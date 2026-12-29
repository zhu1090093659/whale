package dev.dsh.whale.platform

import android.content.Context
import dev.dsh.whale.account.KeyValuePrefs
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.account.SharedPreferencesKeyValuePrefs
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.host.HostPushPreferences
import dev.dsh.whale.host.PushPreferencesStore
import dev.dsh.whale.host.PushPreferencesWire
import dev.dsh.whale.ops.OpsErrorInfo
import dev.dsh.whale.ops.OpsTransport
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

enum class PreferenceStatus { SYNCED, UNSUPPORTED, OFFLINE, FAILED }

/** Debounced, host-scoped push.prefs. This never requests or sends a device push token. */
class HostPreferenceSync(
    context: Context,
    private val client: BridgeClient,
    private val scope: CoroutineScope,
    private val log: EventLog,
) {
    private val appContext = context.applicationContext
    private val prefs: KeyValuePrefs = SharedPreferencesKeyValuePrefs(
        appContext.getSharedPreferences("whale.domain.v1", Context.MODE_PRIVATE),
    )
    private val prefsStore = PushPreferencesStore(prefs)
    private val poolSyncMutex = Mutex()
    private val syncLock = Any()
    private var prefsDebounceJob: Job? = null
    private var multiHostSyncJob: Job? = null
    private val _hostStates = MutableStateFlow<Map<String, PreferenceStatus>>(emptyMap())
    val hostStates: StateFlow<Map<String, PreferenceStatus>> = _hostStates.asStateFlow()
    private val _preferences = MutableStateFlow(prefsStore.load())
    val preferences: StateFlow<HostPushPreferences> = _preferences.asStateFlow()
    private val hostPrefsSignatures = mutableMapOf<String, String>()
    // Multi-host hooks (configured by AndroidServices; pure OpsTransport surface for pool and main).
    @Volatile private var hostsProvider: (() -> List<PairedHost>)? = null
    @Volatile private var activeHostIdProvider: (() -> String?)? = null
    @Volatile private var mainTransportProvider: (() -> OpsTransport)? = null
    @Volatile private var poolTransportProvider: ((String) -> OpsTransport?)? = null

    val activeHostId: String? get() = activeHostIdProvider?.invoke()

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
            hostPrefsSignatures.keys.retainAll(ids)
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
            hostPrefsSignatures.remove(hostId)
            _hostStates.value = _hostStates.value - hostId
        }
    }

    fun setPreferences(next: HostPushPreferences) {
        prefsStore.save(next)
        _preferences.value = next
        prefsDebounceJob?.cancel()
        prefsDebounceJob = scope.launch {
            delay(PREFS_DEBOUNCE_MS)
            syncAllPairedHostsNow()
        }
    }

    private val requests = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val consumer = scope.launch {
        for (request in requests) {
            try {
                syncAllPairedHostsNow()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                log.write("PUSH", "notification preferences could not be synced")
            }
        }
    }

    fun syncAllPairedHostsSoon() { requests.trySend(Unit) }

    suspend fun syncAllPairedHostsNow() = poolSyncMutex.withLock {
        val activeId = activeHostIdProvider?.invoke()
        for (host in hostsProvider?.invoke().orEmpty()) {
            if (activeHostIdProvider?.invoke() != activeId) break
            val transport = if (host.id == activeId) mainTransportProvider?.invoke() else poolTransportProvider?.invoke(host.id)
            val link = transport?.link?.value
            val status = when {
                transport == null || link !is LinkState.Live || !link.paired -> PreferenceStatus.OFFLINE
                PushPreferencesWire.CAPABILITY !in transport.capabilities.value -> PreferenceStatus.UNSUPPORTED
                uploadPreferencesIfSupported(host, transport) -> PreferenceStatus.SYNCED
                else -> PreferenceStatus.FAILED
            }
            synchronized(syncLock) {
                if (hostsProvider?.invoke()?.any { it.id == host.id } == true) {
                    _hostStates.value = _hostStates.value + (host.id to status)
                }
            }
        }
    }

    private suspend fun uploadPreferencesIfSupported(host: PairedHost, transport: OpsTransport): Boolean {
        val signature = host.deviceId + "|" + PushPreferencesWire.signature(_preferences.value)
        val already = synchronized(syncLock) { hostPrefsSignatures[host.id] == signature }
        if (already) return true
        return try {
            val body: JsonObject = transport.request(
                PushPreferencesWire.METHOD, PushPreferencesWire.payload(_preferences.value),
            )
            val parsed = PushPreferencesWire.parsePreferences(body)
            if (parsed != null) {
                synchronized(syncLock) { hostPrefsSignatures[host.id] = signature }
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

    private companion object { const val PREFS_DEBOUNCE_MS = 350L }
}
