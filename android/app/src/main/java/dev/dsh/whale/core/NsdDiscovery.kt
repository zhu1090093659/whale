package dev.dsh.whale.core

import android.annotation.SuppressLint
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

const val NSD_RESOLVE_TIMEOUT_MS: Long = 3_000L
const val NSD_RESOLVE_RETRY_BACKOFF_MS: Long = 300L
const val NSD_MAX_RESOLVE_ATTEMPTS_PER_EPOCH: Int = 2
const val NSD_MAX_QUEUED_RESOLVES: Int = 32
const val NSD_ORIGIN_SOURCE: String = "nsd"

data class NsdTxtHint(
    val hostIdentityHint: String? = null,
    val versionHint: String? = null,
) {
    companion object {
        private val HOST_IDENTITY_REGEX = Regex("^[A-Za-z0-9_-]{43}$")
        private const val MAX_TXT_VALUE_BYTES = 256
        private const val MAX_VERSION_UTF8_BYTES = 32

        val UNTRUSTED_FORBIDDEN_KEYS: Set<String> = setOf(
            "deviceToken",
            "readToken",
            "token",
            "hostPublicKey",
            "publicKey",
            "origin",
            "url",
        )

        fun parse(attributes: Map<String, ByteArray>): NsdTxtHint {
            val identityRaw = decodeTextAttribute(attributes["hostIdentity"])
            val identity = identityRaw?.takeIf {
                HOST_IDENTITY_REGEX.matches(it) && decodeStrictBase64Url(it)?.size == 32
            }
            val versionRaw = decodeTextAttribute(attributes["v"]) ?: decodeTextAttribute(attributes["version"])
            val version = versionRaw?.takeIf { text ->
                text.toByteArray(Charsets.UTF_8).size <= MAX_VERSION_UTF8_BYTES &&
                    text.all { ch -> val code = ch.code; code in 0x20..0x7e }
            }
            return NsdTxtHint(hostIdentityHint = identity, versionHint = version)
        }

        private fun decodeTextAttribute(bytes: ByteArray?): String? {
            if (bytes == null || bytes.size > MAX_TXT_VALUE_BYTES) return null
            return runCatching {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            }.getOrNull()
        }
    }
}

data class NsdDiscoveredCandidate(
    val candidate: RouteCandidate,
    val originSource: String = NSD_ORIGIN_SOURCE,
    val serviceName: String?,
    val txtHint: NsdTxtHint,
    val pinnedHostIdentity: String?,
    val networkGeneration: Long,
    val networkContextKey: String,
) {
    val isVerified: Boolean get() = false
    val originString: String get() = candidate.origin
    val candidateId: String get() = candidate.candidateId

    val matchesPinnedIdentityHint: Boolean?
        get() {
            val txtIdentity = txtHint.hostIdentityHint ?: return null
            val pinned = pinnedHostIdentity ?: return null
            return txtIdentity == pinned
        }
}

interface MulticastLockHandle {
    val isHeld: Boolean
    fun acquire(): Boolean
    fun release(): Boolean
}

class WifiMulticastLockHandle(
    context: Context,
    tag: String = "whale-nsd-discovery",
) : MulticastLockHandle {
    private val appContext: Context = context.applicationContext ?: context
    private val tag: String = tag

    private val lockInstance: WifiManager.MulticastLock? by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        runCatching {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return@runCatching null
            wifi.createMulticastLock(tag).apply { setReferenceCounted(false) }
        }.getOrNull()
    }

    override val isHeld: Boolean
        get() = runCatching { lockInstance?.isHeld == true }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    override fun acquire(): Boolean = runCatching {
        val lock = lockInstance ?: return false
        if (!lock.isHeld) lock.acquire()
        lock.isHeld
    }.getOrDefault(false)

    override fun release(): Boolean = runCatching {
        val lock = lockInstance ?: return true
        if (lock.isHeld) lock.release()
        true
    }.getOrDefault(false)
}

interface NsdServiceBackend {
    interface DiscoveryCallback {
        fun onStarted()
        fun onStopped()
        fun onServiceFound(info: NsdServiceInfo)
        fun onServiceLost(info: NsdServiceInfo)
        fun onError(errorCode: Int)
    }

    interface ResolveCallback {
        fun onResolved(info: NsdServiceInfo)
        fun onFailed(info: NsdServiceInfo, errorCode: Int)
    }

    fun startDiscovery(serviceType: String, callback: DiscoveryCallback): Boolean
    fun stopDiscovery(callback: DiscoveryCallback)
    fun resolve(info: NsdServiceInfo, callback: ResolveCallback)
}

class SystemNsdBackend(private val nsdManager: NsdManager?) : NsdServiceBackend {
    private val lock = Any()
    private val listeners = HashMap<NsdServiceBackend.DiscoveryCallback, NsdManager.DiscoveryListener>()

    override fun startDiscovery(serviceType: String, callback: NsdServiceBackend.DiscoveryCallback): Boolean {
        val manager = nsdManager ?: return false
        synchronized(lock) { if (listeners.containsKey(callback)) return true }
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = callback.onStarted()
            override fun onDiscoveryStopped(serviceType: String) = callback.onStopped()
            override fun onServiceFound(serviceInfo: NsdServiceInfo) = callback.onServiceFound(serviceInfo)
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = callback.onServiceLost(serviceInfo)
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = callback.onError(errorCode)
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = callback.onError(errorCode)
        }
        synchronized(lock) { listeners[callback] = listener }
        return try {
            manager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            true
        } catch (e: Exception) {
            synchronized(lock) { listeners.remove(callback, listener) }
            false
        }
    }

    override fun stopDiscovery(callback: NsdServiceBackend.DiscoveryCallback) {
        val manager = nsdManager ?: return
        val listener = synchronized(lock) { listeners.remove(callback) } ?: return
        try {
            manager.stopServiceDiscovery(listener)
        } catch (e: Exception) {
            // Stopping an already-stopped listener is harmless.
        }
    }

    @Suppress("DEPRECATION")
    override fun resolve(info: NsdServiceInfo, callback: NsdServiceBackend.ResolveCallback) {
        val manager = nsdManager
        if (manager == null) {
            callback.onFailed(info, NsdManager.FAILURE_INTERNAL_ERROR)
            return
        }
        val listener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                callback.onFailed(serviceInfo, errorCode)
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                callback.onResolved(serviceInfo)
            }
        }
        try {
            manager.resolveService(info, listener)
        } catch (e: Exception) {
            callback.onFailed(info, NsdManager.FAILURE_INTERNAL_ERROR)
        }
    }
}

class NsdDiscovery(
    private val backend: NsdServiceBackend?,
    private val scope: CoroutineScope,
    private val multicastLock: MulticastLockHandle? = null,
    private val pinnedHostIdentity: String? = null,
    networkGeneration: Long = 1L,
    networkContextKey: String = "initial",
    private val allowLoopback: Boolean = false,
    private val resolveTimeoutMs: Long = NSD_RESOLVE_TIMEOUT_MS,
    private val retryBackoffMs: Long = NSD_RESOLVE_RETRY_BACKOFF_MS,
    private val maxQueuedResolves: Int = NSD_MAX_QUEUED_RESOLVES,
    private val networkGenerationProvider: (() -> Long)? = null,
    private val onDiagnostic: (String) -> Unit = {},
    private val onUpdate: (List<NsdDiscoveredCandidate>) -> Unit = {},
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        pinnedHostIdentity: String? = null,
        networkGeneration: Long = 1L,
        networkContextKey: String = "initial",
        allowLoopback: Boolean = false,
        networkGenerationProvider: (() -> Long)? = null,
        onDiagnostic: (String) -> Unit = {},
        onUpdate: (List<NsdDiscoveredCandidate>) -> Unit = {},
    ) : this(
        backend = context.getSystemService(NsdManager::class.java)?.let(::SystemNsdBackend),
        scope = scope,
        multicastLock = WifiMulticastLockHandle(context.applicationContext ?: context),
        pinnedHostIdentity = pinnedHostIdentity,
        networkGeneration = networkGeneration,
        networkContextKey = networkContextKey,
        allowLoopback = allowLoopback,
        networkGenerationProvider = networkGenerationProvider,
        onDiagnostic = onDiagnostic,
        onUpdate = onUpdate,
    )

    private data class PendingResolve(
        val key: String,
        val info: NsdServiceInfo,
        val serviceName: String?,
        val txtHint: NsdTxtHint,
        val epoch: Long,
        val networkGeneration: Long,
        val networkContextKey: String,
    )

    private val lock = Any()
    private val pendingQueue = ArrayDeque<PendingResolve>()
    private val queuedKeys = HashSet<String>()
    private val attemptCounts = HashMap<String, Int>()
    private val hints = LinkedHashMap<String, NsdDiscoveredCandidate>()
    private val workAvailable = Channel<Unit>(Channel.CONFLATED)

    private var running = false
    private var epoch = 0L
    private var currentGeneration: Long = networkGeneration
    private var currentContextKey: String = networkContextKey
    private var workerJob: Job? = null
    private var activeResolveKey: String? = null

    val isRunning: Boolean get() = synchronized(lock) { running }
    val generation: Long get() = synchronized(lock) { currentGeneration }
    val contextKey: String get() = synchronized(lock) { currentContextKey }
    val pendingResolveCount: Int get() = synchronized(lock) { pendingQueue.size }
    val inFlightResolveCount: Int get() = synchronized(lock) { if (activeResolveKey != null) 1 else 0 }

    val currentCandidates: List<NsdDiscoveredCandidate>
        get() = synchronized(lock) { snapshotLocked() }

    private val discoveryCallback = object : NsdServiceBackend.DiscoveryCallback {
        override fun onStarted() = Unit
        override fun onStopped() = Unit

        override fun onServiceFound(info: NsdServiceInfo) {
            enqueueService(info)
        }

        override fun onServiceLost(info: NsdServiceInfo) {
            val name = info.serviceName
            val shouldEmit = synchronized(lock) {
                if (!running) return
                var changed = false
                if (name != null) {
                    val iterator = hints.entries.iterator()
                    while (iterator.hasNext()) {
                        if (iterator.next().value.serviceName == name) {
                            iterator.remove()
                            changed = true
                        }
                    }
                    val keyPrefix = "$name|"
                    val queueIterator = pendingQueue.iterator()
                    while (queueIterator.hasNext()) {
                        val queued = queueIterator.next()
                        if (queued.key.startsWith(keyPrefix)) {
                            queuedKeys.remove(queued.key)
                            queueIterator.remove()
                        }
                    }
                }
                changed
            }
            if (shouldEmit) onUpdate(currentCandidates)
        }

        override fun onError(errorCode: Int) {
            onDiagnostic("nsd_discovery_error:$errorCode")
            stop()
        }
    }

    fun start(): Boolean {
        val myEpoch: Long
        synchronized(lock) {
            if (running) return true
            if (backend == null) {
                onDiagnostic("nsd_backend_unavailable")
                return false
            }
            running = true
            epoch += 1L
            myEpoch = epoch
            clearSessionStateLocked()
        }
        val lockAcquired = runCatching { multicastLock?.acquire() ?: false }.getOrDefault(false)
        if (!lockAcquired) onDiagnostic("nsd_multicast_lock_unavailable")

        val started = try {
            backend?.startDiscovery(SERVICE_TYPE, discoveryCallback) ?: false
        } catch (e: Exception) {
            false
        }
        if (!started) {
            synchronized(lock) {
                running = false
                epoch += 1L
                clearSessionStateLocked()
            }
            runCatching { multicastLock?.release() }
            onDiagnostic("nsd_discovery_start_failed")
            return false
        }
        synchronized(lock) {
            if (running && epoch == myEpoch) startWorkerLocked()
        }
        return true
    }

    fun stop() {
        val oldWorker: Job?
        synchronized(lock) {
            if (!running && workerJob == null) return
            running = false
            epoch += 1L
            clearSessionStateLocked()
            oldWorker = workerJob
            workerJob = null
            activeResolveKey = null
        }
        oldWorker?.cancel()
        while (workAvailable.tryReceive().isSuccess) Unit
        val activeBackend = backend
        if (activeBackend != null) {
            try {
                activeBackend.stopDiscovery(discoveryCallback)
            } catch (e: Exception) {
                // Ignore backend teardown failures.
            }
        }
        runCatching { multicastLock?.release() }
    }

    fun updateNetworkContext(networkGeneration: Long, networkContextKey: String) {
        val oldWorker: Job?
        val wasRunning: Boolean
        synchronized(lock) {
            if (currentGeneration == networkGeneration && currentContextKey == networkContextKey) return
            currentGeneration = networkGeneration
            currentContextKey = networkContextKey
            epoch += 1L
            clearSessionStateLocked()
            oldWorker = workerJob
            workerJob = null
            activeResolveKey = null
            wasRunning = running
        }
        oldWorker?.cancel()
        while (workAvailable.tryReceive().isSuccess) Unit
        onUpdate(emptyList())
        if (!wasRunning || backend == null) return

        try {
            backend.stopDiscovery(discoveryCallback)
        } catch (e: Exception) {
            // Continue with fresh discovery start.
        }
        val restarted = try {
            backend?.startDiscovery(SERVICE_TYPE, discoveryCallback) ?: false
        } catch (e: Exception) {
            false
        }
        if (!restarted) {
            stop()
            return
        }
        synchronized(lock) { if (running) startWorkerLocked() }
    }

    private fun clearSessionStateLocked() {
        pendingQueue.clear()
        queuedKeys.clear()
        attemptCounts.clear()
        hints.clear()
    }

    private fun snapshotLocked(): List<NsdDiscoveredCandidate> =
        hints.values.sortedBy { it.candidate.candidateId }

    private fun enqueueService(info: NsdServiceInfo) {
        val serviceType = info.serviceType.orEmpty()
        if (serviceType.isNotEmpty() && !isExpectedServiceType(serviceType)) return
        val serviceName = info.serviceName?.takeIf { it.isNotEmpty() }
        val key = "${serviceName.orEmpty()}|${serviceType}"
        val attributes = runCatching { info.attributes }.getOrNull() ?: emptyMap()
        val hint = NsdTxtHint.parse(attributes)
        var queueFull = false
        synchronized(lock) {
            if (!running) return
            val currentEpoch = epoch
            if (key in queuedKeys || activeResolveKey == key) return
            if ((attemptCounts[key] ?: 0) >= NSD_MAX_RESOLVE_ATTEMPTS_PER_EPOCH) return
            if (pendingQueue.size >= maxQueuedResolves.coerceAtLeast(1)) {
                queueFull = true
            } else {
                pendingQueue.addLast(
                    PendingResolve(
                        key = key,
                        info = info,
                        serviceName = serviceName,
                        txtHint = hint,
                        epoch = currentEpoch,
                        networkGeneration = currentGeneration,
                        networkContextKey = currentContextKey,
                    ),
                )
                queuedKeys.add(key)
                workAvailable.trySend(Unit)
            }
        }
        if (queueFull) onDiagnostic("nsd_resolve_queue_full")
    }

    private fun startWorkerLocked() {
        if (!running || workerJob?.isActive == true) return
        val workerScope = scope
        workerJob = workerScope.launch {
            val myJob = currentCoroutineContext()[Job]
            try {
                while (currentCoroutineContext().isActive) {
                    val next = synchronized(lock) {
                        if (!running) null else pendingQueue.removeFirstOrNull()?.also { item ->
                            queuedKeys.remove(item.key)
                            activeResolveKey = item.key
                        }
                    }
                    if (next != null) {
                        try {
                            processResolve(next)
                        } finally {
                            synchronized(lock) {
                                if (activeResolveKey == next.key) activeResolveKey = null
                            }
                        }
                        continue
                    }
                    if (!isRunning) break
                    workAvailable.receive()
                }
            } finally {
                synchronized(lock) {
                    if (workerJob === myJob) workerJob = null
                }
            }
        }
    }

    private suspend fun processResolve(item: PendingResolve) {
        val maxAttempts = NSD_MAX_RESOLVE_ATTEMPTS_PER_EPOCH
        while (true) {
            if (!isEpochActive(item)) return
            val attemptIndex = synchronized(lock) {
                val nextAttempt = (attemptCounts[item.key] ?: 0) + 1
                attemptCounts[item.key] = nextAttempt
                nextAttempt
            }
            if (attemptIndex > maxAttempts) {
                onDiagnostic("nsd_resolve_attempts_exhausted")
                return
            }
            val resolved = resolveOnce(item)
            if (!isEpochActive(item)) return
            if (resolved != null) {
                deliverResolved(item, resolved)
                return
            }
            if (attemptIndex < maxAttempts) {
                onDiagnostic("nsd_resolve_retry")
                if (retryBackoffMs > 0L) delay(retryBackoffMs)
                if (!isEpochActive(item)) return
            } else {
                onDiagnostic("nsd_resolve_failed")
                return
            }
        }
    }

    private fun isEpochActive(item: PendingResolve): Boolean = synchronized(lock) {
        running && epoch == item.epoch && currentGeneration == item.networkGeneration &&
            networkGenerationProvider?.invoke()?.let { it != item.networkGeneration } != true
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveOnce(item: PendingResolve): NsdServiceInfo? = withTimeoutOrNull(resolveTimeoutMs) {
        suspendCancellableCoroutine { continuation ->
            val once = AtomicBoolean(false)
            val callback = object : NsdServiceBackend.ResolveCallback {
                override fun onResolved(info: NsdServiceInfo) {
                    if (once.compareAndSet(false, true) && continuation.isActive) {
                        continuation.resume(info) {}
                    }
                }

                override fun onFailed(info: NsdServiceInfo, errorCode: Int) {
                    if (once.compareAndSet(false, true) && continuation.isActive) {
                        continuation.resume(null) {}
                    }
                }
            }
            continuation.invokeOnCancellation { once.set(true) }
            try {
                backend?.resolve(item.info, callback)
            } catch (e: Exception) {
                if (once.compareAndSet(false, true) && continuation.isActive) {
                    continuation.resume(null) {}
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun deliverResolved(item: PendingResolve, resolved: NsdServiceInfo) {
        val rawHost = resolved.host?.hostAddress ?: item.info.host?.hostAddress ?: return
        val port = resolved.port.takeIf { it in 1..65535 } ?: item.info.port
        val candidate = makeCandidate(
            host = rawHost,
            port = port,
            pinnedHostIdentity = pinnedHostIdentity,
            serviceName = item.serviceName,
            txtHint = item.txtHint,
            networkGeneration = item.networkGeneration,
            networkContextKey = item.networkContextKey,
            allowLoopback = allowLoopback,
        )
        if (candidate == null) {
            onDiagnostic("nsd_resolve_unusable_address")
            return
        }
        val snapshot: List<NsdDiscoveredCandidate>
        synchronized(lock) {
            if (!running || epoch != item.epoch || currentGeneration != item.networkGeneration) return
            if (networkGenerationProvider?.invoke()?.let { it != item.networkGeneration } == true) return
            hints[candidate.candidate.origin] = candidate
            snapshot = snapshotLocked()
        }
        onUpdate(snapshot)
    }

    companion object {
        const val SERVICE_TYPE: String = "_whale-remote._tcp."
        const val SERVICE_TYPE_PLAIN: String = "_whale-remote._tcp"
        private const val ORIGIN_SOURCE_NSD: String = NSD_ORIGIN_SOURCE

        fun isExpectedServiceType(serviceType: String?): Boolean {
            if (serviceType == null) return false
            return serviceType.trim().trimEnd('.').lowercase() == SERVICE_TYPE_PLAIN
        }

        fun parseTxtHint(attributes: Map<String, ByteArray>): NsdTxtHint = NsdTxtHint.parse(attributes)

        @Suppress("DEPRECATION")
        fun makeCandidate(
            host: String,
            port: Int,
            pinnedHostIdentity: String? = null,
            serviceName: String? = null,
            txtHint: NsdTxtHint = NsdTxtHint(),
            networkGeneration: Long,
            networkContextKey: String,
            allowLoopback: Boolean = false,
        ): NsdDiscoveredCandidate? {
            if (port !in 1..65535) return null
            val clean = host.trim().removePrefix("[").removeSuffix("]").lowercase()
            if (clean.isEmpty() || clean.contains('%')) return null
            if (clean == "0.0.0.0" || clean == "::") return null
            if (isLoopbackHost(clean) && !allowLoopback) return null

            val isIpv4 = isIpv4Literal(clean)
            val isIpv6 = clean.contains(':') && !isIpv4
            if (!isIpv4 && !isIpv6) {
                if (!clean.endsWith(".local")) return null
            } else {
                val address = runCatching { InetAddress.getByName(clean) }.getOrNull() ?: return null
                if (address.isAnyLocalAddress || address.isMulticastAddress) return null
                if (address.isLoopbackAddress && !allowLoopback) return null
            }
            if (!isLanHost(clean) && !isLoopbackHost(clean)) return null
            val authorityHost = if (clean.contains(':')) "[$clean]" else clean
            val origin = "ws://$authorityHost:$port"
            val base = runCatching { RouteCandidate.legacyDirect(origin) }.getOrNull() ?: return null
            if (base.candidateType != CandidateType.HOST || base.tier != 0) return null
            val candidate = base.copy(
                source = "legacy",
                bundleGeneration = 0L,
                hostIdentity = pinnedHostIdentity,
            )
            return NsdDiscoveredCandidate(
                candidate = candidate,
                originSource = ORIGIN_SOURCE_NSD,
                serviceName = serviceName,
                txtHint = txtHint,
                pinnedHostIdentity = pinnedHostIdentity,
                networkGeneration = networkGeneration,
                networkContextKey = networkContextKey,
            )
        }
    }
}