package dev.dsh.whale.platform

import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.account.PushRelayRegistration
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.ops.OpsErrorInfo
import dev.dsh.whale.ops.OpsTransport
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class FcmAvailability { NOT_CONFIGURED, NO_PLAY_SERVICES, REQUESTING, TOKEN_FAILED, READY }
enum class FcmRegistration { REGISTERED, UNSUPPORTED, FAILED }

/** One registration path for main and pool links. Never opens a socket or blocks push.prefs. */
class FcmPushRegistrar(
    initial: FcmAvailability,
    private val bundle: String,
    private val scope: CoroutineScope,
    private val log: EventLog,
    private val hosts: () -> List<PairedHost>,
    private val activeId: () -> String?,
    private val transportFor: (String) -> OpsTransport?,
    private val relayTicket: suspend (String) -> String?,
) {
    val enabled = initial == FcmAvailability.REQUESTING
    private val _availability = MutableStateFlow(initial)
    val availability = _availability.asStateFlow()
    // Firebase owns token persistence. Do not restore stale tokens on unsupported devices.
    private val _token = MutableStateFlow<String?>(null)
    val token = _token.asStateFlow()
    private val _registrations = MutableStateFlow<Map<String, FcmRegistration>>(emptyMap())
    val registrations = _registrations.asStateFlow()
    private val requests = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var generation = 0L
    private var retryJob: Job? = null
    private var retries = 0

    fun start() {
        if (!enabled) return
        scope.launch {
            for (request in requests) {
                if (_token.value == null) {
                    FcmBackend.requestToken { result ->
                        // onNewToken can win the race with the startup read. Never overwrite a rotation.
                        acceptInitialToken(result)
                    }
                } else {
                    sync()
                }
            }
        }
        requests.trySend(Unit)
    }

    @Synchronized
    private fun acceptInitialToken(result: String?) {
        if (_token.value != null) return
        if (result != null) onToken(result) else tokenFailed()
    }

    @Synchronized
    private fun tokenFailed() {
        if (_token.value != null) return
        _availability.value = FcmAvailability.TOKEN_FAILED
        retry()
    }

    @Synchronized
    fun onToken(value: String) {
        if (!enabled) return
        if (!PushRelayRegistration.isValidFcmToken(value)) return tokenFailed()
        if (_token.value == value) return
        _token.value = value
        _availability.value = FcmAvailability.READY
        invalidate()
    }

    /** A new connection, account or token invalidates earlier acknowledgements. */
    @Synchronized
    fun invalidate(hostId: String? = null) {
        if (!enabled) return
        generation++
        _registrations.update { if (hostId == null) emptyMap() else it - hostId }
        if (_token.value == null) return
        retryJob?.cancel()
        retries = 0
        requests.trySend(Unit)
    }

    @Synchronized
    private fun retry() {
        if (retryJob?.isActive == true || retries >= 6) return
        val wait = (2_000L shl retries++).coerceAtMost(60_000L)
        retryJob = scope.launch {
            delay(wait)
            synchronized(this@FcmPushRegistrar) { retryJob = null }
            requests.trySend(Unit)
        }
    }

    @Synchronized
    private fun record(epoch: Long, id: String, status: FcmRegistration) {
        if (generation == epoch) _registrations.update { it + (id to status) }
    }

    internal suspend fun sync() {
        val epoch = generation
        val deviceToken = token.value ?: return
        val selected = activeId()
        var payload: JsonObject? = null
        for (host in hosts()) {
            if (epoch != generation || activeId() != selected) return
            if (registrations.value[host.id] == FcmRegistration.REGISTERED) continue
            val transport = transportFor(host.id) ?: continue
            if ((transport.link.value as? LinkState.Live)?.paired != true) continue
            if (ProtocolV1.Capability.PUSH_FCM !in transport.capabilities.value) {
                record(epoch, host.id, FcmRegistration.UNSUPPORTED)
                continue
            }
            try {
                // A failed account request must not overwrite a working ticket with a direct-only registration.
                val body = payload ?: pushPayload(deviceToken, relayTicket(deviceToken)).also { payload = it }
                if (epoch != generation || activeId() != selected) return
                if ((transport.link.value as? LinkState.Live)?.paired != true) continue
                transport.request(ProtocolV1.Method.PUSH_REGISTER, body)
                record(epoch, host.id, FcmRegistration.REGISTERED)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val code = OpsErrorInfo.from(error).code
                val unsupported = code == ProtocolV1.Code.UNKNOWN_METHOD
                record(epoch, host.id, if (unsupported) FcmRegistration.UNSUPPORTED else FcmRegistration.FAILED)
                log.write("PUSH", "push.register failed: ${error.javaClass.simpleName}")
                if (epoch == generation && !unsupported && (payload == null || code == null || code == "timeout" ||
                        code == "disconnected" || code == ProtocolV1.Code.INTERNAL)) retry()
                if (payload == null) return // The same account ticket would fail on every host.
            }
        }
    }

    private fun pushPayload(token: String, relayToken: String?): JsonObject = buildJsonObject {
        put("deviceToken", token)
        put("environment", "production")
        put("bundle", bundle)
        put("platform", "android")
        put("locale", Locale.getDefault().toLanguageTag())
        relayToken?.takeIf { it.isNotBlank() }?.let { put("relayToken", it) }
    }
}
