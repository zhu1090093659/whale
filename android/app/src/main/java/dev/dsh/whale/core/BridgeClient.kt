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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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
}

sealed interface BridgeSignal {
    data class Event(val seq: Long, val topic: String, val payload: JsonElement) : BridgeSignal
    data class Gap(val expected: Long, val received: Long) : BridgeSignal
    data class Notice(val text: String) : BridgeSignal
}

class BridgeClient(
    private val originProvider: () -> String,
    private val tokenProvider: () -> String?,
    private val log: EventLog,
    private val scope: CoroutineScope,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val policy: ReconnectPolicy = ReconnectPolicy(),
    private val requestTimeoutMillis: Long = 15_000,
) {
    private inner class SocketConnection(val generation: Long) {
        lateinit var socket: WebSocket
        @Volatile var open: Boolean = false
        val closed = CompletableDeferred<Throwable?>()
        val sequence = SeqTracker()
        var watchdog: Job? = null
    }
    private inner class PendingRequest(
        val connection: SocketConnection,
        val method: String,
        val answer: CompletableDeferred<JsonElement>,
    )

    private val generation = AtomicLong()
    private val nextRequestId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, PendingRequest>()
    private val lastReceivedAt = AtomicLong(System.nanoTime())
    private val reconnectRequests = Channel<Unit>(Channel.CONFLATED)
    private val mutableSignals = MutableSharedFlow<BridgeSignal>(extraBufferCapacity = SIGNAL_BUFFER)
    private val running = AtomicBoolean(false)
    private val skipBackoff = AtomicBoolean(false)
    @Volatile private var active: SocketConnection? = null
    private var startJob: Job? = null

    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link
    private val _hostCapabilities = MutableStateFlow<Set<String>>(emptySet())
    val hostCapabilities: StateFlow<Set<String>> = _hostCapabilities
    private val _hello = MutableStateFlow<JsonObject?>(null)
    val hello: StateFlow<JsonObject?> = _hello
    val signals = mutableSignals.asSharedFlow()
    val isConnected: Boolean get() = active?.let { it.open && !it.closed.isCompleted } == true

    @Synchronized
    fun start() {
        if (startJob?.isActive == true) return
        running.set(true)
        skipBackoff.set(false)
        reconnectRequests.tryReceive().getOrNull()
        startJob = scope.launch { connectionLoop() }
    }

    @Synchronized
    fun stop() {
        running.set(false)
        skipBackoff.set(false)
        val connection = active
        active = null
        connection?.socket?.close(1000, "client stopped")
        if (connection != null) cleanup(connection)
        startJob?.cancel()
        startJob = null
        reconnectRequests.tryReceive().getOrNull()
        failAllPending(BridgeRequestFailure.NotConnected)
        _link.value = LinkState.Closed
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
        skipBackoff.set(true)
        if (_link.value is LinkState.Retrying) reconnectRequests.trySend(Unit)
        else reconnectRequests.tryReceive().getOrNull()
        active?.let {
            terminate(it, IOException("reconnect requested: $reason"))
            it.socket.cancel()
        }
    }

    suspend fun request(method: String, payload: JsonObject = emptyPayload()): JsonObject {
        val result = requestElement(method, payload)
        return result as? JsonObject
            ?: throw EnvelopeException.Malformed("$method answered with a non-object result")
    }

    suspend fun requestElement(method: String, payload: JsonObject = emptyPayload()): JsonElement {
        val connection = active?.takeIf { !it.closed.isCompleted } ?: throw BridgeRequestFailure.NotConnected
        val id = nextRequestId.getAndIncrement()
        if (id > 9_007_199_254_740_991) throw IllegalStateException("request id space exhausted")
        val answer = CompletableDeferred<JsonElement>()
        val waiter = PendingRequest(connection, method, answer)
        pending[id] = waiter
        val frame = Envelope.request(id, method, payload)
        try {
            if (connection.closed.isCompleted || !connection.socket.send(frame)) throw BridgeRequestFailure.Disconnected(method)
            log.sent(frame)
            return try {
                withTimeout(requestTimeoutMillis) { answer.await() }
            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                throw BridgeRequestFailure.Timeout(method)
            }
        } finally {
            pending.remove(id, waiter)
        }
    }

    private suspend fun connectionLoop() {
        var failures = 0
        try {
            while (running.get()) {
                currentCoroutineContext().ensureActive()
                val currentGeneration = generation.incrementAndGet()
                _link.value = LinkState.Connecting
                _hostCapabilities.value = emptySet()
                _hello.value = null
                var connection: SocketConnection? = null
                try {
                    val current = openConnection(currentGeneration)
                    connection = current
                    val hello = request(ProtocolV1.Method.HELLO, ProtocolV1.helloPayload)
                    val paired = hello.string("auth") == "paired"
                    _hello.value = hello
                    _hostCapabilities.value = hello.array("capabilities")?.mapNotNull { it.stringOrNull }?.toSet().orEmpty()
                    _link.value = LinkState.Live(paired)
                    failures = 0
                    startWatchdog(current)
                    emitSignal(BridgeSignal.Notice(if (paired) "paired host connected" else "unpaired host connected"), current)
                    val reason = current.closed.await()
                    throw reason ?: IOException("the connection ended")
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                    connection?.let(::cleanup)
                    if (!running.get()) break
                    val reason = error.message ?: error.javaClass.simpleName
                    log.write("WARN", "connection failed: $reason")
                    val forced = skipBackoff.getAndSet(false)
                    if (forced) {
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
                } finally {
                    connection?.let(::cleanup)
                }
            }
        } finally {
            if (!running.get() && _link.value !is LinkState.Failed) _link.value = LinkState.Closed
        }
    }

    private fun openConnection(currentGeneration: Long): SocketConnection {
        val origin = normalizeOrigin(originProvider())
        val socketUri = URI.create(origin.removeSuffix("/") + ProtocolV1.WS_PATH)
        val token = tokenProvider()?.takeIf { it.isNotBlank() }
        val request = Request.Builder().url(socketUri.toString()).apply {
            if (token != null) header("Authorization", "Bearer $token")
        }.build()
        val connection = SocketConnection(currentGeneration)
        log.write("LINK", "dial $socketUri auth=${if (token == null) "none" else "bearer"}")
        connection.socket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (connection.generation != generation.get() || connection.closed.isCompleted) return
                connection.open = true
                lastReceivedAt.set(System.nanoTime())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                lastReceivedAt.set(System.nanoTime())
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
                lastReceivedAt.set(System.nanoTime())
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
                terminate(connection, IOException("socket closed ($code): $reason"))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val status = response?.code?.let { " HTTP $it" }.orEmpty()
                terminate(connection, IOException((t.message ?: "socket failed") + status, t))
            }
        })
        active = connection
        return connection
    }

    private fun handle(frame: ServerFrame, connection: SocketConnection) {
        if (connection.generation != generation.get() || connection.closed.isCompleted) return
        when (frame) {
            is ServerFrame.Response -> {
                val waiter = pending[frame.id]?.takeIf { it.connection === connection } ?: return
                if (!pending.remove(frame.id, waiter)) return
                if (frame.failure == null) waiter.answer.complete(frame.result.orNullObject())
                else waiter.answer.completeExceptionally(BridgeRequestFailure.Refused(frame.failure))
            }
            is ServerFrame.Event -> when (val verdict = connection.sequence.observe(frame.seq)) {
                SeqTracker.Verdict.Opened, SeqTracker.Verdict.Contiguous ->
                    emitSignal(BridgeSignal.Event(frame.seq, frame.topic, frame.payload), connection)
                is SeqTracker.Verdict.Gap -> {
                    emitSignal(BridgeSignal.Gap(verdict.expected, verdict.received), connection)
                    emitSignal(BridgeSignal.Event(frame.seq, frame.topic, frame.payload), connection)
                }
                is SeqTracker.Verdict.Duplicate -> log.write("LINK", "ignored duplicate seq=${verdict.received}")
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
                val idle = (System.nanoTime() - lastReceivedAt.get()).nanoseconds
                if (idle > 20.seconds) {
                    connection.socket.close(1001, "liveness timeout")
                    terminate(connection, IOException("liveness timeout"))
                    break
                }
                if (idle > 8.seconds) connection.socket.send(Envelope.ping(System.currentTimeMillis().toDouble()))
            }
        }
    }

    private fun terminate(connection: SocketConnection, error: Throwable) {
        connection.open = false
        connection.closed.complete(error)
        failPending(connection)
    }

    private fun cleanup(connection: SocketConnection) {
        if (active === connection) active = null
        connection.watchdog?.cancel()
        runCatching { connection.socket.cancel() }
        connection.open = false
        connection.closed.complete(IOException("connection cleaned up"))
        failPending(connection)
    }

    private fun failPending(connection: SocketConnection) {
        pending.entries.forEach { (id, waiter) ->
            if (waiter.connection === connection && pending.remove(id, waiter)) {
                waiter.answer.completeExceptionally(BridgeRequestFailure.Disconnected(waiter.method))
            }
        }
    }

    private fun failAllPending(failure: BridgeRequestFailure) {
        pending.entries.forEach { (id, waiter) ->
            if (pending.remove(id, waiter)) waiter.answer.completeExceptionally(failure)
        }
    }

    companion object {
        private const val SIGNAL_BUFFER = 1024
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
