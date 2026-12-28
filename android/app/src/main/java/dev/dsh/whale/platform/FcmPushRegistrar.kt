package dev.dsh.whale.platform

import android.content.Context
import com.google.firebase.messaging.FirebaseMessaging
import dev.dsh.whale.BuildConfig
import dev.dsh.whale.account.KeyValuePrefs
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.account.SharedPreferencesKeyValuePrefs
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.emptyPayload
import dev.dsh.whale.host.HostPushPreferences
import dev.dsh.whale.host.PushPreferencesStore
import dev.dsh.whale.host.PushPreferencesWire
import dev.dsh.whale.ops.BridgeClientOpsTransport
import dev.dsh.whale.ops.OpsErrorInfo
import dev.dsh.whale.ops.OpsTransport
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed interface PushRegistrationState {
    data object Idle : PushRegistrationState
    data object FirebaseNotConfigured : PushRegistrationState
    data object HostNotCapable : PushRegistrationState
    data object Registering : PushRegistrationState
    data class Registered(val atMillis: Long) : PushRegistrationState
    data class Failed(val message: String) : PushRegistrationState
}

data class HostPushRegistrationStatus(
    val hostId: String,
    val state: State,
    val preferencesSynced: Boolean = false,
    val detail: String? = null,
) {
    enum class State { PENDING, REGISTERED, UNSUPPORTED, OFFLINE, FAILED }
    val id: String get() = hostId
}

class FcmPushRegistrar(
    context: Context,
    private val client: BridgeClient,
    private val scope: CoroutineScope,
    private val log: EventLog,
    tokenStore: FcmTokenStore? = null,
) {
    private val appContext = context.applicationContext
    private val tokens = tokenStore ?: FcmTokenStore(appContext)
    private val prefs: KeyValuePrefs = SharedPreferencesKeyValuePrefs(
        appContext.getSharedPreferences("whale.domain.v1", Context.MODE_PRIVATE),
    )
    private val prefsStore = PushPreferencesStore(prefs)
    private val mutex = Mutex()
    private val poolSyncMutex = Mutex()
    private val syncLock = Any()
    private var registeredKey = ""
    private var retryJob: Job? = null
    private var prefsDebounceJob: Job? = null
    private var multiHostSyncJob: Job? = null
    @Volatile private var prefsDirty = false
    @Volatile private var relayTokenProvider: suspend () -> String? = { null }
    private val _state = MutableStateFlow<PushRegistrationState>(PushRegistrationState.Idle)
    val state: StateFlow<PushRegistrationState> = _state

    private val _hostStates = MutableStateFlow<Map<String, HostPushRegistrationStatus>>(emptyMap())
    val hostStates: StateFlow<Map<String, HostPushRegistrationStatus>> = _hostStates.asStateFlow()

    private val _preferences = MutableStateFlow(prefsStore.load())
    val preferences: StateFlow<HostPushPreferences> = _preferences.asStateFlow()

    private val hostSentKeys = mutableMapOf<String, String>()
    private val hostPrefsSignatures = mutableMapOf<String, String>()
    private val hostNonRetryableKeys = mutableMapOf<String, String>()

    // Multi-host hooks (configured by AndroidServices; pure OpsTransport surface for pool and main).
    @Volatile private var hostsProvider: (() -> List<PairedHost>)? = null
    @Volatile private var activeHostIdProvider: (() -> String?)? = null
    @Volatile private var mainTransportProvider: (() -> OpsTransport)? = null
    @Volatile private var poolTransportProvider: ((String) -> OpsTransport?)? = null

    fun start() {
        if (!BuildConfig.FCM_CONFIGURED) {
            _state.value = PushRegistrationState.FirebaseNotConfigured
            log.write("PUSH", "FCM is not configured; add google-services.json to enable registration")
            return
        }
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token -> onToken(token) }
            .addOnFailureListener { error ->
                _state.value = PushRegistrationState.Failed(error.message ?: "FCM token request failed")
                log.write("PUSH", "FCM token request failed: ${error.message}")
            }
        scope.launch {
            client.link.collect { link ->
                when (link) {
                    LinkState.Connecting -> synchronized(this@FcmPushRegistrar) { registeredKey = "" }
                    is LinkState.Live -> if (link.paired) registerCurrent()
                    else -> Unit
                }
            }
        }
    }

    fun onToken(token: String) {
        val normalized = token.trim()
        if (normalized.isEmpty() || normalized.length > 4096 || normalized.any { it.isWhitespace() || it.isISOControl() }) {
            _state.value = PushRegistrationState.Failed("FCM returned an invalid registration token")
            return
        }
        tokens.token = normalized
        synchronized(this) { registeredKey = "" }
        synchronized(syncLock) {
            hostSentKeys.clear()
            hostNonRetryableKeys.clear()
        }
        scope.launch { registerCurrent() }
        syncAllPairedHostsSoon()
    }

    fun setRelayTokenProvider(provider: suspend () -> String?) {
        relayTokenProvider = provider
        synchronized(this) { registeredKey = "" }
        synchronized(syncLock) { hostSentKeys.clear() }
        scope.launch { registerCurrent() }
        syncAllPairedHostsSoon()
    }

    fun invalidateRegistration() {
        synchronized(this) { registeredKey = "" }
        synchronized(syncLock) {
            hostSentKeys.clear()
            hostNonRetryableKeys.clear()
            hostPrefsSignatures.clear()
        }
        scope.launch { registerCurrent() }
        syncAllPairedHostsSoon()
    }

    /** Registers the active main BridgeClient (existing behavior). */
    suspend fun registerCurrent() = mutex.withLock {
        val token = tokens.token ?: return@withLock
        val link = client.link.value
        if (link !is LinkState.Live || !link.paired) return@withLock
        if (!client.hostCapabilities.value.contains(ProtocolV1.Capability.PUSH_FCM)) {
            _state.value = PushRegistrationState.HostNotCapable
            activeHostIdProvider?.invoke()?.let { id -> putHostStatus(id, HostPushRegistrationStatus.State.UNSUPPORTED, detail = "host lacks push.fcm.v1") }
            return@withLock
        }
        val relayToken = try { relayTokenProvider() } catch (cancel: CancellationException) { throw cancel } catch (error: Exception) {
            _state.value = PushRegistrationState.Failed(error.message ?: "account push registration failed")
            scheduleRetry()
            return@withLock
        }
        val key = token + "|" + relayToken.orEmpty()
        if (synchronized(this) { registeredKey == key }) return@withLock
        _state.value = PushRegistrationState.Registering
        try {
            client.request(ProtocolV1.Method.PUSH_REGISTER, pushPayload(token, relayToken))
            synchronized(this) { registeredKey = key }
            _state.value = PushRegistrationState.Registered(System.currentTimeMillis())
            log.write("PUSH", "FCM registration accepted by the host; relay=${relayToken != null}")
            activeHostIdProvider?.invoke()?.let { id ->
                putHostStatus(id, HostPushRegistrationStatus.State.REGISTERED)
                synchronized(syncLock) { hostSentKeys[id] = id + "|" + key }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            val safeMessage = OpsErrorInfo.from(error).code ?: "push.register failed"
            _state.value = PushRegistrationState.Failed(error.message ?: "push.register failed")
            log.write("PUSH", "FCM registration failed: ${error.javaClass.simpleName}")
            activeHostIdProvider?.invoke()?.let { id -> putHostStatus(id, HostPushRegistrationStatus.State.FAILED, detail = safeMessage) }
            if (error.retryable) scheduleRetry()
        }
    }

    // ---------------- Multi-host registration and push.prefs ----------------

    fun configureMultiHost(
        hosts: () -> List<PairedHost>,
        activeHostId: () -> String?,
        mainTransport: () -> OpsTransport,
        poolTransport: (String) -> OpsTransport?,
    ) {
        hostsProvider = hosts
        activeHostIdProvider = activeHostId
        mainTransportProvider = mainTransport
        poolTransportProvider = poolTransport
        synchronized(syncLock) {
            val ids = hosts().map { it.id }.toSet()
            _hostStates.value = _hostStates.value.filterKeys { it in ids }
            hostSentKeys.keys.retainAll(ids)
            hostPrefsSignatures.keys.retainAll(ids)
            hostNonRetryableKeys.keys.retainAll(ids)
        }
        val first = multiHostSyncJob == null
        if (first) {
            multiHostSyncJob = scope.launch {
                client.link.collect { link ->
                    if (link is LinkState.Live && link.paired) syncAllPairedHostsSoon()
                }
            }
        }
        syncAllPairedHostsSoon()
    }

    fun hostForgotten(hostId: String) {
        synchronized(syncLock) {
            hostSentKeys.remove(hostId)
            hostPrefsSignatures.remove(hostId)
            hostNonRetryableKeys.remove(hostId)
            _hostStates.value = _hostStates.value - hostId
        }
    }

    fun setPreferences(next: HostPushPreferences) {
        prefsStore.save(next)
        _preferences.value = next
        prefsDebounceJob?.cancel()
        prefsDebounceJob = scope.launch {
            delay(PREFS_DEBOUNCE_MS)
            syncPreferencesOnLiveHosts()
        }
    }

    fun syncAllPairedHostsSoon() {
        synchronized(syncLock) {
            prefsDirty = true
            if (poolSyncJob != null) return
            poolSyncJob = scope.launch {
                try {
                    while (true) {
                        val shouldRun = synchronized(syncLock) {
                            if (!prefsDirty) { poolSyncJob = null; false } else { prefsDirty = false; true }
                        }
                        if (!shouldRun) break
                        try {
                            syncAllPairedHostsNow()
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            log.write("PUSH", "multi-host push sync pass failed")
                        }
                    }
                } finally {
                    synchronized(syncLock) { poolSyncJob = null }
                }
            }
        }
    }

    private var poolSyncJob: Job? = null

    /** One pass across every saved host using main transport for active and pool transport for non-active. */
    suspend fun syncAllPairedHostsNow() = poolSyncMutex.withLock {
        val hosts = hostsProvider?.invoke().orEmpty()
        val activeId = activeHostIdProvider?.invoke()
        for (host in hosts) {
            val isActive = host.id == activeId
            val transport = if (isActive) mainTransportProvider?.invoke() else poolTransportProvider?.invoke(host.id)
            val link = transport?.link?.value
            val live = link is LinkState.Live && link.paired
            if (transport == null || !live) {
                if (!BuildConfig.FCM_CONFIGURED) {
                    putHostStatus(host.id, HostPushRegistrationStatus.State.UNSUPPORTED, detail = "FCM not configured")
                } else {
                    val prev = _hostStates.value[host.id]
                    _hostStates.value = _hostStates.value + (host.id to HostPushRegistrationStatus(
                        host.id, HostPushRegistrationStatus.State.OFFLINE,
                        preferencesSynced = prev?.preferencesSynced == true, detail = "link not live",
                    ))
                }
                continue
            }
            val prefsOk = uploadPreferencesIfSupported(host, transport)
            if (!BuildConfig.FCM_CONFIGURED) {
                putHostStatus(host.id, HostPushRegistrationStatus.State.UNSUPPORTED, prefsOk, "FCM not configured")
                continue
            }
            registerOnTransport(host, transport, prefsOk)
        }
    }

    private suspend fun syncPreferencesOnLiveHosts() = poolSyncMutex.withLock {
        val hosts = hostsProvider?.invoke().orEmpty()
        val activeId = activeHostIdProvider?.invoke()
        for (host in hosts) {
            val transport = if (host.id == activeId) mainTransportProvider?.invoke() else poolTransportProvider?.invoke(host.id)
            val link = transport?.link?.value
            if (transport != null && link is LinkState.Live && link.paired) {
                uploadPreferencesIfSupported(host, transport)
            }
        }
    }

    private suspend fun uploadPreferencesIfSupported(host: PairedHost, transport: OpsTransport): Boolean {
        val caps = transport.capabilities.value
        if (caps.isNotEmpty() && PushPreferencesWire.CAPABILITY !in caps) return false
        val signature = host.deviceId + "|" + PushPreferencesWire.signature(_preferences.value)
        val already = synchronized(syncLock) { hostPrefsSignatures[host.id] == signature }
        if (already) {
            markPreferencesSynced(host.id)
            return true
        }
        return try {
            val body: JsonObject = transport.request(
                PushPreferencesWire.METHOD, PushPreferencesWire.payload(_preferences.value),
            )
            val parsed = PushPreferencesWire.parsePreferences(body)
            if (parsed != null) {
                synchronized(syncLock) { hostPrefsSignatures[host.id] = signature }
                markPreferencesSynced(host.id)
                log.write("PUSH", "push.prefs synced for host ${host.id}")
                true
            } else false
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            val info = OpsErrorInfo.from(error)
            if (info.code != ProtocolV1.Code.UNKNOWN_METHOD) {
                log.write("PUSH", "push.prefs failed for ${host.id} (${info.code ?: "error"})")
            }
            false
        }
    }

    private suspend fun registerOnTransport(host: PairedHost, transport: OpsTransport, prefsOk: Boolean) {
        val caps = transport.capabilities.value
        if (caps.isNotEmpty() && ProtocolV1.Capability.PUSH_FCM !in caps) {
            putHostStatus(host.id, HostPushRegistrationStatus.State.UNSUPPORTED, prefsOk, "host lacks push.fcm.v1")
            return
        }
        val token = tokens.token
        if (token.isNullOrBlank()) {
            putHostStatus(host.id, HostPushRegistrationStatus.State.PENDING, prefsOk, "no FCM token")
            return
        }
        val relayToken = try { relayTokenProvider() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        val key = host.id + "|" + token + "|" + relayToken.orEmpty()
        val skip = synchronized(syncLock) { hostSentKeys[host.id] == key || hostNonRetryableKeys[host.id] == key }
        if (skip) {
            if (synchronized(syncLock) { hostSentKeys[host.id] == key }) {
                putHostStatus(host.id, HostPushRegistrationStatus.State.REGISTERED, prefsOk)
            }
            return
        }
        putHostStatus(host.id, HostPushRegistrationStatus.State.PENDING, prefsOk, "registering")
        try {
            transport.request(ProtocolV1.Method.PUSH_REGISTER, pushPayload(token, relayToken))
            synchronized(syncLock) { hostSentKeys[host.id] = key }
            putHostStatus(host.id, HostPushRegistrationStatus.State.REGISTERED, prefsOk)
            log.write("PUSH", "push.register accepted on host ${host.id}")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            val info = OpsErrorInfo.from(error)
            if (info.code == ProtocolV1.Code.UNKNOWN_METHOD) {
                putHostStatus(host.id, HostPushRegistrationStatus.State.UNSUPPORTED, prefsOk, info.code)
            } else {
                if (!isRetryableCode(info.code)) synchronized(syncLock) { hostNonRetryableKeys[host.id] = key }
                putHostStatus(host.id, HostPushRegistrationStatus.State.FAILED, prefsOk, info.code ?: "register-failed")
            }
            log.write("PUSH", "pool push.register failed for ${host.id} (${info.code ?: error.javaClass.simpleName})")
        }
    }

    private fun pushPayload(token: String, relayToken: String?): JsonObject = buildJsonObject {
        put("deviceToken", token)
        put("environment", "production")
        put("bundle", appContext.packageName)
        put("platform", "android")
        put("locale", Locale.getDefault().toLanguageTag())
        relayToken?.takeIf { it.isNotBlank() }?.let { put("relayToken", it) }
    }

    private fun putHostStatus(
        hostId: String,
        state: HostPushRegistrationStatus.State,
        prefsSyncedOverride: Boolean? = null,
        detail: String? = null,
    ) {
        synchronized(syncLock) {
            val prev = _hostStates.value[hostId]
            val prefsOk = prefsSyncedOverride ?: prev?.preferencesSynced ?: false
            _hostStates.value = _hostStates.value + (hostId to HostPushRegistrationStatus(hostId, state, prefsOk, detail))
        }
    }

    private fun markPreferencesSynced(hostId: String) {
        synchronized(syncLock) {
            val prev = _hostStates.value[hostId]
            if (prev != null) _hostStates.value = _hostStates.value + (hostId to prev.copy(preferencesSynced = true))
        }
    }

    private fun isRetryableCode(code: String?): Boolean =
        code == "timeout" || code == "disconnected" || code == ProtocolV1.Code.INTERNAL

    private fun scheduleRetry() {
        if (retryJob?.isActive == true) return
        retryJob = scope.launch {
            try {
                repeat(6) { attempt ->
                    val wait = (2_000L * (1L shl attempt)).coerceAtMost(60_000L)
                    delay(wait)
                    registerCurrent()
                    if (_state.value is PushRegistrationState.Registered || _state.value is PushRegistrationState.HostNotCapable) return@launch
                }
            } finally {
                retryJob = null
            }
        }
    }

    private val Throwable.retryable: Boolean get() = when (this) {
        is BridgeRequestFailure.Timeout, is BridgeRequestFailure.Disconnected -> true
        is BridgeRequestFailure.Refused -> failure.code == ProtocolV1.Code.INTERNAL
        else -> false
    }

    private companion object { const val PREFS_DEBOUNCE_MS = 350L }
}
