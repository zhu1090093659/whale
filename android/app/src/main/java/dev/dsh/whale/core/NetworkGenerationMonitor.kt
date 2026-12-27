package dev.dsh.whale.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import javax.net.SocketFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineScope

const val NETWORK_GENERATION_DEBOUNCE_MS: Long = 300L

enum class NetworkEnvironmentKind(val wire: String) {
    WIFI("wifi"),
    CELLULAR("cellular"),
    ETHERNET("ethernet"),
    OTHER("other"),
    NONE("none"),
}

data class NetworkSnapshot(
    val defaultInterface: String?,
    val kind: NetworkEnvironmentKind,
    val subnetPrefixes: Set<String>,
    val localAddresses: Set<String>,
    val lanContextAvailable: Boolean,
    val networkHandle: Long? = null,
) {
    val networkContextKey: String = computeNetworkContextKey(kind, subnetPrefixes)

    val semanticFingerprint: String
        get() = listOf(
            defaultInterface.orEmpty(),
            kind.wire,
            subnetPrefixes.sorted().joinToString(","),
            localAddresses.sorted().joinToString(","),
        ).joinToString("|")
}

private fun computeNetworkContextKey(kind: NetworkEnvironmentKind, subnets: Set<String>): String {
    val canonical = "${kind.wire}|${subnets.sorted().joinToString(",")}"
    val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
    return encodeBase64Url(digest).take(22)
}

object NetworkSnapshotClassifier {
    fun classify(
        hasWifi: Boolean,
        hasCellular: Boolean,
        hasEthernet: Boolean,
        hasOtherTransport: Boolean = false,
        hasVpn: Boolean = false,
        defaultInterface: String?,
        addressesWithPrefix: List<Pair<String, Int>>,
        networkHandle: Long? = null,
    ): NetworkSnapshot {
        val usable = addressesWithPrefix.mapNotNull { (rawAddress, prefixLength) ->
            val clean = rawAddress.substringBefore('%').lowercase()
            if (prefixLength <= 0) return@mapNotNull null
            val isV4 = isIpv4Literal(clean)
            val isV6 = clean.contains(':') && !isV4
            when {
                isV4 -> {
                    val bytes = clean.split('.').map { it.toInt().toByte() }.toByteArray()
                    if (bytes[0].toInt() and 0xff == 127 || prefixLength > 32) return@mapNotNull null
                    val octets = clean.split('.').map { it.toInt() }
                    if (octets[0] == 169 && octets[1] == 254) return@mapNotNull null
                    clean to formatIpv4Prefix(bytes, prefixLength)
                }
                isV6 -> {
                    val addr = runCatching { InetAddress.getByName(clean) }.getOrNull() as? java.net.Inet6Address
                        ?: return@mapNotNull null
                    val raw = addr.address
                    if (raw[0].toInt() and 0xff == 0xfe && raw[1].toInt() and 0xc0 == 0x80) return@mapNotNull null
                    if (raw.all { it.toInt() == 0 }) return@mapNotNull null
                    if (prefixLength > 128) return@mapNotNull null
                    val formatted = canonicalIpv6FromBytes(raw) ?: return@mapNotNull null
                    formatted to formatIpv6Prefix(raw, prefixLength)
                }
                else -> null
            }
        }
        val kind = when {
            hasWifi -> NetworkEnvironmentKind.WIFI
            hasCellular -> NetworkEnvironmentKind.CELLULAR
            hasEthernet -> NetworkEnvironmentKind.ETHERNET
            hasOtherTransport || hasVpn || usable.isNotEmpty() -> NetworkEnvironmentKind.OTHER
            else -> NetworkEnvironmentKind.NONE
        }
        return NetworkSnapshot(
            defaultInterface = defaultInterface,
            kind = kind,
            subnetPrefixes = usable.map { it.second }.toSet(),
            localAddresses = usable.map { it.first }.toSet(),
            lanContextAvailable = hasWifi || hasEthernet || hasVpn,
            networkHandle = networkHandle,
        )
    }

    private fun formatIpv4Prefix(bytes: ByteArray, prefixLength: Int): String {
        val masked = maskBytes(bytes, prefixLength)
        return "${masked.joinToString(".") { (it.toInt() and 0xff).toString() }}/$prefixLength"
    }

    private fun formatIpv6Prefix(bytes: ByteArray, prefixLength: Int): String {
        val masked = maskBytes(bytes, prefixLength)
        return "${canonicalIpv6FromBytes(masked) ?: "::"}/$prefixLength"
    }

    private fun maskBytes(bytes: ByteArray, prefixLength: Int): ByteArray {
        val out = bytes.copyOf()
        val fullBytes = prefixLength / 8
        val remainder = prefixLength % 8
        if (remainder != 0 && fullBytes < out.size) {
            val mask = (0xff shl (8 - remainder)) and 0xff
            out[fullBytes] = (out[fullBytes].toInt() and mask).toByte()
        }
        val clearFrom = if (remainder == 0) fullBytes else fullBytes + 1
        for (i in clearFrom until out.size) out[i] = 0
        return out
    }
}

data class NetworkGenerationMonitorState(
    val generation: Long,
    val snapshot: NetworkSnapshot?,
    val lanContextAvailable: Boolean,
)

data class NetworkBindingInfo(
    val networkHandle: Long?,
    val networkKind: NetworkEnvironmentKind,
    val lanContextAvailable: Boolean,
    val networkBound: Boolean,
)

class NetworkGenerationReducer(
    private val debounceMs: Long = NETWORK_GENERATION_DEBOUNCE_MS,
) {
    sealed class Effect {
        data object None : Effect()
        data class Schedule(val dueAtMs: Long) : Effect()
        data object CancelTimer : Effect()
        data class BaselineApplied(val generation: Long, val snapshot: NetworkSnapshot) : Effect()
        data class GenerationAdvanced(val generation: Long, val snapshot: NetworkSnapshot) : Effect()
    }

    var generation: Long = 1L
        private set
    var current: NetworkSnapshot? = null
        private set
    var pending: NetworkSnapshot? = null
        private set
    var deadlineMs: Long? = null
        private set

    fun onSnapshot(snapshot: NetworkSnapshot, nowMs: Long): Effect {
        val baseline = current
        if (baseline == null) {
            if (pending == null) {
                pending = snapshot
                deadlineMs = nowMs + debounceMs
            } else if (pending?.semanticFingerprint != snapshot.semanticFingerprint) {
                pending = snapshot
            }
            return Effect.Schedule(deadlineMs ?: (nowMs + debounceMs))
        }
        if (snapshot.semanticFingerprint == baseline.semanticFingerprint) {
            if (pending != null) {
                pending = null
                deadlineMs = null
                return Effect.CancelTimer
            }
            return Effect.None
        }
        if (pending == null) deadlineMs = nowMs + debounceMs
        pending = snapshot
        return Effect.Schedule(deadlineMs ?: (nowMs + debounceMs))
    }

    fun onTimer(nowMs: Long): Effect {
        val due = deadlineMs ?: return Effect.None
        if (nowMs < due) return Effect.None
        val next = pending ?: return Effect.None
        pending = null
        deadlineMs = null
        val baseline = current
        if (baseline == null) {
            current = next
            return Effect.BaselineApplied(generation, next)
        }
        if (next.semanticFingerprint == baseline.semanticFingerprint) return Effect.None
        current = next
        generation += 1L
        return Effect.GenerationAdvanced(generation, next)
    }
}

class NetworkGenerationMonitor(
    context: Context,
    private val scope: CoroutineScope,
    private val debounceMs: Long = NETWORK_GENERATION_DEBOUNCE_MS,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val onGenerationChanged: ((generation: Long, snapshot: NetworkSnapshot) -> Unit)? = null,
) {
    private val appContext: Context = context.applicationContext ?: context
    private val lock = Any()
    private val reducer = NetworkGenerationReducer(debounceMs)
    private val _state = MutableStateFlow(
        NetworkGenerationMonitorState(generation = 1L, snapshot = null, lanContextAvailable = false),
    )
    val state: StateFlow<NetworkGenerationMonitorState> = _state.asStateFlow()

    @Volatile
    private var running = false
    private var timerJob: Job? = null
    private var callback: ConnectivityManager.NetworkCallback? = null

    val generation: Long get() = synchronized(lock) { reducer.generation }
    val currentSnapshot: NetworkSnapshot? get() = synchronized(lock) { reducer.current }

    fun start(): Boolean {
        synchronized(lock) {
            if (running) return true
        }
        val cm = runCatching { appContext.getSystemService(ConnectivityManager::class.java) }.getOrNull()
            ?: return false
        val handler = Handler(Looper.getMainLooper())
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refreshFromSystem()
            override fun onLost(network: Network) = refreshFromSystem()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                refreshFromSystem()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) =
                refreshFromSystem()
        }
        return try {
            cm.registerDefaultNetworkCallback(cb, handler)
            synchronized(lock) { callback = cb; running = true }
            refreshFromSystem()
            true
        } catch (e: Exception) {
            synchronized(lock) { running = false }
            false
        }
    }

    fun stop() {
        val cb = synchronized(lock) {
            running = false
            timerJob?.cancel()
            timerJob = null
            callback.also { callback = null }
        }
        if (cb != null) {
            runCatching {
                appContext.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
            }
        }
    }

    fun submitSnapshot(snapshot: NetworkSnapshot) = pushSnapshot(snapshot)

    fun currentNetwork(): Network? = runCatching {
        appContext.getSystemService(ConnectivityManager::class.java)?.activeNetwork
    }.getOrNull()

    fun socketFactory(): SocketFactory? = currentNetwork()?.let { network ->
        runCatching { network.socketFactory }.getOrNull()
    }

    fun bindSocket(socket: Socket): Boolean {
        val network = currentNetwork() ?: return false
        return try {
            network.bindSocket(socket)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun networkBindingInfo(): NetworkBindingInfo {
        val snap = currentSnapshot
        return NetworkBindingInfo(
            networkHandle = snap?.networkHandle,
            networkKind = snap?.kind ?: NetworkEnvironmentKind.NONE,
            lanContextAvailable = snap?.lanContextAvailable ?: false,
            networkBound = currentNetwork() != null,
        )
    }

    private fun refreshFromSystem() {
        val cm = runCatching { appContext.getSystemService(ConnectivityManager::class.java) }.getOrNull() ?: return
        val snapshot = runCatching {
            val network = cm.activeNetwork
            val caps = network?.let { cm.getNetworkCapabilities(it) }
            val linkProps = network?.let { cm.getLinkProperties(it) }
            val hasWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val hasCellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
            val hasEthernet = caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
            val hasOther = caps?.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) == true ||
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_USB) == true
            val hasVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            val pairs = linkProps?.linkAddresses?.mapNotNull { linkAddress ->
                val addr = linkAddress.address ?: return@mapNotNull null
                addr.hostAddress?.let { it to linkAddress.prefixLength }
            }.orEmpty()
            NetworkSnapshotClassifier.classify(
                hasWifi = hasWifi,
                hasCellular = hasCellular,
                hasEthernet = hasEthernet,
                hasOtherTransport = hasOther,
                hasVpn = hasVpn,
                defaultInterface = linkProps?.interfaceName,
                addressesWithPrefix = pairs,
                networkHandle = network?.networkHandle,
            )
        }.getOrNull() ?: return
        pushSnapshot(snapshot)
    }

    private fun pushSnapshot(snapshot: NetworkSnapshot) {
        val effect = synchronized(lock) { reducer.onSnapshot(snapshot, clock()) }
        applyEffect(effect)
    }

    private fun applyEffect(effect: NetworkGenerationReducer.Effect) {
        when (effect) {
            is NetworkGenerationReducer.Effect.Schedule -> scheduleTimer(effect.dueAtMs)
            NetworkGenerationReducer.Effect.CancelTimer -> synchronized(lock) {
                timerJob?.cancel()
                timerJob = null
            }
            is NetworkGenerationReducer.Effect.BaselineApplied -> {
                _state.value = NetworkGenerationMonitorState(
                    generation = effect.generation,
                    snapshot = effect.snapshot,
                    lanContextAvailable = effect.snapshot.lanContextAvailable,
                )
            }
            is NetworkGenerationReducer.Effect.GenerationAdvanced -> {
                _state.value = NetworkGenerationMonitorState(
                    generation = effect.generation,
                    snapshot = effect.snapshot,
                    lanContextAvailable = effect.snapshot.lanContextAvailable,
                )
                onGenerationChanged?.invoke(effect.generation, effect.snapshot)
            }
            NetworkGenerationReducer.Effect.None -> Unit
        }
    }

    private fun scheduleTimer(dueAtMs: Long) {
        val old = synchronized(lock) {
            timerJob.also { timerJob = null }
        }
        old?.cancel()
        timerJob = scope.launch {
            val waitMs = (dueAtMs - clock()).coerceAtLeast(0L)
            if (waitMs > 0L) delay(waitMs)
            val effect = synchronized(lock) { reducer.onTimer(clock()) }
            applyEffect(effect)
        }
    }
}