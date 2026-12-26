package dev.dsh.whale.core

import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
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
    data class Transport(val detail: String, val transportCause: Throwable? = null) : BridgeRequestFailure(detail, transportCause)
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
    private val livenessTickMillis: Long = 2_000,
    private val livenessProbeMillis: Long = 8_000,
    private val livenessDropMillis: Long = 20_000,
    private val foregroundProbeDeadlineMillis: Long = 3_000,
    private val foregroundReconnectAwayMillis: Long = 10_000,
) {
    private inner class SocketConnection(val generation: Long, val useAead: Boolean) {
        lateinit var socket: WebSocket
        @Volatile var open: Boolean = false
        val opened = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Throwable?>()
        val aeadReady = CompletableDeferred<Unit>()
        val sequence = SeqTracker()
        var watchdog: Job? = null
        @Volatile var aeadSession: BridgeAeadSession? = null
        @Volatile var terminalError: Throwable? = null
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
    @Volatile private var pairingBootstrapToken: String? = null
    @Volatile private var appForeground: Boolean = true
    @Volatile private var backgroundedAtNanos: Long? = null
    @Volatile internal var isPublicAeadHostOverride: ((String) -> Boolean)? = null

    private val _link = MutableStateFlow<LinkState>(LinkState.Idle)
    val link: StateFlow<LinkState> = _link
    private val _hostCapabilities = MutableStateFlow<Set<String>>(emptySet())
    val hostCapabilities: StateFlow<Set<String>> = _hostCapabilities
    private val _hello = MutableStateFlow<JsonObject?>(null)
    val hello: StateFlow<JsonObject?> = _hello
    val signals = mutableSignals.asSharedFlow()
    val isConnected: Boolean get() = active?.let { it.open && !it.closed.isCompleted } == true

    fun setPairingBootstrapToken(token: String?) {
        pairingBootstrapToken = token
    }

    fun appForegrounded() {
        var awayMillis = 0L
        var live = false
        synchronized(this) {
            if (appForeground) return
            appForeground = true
            val since = backgroundedAtNanos
            backgroundedAtNanos = null
            awayMillis = since?.let { ((System.nanoTime() - it).coerceAtLeast(0L)) / 1_000_000L } ?: Long.MAX_VALUE
            live = _link.value is LinkState.Live
        }
        if (!live) {
            log.write("LINK", "app became visible after ${awayMillis}ms away; connection is not live")
            return
        }
        if (awayMillis >= foregroundReconnectAwayMillis) {
            log.write("LINK", "app became visible after ${awayMillis}ms away; forcing a fresh socket")
            reconnectNow("foreground")
            return
        }
        val connection = active ?: return
        log.write("LINK", "app became visible after ${awayMillis}ms away; probing the existing socket")
        scope.launch { probeForeground(connection) }
    }

    fun appBackgrounded() {
        synchronized(this) {
            if (!appForeground) return
            appForeground = false
            backgroundedAtNanos = System.nanoTime()
        }
        log.write("LINK", "app is no longer visible; keeping the socket and its liveness probes")
    }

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
            terminate(it, BridgeRequestFailure.Transport("reconnect requested: $reason"))
            it.socket.cancel()
        }
    }

    suspend fun request(method: String, payload: JsonObject = emptyPayload()): JsonObject {
        val result = requestElement(method, payload)
        return result as? JsonObject
            ?: throw EnvelopeException.Malformed("$method answered with a non-object result")
    }

    suspend fun requestElement(method: String, payload: JsonObject = emptyPayload()): JsonElement {
        val connection = active ?: throw BridgeRequestFailure.NotConnected
        if (connection.closed.isCompleted) throw failureForPending(connection, method)
        val id = nextRequestId.getAndIncrement()
        if (id > 9_007_199_254_740_991) throw IllegalStateException("request id space exhausted")
        val answer = CompletableDeferred<JsonElement>()
        val waiter = PendingRequest(connection, method, answer)
        pending[id] = waiter
        val frame = Envelope.request(id, method, payload)
        try {
            if (connection.closed.isCompleted || !sendInnerFrame(connection, frame)) {
                throw failureForPending(connection, method)
            }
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
                    val reason = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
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

    private fun resolveAeadSecret(): String {
        pairingBootstrapToken?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        tokenProvider()?.takeIf { it.isNotBlank() }?.let { return AeadCrypto.sha256Hex(it) }
        throw BridgeRequestFailure.Transport("pairing required: public relay needs a pairing token or paired device token")
    }

    private suspend fun openConnection(currentGeneration: Long): SocketConnection {
        val origin = normalizeOrigin(originProvider())
        val socketUri = URI.create(origin.removeSuffix("/") + ProtocolV1.WS_PATH)
        val host = socketUri.host ?: throw IllegalArgumentException("dial URI has no host")
        val useAead = isPublicAeadHostOverride?.invoke(host) ?: !isLocalHost(host)
        val secret = if (useAead) resolveAeadSecret() else null
        val token = if (useAead) null else tokenProvider()?.takeIf { it.isNotBlank() }
        val request = Request.Builder().url(socketUri.toString()).apply {
            if (token != null) header("Authorization", "Bearer $token")
        }.build()
        val connection = SocketConnection(currentGeneration, useAead)
        log.write("LINK", "dial $socketUri auth=${if (useAead) "aead" else if (token == null) "none" else "bearer"}")
        try {
            connection.socket = httpClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (connection.generation != generation.get() || connection.closed.isCompleted) return
                    connection.open = true
                    lastReceivedAt.set(System.nanoTime())
                    connection.opened.complete(Unit)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    lastReceivedAt.set(System.nanoTime())
                    if (connection.useAead) {
                        val session = connection.aeadSession
                        if (session == null) {
                            if (!connection.closed.isCompleted) {
                                handleAeadFatal(connection, BridgeAeadException("AEAD protocol error: text frame arrived before AEAD session started"))
                            }
                            return
                        }
                        session.handleWireText(text)
                    } else {
                        handleInnerText(text, connection)
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    lastReceivedAt.set(System.nanoTime())
                    if (connection.useAead) {
                        handleAeadFatal(connection, BridgeAeadException("AEAD protocol error: binary WebSocket frame on a sealed text channel"))
                        return
                    }
                    val data = bytes.toByteArray()
                    try {
                        val text = Envelope.inflate(data)
                        log.received(text, data.size)
                        handle(Envelope.decode(text), connection)
                    } catch (error: Exception) {
                        log.write("WARN", error.message ?: "binary frame decode failed")
                        if (error is EnvelopeException.DirectionViolation) {
                            webSocket.close(1002, "direction violation")
                            terminate(connection, BridgeRequestFailure.Transport(error.message ?: "direction violation", error))
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    terminate(connection, BridgeRequestFailure.Transport("socket closed ($code): $reason"))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val base = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                    val detail = response?.code?.let { "HTTP $it: $base" } ?: base
                    terminate(connection, BridgeRequestFailure.Transport(detail, t))
                }
            })
            active = connection
            try {
                withTimeout(OPEN_TIMEOUT_MILLIS) { connection.opened.await() }
            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                throw BridgeRequestFailure.Transport("WebSocket open timed out", error)
            }
            if (connection.closed.isCompleted) {
                throw connection.terminalError ?: IOException("socket closed before ready")
            }
            if (useAead) {
                val aeadSecret = secret ?: resolveAeadSecret()
                val session = BridgeAeadSession(
                    secret = aeadSecret,
                    sendText = { wire -> connection.socket.send(wire) },
                    onInnerText = { inner -> handleInnerText(inner, connection) },
                    onReady = { connection.aeadReady.complete(Unit) },
                    onFatal = { failure -> handleAeadFatal(connection, failure) },
                )
                connection.aeadSession = session
                session.start()
                try {
                    withTimeout(AEAD_HANDSHAKE_TIMEOUT_MILLIS) { connection.aeadReady.await() }
                } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    throw BridgeRequestFailure.Transport("AEAD handshake timed out", error)
                }
            } else {
                connection.aeadReady.complete(Unit)
            }
            return connection
        } catch (error: Throwable) {
            if (error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException) {
                cleanup(connection)
                throw error
            }
            val failure = connection.terminalError ?: error
            terminate(connection, failure)
            cleanup(connection)
            throw failure
        }
    }

    private fun sendInnerFrame(connection: SocketConnection, text: String): Boolean {
        val session = connection.aeadSession
        return if (session != null) session.sendInner(text) else connection.socket.send(text)
    }

    private fun handleInnerText(text: String, connection: SocketConnection) {
        if (connection.generation != generation.get() || connection.closed.isCompleted) return
        log.received(text)
        try {
            handle(Envelope.decode(text), connection)
        } catch (error: Exception) {
            log.write("WARN", error.message ?: "frame decode failed")
            if (error is EnvelopeException.DirectionViolation) {
                connection.socket.close(1002, "direction violation")
                terminate(connection, BridgeRequestFailure.Transport(error.message ?: "direction violation", error))
            }
        }
    }

    private fun handleAeadFatal(connection: SocketConnection, failure: BridgeAeadException) {
        val detail = failure.message?.takeIf { it.isNotBlank() } ?: "AEAD session failed"
        log.write("WARN", detail)
        runCatching { connection.socket.close(1008, "AEAD policy violation") }
        terminate(connection, BridgeRequestFailure.Transport(detail, failure))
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
            is ServerFrame.Ping -> sendInnerFrame(connection, Envelope.pong(frame.timestamp))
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
                delay(livenessTickMillis)
                // The host expires idle sockets independently. Keep probing while this process is
                // still running in the background; if Android freezes the process there is nothing
                // to send, and the foreground path below detects that stale socket immediately.
                val idleMillis = (System.nanoTime() - lastReceivedAt.get()).coerceAtLeast(0L) / 1_000_000L
                if (idleMillis > livenessDropMillis) {
                    connection.socket.close(1001, "liveness timeout")
                    terminate(connection, IOException("liveness timeout"))
                    break
                }
                if (idleMillis > livenessProbeMillis) {
                    sendInnerFrame(connection, Envelope.ping(System.currentTimeMillis().toDouble()))
                }
            }
        }
    }

    private suspend fun probeForeground(connection: SocketConnection) {
        if (active !== connection || connection.closed.isCompleted) return
        // Anchor before writing: a frame that arrives while ping is being sent also proves that this
        // socket is alive, matching the watchdog's definition of liveness (not merely this pong).
        val sentAt = System.nanoTime()
        if (!sendInnerFrame(connection, Envelope.ping(System.currentTimeMillis().toDouble()))) {
            log.write("LINK", "foreground probe could not be sent")
            return
        }
        log.write("LINK", "foreground probe sent; waiting ${foregroundProbeDeadlineMillis}ms for any frame")
        delay(foregroundProbeDeadlineMillis)
        if (active !== connection || connection.closed.isCompleted) return
        if (lastReceivedAt.get() <= sentAt) {
            log.write("LINK", "foreground probe expired without any frame; dropping the stale socket")
            terminate(connection, IOException("foreground liveness probe timed out"))
        }
    }

    private fun terminate(connection: SocketConnection, error: Throwable) {
        val first = synchronized(connection) {
            if (connection.closed.isCompleted) {
                false
            } else {
                connection.open = false
                connection.terminalError = error
                connection.closed.complete(error)
                true
            }
        }
        if (!first) return
        connection.aeadSession?.close()
        connection.opened.completeExceptionally(error)
        connection.aeadReady.completeExceptionally(error)
        connection.watchdog?.cancel()
        runCatching { connection.socket.cancel() }
        failPending(connection)
    }

    private fun cleanup(connection: SocketConnection) {
        if (active === connection) active = null
        connection.watchdog?.cancel()
        runCatching { connection.socket.cancel() }
        connection.aeadSession?.close()
        connection.open = false
        connection.closed.complete(IOException("connection cleaned up"))
        failPending(connection)
    }

    private fun failureForPending(connection: SocketConnection, method: String): BridgeRequestFailure {
        val recorded = connection.terminalError
        return when {
            recorded is BridgeRequestFailure -> recorded
            recorded is IOException -> BridgeRequestFailure.Transport(recorded.message ?: "I/O error", recorded)
            recorded != null && recorded !is CancellationException -> {
                val detail = recorded.message?.takeIf { it.isNotBlank() } ?: recorded.javaClass.simpleName
                BridgeRequestFailure.Transport(detail, recorded)
            }
            else -> BridgeRequestFailure.Disconnected(method)
        }
    }

    private fun failPending(connection: SocketConnection) {
        pending.entries.forEach { (id, waiter) ->
            if (waiter.connection === connection && pending.remove(id, waiter)) {
                waiter.answer.completeExceptionally(failureForPending(connection, waiter.method))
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
        private const val OPEN_TIMEOUT_MILLIS = 15_000L
        private const val AEAD_HANDSHAKE_TIMEOUT_MILLIS = 10_000L
        internal fun isLocalHost(host: String): Boolean {
            val value = host.removePrefix("[").removeSuffix("]").lowercase()
            if (value == "localhost" || value == "::1" || value == "0.0.0.0" || value.endsWith(".local") || (!value.contains('.') && !value.contains(':'))) return true
            if (value.contains(':')) {
                return value.startsWith("fc") || value.startsWith("fd") ||
                    value.startsWith("fe8") || value.startsWith("fe9") ||
                    value.startsWith("fea") || value.startsWith("feb")
            }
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
