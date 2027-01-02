package dev.dsh.whale.account

import kotlinx.coroutines.CancellationException
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.pow
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.bool

sealed interface AccountState {
    /** Account service origin is not configured; no token will be sent anywhere. */
    data object NotConfigured : AccountState
    data object SignedOut : AccountState
    data class SignedIn(val session: AccountSession) : AccountState
}

data class SignInMethods(val apple: Boolean, val github: Boolean) {
    constructor(providers: AuthProviders, buildHasGitHubApp: Boolean = GitHubOAuth.isConfigured()) : this(
        apple = providers.apple,
        github = providers.github && buildHasGitHubApp,
    )
}

data class LinkedIdentityRows(val rows: List<Row>) {
    sealed interface Row {
        data class Linked(val identity: AccountIdentity) : Row
        data class Add(val provider: AccountProvider) : Row
    }

    companion object {
        fun build(identities: List<AccountIdentity>, canAddGitHub: Boolean): LinkedIdentityRows {
            if (identities.isEmpty()) return LinkedIdentityRows(emptyList())
            val linked = identities.map { it.provider }.toSet()
            val rows = mutableListOf<Row>()
            identities.forEach { rows.add(Row.Linked(it)) }
            if (AccountProvider.GITHUB !in linked && canAddGitHub) rows.add(Row.Add(AccountProvider.GITHUB))
            if (AccountProvider.APPLE !in linked) rows.add(Row.Add(AccountProvider.APPLE))
            return LinkedIdentityRows(rows)
        }
    }
}

sealed interface PushRelayOutcome {
    data object NoSession : PushRelayOutcome
    data class Reused(val expiresAtEpochMs: Long) : PushRelayOutcome
    data class Registered(val expiresAtEpochMs: Long) : PushRelayOutcome
    data class Failed(val reason: String) : PushRelayOutcome
}

class AccountStore(
    initialApi: AccountAPI?,
    private val vault: AccountVault,
    private val log: EventLog? = null,
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    private val transport: AccountHttpTransport = initialApi?.transport ?: OkHttpAccountTransport(),
    private val onEntitlementChanged: ((Entitlement?) -> Unit)? = null,
) {
    private val mutex = Mutex()

    @Volatile
    private var currentApi: AccountAPI? = initialApi

    val api: AccountAPI? get() = currentApi

    private val _state = MutableStateFlow<AccountState>(
        if (initialApi == null) AccountState.NotConfigured else AccountState.SignedOut,
    )
    val state: StateFlow<AccountState> = _state

    private val _entitlement = MutableStateFlow<Entitlement?>(null)
    val entitlement: StateFlow<Entitlement?> = _entitlement

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy

    private val _failure = MutableStateFlow<String?>(null)
    val failure: StateFlow<String?> = _failure

    private val _identities = MutableStateFlow<List<AccountIdentity>>(emptyList())
    val identities: StateFlow<List<AccountIdentity>> = _identities

    private val _pushRelay = MutableStateFlow<PushRelayTicket?>(null)
    val pushRelay: StateFlow<PushRelayTicket?> = _pushRelay

    private val _providers = MutableStateFlow<AuthProviders?>(null)
    val providers: StateFlow<AuthProviders?> = _providers

    private val _providersError = MutableStateFlow<String?>(null)
    val providersError: StateFlow<String?> = _providersError

    private val _lastRelayGrantError = MutableStateFlow<String?>(null)
    val lastRelayGrantError: StateFlow<String?> = _lastRelayGrantError

    private var providersOrigin: String? = null
    private var pushRelayRegistration: PushRelayRegistration? = null
    private var relayGrantRecord: RelayGrant? = null

    val isSignedIn: Boolean get() = _state.value is AccountState.SignedIn
    val session: AccountSession? get() = (_state.value as? AccountState.SignedIn)?.session
    val user: AccountUser? get() = session?.user
    val sessionToken: String? get() = session?.token
    val appAccountToken: String
        get() = session?.user?.resolvedAppAccountToken ?: AccountUser.UNCLAIMED_APP_ACCOUNT_TOKEN
    val signInMethods: SignInMethods
        get() = SignInMethods(_providers.value ?: AuthProviders.APPLE_ONLY)
    val followsRelayAnnouncement: Boolean
        get() = RelayAnnouncement.permits(isSignedIn, _entitlement.value?.tier)

    init {
        restoreFromVault()
    }

    fun restoreFromVault() {
        if (currentApi == null) {
            _state.value = AccountState.NotConfigured
            return
        }
        val stored = try {
            vault.load()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log?.write("ACCOUNT", "stored session unreadable; clearing it")
            runCatching { vault.clear() }
            null
        }
        _state.value = if (stored != null) AccountState.SignedIn(stored) else AccountState.SignedOut
    }

    suspend fun loadProviders(): AuthProviders? {
        val client = currentApi ?: return null
        val originKey = client.baseUrl.toString()
        val cached = _providers.value
        if (cached != null && providersOrigin == originKey) return cached
        return try {
            val answer = client.providers()
            _providers.value = answer
            _providersError.value = null
            providersOrigin = originKey
            log?.write("ACCOUNT", "providers apple=" + answer.apple + " github=" + answer.github)
            answer
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _providersError.value = (e as? AccountApiException)?.userMessage ?: AccountStrings.ERROR_UNREACHABLE
            log?.write("ACCOUNT", "providers fetch failed: " + e.javaClass.simpleName)
            null
        }
    }

    suspend fun signIn(identityToken: String, nonce: String) = runBusy {
        val client = requireApi()
        val bootstrap = client.signInWithApple(identityToken, nonce)
        begin(bootstrap)
    }

    suspend fun signInWithGitHub(
        code: String,
        redirectURI: String,
        codeVerifier: String? = null,
    ) = runBusy {
        val client = requireApi()
        val bootstrap = client.signInWithGitHub(code, redirectURI, codeVerifier)
        begin(bootstrap)
    }

    suspend fun adoptServiceOrigin(origin: String?): Boolean = mutex.withLock {
        val nextOrigin = origin?.trim().orEmpty()
        if (nextOrigin.isEmpty()) {
            val had = isSignedIn || runCatching { vault.load() != null }.getOrDefault(false)
            currentApi = null
            clearSession(notice = if (had) AccountStrings.NOTICE_SERVICE_CHANGED else null)
            _providers.value = null
            providersOrigin = null
            _state.value = AccountState.NotConfigured
            log?.write("ACCOUNT", "account service set to unconfigured")
            return@withLock had
        }
        val validated = ServiceOrigin(nextOrigin)
        val currentNormalized = currentApi?.baseUrl?.toString()?.trimEnd('/')
        if (currentNormalized == validated.originString) return@withLock isSignedIn
        currentApi = AccountAPI(validated.url, transport = transport)
        _providers.value = null
        providersOrigin = null
        val hadSession = isSignedIn || runCatching { vault.load() != null }.getOrDefault(false)
        clearSession(notice = if (hadSession) AccountStrings.NOTICE_SERVICE_CHANGED else null)
        log?.write("ACCOUNT", "account service origin changed")
        hadSession
    }

    suspend fun signOut() {
        mutex.withLock {
            _isBusy.value = true
            _failure.value = null
            try {
                val token = sessionToken
                if (token != null) {
                    deletePushRelayBestEffort(token)
                    try {
                        currentApi?.session(token)?.signOut()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log?.write("ACCOUNT", "sign-out revoke failed: " + e.javaClass.simpleName)
                    }
                }
                clearSession()
                log?.write("ACCOUNT", "signed out")
            } finally {
                _isBusy.value = false
            }
        }
    }

    suspend fun deleteAccount() {
        mutex.withLock {
            _isBusy.value = true
            _failure.value = null
            try {
                val token = sessionToken
                if (token == null) {
                    clearSession()
                    throw AccountApiException.MissingSession
                }
                val client = requireApi()
                try {
                    client.session(token).deleteAccount()
                } catch (e: AccountApiException.Unauthorized) {
                    clearSession(AccountStrings.NOTICE_SESSION_ENDED)
                    throw e
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _failure.value = (e as? AccountApiException)?.userMessage ?: AccountStrings.ERROR_TRANSPORT
                    log?.write("ACCOUNT", "account delete failed: " + e.javaClass.simpleName)
                    throw e
                }
                clearSession()
                log?.write("ACCOUNT", "account deleted on the server")
            } finally {
                _isBusy.value = false
            }
        }
    }

    suspend fun linkGitHub(code: String, redirectURI: String, codeVerifier: String? = null) = runBusy {
        mutateIdentity { client -> client.link(AccountProvider.GITHUB, code, redirectURI, codeVerifier) }
    }

    suspend fun linkApple(identityToken: String, nonce: String) = runBusy {
        mutateIdentity { client -> client.linkApple(identityToken, nonce) }
    }

    suspend fun unlink(provider: AccountProvider) = runBusy {
        mutateIdentity { client -> client.unlink(provider) }
    }

    suspend fun refresh(): AccountProfile = mutex.withLock { refreshInternal() }

    suspend fun registerPushRelay(
        registration: PushRelayRegistration,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): PushRelayOutcome {
        val token = sessionToken ?: return PushRelayOutcome.NoSession
        val client = currentApi ?: return PushRelayOutcome.Failed(AccountStrings.ERROR_SERVICE_NOT_CONFIGURED)
        val cached = _pushRelay.value
        if (cached != null && pushRelayRegistration == registration && cached.expiresAtEpochMs > nowEpochMs) {
            return PushRelayOutcome.Reused(cached.expiresAtEpochMs)
        }
        return try {
            val ticket = client.session(token).registerPushDevice(registration)
            if (sessionToken != token || client !== currentApi) {
                return PushRelayOutcome.Failed(AccountStrings.ERROR_TRANSPORT)
            }
            _pushRelay.value = ticket
            pushRelayRegistration = registration
            log?.write("PUSH", "relay device registered; expiresAtEpochMs=" + ticket.expiresAtEpochMs)
            PushRelayOutcome.Registered(ticket.expiresAtEpochMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = (e as? AccountApiException)?.userMessage ?: AccountStrings.ERROR_TRANSPORT
            log?.write("PUSH", "relay device registration failed: " + e.javaClass.simpleName)
            PushRelayOutcome.Failed(reason)
        }
    }

    /**
     * Optional Android FCM backend: obtain a push ticket, independent of relay grants and subscriptions.
     * Only a missing account session returns null;
     * registration/network failures THROW AccountApiException so the platform never overwrites a
     * previously held relayToken or falls back to direct-only registration on a transient error.
     */
    suspend fun fcmRelayToken(
        fcmToken: String,
        applicationId: String,
        devicePublicKeySpki: ByteArray,
    ): String? {
        val registration = PushRelayRegistration.forAndroidFcm(fcmToken, applicationId, devicePublicKeySpki)
        return when (val outcome = registerPushRelay(registration)) {
            is PushRelayOutcome.Registered, is PushRelayOutcome.Reused ->
                _pushRelay.value?.relayToken ?: throw AccountApiException.Transport("push relay ticket missing")
            PushRelayOutcome.NoSession -> null
            is PushRelayOutcome.Failed -> throw AccountApiException.Transport("push relay registration failed")
        }
    }

    suspend fun relayGrant(nowEpochSeconds: Long = nowEpochSeconds()): String? {
        _lastRelayGrantError.value = null
        if (!followsRelayAnnouncement) return null
        val token = sessionToken ?: return null
        val client = currentApi ?: return null
        val held = relayGrantRecord
        if (held != null && held.expiresAtEpochSeconds - nowEpochSeconds > RELAY_GRANT_MARGIN_SECONDS) {
            return held.grant
        }
        return try {
            val fresh = client.session(token).relayGrant()
            relayGrantRecord = fresh
            log?.write("ACCOUNT", "relay grant issued for tier=" + fresh.tier.wire)
            fresh.grant
        } catch (e: AccountApiException.TierRequired) {
            relayGrantRecord = null
            _lastRelayGrantError.value = AccountStrings.ERROR_TIER_REQUIRED
            log?.write("ACCOUNT", "relay grant refused: tier-required")
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = (e as? AccountApiException)?.userMessage ?: AccountStrings.ERROR_TRANSPORT
            _lastRelayGrantError.value = msg
            log?.write("ACCOUNT", "relay grant fetch failed: " + e.javaClass.simpleName)
            held?.takeIf { it.expiresAtEpochSeconds > nowEpochSeconds }?.grant
        }
    }

    fun adoptEntitlement(updated: Entitlement) {
        _entitlement.value = updated
        onEntitlementChanged?.invoke(updated)
    }

    fun clearFailure() {
        _failure.value = null
    }

    fun isLinked(provider: AccountProvider): Boolean = _identities.value.any { it.provider == provider }

    private suspend fun runBusy(work: suspend () -> Unit) {
        mutex.withLock {
            _isBusy.value = true
            _failure.value = null
            try {
                work()
            } catch (e: AccountApiException) {
                _failure.value = e.userMessage
                log?.write("ACCOUNT", "account call failed: " + e.javaClass.simpleName)
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _failure.value = AccountStrings.ERROR_TRANSPORT
                log?.write("ACCOUNT", "account call failed: " + e.javaClass.simpleName)
                throw AccountApiException.Transport(e.javaClass.simpleName)
            } finally {
                _isBusy.value = false
            }
        }
    }

    private suspend fun mutateIdentity(call: suspend (AccountAPI) -> AccountProfile?) {
        val token = sessionToken ?: throw AccountApiException.MissingSession
        val client = requireApi().session(token)
        val answer = call(client)
        if (answer != null) {
            adoptProfile(answer)
        } else {
            try {
                refreshInternal()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log?.write("ACCOUNT", "profile refresh after identity change failed: " + e.javaClass.simpleName)
            }
        }
        log?.write("ACCOUNT", "identity set changed; count=" + _identities.value.size)
    }

    private suspend fun refreshInternal(): AccountProfile {
        val token = sessionToken ?: throw AccountApiException.MissingSession
        val client = requireApi().session(token)
        try {
            val profile = client.me()
            adoptProfile(profile)
            return profile
        } catch (e: AccountApiException.Unauthorized) {
            clearSession(AccountStrings.NOTICE_SESSION_ENDED)
            log?.write("ACCOUNT", "session expired or revoked")
            throw e
        } catch (e: AccountApiException) {
            _failure.value = e.userMessage
            log?.write("ACCOUNT", "profile read failed: " + e.javaClass.simpleName)
            throw e
        }
    }

    private fun begin(bootstrap: AccountBootstrap) {
        val newSession = AccountSession.fromBootstrap(bootstrap)
        try {
            vault.save(newSession)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log?.write("ACCOUNT", "session could not be stored")
        }
        _pushRelay.value = null
        pushRelayRegistration = null
        _state.value = AccountState.SignedIn(newSession)
        _entitlement.value = bootstrap.entitlement
        _identities.value = bootstrap.identities
        _failure.value = null
        onEntitlementChanged?.invoke(bootstrap.entitlement)
        log?.write("ACCOUNT", "signed in userId=" + newSession.user.id)
    }

    private fun adoptProfile(profile: AccountProfile) {
        val existing = session ?: return
        val refreshed = AccountSession(existing.token, existing.expiresAtEpochSeconds, profile.user)
        if (refreshed != existing) {
            try {
                vault.save(refreshed)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log?.write("ACCOUNT", "refreshed session could not be stored")
            }
            _state.value = AccountState.SignedIn(refreshed)
        }
        _entitlement.value = profile.entitlement
        _identities.value = profile.identities
        onEntitlementChanged?.invoke(profile.entitlement)
    }

    private fun clearSession(notice: String? = null) {
        _state.value = if (currentApi == null) AccountState.NotConfigured else AccountState.SignedOut
        _entitlement.value = null
        _identities.value = emptyList()
        _pushRelay.value = null
        _failure.value = notice
        pushRelayRegistration = null
        relayGrantRecord = null
        _lastRelayGrantError.value = null
        try {
            vault.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log?.write("ACCOUNT", "stored session could not be cleared")
        }
        onEntitlementChanged?.invoke(null)
    }

    private suspend fun deletePushRelayBestEffort(sessionToken: String) {
        val registration = pushRelayRegistration ?: return
        val client = currentApi ?: return
        try {
            client.session(sessionToken).unregisterPushDevice(registration.deviceToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log?.write("PUSH", "relay device unregister failed on sign-out")
        }
    }

    private fun requireApi(): AccountAPI = currentApi ?: throw AccountApiException.ServiceNotConfigured

    companion object {
        private const val RELAY_GRANT_MARGIN_SECONDS = 7L * 24L * 60L * 60L

        /** Builds a Keystore-encrypted session vault backed by private SharedPreferences. */
        fun defaultVault(context: Context): AccountVault {
            val prefs = context.applicationContext.getSharedPreferences("whale.account.v1", Context.MODE_PRIVATE)
            return EncryptedAccountVault(SharedPreferencesKeyValuePrefs(prefs), AndroidKeystoreCipher())
        }
    }
}

/** Epoch-based dedupe/join ledger for bridge push.register (§28.6, §36.2). */
class PushRegistrationLedger {
    enum class Decision { SEND, JOIN, SKIP }

    var epoch: Int = 0
        private set
    private var registered: BridgePushRegistration? = null
    private val inFlight = mutableSetOf<BridgePushRegistration>()

    @Synchronized
    fun nextEpoch(): Int {
        epoch += 1
        registered = null
        inFlight.clear()
        return epoch
    }

    @Synchronized
    fun begin(epoch: Int, request: BridgePushRegistration): Decision {
        if (epoch != this.epoch) return Decision.SEND
        if (registered == request) return Decision.SKIP
        if (inFlight.contains(request)) return Decision.JOIN
        inFlight.add(request)
        return Decision.SEND
    }

    @Synchronized
    fun settle(epoch: Int, request: BridgePushRegistration, registeredNow: Boolean): Boolean {
        if (epoch != this.epoch) return false
        inFlight.remove(request)
        if (registeredNow) registered = request
        return true
    }
}

data class BridgeLiveActivityToken(val activityId: String, val token: String) {
    init {
        require(activityId.isNotBlank() && token.isNotBlank()) { "activity token fields must be non-empty" }
    }

    fun toJson(): JsonObject = buildJsonObject {
        put("activityId", activityId)
        put("token", token)
    }
}

/** Bridge push.register request (§28.3 + optional §36.2 relayToken). deviceToken must be APNs hex. */
class BridgePushRegistration private constructor(
    val deviceToken: String,
    val environment: PushEnvironment,
    val bundle: String,
    val locale: String? = null,
    val liveActivityTokens: List<BridgeLiveActivityToken> = emptyList(),
    val relayToken: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is BridgePushRegistration &&
        deviceToken == other.deviceToken && environment == other.environment && bundle == other.bundle &&
        locale == other.locale && liveActivityTokens == other.liveActivityTokens && relayToken == other.relayToken

    override fun hashCode(): Int =
        ((((deviceToken.hashCode() * 31 + environment.hashCode()) * 31 + bundle.hashCode()) * 31 +
            (locale?.hashCode() ?: 0)) * 31 + liveActivityTokens.hashCode()) * 31 + (relayToken?.hashCode() ?: 0)

    override fun toString(): String = "BridgePushRegistration(environment=" + environment.wire + ", deviceToken=<redacted>)"

    fun toJson(): JsonObject = buildJsonObject {
        put("deviceToken", deviceToken)
        put("environment", environment.wire)
        put("bundle", bundle)
        if (liveActivityTokens.isNotEmpty()) {
            put("liveActivityTokens", kotlinx.serialization.json.JsonArray(liveActivityTokens.map { it.toJson() }))
        }
        locale?.let { put("locale", it) }
        relayToken?.let { put("relayToken", it) }
    }

    companion object {
        fun create(
            deviceToken: String,
            environment: PushEnvironment,
            bundle: String,
            locale: String? = null,
            liveActivityTokens: List<BridgeLiveActivityToken> = emptyList(),
            relayToken: String? = null,
        ): BridgePushRegistration? {
            val token = PushRelayRegistration.normalizeHex(deviceToken, 512) ?: return null
            if (token.length < 2) return null
            val topic = bundle.trim()
            if (topic.isEmpty()) return null
            val tag = locale?.trim()?.takeIf { it.isNotEmpty() }
            val relay = relayToken?.trim()?.takeIf { it.isNotEmpty() }
            return BridgePushRegistration(token, environment, topic, tag, liveActivityTokens, relay)
        }

        fun supported(capabilities: Set<String>): Boolean =
            ProtocolV1.Capability.PUSH in capabilities

        fun isRetryable(code: String?): Boolean = code == null || code == ProtocolV1.Code.INTERNAL

        fun retryDelaySeconds(afterFailedAttempt: Int): Double {
            val step = afterFailedAttempt.coerceIn(1, 6)
            return (2.0 * 2.0.pow(step - 1)).coerceAtMost(60.0)
        }
    }
}

sealed interface BridgePushOutcome {
    data object Registered : BridgePushOutcome
    data object AlreadyRegistered : BridgePushOutcome
    data class NotSent(val reason: Reason, val retryable: Boolean) : BridgePushOutcome

    enum class Reason { CAPABILITY_MISSING, NO_LIVE_LINK, INVALID_REQUEST, REFUSED, TRANSPORT }
}

/**
 * Registers push tokens on the existing BridgeClient only (never opens a WebSocket).
 * Obeys §28.2/§28.7: sends nothing unless host announced push.v1 and link is Live(paired=true).
 */
class BridgePushRegistrar(
    private val bridge: BridgeClient,
    private val log: EventLog? = null,
) {
    val ledger = PushRegistrationLedger()
    private val lock = Any()
    private val inFlight = mutableMapOf<BridgePushRegistration, Deferred<BridgePushOutcome>>()

    suspend fun register(
        request: BridgePushRegistration,
        epoch: Int,
        scope: CoroutineScope,
    ): BridgePushOutcome {
        val link = bridge.link.value
        if (link !is LinkState.Live || !link.paired) {
            return BridgePushOutcome.NotSent(BridgePushOutcome.Reason.NO_LIVE_LINK, retryable = false)
        }
        if (!BridgePushRegistration.supported(bridge.hostCapabilities.value)) {
            return BridgePushOutcome.NotSent(BridgePushOutcome.Reason.CAPABILITY_MISSING, retryable = false)
        }
        var decision: PushRegistrationLedger.Decision = PushRegistrationLedger.Decision.SEND
        val target: Deferred<BridgePushOutcome> = synchronized(lock) {
            decision = ledger.begin(epoch, request)
            when (decision) {
                PushRegistrationLedger.Decision.SKIP -> return BridgePushOutcome.AlreadyRegistered
                PushRegistrationLedger.Decision.JOIN -> inFlight[request] ?: startFlightLocked(request, epoch, scope)
                PushRegistrationLedger.Decision.SEND -> startFlightLocked(request, epoch, scope)
            }
        }
        return target.await()
    }

    private fun startFlightLocked(
        request: BridgePushRegistration,
        epoch: Int,
        scope: CoroutineScope,
    ): Deferred<BridgePushOutcome> {
        val deferred: Deferred<BridgePushOutcome> = scope.async(start = CoroutineStart.LAZY) {
            performSend(request)
        }
        inFlight[request] = deferred
        deferred.invokeOnCompletion {
            val succeeded = runCatching { deferred.getCompleted() is BridgePushOutcome.Registered }.getOrDefault(false)
            ledger.settle(epoch, request, succeeded)
            synchronized(lock) { inFlight.remove(request, deferred) }
        }
        deferred.start()
        return deferred
    }

    /** Observes BridgeClient.link and BridgeClient.hostCapabilities; sends when eligible and clears on epoch change. */
    fun observeHostAndRegister(
        scope: CoroutineScope,
        requestProvider: suspend () -> BridgePushRegistration?,
    ): kotlinx.coroutines.Job = scope.launch {
        var currentEpoch = ledger.nextEpoch()
        combine(bridge.link, bridge.hostCapabilities) { link, caps -> Pair(link, caps) }
            .distinctUntilChanged { old, new ->
                val a = old.first
                val b = new.first
                val oldLive = a is LinkState.Live && a.paired
                val newLive = b is LinkState.Live && b.paired
                oldLive == newLive && old.second == new.second
            }
            .collect { pair ->
                val link = pair.first
                val livePaired = link is LinkState.Live && link.paired
                if (!livePaired) {
                    currentEpoch = ledger.nextEpoch()
                    return@collect
                }
                val request = requestProvider() ?: return@collect
                register(request, currentEpoch, scope)
            }
    }

    private suspend fun performSend(request: BridgePushRegistration): BridgePushOutcome {
        return try {
            val result = bridge.request(ProtocolV1.Method.PUSH_REGISTER, request.toJson())
            if (result.bool("ok") == true) {
                log?.write("PUSH", "push.register ok environment=" + request.environment.wire)
                BridgePushOutcome.Registered
            } else {
                BridgePushOutcome.NotSent(BridgePushOutcome.Reason.REFUSED, retryable = true)
            }
        } catch (e: BridgeRequestFailure.Refused) {
            val code = e.failure.code
            val retryable = BridgePushRegistration.isRetryable(code)
            log?.write("PUSH", "push.register refused code=" + code)
            BridgePushOutcome.NotSent(BridgePushOutcome.Reason.REFUSED, retryable)
        } catch (e: BridgeRequestFailure) {
            log?.write("PUSH", "push.register transport failure: " + e.javaClass.simpleName)
            BridgePushOutcome.NotSent(BridgePushOutcome.Reason.TRANSPORT, retryable = true)
        }
    }
}

sealed interface RelayGrantBridgeOutcome {
    data object Delivered : RelayGrantBridgeOutcome
    data class NotSent(val reason: Reason, val wireCode: String? = null) : RelayGrantBridgeOutcome

    enum class Reason { GRANT_MISSING, CAPABILITY_MISSING, LINK_NOT_LIVE, NOT_PAIRED, REFUSED, TRANSPORT }
}

/** Delivers an account-service relay grant to the bridge via relay.grant (§37.2), reusing BridgeClient. */
class RelayGrantBridge(
    private val bridge: BridgeClient,
    private val log: EventLog? = null,
) {
    suspend fun deliverGrant(grant: String?): RelayGrantBridgeOutcome {
        if (bridge.isStandaloneSession) {
            return RelayGrantBridgeOutcome.NotSent(RelayGrantBridgeOutcome.Reason.CAPABILITY_MISSING)
        }
        val token = grant?.trim().orEmpty()
        if (token.isEmpty()) return RelayGrantBridgeOutcome.NotSent(RelayGrantBridgeOutcome.Reason.GRANT_MISSING)
        if (RELAY_TIER_CAPABILITY !in bridge.hostCapabilities.value) {
            return RelayGrantBridgeOutcome.NotSent(RelayGrantBridgeOutcome.Reason.CAPABILITY_MISSING)
        }
        val link = bridge.link.value
        if (link !is LinkState.Live) {
            return RelayGrantBridgeOutcome.NotSent(RelayGrantBridgeOutcome.Reason.LINK_NOT_LIVE)
        }
        if (!link.paired) {
            return RelayGrantBridgeOutcome.NotSent(RelayGrantBridgeOutcome.Reason.NOT_PAIRED)
        }
        return try {
            bridge.request(RELAY_GRANT_METHOD, buildJsonObject { put("grant", token) })
            log?.write("ACCOUNT", "relay.grant delivered to host")
            RelayGrantBridgeOutcome.Delivered
        } catch (e: BridgeRequestFailure.Refused) {
            log?.write("ACCOUNT", "relay.grant refused code=" + e.failure.code)
            RelayGrantBridgeOutcome.NotSent(RelayGrantBridgeOutcome.Reason.REFUSED, e.failure.code)
        } catch (e: BridgeRequestFailure) {
            log?.write("ACCOUNT", "relay.grant transport failure: " + e.javaClass.simpleName)
            RelayGrantBridgeOutcome.NotSent(RelayGrantBridgeOutcome.Reason.TRANSPORT)
        }
    }

    companion object {
        const val RELAY_TIER_CAPABILITY = "relay.tier.v1"
        const val RELAY_GRANT_METHOD = "relay.grant"
    }
}

sealed interface PushNavigation {
    /** Bridge notification is a hint to navigate and re-read facts (§28.1, §28.6), never session state. */
    data class BridgeSession(
        val sessionId: String,
        val eventKind: String?,
        val workspace: String?,
        val deepLink: String?,
    ) : PushNavigation

    data class Team(val teamId: String?, val issueId: String, val questionId: String?, val eventType: String) : PushNavigation
}

object PushNotificationRouter {
    private val BRIDGE_EVENTS = setOf("turn-end", "turn-error", "question", "approval")

    fun routeBridgeData(data: Map<String, String>): PushNavigation.BridgeSession? {
        val deepLink = data["url"]?.takeIf(::isValidSessionDeepLink)
        val sessionId = (deepLink?.removePrefix("whale://session/") ?: data["s"] ?: data["sessionId"])
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val kind = (data["st"] ?: data["type"])?.takeIf { it in BRIDGE_EVENTS }
        return PushNavigation.BridgeSession(
            sessionId = sessionId,
            eventKind = kind,
            workspace = data["w"]?.takeIf { it.isNotEmpty() },
            deepLink = deepLink,
        )
    }

    fun routeTeamData(data: Map<String, String>): PushNavigation.Team? {
        val issueId = data["issue_id"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val event = data["event_type"]?.takeIf {
            it in setOf("assigned", "question_asked", "review_requested", "mentioned")
        } ?: return null
        return PushNavigation.Team(
            teamId = data["team_id"]?.trim()?.takeIf { it.isNotEmpty() },
            issueId = issueId,
            questionId = data["question_id"]?.trim()?.takeIf { it.isNotEmpty() },
            eventType = event,
        )
    }

    private fun isValidSessionDeepLink(text: String): Boolean {
        if (!text.startsWith("whale://session/")) return false
        val tail = text.removePrefix("whale://session/")
        return tail.isNotEmpty() && '/' !in tail && '?' !in tail && '#' !in tail
    }
}
