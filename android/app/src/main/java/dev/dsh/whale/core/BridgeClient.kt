package dev.dsh.whale.core

import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import dev.dsh.whale.security.ClientSecureHandshake
import dev.dsh.whale.security.CredentialStore
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.security.DeviceIdentity
import dev.dsh.whale.security.HostKeyPinValidator
import dev.dsh.whale.security.PinnedHostSecurity
import dev.dsh.whale.security.SecureRecordCodec
import dev.dsh.whale.security.SecureSession
import dev.dsh.whale.security.SecureSessionException
import dev.dsh.whale.security.SecureSessionStore
import dev.dsh.whale.security.SecureStaticSigner
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import okio.utf8Size

sealed class BridgeRequestFailure(message: String, cause: Throwable? = null) : Exception(message, cause) {
    data class Refused(val failure: BridgeFailure) : BridgeRequestFailure(failure.message, failure)
    data class Timeout(val method: String) : BridgeRequestFailure("$method timed out")
    data class Disconnected(val method: String) : BridgeRequestFailure("$method was cut off by a dropped connection")
    data class Transport(val detail: String, val transportCause: Throwable? = null) : BridgeRequestFailure(detail, transportCause)
    data object NotConnected : BridgeRequestFailure("the bridge is not connected")
    data class NotSent(val method: String, val detail: String = "writer gate closed") :
        BridgeRequestFailure("$method was not sent: $detail")
}

sealed interface BridgeSignal {
    data class Event(val seq: Long, val topic: String, val payload: JsonElement) : BridgeSignal
    data class Gap(val expected: Long, val received: Long) : BridgeSignal
    data class Notice(val text: String) : BridgeSignal
}

enum class RouteMode {
    AUTO, LAN_ONLY, DIRECT_ONLY, RELAY_ONLY, CURRENT_ONLY;

    fun allows(candidate: RouteCandidate, lockedOrigin: String?): Boolean = when (this) {
        AUTO -> true
        LAN_ONLY -> candidate.tier == 0
        DIRECT_ONLY -> candidate.tier == 0 || candidate.tier == 1
        RELAY_ONLY -> candidate.tier == 3
        CURRENT_ONLY -> candidate.origin == lockedOrigin
    }
}

data class ActiveRoute(
    val candidateId: String,
    val origin: String,
    val tier: Int,
    val role: String,
    val transport: String = "websocket",
    val carrier: String = "websocket",
    val connectionGeneration: Long,
    val writerGeneration: Long,
    val encrypted: Boolean = false,
    val handshakeMs: Long = 0L,
    val roundTripMs: Long? = null,
    val directCandidates: Int = 0,
    val directDiagnostic: DirectDiagnostic? = null,
    val relayProvider: String? = null,
    val scheduleActive: Boolean = false,
)

data class WriterLease(
    val connectionGeneration: Long,
    val writerGeneration: Long,
    val candidateId: String,
    val role: String,
)

private open class CandidateAttemptException(message: String, cause: Throwable? = null) : IOException(message, cause)
private class PathCandidateException(message: String, cause: Throwable? = null) : CandidateAttemptException(message, cause)
private class GatewayCandidateException(val status: Int, cause: Throwable) :
    CandidateAttemptException("WebSocket upgrade failed: HTTP $status", cause)
private class CredentialCandidateException(message: String, cause: Throwable? = null) : CandidateAttemptException(message, cause)
private class AeadCandidateException(message: String, cause: Throwable? = null) : CandidateAttemptException(message, cause)
private class StandaloneCandidateException(
    val failure: StandaloneFailureInfo,
    cause: Throwable? = null,
) : CandidateAttemptException("standalone:" + failure.code.wire, cause)

data class SecureClientMaterial(
    val deviceId: String,
    val devicePublicKeySpki: ByteArray,
    val signer: SecureStaticSigner,
)

class BridgeClient(
    private val originProvider: () -> String,
    private val tokenProvider: () -> String?,
    private val log: EventLog,
    private val scope: CoroutineScope,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val policy: ReconnectPolicy = ReconnectPolicy(),
    private val requestTimeoutMillis: Long = 15_000,
    private val candidateProvider: (() -> List<RouteCandidate>)? = null,
    private val pinnedOriginProvider: (() -> String?)? = null,
    private val dialAttemptTimeoutMillis: Long = RACE_ATTEMPT_TIMEOUT_MS,
    private val probeTimeoutMillis: Long = 4_000,
    private val upgradeInitialDelayMillis: Long = 1_000,
    private val upgradeRetryDelayMillis: Long = 10_000,
    private val upgradeCooldownMillis: Long = 3_000,
    private val handoverSettleMillis: Long = 60,
    private val allowLoopbackCandidates: Boolean = false,
    private val credentialProvider: (() -> DeviceCredential?)? = null,
    private val deviceIdentityProvider: (() -> DeviceIdentity)? = null,
    private val secureMaterialProvider: (() -> SecureClientMaterial?)? = null,
    private val secureStore: SecureSessionStore? = null,
    val routeBook: RouteBook = RouteBook(),
    val routeRacer: RouteRacer = RouteRacer(
        maxInFlight = RACE_MAX_IN_FLIGHT,
        staggerMs = RACE_STAGGER_MS,
        tierGraceMs = RACE_TIER_GRACE_MS,
        attemptTimeoutMs = RACE_ATTEMPT_TIMEOUT_MS,
    ),
    private val networkGenerationProvider: (() -> Long)? = null,
    private val networkGenerationFlow: StateFlow<Long>? = null,
    private val networkContextKeyProvider: (() -> String)? = null,
    private val lanContextAvailableProvider: (() -> Boolean)? = null,
    private val discoveredCandidatesProvider: (() -> List<RouteCandidate>)? = null,
    private val rendezvousBaseUrlProvider: (() -> String?)? = null,
    private val rendezvousHttpClient: OkHttpClient? = null,
    private val rendezvousLoopTickMillis: Long = 5_000L,
    private val rendezvousAuthRetryCooldownMillis: Long = 60_000L,
    private val relayFallbackAfterMillis: Long? = null,
    private val livenessTickMillis: Long = 2_000,
    private val livenessProbeMillis: Long = 8_000,
    private val livenessDropMillis: Long = 30_000,
    private val foregroundProbeDeadlineMillis: Long = 6_000,
    private val foregroundReconnectAwayMillis: Long = 10_000,
    private val officialRouteAllowed: (() -> Boolean)? = null,
    fcmEnabled: Boolean = false,
    private val edgeContext: android.content.Context? = null,
    private val customStunServersProvider: () -> List<StunEndpoint> = { emptyList() },
    private val lowPowerModeProvider: () -> Boolean = { false },
    private val standaloneProvider: (() -> StandaloneSessionState)? = null,
) {
    private inner class SocketConnection(
        val generation: Long,
        val candidate: RouteCandidate,
        val networkGeneration: Long,
        var catalogEpoch: Long,
        val useAead: Boolean,
    ) {
        @Volatile var rttMillis: Long = 0L
        @Volatile var bond: RouteBond? = null
        @Volatile var webRtc: WebRtcDirect? = null
        @Volatile var bondNegotiating: Boolean = false
        @Volatile var bondUnavailable: Boolean = false
        val earlyBondFrames = ArrayDeque<String>()
        var nextRouteRefreshMs = 0L
        var routeRefreshNetwork = networkGeneration
        lateinit var socket: WebSocket
        @Volatile var open: Boolean = false
        val opened = CompletableDeferred<Boolean>()
        val closed = CompletableDeferred<Throwable?>()
        val aeadReady = CompletableDeferred<Unit>()
        val sequence = SeqTracker()
        val lastReceivedAt = AtomicLong(System.nanoTime())
        // Bound screenshot bursts per socket. Queued images have no request id or wire deadline yet.
        val imageSlots = Semaphore(2)
        var watchdog: Job? = null
        var writerActive: Boolean = false
        var writerGeneration: Long = 0L
        val sendLock = Any()
        @Volatile var paired: Boolean = false
        @Volatile var peerCapabilities: Set<String> = emptySet()
        val framePackets = FramePacketAssembler()
        @Volatile var helloCompleted: Boolean = false
        @Volatile var offeredSecureSession: Boolean = false
        @Volatile var secureRendezvousCapable: Boolean = false
        @Volatile var secureNegotiating: Boolean = false
        @Volatile var secureActive: Boolean = false
        @Volatile var secureCodec: SecureRecordCodec? = null
        @Volatile var secureHandshake: ClientSecureHandshake? = null
        @Volatile var secureHostIdentity: String? = null
        @Volatile var credential: DeviceCredential? = null
        @Volatile var localSecureMaterial: SecureClientMaterial? = null
        @Volatile var relayGrantSentWriterGeneration: Long = 0L
        @Volatile var flight2Frame: CompletableDeferred<ByteArray>? = null
        @Volatile var aeadSession: BridgeAeadSession? = null
        @Volatile var aeadSecret: String? = null
        @Volatile var terminalError: Throwable? = null
        @Volatile var scheduleEnabled: Boolean = false
        @Volatile var pumpJob: Job? = null
        val scheduler = RelayUplinkScheduler()
        val pumpSignal = Channel<Unit>(Channel.CONFLATED)
    }

    private data class PairingTrustAnchor(
        val deviceId: String,
        val hostPublicKey: String?,
        val hostIdentity: String?,
        val origin: String?,
    )

    private inner class PendingRequest(
        val connection: SocketConnection,
        val method: String,
        val answer: CompletableDeferred<JsonElement>,
        val isWrite: Boolean,
        val writerGeneration: Long,
    ) {
        val unknownWriteRecorded = AtomicBoolean(false)
    }

    private data class HandshakeOutcome(
        val conn: SocketConnection,
        val hello: JsonObject,
        val paired: Boolean,
        val capabilities: Set<String>,
    )

    private sealed interface DialResult {
        data class Connected(val outcome: HandshakeOutcome) : DialResult
        data class Unavailable(
            val reason: String,
            val gatewayStatus: Int? = null,
            val retryAfterMs: Long? = null,
        ) : DialResult
        data class Halted(val failure: StandaloneFailureInfo) : DialResult
        data class CredentialFailed(val reason: String) : DialResult
        data object NetworkChanged : DialResult
    }

    private sealed interface SessionEnd {
        data class Closed(val connection: SocketConnection, val error: Throwable?) : SessionEnd
        data object NetworkChanged : SessionEnd
        data object Stopped : SessionEnd
    }

    private sealed interface SessionEvent {
        data class Closed(val connection: SocketConnection, val error: Throwable?) : SessionEvent
        data class ProbeReady(val source: SocketConnection, val outcome: HandshakeOutcome) : SessionEvent
    }

    private val generation = AtomicLong()
    private val catalogEpochCounter = AtomicLong()
    private val writerGenerationCounter = AtomicLong()
    private val nextRequestId = AtomicLong(1)
    private val unknownWritesCounter = AtomicLong()
    private val pending = ConcurrentHashMap<Long, PendingRequest>()
    private val writerLock = Any()
    private enum class RetryWake { NOW, NEW_ROUTE }
    private val reconnectRequests = Channel<RetryWake>(Channel.CONFLATED)
    private val probeWakeups = Channel<Unit>(Channel.CONFLATED)
    private val rendezvousWakeups = Channel<Unit>(Channel.CONFLATED)
    private val localNetworkGeneration = MutableStateFlow(networkGenerationProvider?.invoke() ?: 1L)
    private val _discoveredCandidates = MutableStateFlow<List<RouteCandidate>>(emptyList())
    private val forceRendezvousRefresh = AtomicBoolean(false)
    @Volatile private var rendezvousCandidates: List<RouteCandidate> = emptyList()
    @Volatile private var lastReadTokenRpcAtMs: Long = 0L
    private val signalBus = SignalPriorityBus(bulkCapacity = SIGNAL_BUFFER - RESERVED_SIGNAL_SLOTS)
    private val running = AtomicBoolean(false)
    private val skipBackoff = AtomicBoolean(false)
    @Volatile private var cooldownUntilMs: Long = 0L
    @Volatile private var bondFailedAtMs: Long? = null
    @Volatile private var learnedHostIdentity: String? = null
    @Volatile private var learnedCandidates: List<RouteCandidate> = emptyList()
    @Volatile private var learnedBootId: String? = null
    @Volatile private var learnedBundleGeneration: Long = 0L
    @Volatile private var learnedPeerCapabilities: Set<String>? = null
    @Volatile private var learnedExpiresAtMs: Long = 0L
    @Volatile private var learnedRawCandidates: kotlinx.serialization.json.JsonArray? = null
    @Volatile private var learnedImmutableHash: ByteArray? = null
    @Volatile private var catalogImmutableHash: ByteArray? = null
    @Volatile private var active: SocketConnection? = null
    private var startJob: Job? = null
    private val credentialFailedIds = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var pairingBootstrapToken: String? = null
    @Volatile private var appForeground: Boolean = true
    @Volatile private var backgroundedAtNanos: Long? = null
    @Volatile internal var isPublicAeadHostOverride: ((String) -> Boolean)? = null
    private val _standaloneFailure = MutableStateFlow<StandaloneFailureInfo?>(null)
    val standaloneFailure: StateFlow<StandaloneFailureInfo?> = _standaloneFailure
    val isStandaloneSession: Boolean get() = standaloneStateNow() is StandaloneSessionState.Active
    @Volatile private var lastStandaloneHalt: StandaloneFailureInfo? = null
    @Volatile private var pinnedTlsClient: Pair<String, OkHttpClient>? = null
    @Volatile private var systemTlsStandaloneClient: OkHttpClient? = null

    private fun standaloneStateNow(): StandaloneSessionState {
        val provider = standaloneProvider ?: return StandaloneSessionState.Disabled
        return try {
            provider()
        } catch (_: Exception) {
            StandaloneSessionState.Blocked(StandaloneFailureInfo(StandaloneErrorCode.BINDING_INCOMPLETE))
        }
    }

    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link
    private val _route = MutableStateFlow<ActiveRoute?>(null)
    val route: StateFlow<ActiveRoute?> = _route
    @Volatile private var lastDirectDiagnostic: DirectDiagnostic? = null
    @Volatile private var lockedOrigin: String? = null
    private val _routeMode = MutableStateFlow(RouteMode.AUTO)
    val routeMode: StateFlow<RouteMode> = _routeMode

    private fun updateDirectDiagnostic(connection: SocketConnection?, diagnostic: DirectDiagnostic) {
        if (connection != null && active !== connection) return
        val previous = lastDirectDiagnostic
        if (previous == diagnostic) return
        lastDirectDiagnostic = diagnostic
        log.write("LINK", diagnostic.logLine())
        synchronized(writerLock) {
            if (connection == null || active === connection) {
                _route.value = _route.value?.copy(directDiagnostic = diagnostic)
            }
        }
    }

    /** True while at least one write RPC has not received a confirmed answer (used to guard host switching). */
    fun hasPendingWrites(): Boolean = synchronized(writerLock) { pending.values.any { it.isWrite } }

    fun selectRouteMode(next: RouteMode): Boolean {
        val current = active
        val lockTo = if (next == RouteMode.CURRENT_ONLY) current?.candidate?.origin else null
        if (next != RouteMode.AUTO && (current == null || !current.paired || current.closed.isCompleted ||
                (!next.allows(current.candidate, lockTo) && selectCandidates(ignoreMode = true).orderedEligible.none { next.allows(it, lockTo) }))) {
            return false
        }
        val reconnect = synchronized(writerLock) {
            if (active !== current || pending.values.any { it.isWrite }) return false
            lockedOrigin = lockTo
            _routeMode.value = next
            val switch = current != null && (!next.allows(current.candidate, lockTo) || (current.bond != null && next != RouteMode.AUTO))
            if (switch) current?.writerActive = false
            switch
        }
        if (next != RouteMode.AUTO) updateDirectDiagnostic(current, DirectDiagnostic(DirectStatusCode.ROUTE_MODE_RESTRICTED))
        if (reconnect || current == null) reconnectNow("route policy") else signalCandidatePoolChanged()
        return true
    }

    internal var directDialer: DirectDialer? = systemDirectDialer(edgeContext)
    internal var loopbackStunPort: Int? = null
    private val autoDirectAvailable get() = edgeContext != null || (allowLoopbackCandidates && loopbackStunPort != null)
    internal fun hasWarmStandby() = active?.bond?.warm == true
    private fun SocketConnection.effectiveTier() = if (bond?.detached == true) 3 else candidate.tier

    private fun permittedByMode(candidate: RouteCandidate): Boolean = _routeMode.value.allows(candidate, lockedOrigin)

    private val _hostCapabilities = MutableStateFlow<Set<String>>(emptySet())
    val hostCapabilities: StateFlow<Set<String>> = _hostCapabilities
    private val _hello = MutableStateFlow<JsonObject?>(null)
    val hello: StateFlow<JsonObject?> = _hello
    private val _activeHostIdentity = MutableStateFlow<String?>(null)
    val activeHostIdentity: StateFlow<String?> = _activeHostIdentity
    private val _secureActive = MutableStateFlow(false)
    val secureActive: StateFlow<Boolean> = _secureActive
    val signals = signalBus.flow
    val isConnected: Boolean get() = active?.let { it.open && !it.closed.isCompleted } == true
    val isSecureSessionActive: Boolean
        get() = active?.let { it.secureActive && it.secureCodec != null && it.open && !it.closed.isCompleted } == true

    private val defaultIdentityLazy by lazy { DeviceIdentity() }
    private val memoryPins = ConcurrentHashMap<String, PinnedHostSecurity>()
    private val readTokenCache = ConcurrentHashMap<String, ReadTokenCredential>()
    @Volatile private var pairingTrustAnchor: PairingTrustAnchor? = null
    @Volatile private var lastRelayGrantPayload: JsonObject? = null
    val unknownWriteCount: Long get() = unknownWritesCounter.get()

    fun currentNetworkGeneration(): Long = networkGenerationProvider?.invoke() ?: localNetworkGeneration.value

    fun notifyNetworkGeneration(generation: Long, available: Boolean = true) = applyNetworkGeneration(generation, available)

    fun updateDiscoveredCandidates(candidates: List<RouteCandidate>) {
        val nowMs = System.currentTimeMillis()
        val sanitized = candidates.filter { candidate ->
            candidate.candidateType == CandidateType.HOST && candidate.tier in 0..1 &&
                (candidate.expiresAt == null || candidate.expiresAt > nowMs)
        }.distinctBy { it.candidateId }
        val previous = _discoveredCandidates.value
        _discoveredCandidates.value = sanitized
        wakeForNewDirectRoute(previous, sanitized)
        probeWakeups.trySend(Unit)
    }

    private fun wakeForNewDirectRoute(previous: List<RouteCandidate>, current: List<RouteCandidate>) {
        if (!running.get() || !appForeground || pairingBootstrapToken != null || _link.value.gatewayStatus == null) return
        val added = current.asSequence().filter { it.tier < 3 && it.hostIdentity != null }.map { it.origin }.toSet() -
            previous.map { it.origin }.toSet()
        // A refreshed lease is not a new path. Keep cooldown, mode, identity and quota checks.
        if (added.isNotEmpty() && selectCandidates().orderedEligible.any { it.tier < 3 && it.origin in added }) {
            reconnectRequests.trySend(RetryWake.NEW_ROUTE)
        }
    }

    fun notifyRouteConfigurationChanged() {
        forceRendezvousRefresh.set(true)
        rendezvousWakeups.trySend(Unit)
        signalCandidatePoolChanged()
    }

    fun invalidateReadToken(hostIdentity: String) {
        readTokenCache.remove(hostIdentity)
        runCatching { effectiveSecureStore()?.clearReadToken(hostIdentity) }
            .onFailure { log.write("WARN", "readToken cache clear failed: ${it.javaClass.simpleName}") }
    }

    fun currentWriterLease(): WriterLease? = synchronized(writerLock) {
        val current = active?.takeIf { it.writerActive && !it.closed.isCompleted } ?: return@synchronized null
        WriterLease(current.generation, current.writerGeneration, current.candidate.candidateId, roleForTier(current.candidate.tier))
    }

    fun setPairingBootstrapToken(token: String?) {
        pairingBootstrapToken = token
    }

    fun appForegrounded() {
        var awayMillis = 0L
        var live = false
        synchronized(this) {
            if (appForeground) return
            appForeground = true
            val since = backgroundedAtNanos
            backgroundedAtNanos = null
            awayMillis = since?.let { ((System.nanoTime() - it).coerceAtLeast(0L)) / 1_000_000L } ?: Long.MAX_VALUE
            live = _link.value is LinkState.Live
        }
        if (!live) {
            log.write("LINK", "app became visible after ${awayMillis}ms away; connection is not live")
            if (awayMillis >= foregroundReconnectAwayMillis &&
                _link.value !is LinkState.Live && running.get() && pairingBootstrapToken == null
            ) reconnectRequests.trySend(RetryWake.NOW)
            return
        }
        probeWakeups.trySend(Unit)
        val connection = active ?: return
        // The watchdog or an authenticated direct lane may have continued exchanging frames while backgrounded.
        val idleMillis = (System.nanoTime() - connection.lastReceivedAt.get()).coerceAtLeast(0L) / 1_000_000L
        val directActive = connection.bond?.hasRecentDirectActivity(15_000L) == true
        if (!directActive && awayMillis >= foregroundReconnectAwayMillis && idleMillis >= foregroundReconnectAwayMillis) {
            log.write("LINK", "app became visible after ${awayMillis}ms away; replacing socket idle for ${idleMillis}ms")
            reconnectNow("foreground")
            return
        }
        log.write("LINK", "app became visible after ${awayMillis}ms away; probing the existing socket")
        scope.launch { probeForeground(connection) }
    }

    fun appBackgrounded() {
        synchronized(this) {
            if (!appForeground) return
            appForeground = false
            backgroundedAtNanos = System.nanoTime()
        }
        log.write("LINK", "app is no longer visible; keeping the socket and its liveness probes")
        active?.let { updateDirectDiagnostic(it, DirectDiagnostic(DirectStatusCode.BACKGROUND_PAUSED)) }
    }

    @Synchronized
    fun start() {
        if (startJob?.isActive == true) return
        val initialStandalone = standaloneStateNow()
        if (initialStandalone is StandaloneSessionState.Blocked) {
            _route.value = null
            _standaloneFailure.value = initialStandalone.failure
            _link.value = LinkState.Failed(initialStandalone.failure.code.wire, initialStandalone.failure.httpStatus)
            running.set(false)
            return
        }
        lastStandaloneHalt = null
        _standaloneFailure.value = null
        credentialFailedIds.clear()
        running.set(true)
        skipBackoff.set(false)
        reconnectRequests.tryReceive().getOrNull()
        startJob = scope.launch {
            coroutineScope {
                launch { watchNetworkGeneration() }
                launch { rendezvousLoop() }
                connectionLoop()
            }
        }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        skipBackoff.set(false)
        val connection = synchronized(writerLock) {
            val current = active
            active = null
            current?.writerActive = false
            current
        }
        if (connection != null) {
            runCatching { connection.socket.close(1000, "client stopped") }
            cleanup(connection)
        }
        startJob?.cancel()
        startJob = null
        bondFailedAtMs = null
        reconnectRequests.tryReceive().getOrNull()
        failAllPending(BridgeRequestFailure.NotConnected)
        _hostCapabilities.value = emptySet()
        _hello.value = null
        _secureActive.value = false
        _route.value = null
        _activeHostIdentity.value = null
        rendezvousCandidates = emptyList()
        _link.value = LinkState.Closed
        learnedCandidates = emptyList()
        learnedHostIdentity = null
        learnedBootId = null
        learnedBundleGeneration = 0L
        lockedOrigin = null
        _routeMode.value = RouteMode.AUTO
        _discoveredCandidates.value = emptyList()
        learnedExpiresAtMs = 0L
        learnedRawCandidates = null
        learnedImmutableHash = null
        catalogImmutableHash = null
        pairingTrustAnchor = null
        learnedPeerCapabilities = null
        lastStandaloneHalt = null
        _standaloneFailure.value = null
        runCatching { pinnedTlsClient?.second?.connectionPool?.evictAll() }
    }

    @Synchronized
    fun restart() {
        stop()
        start()
    }

    fun reconnectNow(reason: String) {
        log.write("LINK", "forced reconnect: $reason")
        if (!running.get()) {
            restart()
            return
        }
        if (startJob?.isActive != true) {
            start()
            return
        }
        credentialFailedIds.clear()
        forceRendezvousRefresh.set(true)
        signalCandidatePoolChanged()
        skipBackoff.set(true)
        if (_link.value is LinkState.Retrying || _link.value is LinkState.Failed) reconnectRequests.trySend(RetryWake.NOW)
        else reconnectRequests.tryReceive().getOrNull()
        active?.let {
            terminate(it, BridgeRequestFailure.Transport("reconnect requested: $reason"))
            it.socket.cancel()
        }
    }

    suspend fun request(method: String, payload: JsonObject = emptyPayload()): JsonObject {
        val result = requestElement(method, payload)
        return result as? JsonObject
            ?: throw EnvelopeException.Malformed("$method answered with a non-object result")
    }

    suspend fun requestElement(method: String, payload: JsonObject = emptyPayload()): JsonElement {
        if (method == ProtocolV1.Method.SESSION_ATTACHMENT || method == ProtocolV1.Method.SESSION_ATTACHMENT_PATH) {
            val owner = active ?: throw BridgeRequestFailure.NotConnected
            return owner.imageSlots.withPermit { sendRequest(method, payload, owner) }
        }
        return sendRequest(method, payload, null)
    }

    private suspend fun sendRequest(method: String, payload: JsonObject, owner: SocketConnection?): JsonElement {
        val context = currentCoroutineContext()
        val isWrite = isBusinessWriteMethod(method)
        val id = nextRequestId.getAndIncrement()
        if (id > 9_007_199_254_740_991) throw IllegalStateException("request id space exhausted")
        if (method == ProtocolV1.Method.RELAY_GRANT && standaloneStateNow() is StandaloneSessionState.Active) {
            throw BridgeRequestFailure.NotSent(method, "relay.grant is disabled on standalone sessions")
        }
        if (method == ProtocolV1.Method.RELAY_GRANT && payload["grant"] != null) {
            lastRelayGrantPayload = payload
        }
        val answer = CompletableDeferred<JsonElement>()
        val sentAt: Long
        val waiter = synchronized(writerLock) {
            val connection = active ?: throw BridgeRequestFailure.NotConnected
            if (owner != null && owner !== connection) throw BridgeRequestFailure.NotConnected
            context.ensureActive()
            val entry = PendingRequest(connection, method, answer, isWrite, connection.writerGeneration)
            sentAt = System.nanoTime()
            transmitLocked(connection, id, method, payload, entry)
            entry
        }
        return try {
            // Keep the same id and deferred. Only a live connection making progress earns one extra read budget.
            var result = withTimeoutOrNull(requestTimeoutMillis) { answer.await() }
            if (result == null && !isWrite && method in PROGRESS_READS && active === waiter.connection &&
                waiter.connection.open && !waiter.connection.closed.isCompleted && waiter.connection.lastReceivedAt.get() > sentAt
            ) {
                result = withTimeoutOrNull(requestTimeoutMillis) { answer.await() }
            }
            if (result == null) {
                markUnknownWrite(waiter)
                throw BridgeRequestFailure.Timeout(method)
            }
            if (method == ProtocolV1.Method.RELAY_GRANT) {
                waiter.connection.relayGrantSentWriterGeneration = waiter.writerGeneration
            }
            result
        } catch (cancel: CancellationException) {
            markUnknownWrite(waiter)
            throw cancel
        } finally {
            pending.remove(id, waiter)
        }
    }

    private fun transmitLocked(connection: SocketConnection, id: Long, method: String, payload: JsonObject, waiter: PendingRequest) {
        if (connection.closed.isCompleted || !connection.open) throw BridgeRequestFailure.NotConnected
        requireSendAllowedLocked(connection, method, waiter)
        val frame = Envelope.request(id, method, payload)
        if (method == ProtocolV1.Method.SESSION_PROMPT) {
            val bytes = frame.utf8Size()
            val singleSealed = connection.useAead && !connection.scheduleEnabled && !connection.secureActive
            if (bytes > ProtocolV1.MAX_FRAME_BYTES ||
                (singleSealed && AeadCrypto.wireBytes(bytes, connection.bond != null) > ProtocolV1.MAX_FRAME_BYTES)
            ) {
                throw BridgeRequestFailure.Refused(BridgeFailure(ProtocolV1.Code.FRAME_TOO_LARGE, "Message too large for this connection"))
            }
        }
        if (connection.scheduleEnabled && method !in PRE_AUTH_METHODS) {
            pending[id] = waiter
            try {
                connection.scheduler.submitRpc(id, method, frame, waiter.isWrite)
            } catch (overflow: RelayUplinkScheduler.QueueOverflowException) {
                pending.remove(id, waiter)
                throw BridgeRequestFailure.NotSent(method, "uplink scheduler queue full")
            } catch (bad: IllegalArgumentException) {
                pending.remove(id, waiter)
                throw BridgeRequestFailure.NotSent(method, "uplink frame cannot be scheduled")
            }
            connection.pumpSignal.trySend(Unit)
            log.sent(frame)
            return
        }
        pending[id] = waiter
        val sent = try {
            if (connection.secureActive) {
                val codec = connection.secureCodec ?: throw BridgeRequestFailure.NotConnected
                synchronized(connection.sendLock) {
                    if (connection.closed.isCompleted || !connection.open) throw BridgeRequestFailure.NotConnected
                    connection.socket.send(codec.sealJSONText(frame).toByteString())
                }
            } else {
                sendInnerFrame(connection, frame)
            }
        } catch (failure: BridgeRequestFailure) {
            pending.remove(id, waiter)
            throw failure
        } catch (error: Exception) {
            pending.remove(id, waiter)
            terminate(connection, PathCandidateException("secure send failed: ${error.javaClass.simpleName}"))
            throw BridgeRequestFailure.NotSent(method, "secure record seal or send failed")
        }
        if (!sent) {
            pending.remove(id, waiter)
            if (connection.secureActive) {
                runCatching { connection.socket.cancel() }
                terminate(connection, PathCandidateException("secure socket rejected encrypted send"))
            }
            throw BridgeRequestFailure.NotSent(method, "socket did not accept frame")
        }
        log.sent(frame)
    }

    private fun sendHeartbeatEnvelope(connection: SocketConnection, frame: String): Boolean {
        if (connection.scheduleEnabled) {
            if (connection.closed.isCompleted || !connection.open) return false
            return try {
                connection.scheduler.submitHeartbeat(frame)
                connection.pumpSignal.trySend(Unit)
                true
            } catch (_: Exception) {
                false
            }
        }
        return try {
            if (connection.secureActive) {
                val codec = connection.secureCodec ?: return false
                synchronized(connection.sendLock) {
                    connection.socket.send(codec.sealJSONText(frame).toByteString())
                }
            } else {
                sendInnerFrame(connection, frame)
            }
        } catch (_: Exception) {
            false
        }
    }

    private enum class PieceSendResult { SENT, DISCARDED_UNSTARTED, TRANSPORT_FAILED }

    private fun startPumpIfNeeded(connection: SocketConnection) {
        if (connection.pumpJob != null) return
        connection.pumpJob = scope.launch { runConnectionPump(connection) }
    }

    private suspend fun runConnectionPump(connection: SocketConnection) {
        try {
            while (currentCoroutineContext().isActive && running.get() && !connection.closed.isCompleted) {
                val initialBatch = synchronized(writerLock) {
                    if (connection.closed.isCompleted || !connection.open) emptyList()
                    else connection.scheduler.pollBatch(PUMP_QUANTUM_PIECES)
                }
                if (initialBatch.isEmpty()) {
                    if (connection.closed.isCompleted || !running.get()) break
                    connection.pumpSignal.receive()
                    continue
                }
                var failedTransport = false
                val droppedRequests = HashSet<Long>()
                for (piece in initialBatch) {
                    if (connection.closed.isCompleted || !running.get() || !currentCoroutineContext().isActive) break
                    val pieceRequestId = piece.requestId
                    if (pieceRequestId != null && pieceRequestId in droppedRequests) continue
                    val outcome = synchronized(writerLock) {
                        if (connection.closed.isCompleted || !connection.open) {
                            PieceSendResult.TRANSPORT_FAILED
                        } else if (piece.firstOfItem && pieceRequestId != null) {
                            val waiter = pending[pieceRequestId]
                            when {
                                waiter == null || waiter.connection !== connection -> {
                                    connection.scheduler.discardRemainingForUnsentFirstItem(pieceRequestId)
                                    PieceSendResult.DISCARDED_UNSTARTED
                                }
                                piece.method != null && isBusinessWriteMethod(piece.method) &&
                                    (!connection.writerActive || waiter.writerGeneration != connection.writerGeneration) -> {
                                    pending.remove(pieceRequestId, waiter)
                                    connection.scheduler.discardRemainingForUnsentFirstItem(pieceRequestId)
                                    waiter.answer.completeExceptionally(
                                        BridgeRequestFailure.NotSent(piece.method, "writer lease changed before scheduled send"),
                                    )
                                    PieceSendResult.DISCARDED_UNSTARTED
                                }
                                else -> sendOneScheduledPiece(connection, piece)
                            }
                        } else {
                            sendOneScheduledPiece(connection, piece)
                        }
                    }
                    when (outcome) {
                        PieceSendResult.SENT -> Unit
                        PieceSendResult.DISCARDED_UNSTARTED -> if (pieceRequestId != null) droppedRequests += pieceRequestId
                        PieceSendResult.TRANSPORT_FAILED -> {
                            // Mid-frame failure (or partial fragment 0) can never be claimed as not_sent.
                            val safeWholeFrameNotSent = piece.firstOfItem && piece.lastOfItem
                            if (pieceRequestId != null && safeWholeFrameNotSent) {
                                val waiter = pending[pieceRequestId]
                                if (waiter != null && waiter.connection === connection && pending.remove(pieceRequestId, waiter)) {
                                    waiter.answer.completeExceptionally(
                                        BridgeRequestFailure.NotSent(waiter.method, "socket did not accept scheduled frame"),
                                    )
                                }
                            } else {
                                failedTransport = true
                            }
                        }
                    }
                    if (failedTransport) break
                }
                if (failedTransport) {
                    terminate(connection, PathCandidateException("scheduled uplink send failed"))
                    break
                }
                if (connection.bond == null && connection.socket.queueSize() > PUMP_HIGH_WATER_BYTES) {
                    delay(PUMP_BACKPRESSURE_DELAY_MS)
                } else {
                    kotlinx.coroutines.yield()
                }
            }
        } catch (_: CancellationException) {
            // Connection closed or client stopped.
        } finally {
            connection.scheduler.clear()
        }
    }

    private fun sendOneScheduledPiece(connection: SocketConnection, piece: ScheduledPiece): PieceSendResult {
        val sent = try {
            synchronized(connection.sendLock) {
                if (connection.closed.isCompleted || !connection.open) return PieceSendResult.TRANSPORT_FAILED
                sendInnerFrame(connection, piece.text)
            }
        } catch (_: Exception) {
            false
        }
        return if (sent) PieceSendResult.SENT else PieceSendResult.TRANSPORT_FAILED
    }

    private fun requireSendAllowedLocked(connection: SocketConnection, method: String, waiter: PendingRequest) {
        if (!catalogConnectionCurrent(connection)) throw BridgeRequestFailure.NotConnected
        if ((method == ProtocolV1.Method.TRANSPORT_ROUTES || method == ProtocolV1.Method.TRANSPORT_BOND) &&
            (!connection.useAead || !connection.paired || method !in connection.peerCapabilities || active !== connection)) {
            throw BridgeRequestFailure.NotSent(method, "device AEAD and route negotiation required")
        }
        if (method == ProtocolV1.Method.TRANSPORT_RENDEZVOUS) {
            if (!connection.secureActive || connection.secureCodec == null || !connection.paired ||
                !connection.offeredSecureSession || !connection.secureRendezvousCapable ||
                ProtocolV1.Capability.SECURE_SESSION !in connection.peerCapabilities ||
                ProtocolV1.Capability.TRANSPORT_RENDEZVOUS !in connection.peerCapabilities
            ) {
                throw BridgeRequestFailure.NotSent(
                    method,
                    "transport.rendezvous.v1 requires Active secure.session.v1 and negotiated capabilities",
                )
            }
            return
        }
        if (connection.secureNegotiating) {
            throw BridgeRequestFailure.NotSent(method, "secure handshake is negotiating")
        }
        if (connection.secureActive) {
            if (method in PRE_AUTH_METHODS) {
                throw BridgeRequestFailure.NotSent(method, "bootstrap method is not allowed on an active secure session")
            }
        } else if (!connection.paired) {
            if (method !in PRE_AUTH_METHODS) {
                throw BridgeRequestFailure.NotSent(method, "unpaired connection only allows pair bootstrap methods")
            }
            return
        }
        if (method in PRE_AUTH_METHODS) return
        if (isBusinessWriteMethod(method)) {
            if (!connection.writerActive) throw BridgeRequestFailure.NotSent(method, "writer is not active (unpaired or non-writer link)")
            if (waiter.writerGeneration != connection.writerGeneration) {
                throw BridgeRequestFailure.NotSent(method, "writer lease generation changed")
            }
        }
    }

    private fun markUnknownWrite(waiter: PendingRequest) {
        if (waiter.isWrite && waiter.unknownWriteRecorded.compareAndSet(false, true)) {
            unknownWritesCounter.incrementAndGet()
        }
    }

    private suspend fun connectionLoop() {
        var failures = 0
        var retryNow = false
        suspend fun waitForRetry(state: LinkState.Retrying) {
            _link.value = state
            retryNow = withTimeoutOrNull(state.delayMillis.coerceAtLeast(1)) { reconnectRequests.receive() } == RetryWake.NOW
            skipBackoff.set(false)
        }
        try {
            while (running.get()) {
                currentCoroutineContext().ensureActive()
                val loopStandalone = standaloneStateNow()
                if (loopStandalone is StandaloneSessionState.Blocked) {
                    running.set(false)
                    _route.value = null
                    _standaloneFailure.value = loopStandalone.failure
                    _link.value = LinkState.Failed(loopStandalone.failure.code.wire, loopStandalone.failure.httpStatus)
                    break
                }
                // A wake-up buys one fresh selection, not a second wait on the same address.
                val routes = selectCandidates(ignoreAddressBackoff = retryNow)
                retryNow = false
                if (routes.orderedEligible.isEmpty()) {
                    // The per-address cooldown can outlast the connection retry timer. Waiting for
                    // a route is not another failed dial, and must not consume the retry budget.
                    val nextDial = routes.skipped.asSequence().filter { it.reason == SkipReason.BACKOFF_ACTIVE }
                        .mapNotNull { routeBook.healthOf(it.candidateId)?.backoffUntilMs }.minOrNull()
                    if (nextDial != null) {
                        val wait = nextDial - System.currentTimeMillis()
                        if (wait > 0) {
                            val prior = _link.value as? LinkState.Retrying
                            waitForRetry(prior?.copy(delayMillis = wait)
                                ?: LinkState.Retrying(failures.coerceAtLeast(1), wait, "waiting for route cooldown"))
                        }
                        continue
                    }
                }
                _link.value = LinkState.Connecting
                reconnectRequests.tryReceive()
                _hostCapabilities.value = emptySet()
                _hello.value = null
                val dial = dialBestCandidate(routes.orderedEligible)
                if (dial is DialResult.NetworkChanged) {
                    failures = 0
                    skipBackoff.set(false)
                    continue
                }
                if (dial !is DialResult.Connected) {
                    val reason = when (dial) {
                        is DialResult.Unavailable -> dial.reason
                        is DialResult.Halted -> dial.failure.code.wire
                        is DialResult.CredentialFailed -> dial.reason
                        is DialResult.NetworkChanged -> "network generation changed"
                        is DialResult.Connected -> "unreachable"
                    }
                    if (dial is DialResult.Unavailable && standaloneStateNow() is StandaloneSessionState.Active) {
                        val prior = _standaloneFailure.value
                        val mapped = when {
                            dial.gatewayStatus != null -> StandaloneErrorCode.fromHttp(dial.gatewayStatus, prior?.code?.wire, dial.retryAfterMs)
                            else -> StandaloneFailureInfo(StandaloneErrorCode.RELAY_UNREACHABLE, null, dial.retryAfterMs)
                        }
                        _standaloneFailure.value = mapped
                    }
                    log.write("WARN", "connection failed: $reason")
                    if (!running.get()) break
                    if (dial is DialResult.Halted) {
                        running.set(false)
                        _route.value = null
                        _standaloneFailure.value = dial.failure
                        _link.value = LinkState.Failed(dial.failure.code.wire, dial.failure.httpStatus)
                        break
                    }
                    if (dial is DialResult.CredentialFailed) {
                        running.set(false)
                        _route.value = null
                        _link.value = LinkState.Failed(reason)
                        break
                    }
                    if (skipBackoff.getAndSet(false)) {
                        failures = 0
                        continue
                    }
                    failures += 1
                    val gateway = (dial as? DialResult.Unavailable)?.gatewayStatus
                    if (!policy.shouldRetry(failures)) {
                        // No more timer-driven dials. Any paired host encountering a non-credential fault may
                        // park and wake on explicit events (new route, network recovery, foreground, or user).
                        val resume = pairingBootstrapToken == null && !tokenProvider().isNullOrBlank()
                        if (!resume) running.set(false)
                        _link.value = LinkState.Failed(reason, gateway)
                        if (!resume) break
                        retryNow = reconnectRequests.receive() == RetryWake.NOW
                        failures = 0
                        skipBackoff.set(false)
                        continue
                    }
                    val wait = maxOf(
                        policy.jittered(policy.delay(failures)),
                        (dial as? DialResult.Unavailable)?.retryAfterMs ?: 0L,
                    )
                    waitForRetry(LinkState.Retrying(failures, wait, reason, gateway))
                    continue
                }
                skipBackoff.set(false)
                val connectedAt = monotonicMs()
                when (val end = serveSession(dial.outcome)) {
                    is SessionEnd.Stopped -> break
                    is SessionEnd.Closed -> {
                        cleanup(end.connection)
                        val standaloneEnd = end.error as? StandaloneCandidateException
                            ?: (end.error?.cause as? StandaloneCandidateException)
                        if (standaloneEnd != null && standaloneEnd.failure.code.halting) {
                            running.set(false)
                            _standaloneFailure.value = standaloneEnd.failure
                            _link.value = LinkState.Failed(standaloneEnd.failure.code.wire, standaloneEnd.failure.httpStatus)
                            break
                        }
                        if (!running.get()) break
                        // Keep backoff across flapping handshakes, not across unrelated healthy sessions.
                        if (monotonicMs() - connectedAt >= minOf(livenessDropMillis, 10_000L)) failures = 0
                        val reason = end.error?.message ?: "the connection ended"
                        log.write("WARN", "connection ended: $reason")
                        if (skipBackoff.getAndSet(false)) {
                            failures = 0
                            continue
                        }
                        failures += 1
                        if (!policy.shouldRetry(failures)) {
                            running.set(false)
                            _link.value = LinkState.Failed(reason)
                            break
                        }
                        val wait = policy.jittered(policy.delay(failures))
                        waitForRetry(LinkState.Retrying(failures, wait, reason))
                    }
                    is SessionEnd.NetworkChanged -> {
                        failures = 0
                        skipBackoff.set(false)
                        continue
                    }
                }
            }
        } finally {
            if (!running.get() && _link.value !is LinkState.Failed) _link.value = LinkState.Closed
        }
    }

    private suspend fun serveSession(initial: HandshakeOutcome): SessionEnd = coroutineScope sessionScope@{
        val events = Channel<SessionEvent>(Channel.UNLIMITED)
        var current = initial.conn
        var currentPaired = initial.paired
        var watchJob: Job? = null
        var upgradeJob: Job? = null

        fun publishState(outcome: HandshakeOutcome) {
            current = outcome.conn
            currentPaired = outcome.paired
            _hello.value = outcome.hello
            _hostCapabilities.value = outcome.capabilities
            _activeHostIdentity.value = resolvedTrustedHostIdentity(current, outcome.hello, outcome.capabilities)
            lastDirectDiagnostic = null
            _route.value = ActiveRoute(
                candidateId = current.candidate.candidateId,
                origin = current.candidate.origin,
                tier = current.candidate.tier,
                role = roleForTier(current.candidate.tier),
                connectionGeneration = current.generation,
                writerGeneration = current.writerGeneration,
                encrypted = current.useAead || current.secureActive,
                handshakeMs = current.rttMillis,
                directCandidates = outcome.hello.obj("transport")?.array("candidates")?.size ?: 0,
                relayProvider = (standaloneStateNow() as? StandaloneSessionState.Active)?.binding?.relayProvider,
                scheduleActive = current.scheduleEnabled && current.useAead,
            )
            _secureActive.value = current.secureActive && current.secureCodec != null
            startWatchdog(current)
            watchJob?.cancel()
            upgradeJob?.cancel()
            val watched = current
            watchJob = this@sessionScope.launch {
                val reason = watched.closed.await()
                events.trySend(SessionEvent.Closed(watched, reason))
            }
            if (currentPaired && (current.candidate.tier > 0 || ProtocolV1.Capability.TRANSPORT_ROUTES in outcome.capabilities)) {
                upgradeJob = this@sessionScope.launch { upgradeProbeLoop(watched, events) }
            }
        }

        try {
            val accepted = synchronized(writerLock) {
                if (current.networkGeneration == currentNetworkGeneration() && catalogConnectionCurrent(current) &&
                    permittedByMode(current.candidate)) {
                    val previous = active
                    active = current
                    current.writerActive = currentPaired
                    if (currentPaired) current.writerGeneration = writerGenerationCounter.incrementAndGet()
                    previous?.let { it.writerActive = false }
                    true
                } else {
                    false
                }
            }
            if (!accepted) {
                cleanup(current)
                return@sessionScope SessionEnd.NetworkChanged
            }
            publishState(initial)
            _standaloneFailure.value = null
            _link.value = LinkState.Live(currentPaired)
            emitSignal(BridgeSignal.Notice(if (currentPaired) "paired host connected" else "unpaired host connected"), current)
            maybeLearnTransport(initial.hello, currentPaired, initial.capabilities)
            _activeHostIdentity.value = resolvedTrustedHostIdentity(current, initial.hello, initial.capabilities)
            recordVerifiedRouteSuccess(current, initial)
            maybeResendRelayGrant(this@sessionScope, current)
            if (currentPaired && current.useAead && ProtocolV1.Capability.TRANSPORT_BOND in initial.capabilities) {
                this@sessionScope.launch {
                    try { tryBond(current) }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (error: Throwable) {
                        log.write("LINK", "alternate paths unavailable; keeping relay (${error.javaClass.simpleName})")
                    }
                }
            }

            while (running.get()) {
                val event = events.receive()
                when (event) {
                    is SessionEvent.Closed -> {
                        if (event.connection !== current) continue
                        return@sessionScope SessionEnd.Closed(current, event.error)
                    }
                    is SessionEvent.ProbeReady -> {
                        if (event.source !== current) {
                            cleanup(event.outcome.conn)
                            continue
                        }
                        val outcome = event.outcome
                        val target = outcome.conn
                        if (!canAttemptHandover(current, target, outcome.paired, outcome.capabilities)) {
                            cleanup(target)
                            continue
                        }
                        delay(handoverSettleMillis)
                        val now = System.currentTimeMillis()
                        val committed = synchronized(writerLock) {
                            if (running.get() && active === current && !current.closed.isCompleted &&
                                current.effectiveTier() > target.candidate.tier && now >= cooldownUntilMs &&
                                target.networkGeneration == currentNetworkGeneration() &&
                                catalogConnectionCurrent(target) && permittedByMode(target.candidate) &&
                                hasRequiredP2pCapability(target.candidate, outcome.capabilities) &&
                                probeSecureActiveOk(target.candidate, target, outcome.capabilities) &&
                                !isExpired(target.candidate, now) && target.open && !target.closed.isCompleted &&
                                // Closing the old socket would also abort a slow snapshot or catalog read.
                                outcome.paired && pending.values.none { it.isWrite || it.connection === current }
                            ) {
                                current.writerActive = false
                                target.writerActive = true
                                target.writerGeneration = writerGenerationCounter.incrementAndGet()
                                active = target
                                cooldownUntilMs = now + upgradeCooldownMillis
                                true
                            } else {
                                false
                            }
                        }
                        if (!committed) {
                            cleanup(target)
                            continue
                        }
                        val old = current
                        publishState(outcome)
                        runCatching { old.socket.close(1000, "route upgraded") }
                        cleanup(old)
                        _standaloneFailure.value = null
                        _link.value = LinkState.Live(currentPaired)
                        emitSignal(BridgeSignal.Gap(expected = 1L, received = 0L), target)
                        emitSignal(BridgeSignal.Notice("route upgraded to ${roleForTier(target.candidate.tier)}"), target)
                        maybeLearnTransport(outcome.hello, outcome.paired, outcome.capabilities)
                        _activeHostIdentity.value = resolvedTrustedHostIdentity(target, outcome.hello, outcome.capabilities)
                        recordVerifiedRouteSuccess(target, outcome)
                        maybeResendRelayGrant(this@sessionScope, target)
                        log.write("LINK", "upgraded active route to tier=${target.candidate.tier} origin=${target.candidate.origin}")
                    }
                }
            }
            return@sessionScope SessionEnd.Stopped
        } finally {
            watchJob?.cancel()
            upgradeJob?.cancel()
            events.close()
        }
    }

    private fun hasRequiredP2pCapability(candidate: RouteCandidate, capabilities: Set<String>): Boolean =
        (candidate.source == "legacy" && candidate.hostIdentity == null) ||
            ProtocolV1.Capability.TRANSPORT_P2P in capabilities

    private fun catalogConnectionCurrent(connection: SocketConnection): Boolean =
        connection.candidate.source == "legacy" || connection.catalogEpoch == catalogEpochCounter.get()

    private fun advanceCatalogEpochIfNewDirectory(immutableHash: ByteArray) {
        val stale = synchronized(writerLock) {
            if (catalogImmutableHash?.contentEquals(immutableHash) == true) return
            val hadDirectory = catalogImmutableHash != null
            catalogImmutableHash = immutableHash.copyOf()
            val nextEpoch = catalogEpochCounter.incrementAndGet()
            val current = active
            if (!hadDirectory && current != null && current.candidate.source != "legacy") {
                current.catalogEpoch = nextEpoch
            }
            current?.takeIf { hadDirectory && it.candidate.source != "legacy" && it.catalogEpoch != nextEpoch }
                ?.also { it.writerActive = false }
        }
        stale?.let { cleanup(it) }
        signalCandidatePoolChanged()
    }

    private fun canAttemptHandover(
        current: SocketConnection,
        target: SocketConnection,
        paired: Boolean,
        capabilities: Set<String>,
    ): Boolean {
        val now = System.currentTimeMillis()
        return running.get() && active === current && !current.closed.isCompleted &&
            target.networkGeneration == currentNetworkGeneration() &&
            catalogConnectionCurrent(target) && permittedByMode(target.candidate) &&
            current.effectiveTier() > target.candidate.tier && now >= cooldownUntilMs &&
            hasRequiredP2pCapability(target.candidate, capabilities) &&
            probeSecureActiveOk(target.candidate, target, capabilities) &&
            !isExpired(target.candidate, now) && target.open && !target.closed.isCompleted && paired
    }

    private fun probeSecureActiveOk(
        candidate: RouteCandidate,
        connection: SocketConnection,
        capabilities: Set<String>,
    ): Boolean {
        if (standaloneStateNow() is StandaloneSessionState.Active &&
            (!connection.useAead || connection.aeadSession?.ready != true)
        ) return false
        val identity = candidate.hostIdentity ?: connection.secureHostIdentity
        val pin = currentPin(candidate.origin, connection.credential?.deviceId ?: connection.localSecureMaterial?.deviceId, identity)
        val secureExpected = (connection.offeredSecureSession && ProtocolV1.Capability.SECURE_SESSION in capabilities) ||
            pin?.securePinned == true
        return !secureExpected || (connection.secureActive && connection.secureCodec != null)
    }

    private fun maybeResendRelayGrant(sessionScope: CoroutineScope, target: SocketConnection) {
        if (standaloneStateNow() is StandaloneSessionState.Active) return
        val payload = lastRelayGrantPayload ?: return
        sessionScope.launch {
            try {
                val sendGeneration: Long? = synchronized(writerLock) {
                    if (standaloneStateNow() is StandaloneSessionState.Active ||
                        active !== target || !target.writerActive || !target.open || target.closed.isCompleted ||
                        !catalogConnectionCurrent(target) ||
                        "relay.tier.v1" !in target.peerCapabilities ||
                        target.relayGrantSentWriterGeneration == target.writerGeneration
                    ) {
                        null
                    } else {
                        target.relayGrantSentWriterGeneration = target.writerGeneration
                        target.writerGeneration
                    }
                } ?: return@launch
                requestOn(target, ProtocolV1.Method.RELAY_GRANT, payload)
                log.write("ACCOUNT", "relay.grant delivered for writer generation $sendGeneration")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                log.write("WARN", "relay.grant generation delivery failed: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun validateRouteDirectory(hello: JsonObject, expectedIdentity: String?, encrypted: Boolean): VerifiedBundle {
        if (!encrypted) throw PathCandidateException("route directory requires device AEAD")
        val directory = hello.obj("transport") ?: throw PathCandidateException("missing route directory")
        val identity = expectedIdentity ?: directory.string("hostIdentity")
            ?: throw PathCandidateException("missing route identity")
        return try {
            RendezvousBundleVerifier.verifySignedBundle(directory, identity, identity, System.currentTimeMillis())
        } catch (_: Exception) {
            throw PathCandidateException("invalid signed route directory")
        }
    }

    private suspend fun refreshRouteDirectory(current: SocketConnection) {
        val identity = learnedHostIdentity ?: return
        if (ProtocolV1.Capability.TRANSPORT_ROUTES !in current.peerCapabilities || !current.useAead ||
            !current.paired || active !== current || !appForeground || current.closed.isCompleted
        ) return
        val now = System.currentTimeMillis()
        val net = currentNetworkGeneration()
        if (now < current.nextRouteRefreshMs && net == current.routeRefreshNetwork) return
        current.nextRouteRefreshMs = now + 15_000L
        current.routeRefreshNetwork = net
        try {
            val start = System.nanoTime()
            val reply = requestOn(current, ProtocolV1.Method.TRANSPORT_ROUTES, buildJsonObject {})
            val elapsed = (System.nanoTime() - start).coerceAtLeast(0) / 1_000_000L
            val verified = validateRouteDirectory(reply, identity, true)
            synchronized(writerLock) {
                if (active !== current || current.closed.isCompleted || currentNetworkGeneration() != net ||
                    !running.get() || !current.writerActive || learnedHostIdentity != identity
                ) return
                current.nextRouteRefreshMs = minOf(now + 45_000L, verified.expiresAt - 20_000L).coerceAtLeast(now + 5_000L)
                maybeLearnTransport(reply, true, current.peerCapabilities)
                if (active === current && current.writerActive) {
                    _route.value = _route.value?.copy(roundTripMs = elapsed, directCandidates = learnedCandidates.size)
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            log.write("LINK", "route refresh unavailable; keeping the authenticated connection")
        }
    }

    private fun isVerifiedDirectCandidate(candidate: RouteCandidate): Boolean =
        candidate.tier == 0 || (candidate.tier == 1 && candidate.source != "legacy")

    private suspend fun tryBond(c: SocketConnection) {
        // After a bond failure, keep the replacement AEAD socket stable during recovery cooldown and bulk reads.
        val coolingDown = bondFailedAtMs?.let { monotonicMs() - it < BOND_FAILURE_COOLDOWN_MS } == true
        if (coolingDown || (bondFailedAtMs != null && pending.values.any { it.connection === c && it.method in PROGRESS_READS })) return
        if (c.bond != null || c.bondNegotiating || c.bondUnavailable || !c.paired || !c.useAead || active !== c) return
        if (!appForeground) {
            updateDirectDiagnostic(c, DirectDiagnostic(DirectStatusCode.BACKGROUND_PAUSED))
            return
        }
        if (_routeMode.value != RouteMode.AUTO || pinnedOriginProvider?.invoke() != null) {
            updateDirectDiagnostic(c, DirectDiagnostic(DirectStatusCode.ROUTE_MODE_RESTRICTED))
            return
        }
        if (ProtocolV1.Capability.TRANSPORT_BOND !in c.peerCapabilities ||
            ProtocolV1.Capability.TRANSPORT_ROUTES !in c.peerCapabilities
        ) {
            updateDirectDiagnostic(c, DirectDiagnostic(DirectStatusCode.CAPABILITY_MISSING))
            return
        }
        val direct = directDialer?.takeIf { ProtocolV1.Capability.DIRECT_QUIC in c.peerCapabilities }
        val standby = isVerifiedDirectCandidate(c.candidate)
        if (standby && selectCandidates().orderedEligible.none { it.tier == 3 }) return
        if (!standby && (!autoDirectAvailable || ProtocolV1.Capability.AUTO_DIRECT !in c.peerCapabilities)) {
            updateDirectDiagnostic(c, DirectDiagnostic(DirectStatusCode.CAPABILITY_MISSING))
        }
        val discover = !standby && autoDirectAvailable && ProtocolV1.Capability.AUTO_DIRECT in c.peerCapabilities
        val claimed = synchronized(writerLock) {
            if (active !== c || !c.writerActive || c.closed.isCompleted || c.bond != null ||
                c.bondNegotiating || c.bondUnavailable || _routeMode.value != RouteMode.AUTO ||
                pinnedOriginProvider?.invoke() != null
            ) {
                false
            } else {
                c.bondNegotiating = true
                true
            }
        }
        if (!claimed) return
        val relayHost = runCatching { URI.create(c.candidate.origin).host?.removePrefix("[")?.removeSuffix("]") }.getOrNull()
        try {
            val offer = requestOn(c, ProtocolV1.Method.TRANSPORT_BOND, buildJsonObject {
                put("standby", standby); put("direct", direct != null)
                if (discover) put("auto", true)
            })
            if (!standby) {
                when (offer.string("auto")) {
                    null, "off" -> updateDirectDiagnostic(c, DirectDiagnostic(DirectStatusCode.HOST_POLICY_OFF))
                    "lan" -> updateDirectDiagnostic(c, DirectDiagnostic(DirectStatusCode.HOST_POLICY_LAN_ONLY))
                    else -> if (lowPowerModeProvider()) {
                        updateDirectDiagnostic(c, DirectDiagnostic(DirectStatusCode.LOW_POWER_PAUSED))
                    }
                }
            }
            val webRtcAllowed = edgeContext != null && ProtocolV1.Capability.WEBRTC in c.peerCapabilities
            val effectiveOffer = if (standaloneStateNow() is StandaloneSessionState.Active) {
                JsonObject(offer + ("edges" to JsonArray(emptyList())))
            } else {
                offer
            }
            if (!RouteBond.hasAlternatePaths(effectiveOffer, allowLoopbackCandidates, standby, direct, discover, webRtcAllowed)) {
                c.bondUnavailable = true
                return
            }
            var installedBond: RouteBond? = null
            synchronized(writerLock) {
                if (active !== c || !c.writerActive || c.closed.isCompleted || c.bond != null || _routeMode.value != RouteMode.AUTO) return
                fun mayKeepDirect() = active === c && c.writerActive && !c.closed.isCompleted &&
                    _routeMode.value == RouteMode.AUTO && pinnedOriginProvider?.invoke() == null
                fun mayDiscover(): Boolean {
                    val bondRef = c.bond
                    val hasSignaling = bondRef == null || !bondRef.detached || bondRef.reliableSignalingReady
                    if (!appForeground) {
                        updateDirectDiagnostic(c, DirectDiagnostic(DirectStatusCode.BACKGROUND_PAUSED))
                        return false
                    }
                    if (!hasSignaling) {
                        updateDirectDiagnostic(c, DirectDiagnostic(DirectStatusCode.NO_SIGNALING_PATH))
                        return false
                    }
                    return mayKeepDirect()
                }
                val failureReason = AtomicReference("unknown")
                val bond = RouteBond(scope, effectiveOffer, edgeContext, allowLoopbackCandidates, standby, direct,
                    automatic = if (!discover) null else AutomaticDirect(
                        fixture = loopbackStunPort.takeIf { allowLoopbackCandidates },
                        allowed = ::mayDiscover,
                        keepVerified = ::mayKeepDirect,
                        wifi = { lanContextAvailableProvider?.invoke() ?: true },
                        generation = ::currentNetworkGeneration,
                        exchange = { query ->
                            check(mayDiscover())
                            requestOn(c, ProtocolV1.Method.TRANSPORT_BOND, buildJsonObject { put("exchange", query) })
                        },
                        relayStunHost = relayHost,
                        customStunServers = customStunServersProvider,
                        lowPowerMode = lowPowerModeProvider,
                        onDiagnostic = { diag -> updateDirectDiagnostic(c, diag) },
                    ),
                    primarySend = { packet -> c.socket.send(packet) },
                    deliver = { sealed ->
                        if (active === c && !c.closed.isCompleted) {
                            c.lastReceivedAt.set(System.nanoTime())
                            c.aeadSession?.handleWireText(sealed)
                        }
                    },
                    fail = {
                        if (active === c && !c.closed.isCompleted) {
                            val reason = failureReason.get()
                            log.write("WARN", "bond failed: $reason")
                            bondFailedAtMs = monotonicMs()
                            terminate(c, PathCandidateException("bond offline: $reason"))
                        }
                    },
                    report = { type, elapsed ->
                        synchronized(writerLock) {
                            if (active === c) _route.value = _route.value?.copy(
                                carrier = if (type == "primary") "websocket" else type,
                                roundTripMs = elapsed.takeIf { it > 0 } ?: _route.value?.roundTripMs,
                            )
                        }
                    },
                    onActivity = {
                        if (active === c && !c.closed.isCompleted) {
                            c.lastReceivedAt.set(System.nanoTime())
                        }
                    },
                    lowPowerMode = lowPowerModeProvider,
                    onDiagnostic = { diag -> updateDirectDiagnostic(c, diag) },
                    onFailureReason = { reason -> failureReason.set(reason) },
                )
                synchronized(c.sendLock) {
                    if (active !== c || !c.writerActive || c.closed.isCompleted || c.bond != null || _routeMode.value != RouteMode.AUTO) {
                        bond.close()
                        return
                    }
                    c.bond = bond
                    installedBond = bond
                    bond.start()
                    while (c.earlyBondFrames.isNotEmpty()) {
                        bond.primaryReceive(c.earlyBondFrames.removeFirst())
                    }
                    c.bondNegotiating = false
                }
            }
            if (installedBond != null && webRtcAllowed && edgeContext != null && effectiveOffer["webrtc"]?.toString() == "true") {
                try {
                    val directWebRtc = WebRtcDirect(
                        edgeContext, installedBond, WebRtcDirect.iceServers(customStunServersProvider()),
                        maySignal = { active === c && c.bond === installedBond && c.writerActive && c.open && !c.closed.isCompleted },
                        log = { reason -> log.write("LINK", reason) },
                    )
                    val start = synchronized(writerLock) {
                        if (active !== c || !c.writerActive || c.closed.isCompleted || c.webRtc != null) false
                        else { c.webRtc = directWebRtc; true }
                    }
                    if (start) scope.launch {
                        directWebRtc.start { payload -> requestOn(c, ProtocolV1.Method.TRANSPORT_WEBRTC, payload) }
                    } else directWebRtc.close()
                } catch (cancel: CancellationException) { throw cancel }
                catch (error: Throwable) {
                    log.write("LINK", "webrtc unavailable: ${error.javaClass.simpleName}")
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            updateDirectDiagnostic(c, DirectDiagnostic(DirectStatusCode.EXCHANGE_FAILED))
            log.write("LINK", "alternate paths unavailable; keeping relay")
        } finally {
            synchronized(c.sendLock) {
                c.bondNegotiating = false
                c.earlyBondFrames.clear()
            }
        }
    }

    private suspend fun upgradeProbeLoop(current: SocketConnection, events: Channel<SessionEvent>) {
        delay(upgradeInitialDelayMillis)
        while (currentCoroutineContext().isActive && running.get() && active === current && !current.closed.isCompleted) {
            refreshRouteDirectory(current)
            tryBond(current)
            val activeTier = current.effectiveTier()
            if (activeTier == 0) {
                withTimeoutOrNull(upgradeRetryDelayMillis.coerceAtLeast(1L)) { probeWakeups.receive() }
                continue
            }
            val nowMs = System.currentTimeMillis()
            val netGen = currentNetworkGeneration()
            if (nowMs >= cooldownUntilMs) {
                val targets = selectCandidates().orderedEligible.filter { it.tier < activeTier }.take(MAX_RACE_CANDIDATES)
                if (targets.isNotEmpty()) {
                    val raceResult = routeRacer.race(
                        candidates = targets,
                        networkGeneration = netGen,
                        networkGenerationFlow = localNetworkGeneration,
                        currentNetworkGeneration = { currentNetworkGeneration() },
                        activeCandidateId = current.candidate.candidateId.takeUnless { current.bond?.detached == true },
                        preferredCandidateId = preferredRecentCandidateId(targets),
                        healthScoreOf = { candidate -> healthScoreFor(candidate) },
                        relayAlreadyLive = true,
                        relayFallbackAfterMs = null,
                        onDiscard = { winner -> (winner.payload as? HandshakeOutcome)?.conn?.let(::cleanup) },
                    ) { candidate ->
                        probeRaceCandidate(
                            candidate = candidate,
                            timeoutMillis = minOf(probeTimeoutMillis, RACE_ATTEMPT_TIMEOUT_MS),
                            networkGeneration = netGen,
                            allowUnpairedBootstrap = false,
                        )
                    }
                    when (raceResult) {
                        is RouteRaceResult.Won -> {
                            val outcome = raceResult.winner.payload as? HandshakeOutcome
                            if (outcome != null) {
                                if (!canAttemptHandover(current, outcome.conn, outcome.paired, outcome.capabilities)) {
                                    cleanup(outcome.conn)
                                } else {
                                    val sent = events.trySend(SessionEvent.ProbeReady(current, outcome))
                                    if (!sent.isSuccess) cleanup(outcome.conn)
                                    else delay(upgradeCooldownMillis.coerceAtLeast(handoverSettleMillis))
                                }
                            }
                        }
                        is RouteRaceResult.Ended -> {
                            if (raceResult.reason == RouteRaceEndReason.CREDENTIAL_FAILED) {
                                raceResult.credentialFailedCandidateId?.let { failedId ->
                                    credentialFailedIds.add(failedId)
                                    routeBook.recordCredentialFailure(failedId)
                                }
                                log.write("WARN", "upgrade probe stopped on credential refusal; active route kept")
                            }
                        }
                    }
                }
            }
            if (!currentCoroutineContext().isActive || active !== current || current.closed.isCompleted) break
            withTimeoutOrNull(upgradeRetryDelayMillis.coerceAtLeast(1L)) { probeWakeups.receive() }
        }
    }

    private suspend fun dialBestCandidate(ordered: List<RouteCandidate>): DialResult {
        if (ordered.isEmpty()) return DialResult.Unavailable("no eligible route candidates")
        var lastReason = "no route candidates"
        val gatewayFailure = AtomicReference<GatewayCandidateException?>()
        val standaloneFailureRef = AtomicReference<StandaloneFailureInfo?>(null)
        var aeadPolicyFailure = false
        val netGen = currentNetworkGeneration()
        val raceResult = routeRacer.race(
            candidates = ordered,
            networkGeneration = netGen,
            networkGenerationFlow = localNetworkGeneration,
            currentNetworkGeneration = { currentNetworkGeneration() },
            activeCandidateId = active?.candidate?.candidateId,
            preferredCandidateId = preferredRecentCandidateId(ordered),
            healthScoreOf = { candidate -> healthScoreFor(candidate) },
            relayAlreadyLive = false,
            relayFallbackAfterMs = relayFallbackAfterMillis,
            onDiscard = { winner -> (winner.payload as? HandshakeOutcome)?.conn?.let(::cleanup) },
        ) { candidate ->
            probeRaceCandidate(
                candidate = candidate,
                timeoutMillis = minOf(dialAttemptTimeoutMillis, RACE_ATTEMPT_TIMEOUT_MS),
                networkGeneration = netGen,
                allowUnpairedBootstrap = true,
                onFailureReason = { reason ->
                    lastReason = reason
                    log.write("LINK", "candidate tier=${candidate.tier} origin=${candidate.origin} failed: $reason")
                },
                onGatewayFailure = gatewayFailure::set,
                onAeadFailure = { aeadPolicyFailure = true },
                onStandaloneFailure = { info ->
                    val current = standaloneFailureRef.get()
                    if (info.code.halting || current == null) standaloneFailureRef.set(info)
                    _standaloneFailure.value = standaloneFailureRef.get()
                },
            )
        }
        return when (raceResult) {
            is RouteRaceResult.Won -> {
                val outcome = raceResult.winner.payload as? HandshakeOutcome
                if (outcome == null || !outcome.conn.open || outcome.conn.closed.isCompleted) {
                    outcome?.conn?.let(::cleanup)
                    DialResult.Unavailable("race winner closed before commit")
                } else {
                    DialResult.Connected(outcome)
                }
            }
            is RouteRaceResult.Ended -> when (raceResult.reason) {
                RouteRaceEndReason.CREDENTIAL_FAILED -> {
                    val halt = lastStandaloneHalt ?: standaloneFailureRef.get()?.takeIf { it.code.halting }
                    if (halt != null) {
                        lastStandaloneHalt = null
                        DialResult.Halted(halt)
                    } else if (aeadPolicyFailure) {
                        DialResult.Unavailable(lastReason)
                    } else {
                        val failedId = raceResult.credentialFailedCandidateId
                        if (failedId != null) {
                            credentialFailedIds.add(failedId)
                            routeBook.recordCredentialFailure(failedId)
                        }
                        log.write("WARN", "credential refused on candidate $failedId; relay/direct cycling suppressed")
                        DialResult.CredentialFailed("credential refused: $lastReason")
                    }
                }
                RouteRaceEndReason.NETWORK_GENERATION_CHANGED -> DialResult.NetworkChanged
                // A slow LAN timeout should not hide a concrete gateway response. A winner or
                // credential refusal above always takes precedence over a failed candidate.
                RouteRaceEndReason.ALL_FAILED -> {
                    val standaloneInfo = standaloneFailureRef.get()
                    val gateway = gatewayFailure.get()
                    when {
                        standaloneInfo != null -> DialResult.Unavailable(
                            standaloneInfo.code.wire,
                            standaloneInfo.httpStatus ?: gateway?.status,
                            standaloneInfo.retryAfterMs,
                        )
                        gateway != null -> DialResult.Unavailable(gateway.message ?: lastReason, gateway.status)
                        else -> DialResult.Unavailable(lastReason)
                    }
                }
            }
        }
    }

    private suspend fun probeRaceCandidate(
        candidate: RouteCandidate,
        timeoutMillis: Long,
        networkGeneration: Long,
        allowUnpairedBootstrap: Boolean,
        onFailureReason: (String) -> Unit = {},
        onGatewayFailure: (GatewayCandidateException) -> Unit = {},
        onAeadFailure: () -> Unit = {},
        onStandaloneFailure: (StandaloneFailureInfo) -> Unit = {},
    ): RouteProbeResult {
        currentCoroutineContext().ensureActive()
        if (!running.get()) return RouteProbeResult.Failed(RouteProbeFailureKind.ADDRESS)
        if (standaloneStateNow() is StandaloneSessionState.Blocked) {
            return RouteProbeResult.Failed(RouteProbeFailureKind.ADDRESS)
        }
        val startedNs = System.nanoTime()
        return try {
            val outcome = performHandshake(candidate, timeoutMillis)
            val rttMs = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
            outcome.conn.rttMillis = rttMs
            if (!catalogConnectionCurrent(outcome.conn)) {
                cleanup(outcome.conn)
                onFailureReason("catalog epoch changed during candidate handshake")
                return RouteProbeResult.Failed(RouteProbeFailureKind.UNAVAILABLE)
            }
            val standaloneNow = standaloneStateNow() is StandaloneSessionState.Active
            val acceptable: Boolean
            val unpairedCredentialFailure: Boolean
            if (standaloneNow) {
                val bootstrapUnpairedOk = allowUnpairedBootstrap && pairingBootstrapToken != null &&
                    candidate.source == "legacy" && outcome.conn.useAead
                acceptable = (outcome.paired && outcome.conn.useAead &&
                    probeSecureActiveOk(candidate, outcome.conn, outcome.capabilities) &&
                    hasRequiredP2pCapability(candidate, outcome.capabilities)) || bootstrapUnpairedOk
                unpairedCredentialFailure = !outcome.paired && !bootstrapUnpairedOk
            } else {
                acceptable = if (allowUnpairedBootstrap) {
                    candidate.source == "legacy" || outcome.paired
                } else {
                    outcome.paired && probeSecureActiveOk(candidate, outcome.conn, outcome.capabilities) &&
                        hasRequiredP2pCapability(candidate, outcome.capabilities)
                }
                unpairedCredentialFailure =
                    !outcome.paired && (!allowUnpairedBootstrap || candidate.source != "legacy")
            }
            if (unpairedCredentialFailure) {
                cleanup(outcome.conn)
                routeBook.recordCredentialFailure(candidate.candidateId)
                credentialFailedIds.add(candidate.candidateId)
                onFailureReason("unpaired hello refused on non-bootstrap candidate")
                RouteProbeResult.Failed(RouteProbeFailureKind.CREDENTIAL)
            } else if (!acceptable || outcome.conn.closed.isCompleted || !outcome.conn.open ||
                (networkGenerationProvider != null && outcome.conn.networkGeneration != currentNetworkGeneration())
            ) {
                cleanup(outcome.conn)
                routeBook.recordAddressFailure(candidate.candidateId, networkGeneration, System.currentTimeMillis())
                onFailureReason("hello/auth/capability verification failed")
                RouteProbeResult.Failed(RouteProbeFailureKind.UNAVAILABLE)
            } else {
                routeBook.recordProbeSuccess(candidate.candidateId, rttMs, networkGeneration, monotonicMs())
                RouteProbeResult.Ready(rttMs = rttMs, payload = outcome)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: StandaloneCandidateException) {
            onStandaloneFailure(error.failure)
            onFailureReason(error.failure.code.wire)
            if (error.failure.code.halting) {
                lastStandaloneHalt = error.failure
                credentialFailedIds.add(candidate.candidateId)
                RouteProbeResult.Failed(RouteProbeFailureKind.CREDENTIAL)
            } else {
                routeBook.recordAddressFailure(candidate.candidateId, networkGeneration, System.currentTimeMillis())
                RouteProbeResult.Failed(RouteProbeFailureKind.ADDRESS)
            }
        } catch (aead: AeadCandidateException) {
            onAeadFailure()
            onFailureReason(aead.message ?: "AEAD handshake failed")
            RouteProbeResult.Failed(RouteProbeFailureKind.CREDENTIAL)
        } catch (credential: CredentialCandidateException) {
            routeBook.recordCredentialFailure(candidate.candidateId)
            credentialFailedIds.add(candidate.candidateId)
            onFailureReason(credential.message ?: "credential refused")
            RouteProbeResult.Failed(RouteProbeFailureKind.CREDENTIAL)
        } catch (error: Throwable) {
            if (error is GatewayCandidateException) onGatewayFailure(error)
            val reason = error.message ?: error.javaClass.simpleName
            onFailureReason(reason)
            routeBook.recordAddressFailure(candidate.candidateId, networkGeneration, System.currentTimeMillis())
            RouteProbeResult.Failed(RouteProbeFailureKind.ADDRESS)
        }
    }

    private fun selectCandidates(ignoreMode: Boolean = false, ignoreAddressBackoff: Boolean = false): SelectionResult {
        val standaloneState = standaloneStateNow()
        if (standaloneState is StandaloneSessionState.Blocked) return SelectionResult(emptyList(), emptyList())
        val nowMs = System.currentTimeMillis()
        val netGen = currentNetworkGeneration()
        val contextKey = currentNetworkContextKey()
        val supplied = candidateProvider?.let { provider ->
            runCatching { provider() }.getOrDefault(emptyList())
        } ?: emptyList()
        val legacyBase = if (supplied.isEmpty()) {
            listOfNotNull(runCatching { RouteCandidate.legacyAuto(originProvider()) }.getOrNull())
        } else {
            supplied
        }
        val base = if (standaloneState is StandaloneSessionState.Active) {
            standaloneCandidates(standaloneState.binding, standaloneState.lanOrigin)
        } else {
            legacyBase
        }
        val providerDiscovered = discoveredCandidatesProvider?.let { provider ->
            runCatching { provider() }.getOrDefault(emptyList())
        } ?: emptyList()
        val expectedHostId = active?.let { it.secureHostIdentity ?: it.candidate.hostIdentity } ?: learnedHostIdentity
        val identityAnchor: String? = if (standaloneState is StandaloneSessionState.Active) {
            val deviceIdForPin = runCatching { credentialProvider?.invoke()?.deviceId }.getOrNull()
            active?.secureHostIdentity
                ?: runCatching {
                    currentPin(standaloneState.binding.publicOrigin, deviceIdForPin, null)?.hostIdentity
                }.getOrNull()
                ?: active?.credential?.hostIdentity
                ?: learnedHostIdentity
        } else {
            null
        }
        val freshRendezvous = if (standaloneState is StandaloneSessionState.Active) {
            emptyList()
        } else {
            rendezvousCandidates.filter { candidate ->
                (candidate.expiresAt == null || candidate.expiresAt > nowMs) &&
                    (expectedHostId == null || candidate.hostIdentity == expectedHostId)
            }
        }
        val freshLearned = if (standaloneState is StandaloneSessionState.Active) {
            learnedCandidates.filter { candidate ->
                !RelaySuffixes.isOfficialOrigin(candidate.origin) &&
                    StandaloneOrigin.endpointComparisonKey(candidate.origin) !=
                        StandaloneOrigin.endpointComparisonKey(standaloneState.binding.publicOrigin) &&
                    (candidate.expiresAt == null || candidate.expiresAt > nowMs) &&
                    identityAnchor != null && candidate.hostIdentity == identityAnchor
            }
        } else {
            learnedCandidates.filter { candidate ->
                (candidate.expiresAt == null || candidate.expiresAt > nowMs) &&
                    (expectedHostId == null || candidate.hostIdentity == expectedHostId)
            }
        }
        val discoveredForMerge = if (standaloneState is StandaloneSessionState.Active) {
            (_discoveredCandidates.value + providerDiscovered).filter { candidate ->
                !RelaySuffixes.isOfficialOrigin(candidate.origin) &&
                    StandaloneOrigin.endpointComparisonKey(candidate.origin) !=
                        StandaloneOrigin.endpointComparisonKey(standaloneState.binding.publicOrigin) &&
                    candidate.tier in 0..1 && identityAnchor != null && candidate.hostIdentity == identityAnchor
            }
        } else {
            _discoveredCandidates.value + providerDiscovered
        }
        val hostKey = routeBookHostKey()
        val rawMerged = routeBook.mergeCandidates(
            structured = base + freshLearned + freshRendezvous,
            discovered = discoveredForMerge,
            includeRecentSuccess = hostKey.isNotBlank(),
            hostKey = hostKey,
            networkContextKey = contextKey,
            networkGeneration = netGen,
            nowMs = nowMs,
        )
        val merged = if (standaloneState is StandaloneSessionState.Active) {
            val canonicalIds = base.map { it.candidateId }.toSet()
            (base + rawMerged).filter { candidate ->
                val cleanOrigin = runCatching { normalizeOrigin(candidate.origin) }.getOrNull()
                    ?: return@filter false
                !RelaySuffixes.isOfficialOrigin(cleanOrigin) && when {
                    cleanOrigin == standaloneState.binding.publicOrigin ->
                        candidate.candidateId in canonicalIds ||
                            (candidate.tier == 3 && candidate.candidateType == CandidateType.RELAY)
                    candidate.tier in 0..1 && candidate.candidateType == CandidateType.HOST ->
                        candidate.candidateId in canonicalIds ||
                            (candidate.source != "legacy" && identityAnchor != null && candidate.hostIdentity == identityAnchor)
                    else -> false
                }
            }.distinctBy { it.candidateId }
        } else {
            rawMerged
        }
        // Apply the same boundary to learned routes, cached successes and discovery as to the configured relay.
        val permitted = if (officialRouteAllowed == null) merged else {
            val configured = base.map { it.origin }.filter(RelaySuffixes::isOfficialOrigin).toSet()
            val allowed = configured.isNotEmpty() && officialRouteAllowed.invoke()
            merged.filter { !RelaySuffixes.isOfficialOrigin(it.origin) || (allowed && it.origin in configured) }
        }
        val preferredRecentId = preferredRecentCandidateId(permitted)
        val peerCaps = learnedPeerCapabilities ?: active?.takeIf { it.helloCompleted }?.peerCapabilities
        val enriched = permitted.filter { !isExpired(it, nowMs) }.map { candidate ->
            if (candidate.rttMillis == null) {
                val ewma = routeBook.healthOf(candidate.candidateId)?.rttEwmaMs
                if (ewma != null) candidate.copy(rttMillis = ewma.toLong()) else candidate
            } else {
                candidate
            }
        }
        val result = RouteSelection.select(
            nowMs = nowMs,
            localCapabilities = bridgeHelloCapabilities.toSet(),
            peerCapabilities = peerCaps,
            candidates = enriched,
            activeCandidateId = active?.candidate?.candidateId,
            preferredSameTierCandidateId = preferredRecentId,
            pinnedOverrideOrigin = pinnedOriginProvider?.invoke(),
            lanContextAvailable = lanContextAvailableProvider?.invoke() ?: true,
            allowLoopback = allowLoopbackCandidates,
            credentialFailedIds = credentialFailedIds.toSet(),
            backoffUntilMs = if (ignoreAddressBackoff) emptyMap() else routeBook.backoffUntilMap(nowMs),
        )
        return if (ignoreMode || _routeMode.value == RouteMode.AUTO) result
        else result.copy(orderedEligible = result.orderedEligible.filter(::permittedByMode))
    }

    private suspend fun performHandshake(candidate: RouteCandidate, timeoutMillis: Long): HandshakeOutcome {
        if (isExpired(candidate, System.currentTimeMillis())) throw PathCandidateException("candidate expired")
        val handshakeStartedNs = System.nanoTime()
        val connection = openSocket(candidate, generation.incrementAndGet())
        try {
            return withTimeout(timeoutMillis) {
                connection.opened.await()
                awaitAeadReady(connection)
                val material = if (connection.useAead) null else resolveSecureMaterial(connection)
                connection.localSecureMaterial = material
                connection.offeredSecureSession = material != null
                val hello = requestOn(connection, ProtocolV1.Method.HELLO, clientHelloPayload(
                    secureSession = material != null, relayAead = connection.useAead && !isVerifiedDirectCandidate(candidate),
                ))
                verifyHelloMetadata(candidate, hello)
                val paired = hello.string("auth") == "paired"
                val caps = hello.array("capabilities")?.mapNotNull { it.stringOrNull }?.toSet().orEmpty()
                connection.paired = paired
                connection.peerCapabilities = caps
                connection.helloCompleted = true
                val standaloneForSchedule = standaloneStateNow() as? StandaloneSessionState.Active
                if (standaloneForSchedule != null && connection.useAead &&
                    ProtocolV1.Capability.FRAME_PACKET in caps && ProtocolV1.Capability.RELAY_SCHEDULE in caps
                ) {
                    connection.scheduleEnabled = true
                    startPumpIfNeeded(connection)
                }
                if (candidate.source != "legacy" && ProtocolV1.Capability.TRANSPORT_P2P !in caps) {
                    throw PathCandidateException("transport.p2p.v1 not negotiated")
                }
                val transport = hello.obj("transport")
                val announcedHostIdentity = transport?.string("hostIdentity") ?: hello.string("hostIdentity")
                val deviceId = material?.deviceId ?: connection.credential?.deviceId
                val basePin = currentPin(candidate.origin, deviceId, candidate.hostIdentity)
                val anchor = pairingTrustAnchor?.takeIf { it.deviceId == deviceId }
                val trustedPinIdentity = basePin?.hostIdentity ?: connection.credential?.hostIdentity
                    ?: anchor?.hostIdentity ?: learnedHostIdentity
                if (trustedPinIdentity != null &&
                    ((candidate.hostIdentity != null && candidate.hostIdentity != trustedPinIdentity) ||
                        (announcedHostIdentity != null && announcedHostIdentity != trustedPinIdentity))
                ) {
                    runCatching { connection.socket.close(SecureSession.CLOSE_POLICY_VIOLATION, "hostIdentity mismatch") }
                    throw PathCandidateException("hostIdentity conflicts with pinned hostIdentity")
                }
                if (ProtocolV1.Capability.TRANSPORT_ROUTES in caps) {
                    if (!paired || ProtocolV1.Capability.TRANSPORT_P2P !in caps) throw PathCandidateException("unpaired route directory")
                    val verified = validateRouteDirectory(hello, trustedPinIdentity ?: candidate.hostIdentity, connection.useAead)
                    connection.nextRouteRefreshMs = minOf(System.currentTimeMillis() + 45_000L, verified.expiresAt - 20_000L)
                }
                val expectedHostIdentity = candidate.hostIdentity ?: trustedPinIdentity ?: announcedHostIdentity
                val pin = currentPin(candidate.origin, deviceId, expectedHostIdentity) ?: basePin
                val pinnedIdentity = expectedHostIdentity ?: pin?.hostIdentity
                val hostSecureCapable = ProtocolV1.Capability.SECURE_SESSION in caps

                if (!connection.useAead && paired && pin?.securePinned == true && (!hostSecureCapable || !connection.offeredSecureSession)) {
                    runCatching { connection.socket.close(SecureSession.CLOSE_POLICY_VIOLATION, "secure session required") }
                    throw PathCandidateException("securePinned connection refuses legacy plaintext")
                }

                if (paired && hostSecureCapable && connection.offeredSecureSession) {
                    val hostKey = resolveHostPublicKey(connection, hello, pin)
                        ?: run {
                            runCatching { connection.socket.close(SecureSession.CLOSE_POLICY_VIOLATION, "secure host key missing") }
                            throw PathCandidateException("hostPublicKey unavailable for secure.session.v1")
                        }
                    val validatedKeyPair = HostKeyPinValidator.validated(hostKey, pinnedIdentity)
                    val hostSpkiDer = SecureSession.decodeCanonicalBase64Url(validatedKeyPair.first ?: hostKey)
                    val trustedIdentity = validatedKeyPair.second
                        ?: throw PathCandidateException("secure session hostIdentity missing")
                    val localMaterial = material ?: throw PathCandidateException("secure client material missing")
                    val hs = try {
                        ClientSecureHandshake(
                            deviceId = localMaterial.deviceId,
                            devicePublicKeySpki = localMaterial.devicePublicKeySpki,
                            hostPublicKeySpki = hostSpkiDer,
                            staticSigner = localMaterial.signer,
                            expectedHostIdentity = trustedIdentity,
                        )
                    } catch (error: Exception) {
                        throw PathCandidateException("secure host key initialization failed", error)
                    }
                    connection.secureHandshake = hs
                    connection.secureHostIdentity = trustedIdentity
                    try {
                        val flight2Answer = CompletableDeferred<ByteArray>()
                        connection.flight2Frame = flight2Answer
                        connection.secureNegotiating = true
                        val flight1 = hs.createFlight1()
                        synchronized(connection.sendLock) {
                            if (connection.closed.isCompleted || !connection.open ||
                                !connection.socket.send(flight1.toByteString())
                            ) {
                                throw PathCandidateException("socket rejected Flight 1")
                            }
                        }
                        val flight2 = withTimeout(minOf(SECURE_NEGOTIATION_TIMEOUT_MS, timeoutMillis)) {
                            flight2Answer.await()
                        }
                        val flight3 = hs.receiveFlight2(flight2)
                        val codec = hs.requireCodec()
                        synchronized(connection.sendLock) {
                            if (connection.closed.isCompleted || !connection.open) {
                                throw PathCandidateException("connection closed before Flight 3")
                            }
                            connection.secureCodec = codec
                            connection.secureActive = true
                            connection.secureNegotiating = false
                            if (!connection.socket.send(flight3.toByteString())) {
                                connection.secureActive = false
                                connection.secureCodec = null
                                codec.close()
                                throw PathCandidateException("socket rejected Flight 3")
                            }
                        }
                        connection.secureRendezvousCapable =
                            ProtocolV1.Capability.TRANSPORT_RENDEZVOUS in caps &&
                                hostSecureCapable && connection.offeredSecureSession
                        persistSecurePin(
                            PinnedHostSecurity(
                                hostPublicKey = hostKey,
                                hostIdentity = trustedIdentity,
                                securePinned = true,
                                origin = candidate.origin,
                                deviceId = localMaterial.deviceId,
                            ),
                        )
                        log.write("LINK", "secure.session.v1 Active tier=${candidate.tier} identity=${trustedIdentity.take(8)}")
                    } catch (timeout: TimeoutCancellationException) {
                        cleanupSecureState(connection)
                        runCatching { connection.socket.close(SecureSession.CLOSE_POLICY_VIOLATION, "secure handshake timeout") }
                        throw PathCandidateException("secure handshake timed out", timeout)
                    } catch (cancel: CancellationException) {
                        cleanupSecureState(connection)
                        throw cancel
                    } catch (error: Throwable) {
                        cleanupSecureState(connection)
                        runCatching { connection.socket.close(SecureSession.CLOSE_POLICY_VIOLATION, "secure handshake failed") }
                        if (error is CandidateAttemptException) throw error
                        throw PathCandidateException("secure handshake failed: ${error.javaClass.simpleName}", error)
                    }
                }
                connection.rttMillis = ((System.nanoTime() - handshakeStartedNs) / 1_000_000L).coerceAtLeast(0L)
                HandshakeOutcome(connection, hello, paired, caps)
            }
        } catch (error: StandaloneCandidateException) {
            cleanup(connection)
            throw error
        } catch (timeout: TimeoutCancellationException) {
            val standaloneTimeout = connection.terminalError as? StandaloneCandidateException
            cleanup(connection)
            if (standaloneTimeout != null) throw standaloneTimeout
            throw PathCandidateException("candidate handshake timed out", timeout)
        } catch (cancel: CancellationException) {
            cleanup(connection)
            throw cancel
        } catch (refused: BridgeRequestFailure.Refused) {
            val standaloneRefusal = connection.terminalError as? StandaloneCandidateException
            cleanup(connection)
            if (standaloneRefusal != null) throw standaloneRefusal
            if (refused.failure.code in CREDENTIAL_CODES) {
                throw CredentialCandidateException(refused.failure.message, refused)
            }
            throw PathCandidateException(refused.message ?: "hello refused", refused)
        } catch (failure: CandidateAttemptException) {
            val standaloneCause = failure as? StandaloneCandidateException ?: connection.terminalError as? StandaloneCandidateException
            cleanup(connection)
            if (standaloneCause != null) throw standaloneCause
            throw failure
        } catch (error: Throwable) {
            val standaloneCause = error as? StandaloneCandidateException ?: connection.terminalError as? StandaloneCandidateException
            cleanup(connection)
            if (standaloneCause != null) throw standaloneCause
            throw PathCandidateException(error.message ?: "candidate handshake failed", error)
        }
    }

    private fun verifyHelloMetadata(candidate: RouteCandidate, hello: JsonObject) {
        val proto = hello.int("proto")
        if (proto != ProtocolV1.PROTO) throw PathCandidateException("unsupported or missing proto $proto")
        val transport = hello.obj("transport")
        val announcedIdentity = transport?.string("hostIdentity")
        if (candidate.hostIdentity != null && announcedIdentity != candidate.hostIdentity &&
            !(candidate.source == "legacy" && announcedIdentity == null)
        ) {
            throw PathCandidateException("hostIdentity mismatch")
        }
        if (candidate.hostIdentity == null && announcedIdentity != null &&
            learnedHostIdentity != null && announcedIdentity != learnedHostIdentity
        ) {
            throw PathCandidateException("hostIdentity mismatch")
        }
        if (candidate.bootId != null && transport?.string("bootId") != candidate.bootId) {
            throw PathCandidateException("bootId mismatch")
        }
        if (candidate.bundleGeneration > 0L && transport?.long("generation") != candidate.bundleGeneration) {
            throw PathCandidateException("bundle generation mismatch")
        }
        val transportExpiry = transport?.long("expiresAt")
        if (transportExpiry != null && transportExpiry <= System.currentTimeMillis()) {
            throw PathCandidateException("transport metadata expired")
        }
    }

    private fun maybeLearnTransport(hello: JsonObject, paired: Boolean, capabilities: Set<String>) {
        if (!paired || ProtocolV1.Capability.TRANSPORT_P2P !in capabilities) return
        val transport = hello.obj("transport") ?: return
        val hostIdentity = transport.string("hostIdentity")?.takeIf { it.isNotEmpty() } ?: return
        val known = learnedHostIdentity
        if (known != null && known != hostIdentity) {
            log.write("WARN", "ignored hello.r.transport with unexpected hostIdentity")
            return
        }
        val rawCandidates = transport.array("candidates") ?: return
        val expiresAt = transport.long("expiresAt") ?: return
        val immutableHash = runCatching { RendezvousBundleVerifier.immutableJcs(transport) }.getOrNull() ?: return
        val bundle = RouteCandidate.fromBundle(transport, System.currentTimeMillis()) ?: return
        val bootId = transport.string("bootId") ?: return
        val generation = transport.long("generation") ?: return
        if (known == hostIdentity && learnedBootId == bootId) {
            if (generation < learnedBundleGeneration) {
                log.write("LINK", "ignored rollback transport generation=$generation")
                return
            }
            if (generation == learnedBundleGeneration) {
                val unchanged = learnedRawCandidates == rawCandidates &&
                    learnedImmutableHash?.contentEquals(immutableHash) == true
                if (!unchanged || expiresAt <= learnedExpiresAtMs) {
                    log.write("LINK", "ignored equivocal or non-extending transport renewal generation=$generation")
                    return
                }
                learnedExpiresAtMs = expiresAt
                learnedCandidates = transportCandidatesForStore(bundle)
                learnedPeerCapabilities = capabilities
                return
            }
        }
        if (ProtocolV1.Capability.TRANSPORT_ROUTES in capabilities) {
            val connected = active ?: return
            val id = connected.credential?.deviceId
            if (!id.isNullOrBlank() && id != "unknown" && currentPin(connected.candidate.origin, id, null)?.hostIdentity == null) {
                persistSecurePin(PinnedHostSecurity(transport.string("hostPublicKey"), hostIdentity,
                    origin = connected.credential?.origin ?: connected.candidate.origin, deviceId = id))
            }
        }
        learnedHostIdentity = hostIdentity
        learnedBootId = bootId
        learnedBundleGeneration = generation
        learnedExpiresAtMs = expiresAt
        learnedRawCandidates = rawCandidates
        learnedImmutableHash = immutableHash
        learnedPeerCapabilities = capabilities
        learnedCandidates = transportCandidatesForStore(bundle)
        if (standaloneStateNow() is StandaloneSessionState.Disabled) forceRendezvousRefresh.set(true)
        advanceCatalogEpochIfNewDirectory(immutableHash)
    }

    private fun transportCandidatesForStore(bundle: List<RouteCandidate>): List<RouteCandidate> {
        val standalone = (standaloneStateNow() as? StandaloneSessionState.Active)?.binding ?: return bundle
        return bundle.filter {
            !RelaySuffixes.isOfficialOrigin(it.origin) &&
                StandaloneOrigin.endpointComparisonKey(it.origin) !=
                    StandaloneOrigin.endpointComparisonKey(standalone.publicOrigin)
        }
    }

    fun rememberPairingTrustAnchor(
        deviceId: String,
        hostPublicKey: String?,
        hostIdentity: String?,
        origin: String?,
    ) {
        val pair = try {
            HostKeyPinValidator.validated(hostPublicKey, hostIdentity)
        } catch (error: IllegalArgumentException) {
            log.write("WARN", "pairing trust anchor rejected: ${error.message}")
            return
        }
        val resolvedOrigin = origin ?: runCatching { originProvider() }.getOrNull()
        pairingTrustAnchor = PairingTrustAnchor(deviceId, pair.first, pair.second, resolvedOrigin)
        if (pair.first != null || pair.second != null) {
            val pin = PinnedHostSecurity(
                hostPublicKey = pair.first,
                hostIdentity = pair.second,
                securePinned = false,
                origin = resolvedOrigin,
                deviceId = deviceId,
            )
            persistSecurePin(pin, resetSecurePinned = true)
        }
    }

    suspend fun requestReadToken(rotate: Boolean = false, hostIdentity: String? = null): ReadTokenCredential {
        val connection = synchronized(writerLock) { active } ?: throw BridgeRequestFailure.NotConnected
        val expected = hostIdentity ?: connection.secureHostIdentity ?: connection.credential?.hostIdentity
            ?: connection.candidate.hostIdentity
            ?: throw BridgeRequestFailure.NotSent(
                ProtocolV1.Method.TRANSPORT_RENDEZVOUS,
                "expected hostIdentity is unknown",
            )
        runCatching { HostKeyPinValidator.validated(null, expected) }
            .onFailure {
                throw BridgeRequestFailure.NotSent(ProtocolV1.Method.TRANSPORT_RENDEZVOUS, "hostIdentity is not canonical")
            }
        if (!connection.secureActive || connection.secureCodec == null || !connection.paired ||
            !connection.offeredSecureSession || !connection.secureRendezvousCapable
        ) {
            throw BridgeRequestFailure.NotSent(
                ProtocolV1.Method.TRANSPORT_RENDEZVOUS,
                "requires Active secure.session.v1 and transport.rendezvous.v1 intersection",
            )
        }
        val payload = buildJsonObject {
            put("version", 1)
            put("hostIdentity", expected)
            put("rotate", rotate)
        }
        val result = request(ProtocolV1.Method.TRANSPORT_RENDEZVOUS, payload)
        lastReadTokenRpcAtMs = System.currentTimeMillis()
        val credential = ReadTokenCredential.fromEncryptedRpcPayload(
            result,
            expected,
            System.currentTimeMillis(),
        ) ?: throw BridgeRequestFailure.Refused(
            BridgeFailure(ProtocolV1.Code.MALFORMED, "encrypted readToken response failed validation"),
        )
        readTokenCache[credential.hostIdentity] = credential
        runCatching { effectiveSecureStore()?.saveReadToken(credential) }
            .onFailure { log.write("WARN", "readToken secure persistence failed: ${it.javaClass.simpleName}") }
        log.write("LINK", "readToken acquired over secure.session.v1 for hostIdentity=${expected.take(8)}")
        return credential
    }

    suspend fun readToken(hostIdentity: String? = null, rotate: Boolean = false): String {
        if (rotate) return requestReadToken(rotate = true, hostIdentity = hostIdentity).readToken
        val connection = synchronized(writerLock) { active }
        val expected = hostIdentity ?: connection?.secureHostIdentity ?: connection?.credential?.hostIdentity
            ?: connection?.candidate?.hostIdentity
        if (expected != null) {
            val now = System.currentTimeMillis()
            val cached = readTokenCache[expected]?.takeIf { it.isUsableAt(now) }
                ?: runCatching { effectiveSecureStore()?.loadReadToken(expected, now) }.getOrNull()
                    ?.takeIf { it.isUsableAt(now) }
            if (cached != null) {
                readTokenCache[expected] = cached
                return cached.readToken
            }
        }
        return requestReadToken(rotate = false, hostIdentity = expected).readToken
    }

    private fun effectiveSecureStore(): SecureSessionStore? = secureStore ?: CredentialStore.sharedStore()

    private fun resolveCredentialForToken(token: String?, candidateOrigin: String? = null): DeviceCredential? {
        val standalone = standaloneStateNow() as? StandaloneSessionState.Active
        fun usable(candidate: DeviceCredential?): DeviceCredential? {
            candidate ?: return null
            if (token != null && candidate.deviceToken != token) return null
            if (standalone != null) {
                if (candidate.relayProvider != standalone.binding.relayProvider) return null
                val boundOrigin = candidate.publicOrigin ?: candidate.origin
                if (StandaloneOrigin.endpointComparisonKey(boundOrigin) !=
                    StandaloneOrigin.endpointComparisonKey(standalone.binding.publicOrigin)
                ) return null
            }
            return candidate
        }
        runCatching { credentialProvider?.invoke() }?.getOrNull()?.let { supplied ->
            usable(supplied)?.let { return it }
        }
        if (token == null) return null
        CredentialStore.sharedCredentialForToken(token)?.let { cached -> usable(cached)?.let { return it } }
        return runCatching { CredentialStore.sharedStore()?.load()?.let { stored -> usable(stored) } }.getOrNull()
    }

    private fun resolveSecureMaterial(connection: SocketConnection): SecureClientMaterial? {
        secureMaterialProvider?.let { provider ->
            return runCatching { provider.invoke() }.getOrNull()
        }
        val credential = connection.credential ?: return null
        if (credential.deviceId.isBlank() || credential.deviceId == "unknown") return null
        return runCatching {
            val identity = deviceIdentityProvider?.invoke() ?: defaultIdentityLazy
            SecureClientMaterial(
                deviceId = credential.deviceId,
                devicePublicKeySpki = identity.publicKeySPKI(),
                signer = SecureSession.deviceIdentitySigner(identity),
            )
        }.getOrNull()
    }

    private fun resolveHostPublicKey(
        connection: SocketConnection,
        hello: JsonObject,
        pin: PinnedHostSecurity?,
    ): String? {
        val transport = hello.obj("transport")
        val deviceId = connection.localSecureMaterial?.deviceId ?: connection.credential?.deviceId
        val anchor = pairingTrustAnchor
        val candidates = listOfNotNull(
            pin?.hostPublicKey,
            connection.credential?.hostPublicKey,
            anchor?.hostPublicKey?.takeIf { anchor.deviceId == deviceId || deviceId.isNullOrBlank() },
            transport?.string("hostPublicKey"),
            hello.string("hostPublicKey"),
        )
        return candidates.firstOrNull()
    }

    private fun persistSecurePin(pin: PinnedHostSecurity, resetSecurePinned: Boolean = false) {
        val key = memoryPinKey(pin)
        val merged = memoryPins[key]?.let { existing ->
            pin.copy(
                securePinned = if (resetSecurePinned) pin.securePinned else existing.securePinned || pin.securePinned,
                hostPublicKey = pin.hostPublicKey ?: existing.hostPublicKey,
                hostIdentity = pin.hostIdentity ?: existing.hostIdentity,
            )
        } ?: pin
        memoryPins[key] = merged
        runCatching { effectiveSecureStore()?.savePin(pin, resetSecurePinned) }
            .onFailure { log.write("WARN", "secure pin persistence failed: ${it.javaClass.simpleName}") }
    }

    private fun currentPin(origin: String?, deviceId: String?, hostIdentity: String?): PinnedHostSecurity? {
        val stored = runCatching { effectiveSecureStore()?.loadPin(origin, deviceId, hostIdentity) }.getOrNull()
        val fromMemory = memoryPins.values.filter { pinMatches(pin = it, origin = origin, deviceId = deviceId, hostIdentity = hostIdentity) }
            .maxByOrNull { pin -> (if (pin.hostIdentity == hostIdentity) 2 else 0) + (if (pin.deviceId == deviceId) 1 else 0) }
        val combined = when {
            stored == null -> fromMemory
            fromMemory == null -> stored
            else -> stored.copy(
                hostPublicKey = stored.hostPublicKey ?: fromMemory.hostPublicKey,
                hostIdentity = stored.hostIdentity ?: fromMemory.hostIdentity,
                securePinned = stored.securePinned || fromMemory.securePinned,
            )
        }
        val anchor = pairingTrustAnchor
        if (combined?.hostPublicKey != null) return combined
        if (anchor != null && anchor.hostPublicKey != null &&
            (hostIdentity == null || anchor.hostIdentity == hostIdentity) &&
            (deviceId == null || anchor.deviceId == deviceId)
        ) {
            return (combined ?: PinnedHostSecurity()).copy(
                hostPublicKey = anchor.hostPublicKey,
                hostIdentity = combined?.hostIdentity ?: anchor.hostIdentity,
            )
        }
        return combined
    }

    private fun pinMatches(pin: PinnedHostSecurity, origin: String?, deviceId: String?, hostIdentity: String?): Boolean {
        if (hostIdentity != null && pin.hostIdentity != null && pin.hostIdentity != hostIdentity) return false
        if (!deviceId.isNullOrBlank() && deviceId != "unknown" && pin.deviceId != null && pin.deviceId != deviceId) return false
        if (pin.hostIdentity != null && hostIdentity != null && pin.hostIdentity == hostIdentity) return true
        if (pin.deviceId != null && pin.deviceId == deviceId) return true
        return pin.hostIdentity == null && pin.deviceId == null && origin != null && pin.origin != null &&
            runCatching { normalizeOrigin(pin.origin) == normalizeOrigin(origin) }.getOrDefault(false)
    }

    private fun memoryPinKey(pin: PinnedHostSecurity): String =
        "${pin.hostIdentity ?: pin.origin ?: "unknown"}|${pin.deviceId ?: "any"}"

    private fun cleanupSecureState(connection: SocketConnection) {
        connection.secureActive = false
        connection.secureNegotiating = false
        connection.secureRendezvousCapable = false
        val pendingFlight2 = connection.flight2Frame
        connection.flight2Frame = null
        pendingFlight2?.completeExceptionally(PathCandidateException("secure handshake aborted"))
        runCatching { connection.secureCodec?.close() }
        connection.secureCodec = null
        runCatching { connection.secureHandshake?.close() }
        connection.secureHandshake = null
        if (active === connection) _secureActive.value = false
    }

    private suspend fun requestOn(connection: SocketConnection, method: String, payload: JsonObject): JsonObject {
        val id = nextRequestId.getAndIncrement()
        if (id > 9_007_199_254_740_991) throw IllegalStateException("request id space exhausted")
        val answer = CompletableDeferred<JsonElement>()
        val waiter = PendingRequest(connection, method, answer, isBusinessWriteMethod(method), connection.writerGeneration)
        synchronized(writerLock) {
            transmitLocked(connection, id, method, payload, waiter)
        }
        return try {
            val result = withTimeout(requestTimeoutMillis) { answer.await() }
            result as? JsonObject ?: throw EnvelopeException.Malformed("$method answered with a non-object result")
        } finally {
            pending.remove(id, waiter)
        }
    }

    private fun openSocket(candidate: RouteCandidate, currentGeneration: Long): SocketConnection {
        val standaloneState = standaloneStateNow()
        if (standaloneState is StandaloneSessionState.Blocked) throw StandaloneCandidateException(standaloneState.failure)
        val standalone = (standaloneState as? StandaloneSessionState.Active)?.binding
        val origin = normalizeOrigin(candidate.origin)
        val socketUri = URI.create(origin.removeSuffix("/") + ProtocolV1.WS_PATH)
        val host = socketUri.host ?: throw PathCandidateException("dial URI has no host")
        val exactStandaloneRelay = standalone != null && StandaloneOrigin.canAttachRouteHeader(origin, standalone)
        if (standalone != null) {
            if (RelaySuffixes.isOfficialOrigin(origin)) {
                throw StandaloneCandidateException(StandaloneFailureInfo(StandaloneErrorCode.INVALID_ORIGIN_OFFICIAL))
            }
            if (candidate.routeId != null && (!exactStandaloneRelay || candidate.routeId != standalone.routeId)) {
                throw StandaloneCandidateException(StandaloneFailureInfo(StandaloneErrorCode.BINDING_INCOMPLETE))
            }
        }
        val suppliedToken = tokenProvider()?.takeIf { it.isNotBlank() }
        val credential = resolveCredentialForToken(suppliedToken)
        val loopback = isLoopbackHost(host)
        val hasSecret = !pairingBootstrapToken.isNullOrBlank() || credential != null || suppliedToken != null
        val wsec = pairingBootstrapToken == null && (secureMaterialProvider != null || credential?.securePinned == true ||
            currentPin(origin, credential?.deviceId, candidate.hostIdentity)?.securePinned == true)
        val useAead = if (standalone != null) true
            else isPublicAeadHostOverride?.invoke(host) ?: (!isLocalHost(host) || (!loopback && hasSecret && !wsec))
        val aeadSecret = if (standalone != null) {
            try {
                resolveAeadSecret(credential)
            } catch (error: Exception) {
                throw StandaloneCandidateException(StandaloneFailureInfo(StandaloneErrorCode.AUTH_FAILED), error)
            }
        } else if (useAead) resolveAeadSecret(credential) else null
        val token = if (useAead) null else credential?.deviceToken?.takeIf { it.isNotBlank() } ?: suppliedToken
        val socketClient = if (exactStandaloneRelay && standalone != null && standalone.relayPin != null) {
            val cacheKey = "$origin|${standalone.relayPin}"
            val cached = pinnedTlsClient
            if (cached != null && cached.first == cacheKey) {
                cached.second
            } else {
                try {
                    StandaloneTls.pinnedHttpClient(standalone.publicOrigin, standalone.relayPin, httpClient)
                        .also { pinnedTlsClient = cacheKey to it }
                } catch (error: Exception) {
                    throw StandaloneCandidateException(StandaloneFailureInfo(StandaloneErrorCode.PIN_UNSUPPORTED), error)
                }
            }
        } else if (standalone != null) {
            systemTlsStandaloneClient ?: StandaloneTls.noRedirectClient(httpClient).also { systemTlsStandaloneClient = it }
        } else {
            httpClient
        }
        val request = Request.Builder().url(socketUri.toString()).apply {
            if (token != null) header("Authorization", "Bearer $token")
            if (exactStandaloneRelay && standalone != null) {
                header(StandaloneRelay.ROUTE_HEADER, standalone.routeId)
            }
        }.build()
        val connection = SocketConnection(
            currentGeneration,
            candidate.copy(origin = origin),
            currentNetworkGeneration(),
            catalogEpochCounter.get(),
            useAead,
        )
        connection.credential = credential
        connection.aeadSecret = aeadSecret
        val auth = when {
            useAead -> "aead"
            token == null -> "none"
            else -> "bearer"
        }
        log.write("LINK", "dial $socketUri tier=${candidate.tier} auth=$auth")
        connection.socket = socketClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (connection.closed.isCompleted) {
                    webSocket.close(1000, "connection closed")
                    return
                }
                connection.open = true
                connection.lastReceivedAt.set(System.nanoTime())
                connection.opened.complete(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.startsWith("W1.")) {
                    val routed = synchronized(connection.sendLock) {
                        val bond = connection.bond
                        when {
                            bond != null -> {
                                bond.primaryReceive(text)
                                true
                            }
                            connection.bondNegotiating && connection.earlyBondFrames.size < 32 -> {
                                connection.earlyBondFrames.addLast(text)
                                true
                            }
                            else -> false
                        }
                    }
                    if (routed) return
                }
                connection.lastReceivedAt.set(System.nanoTime())
                if (connection.useAead) {
                    val session = connection.aeadSession
                    if (session == null) {
                        handleAeadFatal(connection, BridgeAeadException("AEAD protocol error: text frame arrived before AEAD session started"))
                    } else {
                        session.handleWireText(text)
                    }
                    return
                }
                if (connection.secureActive || connection.secureNegotiating) {
                    log.write("WARN", "rejected plaintext text frame on secure.session.v1 connection")
                    runCatching { webSocket.close(SecureSession.CLOSE_POLICY_VIOLATION, "policy violation") }
                    cleanupSecureState(connection)
                    terminate(connection, PathCandidateException("plaintext frame on secure connection"))
                    return
                }
                handleInnerText(text, connection)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                connection.lastReceivedAt.set(System.nanoTime())
                if (connection.useAead) {
                    handleAeadFatal(connection, BridgeAeadException("AEAD protocol error: binary WebSocket frame on a sealed text channel"))
                    return
                }
                val data = bytes.toByteArray()
                if (connection.secureActive) {
                    handleSecureRecord(webSocket, data, connection)
                    return
                }
                if (connection.secureNegotiating) {
                    val isFlight2 = data.size == SecureSession.FLIGHT2_BYTES &&
                        data.copyOfRange(0, 6).contentEquals(byteArrayOf(0x57, 0x53, 0x45, 0x43, 0x01, 0x02))
                    val waiter = connection.flight2Frame
                    if (!isFlight2 || waiter == null || !waiter.complete(data)) {
                        runCatching { webSocket.close(SecureSession.CLOSE_POLICY_VIOLATION, "policy violation") }
                        cleanupSecureState(connection)
                        terminate(connection, PathCandidateException("unexpected binary frame during secure handshake"))
                    }
                    return
                }
                try {
                    val text = Envelope.inflate(data)
                    val complete = try { completeFrameText(text, connection) } catch (error: FramePacketException) {
                        log.write("WARN", "packet frame rejected: ${error.message}")
                        return
                    } ?: return
                    log.received(complete, data.size)
                    handle(Envelope.decode(complete), connection)
                } catch (error: Exception) {
                    log.write("WARN", error.message ?: "binary frame decode failed")
                    if (error is EnvelopeException.DirectionViolation) {
                        webSocket.close(1002, "direction violation")
                        terminate(connection, error)
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (keepBondAfterPrimaryClosed(connection, code)) return
                terminate(connection, PathCandidateException("socket closed ($code): $reason"))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (standalone != null) {
                    handleStandaloneSocketFailure(
                        connection, t, response,
                        pinnedHere = exactStandaloneRelay && standalone.relayPin != null,
                    )
                    return
                }
                if (response == null && keepBondAfterPrimaryClosed(connection, null)) return
                val status = response?.code
                val suffix = status?.let { " HTTP $it" }.orEmpty()
                val error = when (val code = status ?: 0) {
                    401, 403 -> CredentialCandidateException((t.message ?: "socket failed") + suffix, t)
                    502, 503, 504, in 520..524, 530 -> GatewayCandidateException(code, t)
                    else -> PathCandidateException((t.message ?: "socket failed") + suffix, t)
                }
                terminate(connection, error)
            }
        })
        return connection
    }

    private fun handleStandaloneSocketFailure(
        connection: SocketConnection,
        t: Throwable,
        response: Response?,
        pinnedHere: Boolean,
    ) {
        if (response != null) {
            val body = runCatching { response.peekBody(4096).string() }.getOrNull()
            val info = StandaloneErrorCode.fromHttpBody(response.code, body)
            terminate(connection, StandaloneCandidateException(info))
            return
        }
        if (StandaloneTls.isTlsFailure(t)) {
            terminate(connection, StandaloneCandidateException(StandaloneTls.classifyTlsFailure(pinnedHere), t))
            return
        }
        if (!keepBondAfterPrimaryClosed(connection, null)) {
            terminate(
                connection,
                StandaloneCandidateException(StandaloneFailureInfo(StandaloneErrorCode.RELAY_UNREACHABLE), t),
            )
        }
    }

    private fun keepBondAfterPrimaryClosed(connection: SocketConnection, code: Int?): Boolean {
        if (!primaryCloseAllowsAlternatePath(code)) return false
        val bond = synchronized(writerLock) {
            if (active === connection && connection.writerActive) connection.bond else null
        } ?: return false
        return bond.primaryLost()
    }

    private suspend fun awaitAeadReady(connection: SocketConnection) {
        if (!connection.useAead) {
            connection.aeadReady.complete(Unit)
            return
        }
        val session = BridgeAeadSession(
            secret = connection.aeadSecret ?: throw AeadCandidateException("AEAD secret missing before dial"),
            sendText = { wire ->
                synchronized(connection.sendLock) {
                    connection.bond?.send(wire) ?: connection.socket.send(wire)
                }
            },
            onInnerText = { inner -> handleInnerText(inner, connection) },
            onReady = { connection.aeadReady.complete(Unit) },
            onFatal = { failure -> handleAeadFatal(connection, failure) },
        )
        connection.aeadSession = session
        session.start()
        try {
            withTimeout(AEAD_HANDSHAKE_TIMEOUT_MILLIS) { connection.aeadReady.await() }
        } catch (error: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw PathCandidateException("AEAD handshake timed out", error)
        }
        if (connection.closed.isCompleted) {
            val failure = connection.terminalError
            if (failure is CandidateAttemptException) throw failure
            throw PathCandidateException(failure?.message ?: "socket closed before AEAD ready", failure)
        }
    }

    private fun resolveAeadSecret(credential: DeviceCredential?): String {
        pairingBootstrapToken?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val token = credential?.deviceToken?.takeIf { it.isNotBlank() }
            ?: tokenProvider()?.takeIf { it.isNotBlank() }
            ?: throw AeadCandidateException("pairing required: public relay needs a pairing token or paired device token")
        return AeadCrypto.sha256Hex(token)
    }

    private fun sendInnerFrame(connection: SocketConnection, text: String): Boolean =
        if (connection.useAead) connection.aeadSession?.sendInner(text) ?: false else connection.socket.send(text)

    private fun completeFrameText(text: String, connection: SocketConnection): String? =
        connection.framePackets.accept(text)

    private fun handleInnerText(text: String, connection: SocketConnection) {
        if (connection.closed.isCompleted) return
        val complete = try { completeFrameText(text, connection) } catch (error: FramePacketException) {
            log.write("WARN", "packet frame rejected: ${error.message}")
            return
        }
        // A partial packet sequence is consumed here; no envelope is dispatched until complete.
        if (complete == null) return
        log.received(complete)
        try {
            handle(Envelope.decode(complete), connection)
        } catch (error: Exception) {
            log.write("WARN", error.message ?: "frame decode failed")
            if (error is EnvelopeException.DirectionViolation) {
                connection.socket.close(1002, "direction violation")
                terminate(connection, error)
            }
        }
    }

    private fun handleAeadFatal(connection: SocketConnection, failure: BridgeAeadException) {
        val detail = failure.message?.takeIf { it.isNotBlank() } ?: "AEAD session failed"
        log.write("WARN", detail)
        runCatching { connection.socket.close(1008, "AEAD policy violation") }
        terminate(connection, AeadCandidateException(detail, failure))
    }
    private fun handleSecureRecord(webSocket: WebSocket, data: ByteArray, connection: SocketConnection) {
        val inspection = SecureSession.inspectActiveInbound(data, isBinary = true)
        val codec = connection.secureCodec
        if (!inspection.allowed || codec == null) {
            runCatching { webSocket.close(SecureSession.CLOSE_POLICY_VIOLATION, "policy violation") }
            cleanupSecureState(connection)
            terminate(connection, PathCandidateException("non-encrypted or invalid record on Active secure session"))
            return
        }
        val text = try {
            codec.openText(data)
        } catch (error: Exception) {
            val reason = (error as? SecureSessionException)?.code?.metricReason ?: "decrypt_failed"
            log.write("WARN", "secure record rejected reason=$reason")
            runCatching { webSocket.close(SecureSession.CLOSE_POLICY_VIOLATION, "policy violation") }
            cleanupSecureState(connection)
            terminate(connection, PathCandidateException("secure record rejected: $reason"))
            return
        }
        val complete = try { completeFrameText(text, connection) } catch (error: FramePacketException) {
            val reason = "packet-frame-invalid"
            log.write("WARN", "secure packet frame rejected: ${error.message}")
            runCatching { webSocket.close(SecureSession.CLOSE_POLICY_VIOLATION, "policy violation") }
            cleanupSecureState(connection)
            terminate(connection, PathCandidateException("secure packet frame rejected: $reason"))
            return
        } ?: return
        log.received(complete, data.size)
        try {
            handle(Envelope.decode(complete), connection)
        } catch (error: Exception) {
            log.write("WARN", "decrypted inner envelope rejected: ${error.javaClass.simpleName}")
            runCatching { webSocket.close(SecureSession.CLOSE_POLICY_VIOLATION, "policy violation") }
            cleanupSecureState(connection)
            terminate(connection, PathCandidateException("decrypted inner envelope invalid"))
        }
    }

    private fun handle(frame: ServerFrame, connection: SocketConnection) {
        if (connection.closed.isCompleted) return
        when (frame) {
            is ServerFrame.Response -> {
                val waiter = pending[frame.id]?.takeIf { it.connection === connection } ?: return
                if (!pending.remove(frame.id, waiter)) return
                if (frame.failure == null) waiter.answer.complete(frame.result.orNullObject())
                else waiter.answer.completeExceptionally(BridgeRequestFailure.Refused(frame.failure))
            }
            is ServerFrame.Event -> {
                if (active !== connection) return
                when (val verdict = connection.sequence.observe(frame.seq)) {
                    SeqTracker.Verdict.Opened, SeqTracker.Verdict.Contiguous ->
                        emitSignal(BridgeSignal.Event(frame.seq, frame.topic, frame.payload), connection)
                    is SeqTracker.Verdict.Gap -> {
                        emitSignal(BridgeSignal.Gap(verdict.expected, verdict.received), connection)
                        emitSignal(BridgeSignal.Event(frame.seq, frame.topic, frame.payload), connection)
                    }
                    is SeqTracker.Verdict.Duplicate -> log.write("LINK", "ignored duplicate seq=${verdict.received}")
                }
            }
            is ServerFrame.Ping -> sendHeartbeatEnvelope(connection, Envelope.pong(frame.timestamp))
            is ServerFrame.Pong -> Unit
        }
    }

    private fun emitSignal(signal: BridgeSignal, connection: SocketConnection) {
        // Bulk floods are bounded and coalesced into a baseline-pull Gap by SignalPriorityBus;
        // approvals/questions jump ahead of bulk per collector and never force a socket close.
        signalBus.tryEmit(signal)
    }

    private fun startWatchdog(connection: SocketConnection) {
        connection.watchdog?.cancel()
        connection.watchdog = scope.launch {
            var lastProbe = connection.lastReceivedAt.get()
            while (active === connection && !connection.closed.isCompleted) {
                delay(livenessTickMillis)
                // Keep probing while the process is running in the background; a frozen process
                // cannot send, and the foreground path handles that stale socket on return.
                val now = System.nanoTime()
                val idleMillis = (now - connection.lastReceivedAt.get()).coerceAtLeast(0L) / 1_000_000L
                if (idleMillis > livenessDropMillis) {
                    connection.socket.close(1001, "liveness timeout")
                    terminate(connection, PathCandidateException("liveness timeout"))
                    break
                }
                if (idleMillis <= livenessProbeMillis || (now - lastProbe) / 1_000_000L < livenessProbeMillis) continue
                lastProbe = now
                if (!sendHeartbeatEnvelope(connection, Envelope.ping(System.currentTimeMillis().toDouble()))) {
                    terminate(connection, PathCandidateException("heartbeat send failed"))
                    break
                }
            }
        }
    }

    private suspend fun probeForeground(connection: SocketConnection, network: Long = currentNetworkGeneration()) {
        if (active !== connection || connection.closed.isCompleted) return
        // Anchor before writing: a frame that arrives while ping is being sent also proves that this
        // socket is alive, matching the watchdog's definition of liveness (not merely this pong).
        val sentAt = System.nanoTime()
        if (!sendHeartbeatEnvelope(connection, Envelope.ping(System.currentTimeMillis().toDouble()))) {
            log.write("LINK", "foreground probe could not be sent")
            return
        }
        log.write("LINK", "foreground probe sent; waiting ${foregroundProbeDeadlineMillis}ms for any frame")
        delay(foregroundProbeDeadlineMillis)
        if (currentNetworkGeneration() != network) return
        if (active !== connection || connection.closed.isCompleted) return
        if (connection.lastReceivedAt.get() <= sentAt) {
            log.write("LINK", "foreground probe expired without any frame; dropping the stale socket")
            terminate(connection, IOException("foreground liveness probe timed out"))
        }
    }

    private fun terminate(connection: SocketConnection, error: Throwable) {
        val first = synchronized(connection) {
            if (connection.closed.isCompleted) {
                false
            } else {
                connection.open = false
                connection.terminalError = error
                connection.closed.complete(error)
                true
            }
        }
        if (!first) return
        synchronized(connection.sendLock) {
            connection.bondNegotiating = false
            connection.earlyBondFrames.clear()
        }
        connection.webRtc?.close()
        connection.webRtc = null
        connection.bond?.close()
        cleanupSecureState(connection)
        connection.aeadSession?.close()
        connection.opened.completeExceptionally(error)
        connection.aeadReady.completeExceptionally(error)
        connection.watchdog?.cancel()
        connection.scheduleEnabled = false
        connection.scheduler.clear()
        connection.pumpSignal.trySend(Unit)
        connection.pumpJob?.cancel()
        failPending(connection)
    }

    private fun cleanup(connection: SocketConnection) {
        val removedActive = synchronized(writerLock) {
            connection.writerActive = false
            if (active === connection) {
                active = null
                true
            } else {
                false
            }
        }
        if (removedActive) {
            _route.value = null
            _secureActive.value = false
        }
        connection.watchdog?.cancel()
        connection.scheduleEnabled = false
        connection.scheduler.clear()
        connection.pumpJob?.cancel()
        val closeSent = runCatching { connection.socket.close(1000, "connection cleaned up") }.getOrDefault(false)
        if (!closeSent) runCatching { connection.socket.cancel() }
        terminate(connection, PathCandidateException("connection cleaned up"))
        failPending(connection)
    }

    private fun failureForPending(connection: SocketConnection, method: String): BridgeRequestFailure {
        val recorded = connection.terminalError
        return when {
            recorded is BridgeRequestFailure -> recorded
            recorded is IOException -> BridgeRequestFailure.Transport(recorded.message ?: "I/O error", recorded)
            recorded != null && recorded !is CancellationException -> {
                val detail = recorded.message?.takeIf { it.isNotBlank() } ?: recorded.javaClass.simpleName
                BridgeRequestFailure.Transport(detail, recorded)
            }
            else -> BridgeRequestFailure.Disconnected(method)
        }
    }

    private fun failPending(connection: SocketConnection) {
        pending.entries.forEach { (id, waiter) ->
            if (waiter.connection === connection && pending.remove(id, waiter)) {
                markUnknownWrite(waiter)
                val failure = if (waiter.isWrite) {
                    BridgeRequestFailure.Disconnected(waiter.method)
                } else {
                    failureForPending(connection, waiter.method)
                }
                waiter.answer.completeExceptionally(failure)
            }
        }
    }

    private fun failAllPending(failure: BridgeRequestFailure) {
        pending.entries.forEach { (id, waiter) ->
            if (pending.remove(id, waiter)) {
                markUnknownWrite(waiter)
                val settled = if (waiter.isWrite && failure is BridgeRequestFailure.NotConnected) {
                    BridgeRequestFailure.Disconnected(waiter.method)
                } else {
                    failure
                }
                waiter.answer.completeExceptionally(settled)
            }
        }
    }

    private fun signalCandidatePoolChanged() {
        probeWakeups.trySend(Unit)
        rendezvousWakeups.trySend(Unit)
    }

    private fun currentNetworkContextKey(): String =
        networkContextKeyProvider?.invoke()?.takeIf { it.isNotBlank() } ?: "default-network-context"

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L

    private fun routeBookHostKey(): String {
        val conn = synchronized(writerLock) { active }
        val pinIdentity = conn?.let { c ->
            currentPin(c.candidate.origin, c.credential?.deviceId, c.candidate.hostIdentity)?.hostIdentity
        }
        return conn?.secureHostIdentity
            ?: pinIdentity
            ?: conn?.credential?.hostIdentity
            ?: pairingTrustAnchor?.hostIdentity
            ?: learnedHostIdentity
            ?: conn?.credential?.deviceId?.takeIf { it.isNotBlank() && it != "unknown" }
            ?: runCatching { credentialProvider?.invoke()?.deviceId }.getOrNull()
                ?.takeIf { it.isNotBlank() && it != "unknown" }
            ?: ""
    }

    private fun expectedRendezvousHostIdentity(): String? {
        val conn = synchronized(writerLock) { active }
        val pinIdentity = conn?.let { c ->
            currentPin(c.candidate.origin, c.credential?.deviceId, c.candidate.hostIdentity)?.hostIdentity
        }
        val candidate = conn?.secureHostIdentity
            ?: pinIdentity
            ?: conn?.credential?.hostIdentity
            ?: pairingTrustAnchor?.hostIdentity
            ?: learnedHostIdentity
        return candidate?.takeIf {
            HOST_IDENTITY_43_REGEX.matches(it) && runCatching { HostKeyPinValidator.validated(null, it) }.isSuccess
        }
    }

    private fun resolvedTrustedHostIdentity(conn: SocketConnection, hello: JsonObject, capabilities: Set<String>): String? {
        val pin = currentPin(conn.candidate.origin, conn.credential?.deviceId, conn.candidate.hostIdentity)
        val inband = hello.obj("transport")?.string("hostIdentity")?.takeIf {
            conn.paired && ProtocolV1.Capability.TRANSPORT_P2P in capabilities
        }
        return conn.secureHostIdentity
            ?: pin?.hostIdentity
            ?: pairingTrustAnchor?.hostIdentity
            ?: conn.credential?.hostIdentity
            ?: conn.candidate.hostIdentity
            ?: inband?.takeIf { learnedHostIdentity == null || learnedHostIdentity == it }
    }

    private fun recordVerifiedRouteSuccess(conn: SocketConnection, outcome: HandshakeOutcome) {
        if (!outcome.paired) return
        val hostKey = resolvedTrustedHostIdentity(conn, outcome.hello, outcome.capabilities)
            ?: conn.credential?.deviceId?.takeIf { it.isNotBlank() && it != "unknown" }
            ?: return
        val pin = currentPin(conn.candidate.origin, conn.credential?.deviceId, conn.candidate.hostIdentity)
        routeBook.recordSuccess(
            candidate = conn.candidate,
            hostKey = hostKey,
            networkContextKey = currentNetworkContextKey(),
            rttMs = conn.rttMillis.coerceAtLeast(0L),
            evidence = RouteSuccessEvidence(
                helloOk = true,
                authPaired = true,
                identityMatched = true,
                secureSessionRequired = pin?.securePinned == true || conn.secureActive,
                secureSessionActive = conn.secureActive && conn.secureCodec != null,
            ),
            networkGeneration = conn.networkGeneration,
            nowMs = System.currentTimeMillis(),
            nowMonotonicMs = monotonicMs(),
        )
    }

    private fun preferredRecentCandidateId(candidates: List<RouteCandidate>): String? {
        val hostKey = routeBookHostKey()
        if (hostKey.isBlank()) return null
        val entries = routeBook.recentSuccessEntries(
            hostKey, currentNetworkContextKey(), currentNetworkGeneration(), System.currentTimeMillis(),
        )
        if (entries.isEmpty()) return null
        val ids = entries.map { it.candidateId }.toSet()
        return candidates.firstOrNull { it.candidateId in ids }?.candidateId
    }

    private fun healthScoreFor(candidate: RouteCandidate): Int {
        val activeId = active?.candidate?.candidateId
        return routeBook.healthScore(
            candidate.candidateId,
            monotonicMs(),
            activeId,
            activeId == candidate.candidateId && isConnected,
        )
    }

    private suspend fun watchNetworkGeneration() {
        localNetworkGeneration.value = currentNetworkGeneration()
        val externalFlow = networkGenerationFlow
        when {
            externalFlow != null -> externalFlow.collect { externalValue ->
                applyNetworkGeneration(networkGenerationProvider?.invoke() ?: externalValue)
            }
            networkGenerationProvider != null -> while (currentCoroutineContext().isActive && running.get()) {
                applyNetworkGeneration(currentNetworkGeneration())
                delay(500L)
            }
        }
    }

    private fun applyNetworkGeneration(newGeneration: Long, available: Boolean = true) {
        val previous = localNetworkGeneration.value
        if (previous == newGeneration) return
        localNetworkGeneration.value = newGeneration
        bondFailedAtMs = null
        routeBook.onNetworkGenerationChanged(newGeneration, active?.candidate?.candidateId)
        log.write("LINK", "network generation advanced $previous -> $newGeneration")
        val state = _link.value
        val parked = state is LinkState.Failed && running.get() && appForeground && pairingBootstrapToken == null
        if (available && (state is LinkState.Retrying || parked)) reconnectRequests.trySend(RetryWake.NOW)
        active?.takeIf { appForeground && it.paired }?.let { connection ->
            scope.launch { probeForeground(connection, newGeneration) }
        }
        signalCandidatePoolChanged()
    }

    private data class RendezvousOutcome(val delayMs: Long, val resetFailures: Boolean)

    private suspend fun rendezvousLoop() {
        val clients = HashMap<String, RendezvousClient>()
        val trackers = HashMap<String, RendezvousBundleTracker>()
        var failures = 0
        var nextDueAtMs = 0L
        var lastFetchNetworkGeneration: Long? = null
        while (currentCoroutineContext().isActive && running.get()) {
            if (standaloneStateNow() !is StandaloneSessionState.Disabled) {
                rendezvousCandidates = emptyList()
                delay(rendezvousLoopTickMillis.coerceAtLeast(1_000L))
                continue
            }
            val now = System.currentTimeMillis()
            if (now < nextDueAtMs && !forceRendezvousRefresh.get()) {
                withTimeoutOrNull((nextDueAtMs - now).coerceAtLeast(1L)) { rendezvousWakeups.receive() }
                continue
            }
            val baseUrl = rendezvousBaseUrlProvider?.let { provider -> runCatching { provider() }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
            val hostIdentity = expectedRendezvousHostIdentity()
            if (baseUrl == null || hostIdentity == null) {
                nextDueAtMs = System.currentTimeMillis() + rendezvousLoopTickMillis.coerceAtLeast(1_000L)
                continue
            }
            val tracker = trackers.getOrPut(hostIdentity) { RendezvousBundleTracker(hostIdentity) }
            val client = try {
                clients.getOrPut("$baseUrl|$hostIdentity") {
                    RendezvousClient(
                        baseUrl = baseUrl,
                        hostIdentity = hostIdentity,
                        okHttpClient = rendezvousHttpClient ?: httpClient,
                        tracker = tracker,
                    )
                }
            } catch (error: IllegalArgumentException) {
                log.write("WARN", "rendezvous base rejected: ${error.message}")
                nextDueAtMs = System.currentTimeMillis() + 30_000L
                continue
            }
            if (clients.size > 8) {
                val keep = "$baseUrl|$hostIdentity"
                clients.keys.toList().filter { it != keep }.forEach { clients.remove(it) }
            }
            val currentBundle = tracker.currentBundle()
            val netGen = currentNetworkGeneration()
            val bundleStale = currentBundle == null || currentBundle.expiresAt <= now ||
                currentBundle.expiresAt - now < RENDEZVOUS_BUNDLE_REFRESH_THRESHOLD_MS
            val forceFetch = forceRendezvousRefresh.getAndSet(false)
            val needsFetch = forceFetch || bundleStale ||
                (lastFetchNetworkGeneration != null && lastFetchNetworkGeneration != netGen)
            if (!needsFetch && currentBundle != null) {
                lastFetchNetworkGeneration = netGen
                val untilRefresh = currentBundle.expiresAt - now - RENDEZVOUS_BUNDLE_REFRESH_MARGIN_MS
                nextDueAtMs = now + untilRefresh.coerceIn(5_000L, 25_000L)
                continue
            }
            lastFetchNetworkGeneration = netGen
            val token = try {
                readToken(hostIdentity = hostIdentity, rotate = false)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                log.write("LINK", "rendezvous readToken unavailable: ${error.javaClass.simpleName}")
                failures = (failures + 1).coerceAtMost(6)
                nextDueAtMs = System.currentTimeMillis() + rendezvousBackoffDelay(failures)
                continue
            }
            val outcome = try {
                val result = client.fetchBundle(token, forceRefresh = forceFetch)
                val detail = (result as? RendezvousFetchResult.NetworkFailure)?.reason?.let { ":$it" }.orEmpty()
                log.write("LINK", "rendezvous GET ${result.javaClass.simpleName}$detail host=${hostIdentity.take(8)}")
                handleRendezvousResult(result, client, hostIdentity, failures)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                log.write("WARN", "rendezvous refresh failed: ${error.javaClass.simpleName}")
                RendezvousOutcome(rendezvousBackoffDelay(failures + 1), false)
            }
            failures = if (outcome.resetFailures) 0 else (failures + 1).coerceAtMost(6)
            nextDueAtMs = System.currentTimeMillis() + outcome.delayMs
        }
    }

    private suspend fun handleRendezvousResult(
        result: RendezvousFetchResult,
        client: RendezvousClient,
        hostIdentity: String,
        failures: Int,
    ): RendezvousOutcome {
        return when (result) {
        is RendezvousFetchResult.Applied -> {
            publishRendezvousCandidates(client)
            RendezvousOutcome(rendezvousRefreshDelay(result.bundle.expiresAt), true)
        }
        is RendezvousFetchResult.Throttled -> {
            publishRendezvousCandidates(client)
            RendezvousOutcome(result.retryAfterMs.coerceAtLeast(1_000L), true)
        }
        is RendezvousFetchResult.AuthFailed -> {
            invalidateReadToken(hostIdentity)
            val cooldownRemaining = rendezvousAuthRetryCooldownMillis - (System.currentTimeMillis() - lastReadTokenRpcAtMs)
            if (cooldownRemaining <= 0L) {
                try {
                    val fresh = requestReadToken(rotate = false, hostIdentity = hostIdentity)
                    val retry = client.fetchBundle(fresh.readToken, forceRefresh = true)
                    if (retry is RendezvousFetchResult.Applied) {
                        publishRendezvousCandidates(client)
                        return RendezvousOutcome(rendezvousRefreshDelay(retry.bundle.expiresAt), true)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Throwable) {
                    log.write("WARN", "rendezvous readToken re-acquire failed: ${error.javaClass.simpleName}")
                }
            }
            RendezvousOutcome(rendezvousBackoffDelay(failures + 1).coerceAtLeast(10_000L), false)
        }
        is RendezvousFetchResult.RateLimited -> {
            val baseMs = result.retryAfterMs?.takeIf { it > 0L } ?: 20_000L
            val jitterMs = kotlin.random.Random.nextLong(500L, 2_500L)
            RendezvousOutcome((baseMs + jitterMs).coerceAtLeast(5_000L), true)
        }
        is RendezvousFetchResult.BundleUnavailable -> {
            RendezvousOutcome(20_000L + kotlin.random.Random.nextLong(0L, 5_000L), false)
        }
        is RendezvousFetchResult.RedirectRejected,
        is RendezvousFetchResult.HttpError,
        is RendezvousFetchResult.InvalidPayload,
        is RendezvousFetchResult.NetworkFailure -> {
            RendezvousOutcome(rendezvousBackoffDelay(failures + 1), false)
        }
    }
    }

    private fun publishRendezvousCandidates(client: RendezvousClient) {
        client.tracker.currentBundle()?.immutableHash?.let { advanceCatalogEpochIfNewDirectory(it) }
        val nowMs = System.currentTimeMillis()
        val previous = rendezvousCandidates
        rendezvousCandidates = client.tracker.dialableCandidates(nowMs)
            .filter { it.hostIdentity == client.hostIdentity }
        wakeForNewDirectRoute(previous, rendezvousCandidates)
        probeWakeups.trySend(Unit)
    }

    private fun rendezvousRefreshDelay(expiresAtMs: Long): Long {
        val ttlMs = expiresAtMs - System.currentTimeMillis()
        return if (ttlMs <= RENDEZVOUS_BUNDLE_REFRESH_THRESHOLD_MS) 5_000L
        else (ttlMs - RENDEZVOUS_BUNDLE_REFRESH_MARGIN_MS).coerceIn(5_000L, 25_000L)
    }

    private fun rendezvousBackoffDelay(failures: Int): Long {
        val shift = (failures - 1).coerceIn(0, 4)
        return (5_000L * (1L shl shift)).coerceAtMost(60_000L)
    }

    private fun isExpired(candidate: RouteCandidate, nowMs: Long): Boolean =
        candidate.expiresAt != null && nowMs >= candidate.expiresAt

    private val bridgeHelloCapabilities = if (fcmEnabled) {
        ProtocolV1.clientCapabilities + ProtocolV1.Capability.PUSH_FCM
    } else ProtocolV1.clientCapabilities

    internal fun clientHelloPayload(secureSession: Boolean, relayAead: Boolean): JsonObject {
        val base = ProtocolV1.helloPayload(secureSession = secureSession)
        val capabilities = if (secureSession) bridgeHelloCapabilities + ProtocolV1.Capability.SECURE_SESSION +
            ProtocolV1.Capability.TRANSPORT_RENDEZVOUS else bridgeHelloCapabilities
        val offered = buildList {
            addAll(capabilities)
            if (!secureSession && directDialer != null) add(ProtocolV1.Capability.DIRECT_QUIC)
            if (!secureSession && relayAead && autoDirectAvailable && pinnedOriginProvider?.invoke() == null) {
                add(ProtocolV1.Capability.AUTO_DIRECT)
            }
            if (!secureSession && standaloneStateNow() is StandaloneSessionState.Active) {
                add(ProtocolV1.Capability.RELAY_SCHEDULE)
            }
        }
        return JsonObject(base + ("cap" to JsonArray(offered.map { JsonPrimitive(it) })))
    }

    companion object {
        private const val SIGNAL_BUFFER = 1024
        private const val RESERVED_SIGNAL_SLOTS = 128
        private const val MAX_RACE_CANDIDATES = 16
        private const val RENDEZVOUS_BUNDLE_REFRESH_MARGIN_MS = 15_000L
        private const val RENDEZVOUS_BUNDLE_REFRESH_THRESHOLD_MS = 20_000L
        private val HOST_IDENTITY_43_REGEX = Regex("^[A-Za-z0-9_-]{43}$")
        private const val SECURE_NEGOTIATION_TIMEOUT_MS = 5_000L
        private val CREDENTIAL_CODES = setOf(ProtocolV1.Code.TOKEN_INVALID, ProtocolV1.Code.UNPAIRED)
        private val PROGRESS_READS = setOf(
            ProtocolV1.Method.SESSION_LIST,
            ProtocolV1.Method.SESSION_SNAPSHOT,
            ProtocolV1.Method.SESSION_HISTORY,
            ProtocolV1.Method.SESSION_HISTORY_DEEP,
            ProtocolV1.Method.SESSION_ATTACHMENT,
            ProtocolV1.Method.SESSION_ATTACHMENT_PATH,
            ProtocolV1.Method.FILES_READ,
            ProtocolV1.Method.FILES_READ_BYTES,
        )
        val PRE_AUTH_METHODS: Set<String> = setOf(
            ProtocolV1.Method.HELLO,
            ProtocolV1.Method.PAIR_BEGIN,
            ProtocolV1.Method.PAIR_FINISH,
        )
        private val READ_ONLY_METHODS = setOf(
            ProtocolV1.Method.HELLO,
            ProtocolV1.Method.SESSION_LIST,
            ProtocolV1.Method.SESSION_TITLES,
            ProtocolV1.Method.SESSION_SNAPSHOT,
            ProtocolV1.Method.SESSION_HISTORY,
            ProtocolV1.Method.SESSION_HISTORY_DEEP,
            ProtocolV1.Method.SESSION_MODELS,
            ProtocolV1.Method.SESSION_PERMISSIONS,
            ProtocolV1.Method.SESSION_ATTACHMENT,
            ProtocolV1.Method.SESSION_ATTACHMENT_PATH,
            ProtocolV1.Method.SESSION_COMMANDS,
            ProtocolV1.Method.WORKSPACE_LIST,
            ProtocolV1.Method.PRESETS_LIST,
            ProtocolV1.Method.QUESTION_LIST,
            ProtocolV1.Method.BOARD_SNAPSHOT,
            ProtocolV1.Method.BOARD_OPTIONS,
            ProtocolV1.Method.JOBS_LIST,
            ProtocolV1.Method.SQUADS_STATE,
            ProtocolV1.Method.SQUADS_LIST,
            ProtocolV1.Method.SQUADS_RUNS,
            ProtocolV1.Method.USAGE_SESSION,
            ProtocolV1.Method.USAGE_BALANCE,
            ProtocolV1.Method.USAGE_STATS,
            ProtocolV1.Method.UI_LIST,
            ProtocolV1.Method.TRANSPORT_RENDEZVOUS,
            ProtocolV1.Method.TRANSPORT_ROUTES,
            ProtocolV1.Method.TRANSPORT_BOND,
            ProtocolV1.Method.APPROVAL_LIST,
            ProtocolV1.Method.SESSION_QUEUE,
            ProtocolV1.Method.SEARCH_GLOBAL,
            ProtocolV1.Method.SESSION_FILE_REFERENCES,
            ProtocolV1.Method.FILES_LIST,
            ProtocolV1.Method.FILES_READ,
            ProtocolV1.Method.FILES_STAT,
            ProtocolV1.Method.FILES_READ_BYTES,
            ProtocolV1.Method.FILES_SEARCH,
            ProtocolV1.Method.JOBS_OUTPUT,
            ProtocolV1.Method.HOST_READINESS,
            ProtocolV1.Method.DEVICES_LIST,
            ProtocolV1.Method.DIAGNOSTICS_LINK,
            ProtocolV1.Method.PLUGINS_LIST,
            "schedule.deliveryLimits",
            "schedule.catalog",
            "schedule.list",
            "schedule.view",
            "schedule.history",
            "terminal.list",
            "terminal.shells",
        )

        fun isBusinessWriteMethod(method: String): Boolean = method !in READ_ONLY_METHODS

        fun roleForTier(tier: Int): String = when (tier) {
            0 -> "lan"
            1 -> "wanTcp"
            2 -> "wanUdp"
            else -> "relay"
        }

        private const val AEAD_HANDSHAKE_TIMEOUT_MILLIS = 10_000L
        private const val BOND_FAILURE_COOLDOWN_MS = 15_000L
        private const val PUMP_QUANTUM_PIECES = 2
        private const val PUMP_HIGH_WATER_BYTES = 262_144L
        private const val PUMP_BACKPRESSURE_DELAY_MS = 15L

        internal fun isLocalHost(host: String): Boolean {
            val value = host.removePrefix("[").removeSuffix("]").lowercase()
            if (value == "localhost" || value == "::1" || value == "0.0.0.0" || value.endsWith(".local") || (!value.contains('.') && !value.contains(':'))) return true
            if (value.contains(':')) {
                return value.startsWith("fc") || value.startsWith("fd") ||
                    value.startsWith("fe8") || value.startsWith("fe9") ||
                    value.startsWith("fea") || value.startsWith("feb")
            }
            val parts = value.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4 || parts.any { it !in 0..255 }) return false
            return parts[0] == 127 || parts[0] == 10 || parts[0] == 169 && parts[1] == 254 ||
                parts[0] == 192 && parts[1] == 168 || parts[0] == 172 && parts[1] in 16..31
        }
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        fun normalizeOrigin(raw: String): String {
            val input = raw.trim().ifEmpty { throw IllegalArgumentException("host origin is empty") }
            val uri = URI.create(if ("://" in input) input else "wss://$input")
            val scheme = when (uri.scheme?.lowercase()) {
                "http", "ws" -> "ws"
                "https", "wss" -> "wss"
                else -> throw IllegalArgumentException("origin must use ws, wss, http or https")
            }
            val host = uri.host?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("origin has no host")
            if (scheme == "ws" && !isLocalHost(host)) throw IllegalArgumentException("cleartext ws is only allowed for loopback, LAN or .local hosts")
            return URI(scheme, null, host, uri.port, null, null, null).toString()
        }
    }
}
