package dev.dsh.whale.platform

import android.content.Context
import com.google.firebase.messaging.FirebaseMessaging
import dev.dsh.whale.BuildConfig
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

class FcmPushRegistrar(
    context: Context,
    private val client: BridgeClient,
    private val scope: CoroutineScope,
    private val log: EventLog,
    tokenStore: FcmTokenStore? = null,
) {
    private val appContext = context.applicationContext
    private val tokens = tokenStore ?: FcmTokenStore(appContext)
    private val mutex = Mutex()
    private var registeredKey = ""
    private var retryJob: Job? = null
    @Volatile private var relayTokenProvider: suspend () -> String? = { null }
    private val _state = MutableStateFlow<PushRegistrationState>(PushRegistrationState.Idle)
    val state: StateFlow<PushRegistrationState> = _state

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
        scope.launch { registerCurrent() }
    }

    fun setRelayTokenProvider(provider: suspend () -> String?) {
        relayTokenProvider = provider
        synchronized(this) { registeredKey = "" }
        scope.launch { registerCurrent() }
    }

    fun invalidateRegistration() {
        synchronized(this) { registeredKey = "" }
        scope.launch { registerCurrent() }
    }

    suspend fun registerCurrent() = mutex.withLock {
        val token = tokens.token ?: return@withLock
        val link = client.link.value
        if (link !is LinkState.Live || !link.paired) return@withLock
        if (!client.hostCapabilities.value.contains(ProtocolV1.Capability.PUSH_FCM)) {
            _state.value = PushRegistrationState.HostNotCapable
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
            client.request(ProtocolV1.Method.PUSH_REGISTER, buildJsonObject {
                put("deviceToken", token)
                put("environment", "production")
                put("bundle", appContext.packageName)
                put("platform", "android")
                put("locale", Locale.getDefault().toLanguageTag())
                relayToken?.takeIf { it.isNotBlank() }?.let { put("relayToken", it) }
            })
            synchronized(this) { registeredKey = key }
            _state.value = PushRegistrationState.Registered(System.currentTimeMillis())
            log.write("PUSH", "FCM registration accepted by the host; relay=${relayToken != null}")
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            _state.value = PushRegistrationState.Failed(error.message ?: "push.register failed")
            log.write("PUSH", "FCM registration failed: ${error.message}")
            if (error.retryable) scheduleRetry()
        }
    }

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
}
