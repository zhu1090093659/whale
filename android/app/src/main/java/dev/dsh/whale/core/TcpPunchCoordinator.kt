package dev.dsh.whale.core

import android.net.Network
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

const val TCP_SIMOPEN_CAPABILITY: String = "transport.tcp.simopen.v1"
const val TCP_SIMOPEN_DEFAULT_TIMEOUT_MS: Long = 5_000L
const val TCP_SIMOPEN_MAX_TIMEOUT_MS: Long = 30_000L

enum class TcpPunchStatus {
    VERIFIED,
    TIMEOUT,
    CANCELLED,
    FAILED,
}

data class TcpPunchResult(
    val status: TcpPunchStatus,
    val transport: String = "tcp",
    val socket: Socket? = null,
    val localEndpoint: InetSocketAddress? = null,
    val remoteEndpoint: InetSocketAddress? = null,
    val generation: Long,
    val rttMs: Long? = null,
    val reuseAddressSupported: Boolean = false,
    val boundSocketCount: Int = 0,
    val simopenCapabilityIntersected: Boolean = false,
    val reason: String? = null,
) {
    val verified: Boolean
        get() = status == TcpPunchStatus.VERIFIED && socket != null && socket.isConnected && !socket.isClosed
}

class TcpPunchCoordinator(
    private val socketProvider: () -> Socket = { Socket() },
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : AutoCloseable {
    private class AttemptControl(val generation: Long) {
        val sockets: MutableList<Socket> = Collections.synchronizedList(ArrayList())

        @Volatile
        var cancelReason: String? = null
    }

    private val lock = Any()
    private val attemptIds = AtomicLong(0L)
    private val activeAttempts = LinkedHashMap<Long, AttemptControl>()
    private var currentGeneration: Long = 1L
    private var closed: Boolean = false
    private var verifiedGeneration: Long? = null
    private var lastVerifiedRemote: InetSocketAddress? = null
    private var lastVerifiedAtMs: Long? = null
    private var simopenIntersected: Boolean = false
    private var capabilityIntersection: Set<String> = emptySet()

    val generation: Long get() = synchronized(lock) { currentGeneration }

    val activeAttemptCount: Int get() = synchronized(lock) { activeAttempts.size }

    val simopenCapabilityIntersected: Boolean get() = synchronized(lock) { simopenIntersected }

    val lastCapabilityIntersection: Set<String> get() = synchronized(lock) { capabilityIntersection }

    val verifiedRemote: InetSocketAddress? get() = synchronized(lock) { lastVerifiedRemote }

    val lastVerifiedAtMsOrNull: Long? get() = synchronized(lock) { lastVerifiedAtMs }

    fun updateCapabilityIntersection(
        localCapabilities: Collection<String>,
        peerCapabilities: Collection<String>?,
    ): Set<String> = synchronized(lock) {
        val local = localCapabilities.toSet()
        val peer = peerCapabilities?.toSet()
        capabilityIntersection = if (peer == null) emptySet() else local.intersect(peer)
        simopenIntersected = peer != null &&
            TCP_SIMOPEN_CAPABILITY in local &&
            TCP_SIMOPEN_CAPABILITY in peer
        capabilityIntersection
    }

    fun announcedCapabilities(): Set<String> = synchronized(lock) {
        if (!closed && simopenIntersected && verifiedGeneration != null && verifiedGeneration == currentGeneration) {
            setOf(TCP_SIMOPEN_CAPABILITY)
        } else {
            emptySet()
        }
    }

    fun isSimopenVerified(): Boolean = synchronized(lock) {
        verifiedGeneration != null && verifiedGeneration == currentGeneration
    }

    suspend fun punch(
        target: InetSocketAddress,
        localAddress: InetAddress? = null,
        localPort: Int = 0,
        timeoutMs: Long = TCP_SIMOPEN_DEFAULT_TIMEOUT_MS,
        network: Network? = null,
        generation: Long = this.generation,
    ): TcpPunchResult = open(
        targets = listOf(target),
        localAddress = localAddress,
        localPort = localPort,
        timeoutMs = timeoutMs,
        network = network,
        generation = generation,
    )

    suspend fun open(
        targets: List<InetSocketAddress>,
        localAddress: InetAddress? = null,
        localPort: Int = 0,
        parallelSockets: Int = 2,
        timeoutMs: Long = TCP_SIMOPEN_DEFAULT_TIMEOUT_MS,
        network: Network? = null,
        generation: Long = this.generation,
    ): TcpPunchResult {
        require(targets.isNotEmpty() && targets.size <= 32) { "targets must contain 1..32 endpoints" }
        for (target in targets) {
            require(target.port in 1..65_535 && !isUnspecified(target.address)) { "invalid TCP punch target" }
        }
        require(localPort in 0..65_535) { "localPort must be in 0..65535" }
        require(parallelSockets in 1..8) { "parallelSockets must be in 1..8" }
        require(timeoutMs in 1..TCP_SIMOPEN_MAX_TIMEOUT_MS) { "timeoutMs must be in 1..$TCP_SIMOPEN_MAX_TIMEOUT_MS" }

        val resolvedTargets = withContext(Dispatchers.IO) {
            targets.map { target ->
                val resolved = if (target.isUnresolved) InetSocketAddress(target.hostString, target.port) else target
                require(!resolved.isUnresolved && resolved.address != null) { "unresolved TCP punch target" }
                resolved
            }
        }

        require(generation >= 1L) { "generation must be >= 1" }
        if (generation > this.generation) {
            setGeneration(generation)
        }
        if (generation < this.generation) {
            return cancelledResult("generation-cancelled", generation, synchronized(lock) { simopenIntersected })
        }
        val gen = this.generation
        val control = AttemptControl(gen)
        val attemptKey = attemptIds.incrementAndGet()
        synchronized(lock) {
            if (closed || generation != currentGeneration) {
                return cancelledResult(
                    reason = if (closed) "closed" else "generation-cancelled",
                    gen = gen,
                    intersected = simopenIntersected,
                )
            }
            activeAttempts[attemptKey] = control
        }

        var keepSocket: Socket? = null
        val sockets = control.sockets
        try {
            return withContext(Dispatchers.IO) {
                val bound = ArrayList<Pair<Socket, InetSocketAddress>>()
                var sharedLocalPort = localPort
                var anyReuseApplied = false
                val count = maxOf(parallelSockets, resolvedTargets.size).coerceAtMost(8)
                for (i in 0 until count) {
                    if (!isAttemptCurrent(control)) break
                    val socket = runCatching { socketProvider() }.getOrNull() ?: continue
                    if (socket.isClosed) continue
                    val reuseApplied = runCatching {
                        socket.reuseAddress = true
                        socket.reuseAddress
                    }.getOrDefault(false)
                    anyReuseApplied = anyReuseApplied || reuseApplied
                    val boundOk = try {
                        if (network != null) network.bindSocket(socket)
                        if (!socket.isBound) socket.bind(InetSocketAddress(localAddress, sharedLocalPort))
                        !socket.isClosed && socket.isBound
                    } catch (_: Throwable) {
                        false
                    }
                    if (!boundOk) {
                        closeQuietly(socket)
                        continue
                    }
                    if (sharedLocalPort == 0) {
                        sharedLocalPort = (socket.localSocketAddress as? InetSocketAddress)?.port ?: 0
                    }
                    val registered = synchronized(lock) {
                        if (closed || currentGeneration != control.generation || control.cancelReason != null) {
                            false
                        } else {
                            sockets.add(socket)
                            bound.add(socket to resolvedTargets[i % resolvedTargets.size])
                            true
                        }
                    }
                    if (!registered) {
                        closeQuietly(socket)
                        break
                    }
                }

                val intersected = synchronized(lock) { simopenIntersected }
                if (bound.isEmpty()) {
                    val reason = control.cancelReason ?: if (isClosed()) "closed" else "bind-failed"
                    return@withContext TcpPunchResult(
                        status = if (control.cancelReason != null || isClosed()) TcpPunchStatus.CANCELLED else TcpPunchStatus.FAILED,
                        generation = gen,
                        reuseAddressSupported = anyReuseApplied,
                        simopenCapabilityIntersected = intersected,
                        reason = reason,
                    )
                }

                val startedAt = monotonicMs()
                val outcomes = Channel<Socket?>(bound.size)
                val winnerRef = AtomicReference<Socket?>(null)
                val timeoutMarker = Any()
                val exhaustedMarker = Any()
                val outcome: Any? = coroutineScope {
                    val jobs = bound.map { (socket, remote) ->
                        async(Dispatchers.IO) {
                            val connected = try {
                                socket.connect(remote, timeoutMs.toInt())
                                socket.isConnected && !socket.isClosed
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                false
                            }
                            if (connected && isAttemptCurrent(control) && winnerRef.compareAndSet(null, socket)) {
                                outcomes.trySend(socket)
                            } else {
                                outcomes.trySend(null)
                            }
                        }
                    }
                    try {
                        withTimeoutOrNull(timeoutMs) {
                            var remaining = bound.size
                            while (remaining > 0) {
                                remaining--
                                val candidate = outcomes.receive()
                                if (candidate != null) return@withTimeoutOrNull candidate
                            }
                            exhaustedMarker
                        } ?: timeoutMarker
                    } finally {
                        val winnerSocket = winnerRef.get()
                        for (socket in sockets) {
                            if (socket !== winnerSocket) closeQuietly(socket)
                        }
                        jobs.forEach { it.cancel() }
                    }
                }
                val winner = if (outcome === timeoutMarker) null else outcome as? Socket

                if (winner != null && isAttemptCurrent(control) && winner.isConnected && !winner.isClosed) {
                    keepSocket = winner
                    val now = clockMs()
                    synchronized(lock) {
                        verifiedGeneration = gen
                        lastVerifiedRemote = winner.remoteSocketAddress as? InetSocketAddress
                        lastVerifiedAtMs = now
                    }
                    return@withContext TcpPunchResult(
                        status = TcpPunchStatus.VERIFIED,
                        socket = winner,
                        localEndpoint = winner.localSocketAddress as? InetSocketAddress,
                        remoteEndpoint = winner.remoteSocketAddress as? InetSocketAddress,
                        generation = gen,
                        rttMs = (monotonicMs() - startedAt).coerceAtLeast(0L),
                        reuseAddressSupported = anyReuseApplied,
                        boundSocketCount = bound.size,
                        simopenCapabilityIntersected = intersected,
                    )
                }

                val cancelReason = control.cancelReason ?: when {
                    isClosed() -> "closed"
                    this@TcpPunchCoordinator.generation != gen -> "generation-cancelled"
                    else -> null
                }
                val timedOut = outcome === timeoutMarker
                val status = when {
                    cancelReason != null -> TcpPunchStatus.CANCELLED
                    timedOut -> TcpPunchStatus.TIMEOUT
                    else -> TcpPunchStatus.FAILED
                }
                TcpPunchResult(
                    status = status,
                    localEndpoint = bound.firstOrNull()?.first?.localSocketAddress as? InetSocketAddress,
                    generation = gen,
                    reuseAddressSupported = anyReuseApplied,
                    boundSocketCount = bound.size,
                    simopenCapabilityIntersected = intersected,
                    reason = cancelReason ?: if (timedOut) "timeout" else "connect-failed",
                )
            }
        } finally {
            synchronized(lock) { activeAttempts.remove(attemptKey) }
            synchronized(sockets) {
                for (socket in sockets) {
                    if (socket !== keepSocket) closeQuietly(socket)
                }
            }
        }
    }

    fun cancel(generation: Long? = null): Boolean {
        val targets = synchronized(lock) {
            val filterGen = generation ?: currentGeneration
            activeAttempts.values.filter { it.generation == filterGen && it.cancelReason == null }
        }
        if (targets.isEmpty()) return false
        targets.forEach { it.cancelReason = "cancelled" }
        closeSocketsOf(targets)
        return true
    }

    fun setGeneration(nextGeneration: Long) {
        require(nextGeneration >= 1L) { "generation must be >= 1" }
        val cancelled = synchronized(lock) {
            require(nextGeneration >= currentGeneration) { "generation must never decrease" }
            if (nextGeneration == currentGeneration) return
            currentGeneration = nextGeneration
            activeAttempts.values.filter { it.generation < nextGeneration && it.cancelReason == null }
                .onEach { it.cancelReason = "generation-cancelled" }
        }
        closeSocketsOf(cancelled)
    }

    override fun close() {
        val cancelled = synchronized(lock) {
            if (closed) return
            closed = true
            activeAttempts.values.filter { it.cancelReason == null }
                .onEach { it.cancelReason = "closed" }
        }
        closeSocketsOf(cancelled)
    }

    private fun closeSocketsOf(controls: List<AttemptControl>) {
        for (control in controls) {
            val snapshot: List<Socket> = synchronized(control.sockets) { control.sockets.toList() }
            for (socket in snapshot) closeQuietly(socket)
        }
    }

    private fun isAttemptCurrent(control: AttemptControl): Boolean =
        control.cancelReason == null && synchronized(lock) { !closed && currentGeneration == control.generation }

    private fun isClosed(): Boolean = synchronized(lock) { closed }

    private fun cancelledResult(reason: String, gen: Long, intersected: Boolean): TcpPunchResult = TcpPunchResult(
        status = TcpPunchStatus.CANCELLED,
        generation = gen,
        simopenCapabilityIntersected = intersected,
        reason = reason,
    )

    private fun closeQuietly(socket: Socket) {
        runCatching { socket.close() }
    }

    private fun isUnspecified(address: InetAddress?): Boolean =
        address == null || address.isAnyLocalAddress
}
