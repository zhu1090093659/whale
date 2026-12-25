package dev.dsh.whale.core

import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

sealed class BridgeRequestFailure(message: String, cause: Throwable? = null) : Exception(message, cause) {
    data class Refused(val failure: BridgeFailure) : BridgeRequestFailure(failure.message, failure)
    data class Timeout(val method: String) : BridgeRequestFailure("$method timed out")
    data class Disconnected(val method: String) : BridgeRequestFailure("$method was cut off by a dropped connection")
    data object NotConnected : BridgeRequestFailure("the bridge is not connected")
    data class NotSent(val method: String, val detail: String = "writer gate closed") :
        BridgeRequestFailure("$method was not sent: $detail")
}

sealed interface BridgeSignal {
    data class Event(val seq: Long, val topic: String, val payload: JsonElement) : BridgeSignal
    data class Gap(val expected: Long, val received: Long) : BridgeSignal
    data class Notice(val text: String) : BridgeSignal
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
)

data class WriterLease(
    val connectionGeneration: Long,
    val writerGeneration: Long,
    val candidateId: String,
    val role: String,
)

private open class CandidateAttemptException(message: String, cause: Throwable? = null) : IOException(message, cause)
private class PathCandidateException(message: String, cause: Throwable? = null) : CandidateAttemptException(message, cause)
private class CredentialCandidateException(message: String, cause: Throwable? = null) : CandidateAttemptException(message, cause)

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
    private val dialAttemptTimeoutMillis: Long = 5_000,
    private val probeTimeoutMillis: Long = 4_000,
    private val upgradeInitialDelayMillis: Long = 1_000,
    private val upgradeRetryDelayMillis: Long = 10_000,
    private val upgradeCooldownMillis: Long = 3_000,
    private val handoverSettleMillis: Long = 60,
    private val allowLoopbackCandidates: Boolean = false,
) {
    private inner class SocketConnection(
        val generation: Long,
        val candidate: RouteCandidate,
    ) {
        lateinit var socket: WebSocket
        @Volatile var open: Boolean = false
        val opened = CompletableDeferred<Boolean>()
        val closed = CompletableDeferred<Throwable?>()
        val sequence = SeqTracker()
        val lastReceivedAt = AtomicLong(System.nanoTime())
        var watchdog: Job? = null
        var writerActive: Boolean = false
        var writerGeneration: Long = 0L
    }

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
        data class Unavailable(val reason: String) : DialResult
        data class CredentialFailed(val reason: String) : DialResult
    }

    private sealed interface SessionEnd {
        data class Closed(val connection: SocketConnection, val error: Throwable?) : SessionEnd
        data object Stopped : SessionEnd
    }

    private sealed interface SessionEvent {
        data class Closed(val connection: SocketConnection, val error: Throwable?) : SessionEvent
        data class ProbeReady(val source: SocketConnection, val outcome: HandshakeOutcome) : SessionEvent
    }

    private val generation = AtomicLong()
    private val writerGenerationCounter = AtomicLong()
    private val nextRequestId = AtomicLong(1)
    private val unknownWritesCounter = AtomicLong()
    private val pending = ConcurrentHashMap<Long, PendingRequest>()
    private val writerLock = Any()
    private val reconnectRequests = Channel<Unit>(Channel.CONFLATED)
    private val mutableSignals = MutableSharedFlow<BridgeSignal>(extraBufferCapacity = SIGNAL_BUFFER)
    private val running = AtomicBoolean(false)
    private val skipBackoff = AtomicBoolean(false)
    @Volatile private var cooldownUntilMs: Long = 0L
    @Volatile private var learnedHostIdentity: String? = null
    @Volatile private var learnedCandidates: List<RouteCandidate> = emptyList()
    @Volatile private var learnedBootId: String? = null
    @Volatile private var learnedBundleGeneration: Long = 0L
    @Volatile private var learnedPeerCapabilities: Set<String>? = null
    @Volatile private var active: SocketConnection? = null
    private var startJob: Job? = null
    private val credentialFailedIds = ConcurrentHashMap.newKeySet<String>()

    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link
    private val _route = MutableStateFlow<ActiveRoute?>(null)
    val route: StateFlow<ActiveRoute?> = _route
    private val _hostCapabilities = MutableStateFlow<Set<String>>(emptySet())
    val hostCapabilities: StateFlow<Set<String>> = _hostCapabilities
    private val _hello = MutableStateFlow<JsonObject?>(null)
    val hello: StateFlow<JsonObject?> = _hello
    val signals = mutableSignals.asSharedFlow()
    val isConnected: Boolean get() = active?.let { it.open && !it.closed.isCompleted } == true
    val unknownWriteCount: Long get() = unknownWritesCounter.get()

    fun currentWriterLease(): WriterLease? = synchronized(writerLock) {
        val current = active?.takeIf { it.writerActive && !it.closed.isCompleted } ?: return@synchronized null
        WriterLease(current.generation, current.writerGeneration, current.candidate.candidateId, roleForTier(current.candidate.tier))
    }

    @Synchronized
    fun start() {
        if (startJob?.isActive == true) return
        credentialFailedIds.clear()
        running.set(true)
        skipBackoff.set(false)
        reconnectRequests.tryReceive().getOrNull()
        startJob = scope.launch { connectionLoop() }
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
        reconnectRequests.tryReceive().getOrNull()
        failAllPending(BridgeRequestFailure.NotConnected)
        _hostCapabilities.value = emptySet()
        _hello.value = null
        _route.value = null
        _link.value = LinkState.Closed
        learnedCandidates = emptyList()
        learnedHostIdentity = null
        learnedBootId = null
        learnedBundleGeneration = 0L
        learnedPeerCapabilities = null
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
        skipBackoff.set(true)
        if (_link.value is LinkState.Retrying) reconnectRequests.trySend(Unit)
        else reconnectRequests.tryReceive().getOrNull()
        active?.let {
            terminate(it, PathCandidateException("reconnect requested: $reason"))
            it.socket.cancel()
        }
    }

    suspend fun request(method: String, payload: JsonObject = emptyPayload()): JsonObject {
        val result = requestElement(method, payload)
        return result as? JsonObject
            ?: throw EnvelopeException.Malformed("$method answered with a non-object result")
    }

    suspend fun requestElement(method: String, payload: JsonObject = emptyPayload()): JsonElement {
        val isWrite = isBusinessWriteMethod(method)
        val id = nextRequestId.getAndIncrement()
        if (id > 9_007_199_254_740_991) throw IllegalStateException("request id space exhausted")
        val answer = CompletableDeferred<JsonElement>()
        val waiter = synchronized(writerLock) {
            val connection = active ?: throw BridgeRequestFailure.NotConnected
            val entry = PendingRequest(connection, method, answer, isWrite, connection.writerGeneration)
            transmitLocked(connection, id, method, payload, entry)
            entry
        }
        return try {
            withTimeout(requestTimeoutMillis) { answer.await() }
        } catch (error: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            markUnknownWrite(waiter)
            throw BridgeRequestFailure.Timeout(method)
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
        pending[id] = waiter
        val frame = Envelope.request(id, method, payload)
        if (!connection.socket.send(frame)) {
            pending.remove(id, waiter)
            throw BridgeRequestFailure.NotSent(method, "socket did not accept frame")
        }
        log.sent(frame)
    }

    private fun requireSendAllowedLocked(connection: SocketConnection, method: String, waiter: PendingRequest) {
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
        try {
            while (running.get()) {
                currentCoroutineContext().ensureActive()
                _link.value = LinkState.Connecting
                _hostCapabilities.value = emptySet()
                _hello.value = null
                val dial = dialBestCandidate()
                if (dial !is DialResult.Connected) {
                    val reason = when (dial) {
                        is DialResult.Unavailable -> dial.reason
                        is DialResult.CredentialFailed -> dial.reason
                        is DialResult.Connected -> "unreachable"
                    }
                    log.write("WARN", "connection failed: $reason")
                    if (!running.get()) break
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
                    if (!policy.shouldRetry(failures)) {
                        running.set(false)
                        _link.value = LinkState.Failed(reason)
                        break
                    }
                    val wait = policy.jittered(policy.delay(failures))
                    _link.value = LinkState.Retrying(failures, wait, reason)
                    withTimeoutOrNull(wait.coerceAtLeast(1)) { reconnectRequests.receive() }
                    skipBackoff.set(false)
                    continue
                }
                skipBackoff.set(false)
                when (val end = serveSession(dial.outcome)) {
                    is SessionEnd.Stopped -> break
                    is SessionEnd.Closed -> {
                        cleanup(end.connection)
                        if (!running.get()) break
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
                        _link.value = LinkState.Retrying(failures, wait, reason)
                        withTimeoutOrNull(wait.coerceAtLeast(1)) { reconnectRequests.receive() }
                        skipBackoff.set(false)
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
            _route.value = ActiveRoute(
                candidateId = current.candidate.candidateId,
                origin = current.candidate.origin,
                tier = current.candidate.tier,
                role = roleForTier(current.candidate.tier),
                connectionGeneration = current.generation,
                writerGeneration = current.writerGeneration,
            )
            startWatchdog(current)
            watchJob?.cancel()
            upgradeJob?.cancel()
            val watched = current
            watchJob = this@sessionScope.launch {
                val reason = watched.closed.await()
                events.trySend(SessionEvent.Closed(watched, reason))
            }
            if (currentPaired && current.candidate.tier > 0) {
                upgradeJob = this@sessionScope.launch { upgradeProbeLoop(watched, events) }
            }
        }

        try {
            synchronized(writerLock) {
                val previous = active
                active = current
                current.writerActive = currentPaired
                if (currentPaired) current.writerGeneration = writerGenerationCounter.incrementAndGet()
                previous?.let { it.writerActive = false }
            }
            publishState(initial)
            _link.value = LinkState.Live(currentPaired)
            emitSignal(BridgeSignal.Notice(if (currentPaired) "paired host connected" else "unpaired host connected"), current)
            maybeLearnTransport(initial.hello, currentPaired, initial.capabilities)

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
                                current.candidate.tier > target.candidate.tier && now >= cooldownUntilMs &&
                                hasRequiredP2pCapability(target.candidate, outcome.capabilities) &&
                                !isExpired(target.candidate, now) && target.open && !target.closed.isCompleted &&
                                outcome.paired && pending.values.none { it.isWrite }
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
                        _link.value = LinkState.Live(currentPaired)
                        emitSignal(BridgeSignal.Gap(expected = 1L, received = 0L), target)
                        emitSignal(BridgeSignal.Notice("route upgraded to ${roleForTier(target.candidate.tier)}"), target)
                        maybeLearnTransport(outcome.hello, outcome.paired, outcome.capabilities)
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

    private fun canAttemptHandover(
        current: SocketConnection,
        target: SocketConnection,
        paired: Boolean,
        capabilities: Set<String>,
    ): Boolean {
        val now = System.currentTimeMillis()
        return running.get() && active === current && !current.closed.isCompleted &&
            current.candidate.tier > target.candidate.tier && now >= cooldownUntilMs &&
            hasRequiredP2pCapability(target.candidate, capabilities) &&
            !isExpired(target.candidate, now) && target.open && !target.closed.isCompleted && paired
    }

    private suspend fun upgradeProbeLoop(current: SocketConnection, events: Channel<SessionEvent>) {
        delay(upgradeInitialDelayMillis)
        while (currentCoroutineContext().isActive && running.get() && active === current && !current.closed.isCompleted) {
            val activeTier = current.candidate.tier
            val targets = orderedCandidates().filter { it.tier < activeTier }.take(MAX_PROBE_TARGETS)
            for (candidate in targets) {
                if (!currentCoroutineContext().isActive || active !== current || current.closed.isCompleted) break
                if (System.currentTimeMillis() < cooldownUntilMs) break
                var credentialRefused = false
                val outcome = try {
                    performHandshake(candidate, probeTimeoutMillis)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (credential: CredentialCandidateException) {
                    credentialRefused = true
                    log.write("WARN", "probe credential refused tier=${candidate.tier}: ${credential.message}")
                    null
                } catch (error: Throwable) {
                    log.write("LINK", "direct probe failed tier=${candidate.tier}: ${error.message ?: error.javaClass.simpleName}")
                    null
                }
                if (credentialRefused) break
                if (outcome != null) {
                    if (!outcome.paired) {
                        cleanup(outcome.conn)
                        break
                    } else {
                        val sent = events.trySend(SessionEvent.ProbeReady(current, outcome))
                        if (!sent.isSuccess) cleanup(outcome.conn)
                        break
                    }
                }
            }
            delay(upgradeRetryDelayMillis)
        }
    }

    private suspend fun dialBestCandidate(): DialResult {
        val ordered = orderedCandidates()
        if (ordered.isEmpty()) return DialResult.Unavailable("no eligible route candidates")
        var lastReason = "no route candidates"
        for (candidate in ordered) {
            if (!running.get()) return DialResult.Unavailable("client stopped")
            currentCoroutineContext().ensureActive()
            if (isExpired(candidate, System.currentTimeMillis())) continue
            try {
                val outcome = performHandshake(candidate, dialAttemptTimeoutMillis)
                return DialResult.Connected(outcome)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (credential: CredentialCandidateException) {
                log.write("WARN", "credential refused on ${candidate.tier} candidate: ${credential.message}")
                credentialFailedIds.add(candidate.candidateId)
                return DialResult.CredentialFailed("credential refused: ${credential.message ?: "unauthorized"}")
            } catch (error: Throwable) {
                lastReason = error.message ?: error.javaClass.simpleName
                log.write("LINK", "candidate tier=${candidate.tier} origin=${candidate.origin} failed: $lastReason")
            }
        }
        return DialResult.Unavailable(lastReason)
    }

    private fun orderedCandidates(): List<RouteCandidate> {
        val supplied = candidateProvider?.let { provider ->
            runCatching { provider() }.getOrDefault(emptyList())
        } ?: emptyList()
        val base = if (supplied.isEmpty()) {
            listOfNotNull(runCatching { RouteCandidate.legacyAuto(originProvider()) }.getOrNull())
        } else {
            supplied
        }
        val merged = base + learnedCandidates
        return RouteSelection.select(
            nowMs = System.currentTimeMillis(),
            localCapabilities = ProtocolV1.clientCapabilities.toSet(),
            peerCapabilities = if (learnedCandidates.isNotEmpty()) learnedPeerCapabilities else null,
            candidates = merged,
            activeCandidateId = active?.candidate?.candidateId,
            pinnedOverrideOrigin = pinnedOriginProvider?.invoke(),
            allowLoopback = allowLoopbackCandidates,
            credentialFailedIds = credentialFailedIds.toSet(),
        ).orderedEligible
    }

    private suspend fun performHandshake(candidate: RouteCandidate, timeoutMillis: Long): HandshakeOutcome {
        if (isExpired(candidate, System.currentTimeMillis())) throw PathCandidateException("candidate expired")
        val connection = openSocket(candidate, generation.incrementAndGet())
        try {
            return withTimeout(timeoutMillis) {
                connection.opened.await()
                val hello = requestOn(connection, ProtocolV1.Method.HELLO, ProtocolV1.helloPayload)
                verifyHelloMetadata(candidate, hello)
                val paired = hello.string("auth") == "paired"
                val caps = hello.array("capabilities")?.mapNotNull { it.stringOrNull }?.toSet().orEmpty()
                if (candidate.source != "legacy" && ProtocolV1.Capability.TRANSPORT_P2P !in caps) {
                    throw PathCandidateException("transport.p2p.v1 not negotiated")
                }
                HandshakeOutcome(connection, hello, paired, caps)
            }
        } catch (timeout: TimeoutCancellationException) {
            cleanup(connection)
            throw PathCandidateException("candidate handshake timed out", timeout)
        } catch (cancel: CancellationException) {
            cleanup(connection)
            throw cancel
        } catch (refused: BridgeRequestFailure.Refused) {
            cleanup(connection)
            if (refused.failure.code in CREDENTIAL_CODES) {
                throw CredentialCandidateException(refused.failure.message, refused)
            }
            throw PathCandidateException(refused.message ?: "hello refused", refused)
        } catch (failure: CandidateAttemptException) {
            cleanup(connection)
            throw failure
        } catch (error: Throwable) {
            cleanup(connection)
            throw PathCandidateException(error.message ?: "candidate handshake failed", error)
        }
    }

    private fun verifyHelloMetadata(candidate: RouteCandidate, hello: JsonObject) {
        val proto = hello.int("proto")
        if (proto != ProtocolV1.PROTO) throw PathCandidateException("unsupported or missing proto $proto")
        val transport = hello.obj("transport")
        val announcedIdentity = transport?.string("hostIdentity")
        if (candidate.hostIdentity != null && announcedIdentity != candidate.hostIdentity) {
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
        val bundle = RouteCandidate.fromBundle(transport, System.currentTimeMillis()) ?: return
        val bootId = transport.string("bootId") ?: return
        val generation = transport.long("generation") ?: return
        if (known == hostIdentity && learnedBootId == bootId && generation <= learnedBundleGeneration) {
            log.write("LINK", "ignored non-increasing or equivocal transport generation=$generation")
            return
        }
        learnedHostIdentity = hostIdentity
        learnedBootId = bootId
        learnedBundleGeneration = generation
        learnedPeerCapabilities = capabilities
        learnedCandidates = bundle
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
        val origin = normalizeOrigin(candidate.origin)
        val socketUri = URI.create(origin.removeSuffix("/") + ProtocolV1.WS_PATH)
        val token = tokenProvider()?.takeIf { it.isNotBlank() }
        val request = Request.Builder().url(socketUri.toString()).apply {
            if (token != null) header("Authorization", "Bearer $token")
        }.build()
        val connection = SocketConnection(currentGeneration, candidate.copy(origin = origin))
        log.write("LINK", "dial $socketUri tier=${candidate.tier} auth=${if (token == null) "none" else "bearer"}")
        connection.socket = httpClient.newWebSocket(request, object : WebSocketListener() {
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
                connection.lastReceivedAt.set(System.nanoTime())
                log.received(text)
                try {
                    handle(Envelope.decode(text), connection)
                } catch (error: Exception) {
                    log.write("WARN", error.message ?: "frame decode failed")
                    if (error is EnvelopeException.DirectionViolation) {
                        webSocket.close(1002, "direction violation")
                        terminate(connection, error)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                connection.lastReceivedAt.set(System.nanoTime())
                val data = bytes.toByteArray()
                try {
                    val text = Envelope.inflate(data)
                    log.received(text, data.size)
                    handle(Envelope.decode(text), connection)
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
                terminate(connection, PathCandidateException("socket closed ($code): $reason"))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.code
                val suffix = status?.let { " HTTP $it" }.orEmpty()
                val error = if (status == 401 || status == 403) {
                    CredentialCandidateException((t.message ?: "socket failed") + suffix, t)
                } else {
                    PathCandidateException((t.message ?: "socket failed") + suffix, t)
                }
                terminate(connection, error)
            }
        })
        return connection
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
            is ServerFrame.Ping -> connection.socket.send(Envelope.pong(frame.timestamp))
            is ServerFrame.Pong -> Unit
        }
    }

    private fun emitSignal(signal: BridgeSignal, connection: SocketConnection) {
        if (!mutableSignals.tryEmit(signal)) {
            log.write("WARN", "signal consumers are $SIGNAL_BUFFER frames behind; reconnecting for a fresh baseline")
            connection.socket.close(1013, "client backpressure")
            terminate(connection, IOException("signal consumer backpressure"))
        }
    }

    private fun startWatchdog(connection: SocketConnection) {
        connection.watchdog?.cancel()
        connection.watchdog = scope.launch {
            while (active === connection && !connection.closed.isCompleted) {
                delay(2.seconds)
                val idle = (System.nanoTime() - connection.lastReceivedAt.get()).nanoseconds
                if (idle > 20.seconds) {
                    connection.socket.close(1001, "liveness timeout")
                    terminate(connection, PathCandidateException("liveness timeout"))
                    break
                }
                if (idle > 8.seconds) connection.socket.send(Envelope.ping(System.currentTimeMillis().toDouble()))
            }
        }
    }

    private fun terminate(connection: SocketConnection, error: Throwable) {
        connection.open = false
        if (connection.closed.complete(error)) {
            connection.opened.completeExceptionally(error)
            failPending(connection)
        }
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
        if (removedActive) _route.value = null
        connection.watchdog?.cancel()
        runCatching { connection.socket.cancel() }
        terminate(connection, PathCandidateException("connection cleaned up"))
        failPending(connection)
    }

    private fun failPending(connection: SocketConnection) {
        pending.entries.forEach { (id, waiter) ->
            if (waiter.connection === connection && pending.remove(id, waiter)) {
                markUnknownWrite(waiter)
                waiter.answer.completeExceptionally(BridgeRequestFailure.Disconnected(waiter.method))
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

    private fun isExpired(candidate: RouteCandidate, nowMs: Long): Boolean =
        candidate.expiresAt != null && nowMs >= candidate.expiresAt

    companion object {
        private const val SIGNAL_BUFFER = 1024
        private const val MAX_PROBE_TARGETS = 3
        private val CREDENTIAL_CODES = setOf(ProtocolV1.Code.TOKEN_INVALID, ProtocolV1.Code.UNPAIRED)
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
        )

        fun isBusinessWriteMethod(method: String): Boolean = method !in READ_ONLY_METHODS

        fun roleForTier(tier: Int): String = when (tier) {
            0 -> "lan"
            1 -> "wanTcp"
            2 -> "wanUdp"
            else -> "relay"
        }

        private fun isLocalHost(host: String): Boolean {
            val value = host.removePrefix("[").removeSuffix("]").lowercase()
            if (value == "localhost" || value == "::1" || value.endsWith(".local") || !value.contains('.')) return true
            val parts = value.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4 || parts.any { it !in 0..255 }) return false
            return parts[0] == 127 || parts[0] == 10 || parts[0] == 169 && parts[1] == 254 ||
                parts[0] == 192 && parts[1] == 168 || parts[0] == 172 && parts[1] in 16..31
        }
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(0, TimeUnit.MILLISECONDS)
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
