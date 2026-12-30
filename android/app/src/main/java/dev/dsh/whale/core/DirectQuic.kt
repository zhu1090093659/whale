package dev.dsh.whale.core

import android.content.Context
import android.net.http.BidirectionalStream
import android.net.http.HeaderBlock
import android.net.http.HttpEngine
import android.net.http.HttpException
import android.net.http.UrlResponseInfo
import android.os.Build
import android.os.ext.SdkExtensions
import androidx.annotation.RequiresExtension
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject

internal class DirectTarget(val uri: URI, val slot: String) {
    val preface: String get() = "WQ1 ${ProtocolV1.WS_PATH} $slot"
    companion object {
        fun parse(value: JsonObject?, allowLoopback: Boolean): DirectTarget? = runCatching {
            val raw = value?.string("origin") ?: return null
            val uri = URI(raw)
            val host = uri.host?.removeSurrounding("[", "]") ?: return null
            if (uri.scheme != "https" || uri.userInfo != null || uri.rawPath.isNotEmpty() || uri.rawQuery != null ||
                uri.rawFragment != null || uri.port == 0 || uri.port > 65535 || host.contains('%') ||
                RelaySuffixes.isOfficialOrigin("wss://" + uri.rawAuthority) ||
                (BridgeClient.isLocalHost(host) && !(allowLoopback && isLoopbackHost(host)))) return null
            val slot = value.string("slot") ?: return null
            val bytes = Base64.getUrlDecoder().decode(slot)
            if (bytes.size != 32 || Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != slot) return null
            DirectTarget(URI(raw + ProtocolV1.WS_PATH), slot)
        }.getOrNull()

        fun directResponse(protocol: String?, status: Int, marker: String?) =
            protocol == "h3" && status == 200 && marker == "whale-v1"
    }
}

internal fun interface DirectDialer {
    fun start(scope: CoroutineScope, target: DirectTarget, bond: RouteBond)
}

internal fun systemDirectDialer(context: Context?): DirectDialer? =
    if (context != null && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7) {
        SystemDirectDialer(context.applicationContext)
    } else null

// A single native HTTP/3 bidirectional stream, never a pair of relay polls or an HTTPS fallback.
@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
private class SystemDirectDialer(private val context: Context) : DirectDialer {
    override fun start(scope: CoroutineScope, target: DirectTarget, bond: RouteBond) {
        scope.launch {
            val port = target.uri.port.takeIf { it > 0 } ?: 443
            val engine = runCatching {
                HttpEngine.Builder(context).setEnableQuic(true).setEnableHttp2(false)
                    .addQuicHint(target.uri.host.removeSurrounding("[", "]"), port, port).build()
            }.getOrNull() ?: return@launch
            try {
                var backoff = 1000L
                while (isActive) {
                    val connection = DirectStream(target, bond)
                    runCatching { connection.exchange(engine) }
                    if (connection.established) backoff = 1000L
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30000L)
                }
            } finally { runCatching { engine.shutdown() } }
        }
    }
}

@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
private class DirectStream(private val target: DirectTarget, private val bond: RouteBond) : BidirectionalStream.Callback {
    private val executor = Dispatchers.IO.limitedParallelism(1).asExecutor()
    private val requests = Channel<String>(64)
    private val writable = Channel<Unit>(1)
    private val connected = CompletableDeferred<Boolean>()
    private val finished = CompletableDeferred<Unit>()
    private val frame = ByteArrayOutputStream()
    private val lane = BondLane("quic") { it.length <= 10485760 && requests.trySend(it).isSuccess }
    @Volatile var established = false
        private set

    suspend fun exchange(engine: HttpEngine) = coroutineScope {
        val stream = engine.newBidirectionalStreamBuilder(target.uri.toString(), executor, this@DirectStream)
            .setHttpMethod("POST").setDelayRequestHeadersUntilFirstFlushEnabled(false)
            .addHeader("Content-Type", "application/octet-stream").build()
        try {
            stream.start()
            if (!withTimeout(6000L) { connected.await() }) return@coroutineScope
            bond.up(lane)
            val sender = launch {
                for (packet in requests) {
                    writable.receive()
                    write(stream, packet)
                }
            }
            try { finished.await() } finally { sender.cancel() }
        } finally {
            requests.cancel(); bond.down(lane); stream.cancel()
        }
    }

    private fun write(stream: BidirectionalStream, text: String) {
        val bytes = (text + "\n").toByteArray()
        val buffer = ByteBuffer.allocateDirect(bytes.size)
        buffer.put(bytes); buffer.flip()
        stream.write(buffer, false); stream.flush()
    }
    private fun end() { connected.complete(false); finished.complete(Unit) }
    override fun onStreamReady(stream: BidirectionalStream) = Unit
    override fun onResponseHeadersReceived(stream: BidirectionalStream, info: UrlResponseInfo) {
        val marker = info.headers.asList.singleOrNull { it.key.equals("Whale-Direct", true) }?.value
        if (!DirectTarget.directResponse(info.negotiatedProtocol, info.httpStatusCode, marker) || info.urlChain.size != 1) {
            end(); stream.cancel(); return
        }
        // No slot or ciphertext leaves the device before TLS, h3 and the exact desktop marker.
        write(stream, target.preface)
        stream.read(ByteBuffer.allocateDirect(32768))
    }
    override fun onReadCompleted(stream: BidirectionalStream, info: UrlResponseInfo, buffer: ByteBuffer, endOfStream: Boolean) {
        buffer.flip()
        while (buffer.hasRemaining()) {
            val byte = buffer.get().toInt() and 255
            if (byte == 10) {
                val line = frame.toString("UTF-8"); frame.reset()
                if (!established) {
                    if (line != "WQ1 OK") { end(); return }
                    established = true; connected.complete(true)
                } else if (line.startsWith("W1.")) bond.receive(lane, line) else { end(); return }
            } else {
                if (frame.size() >= (if (established) 10485760 else 16)) { end(); return }
                frame.write(byte)
            }
        }
        if (endOfStream) end() else { buffer.clear(); stream.read(buffer) }
    }
    override fun onWriteCompleted(stream: BidirectionalStream, info: UrlResponseInfo, buffer: ByteBuffer, endOfStream: Boolean) {
        if (endOfStream) end() else writable.trySend(Unit)
    }
    override fun onResponseTrailersReceived(stream: BidirectionalStream, info: UrlResponseInfo, trailers: HeaderBlock) = Unit
    override fun onSucceeded(stream: BidirectionalStream, info: UrlResponseInfo) = end()
    override fun onFailed(stream: BidirectionalStream, info: UrlResponseInfo?, error: HttpException) = end()
    override fun onCanceled(stream: BidirectionalStream, info: UrlResponseInfo?) = end()
}
