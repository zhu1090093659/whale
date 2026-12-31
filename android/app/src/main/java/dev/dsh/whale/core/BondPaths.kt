package dev.dsh.whale.core

import android.content.Context
import android.os.Build
import android.os.ext.SdkExtensions
import androidx.annotation.RequiresExtension
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.HttpURLConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

private fun endpoint(value: String?, local: Boolean): InetSocketAddress? {
    val host = value?.substringBefore(':') ?: return null
    val port = value.substringAfter(':').toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
    if (!isIpv4Literal(host)) return null
    val addr = InetAddress.getByName(host)
    val a = addr.address.map { it.toInt() and 255 }
    if (addr.hostAddress != host || addr.isLoopbackAddress != local || addr.isSiteLocalAddress || addr.isLinkLocalAddress ||
        a[0] == 0 || a[0] >= 224 || (a[0] == 100 && a[1] in 64..127)) return null
    return InetSocketAddress(addr, port)
}

private fun InputStream.line(limit: Int): String {
    val buffer = StringBuilder()
    while (buffer.length <= limit) {
        val byte = read()
        if (byte == 10) return buffer.toString()
        require(byte in 32..126)
        buffer.append(byte.toChar())
    }
    error("frame too large")
}

internal class BondEdge private constructor(
    private val url: URL, private val slot: String, private val phone: String, private val match: InetSocketAddress?,
) {
    companion object {
        private val token = Regex("[A-Za-z0-9_-]{43}")
        fun parse(obj: JsonObject?, local: Boolean): BondEdge? = runCatching {
            val origin = obj?.string("origin") ?: return null
            val uri = URI(origin)
            if (uri.scheme != "https" || uri.host == null || uri.userInfo != null || uri.rawPath.isNotEmpty() ||
                uri.rawQuery != null || uri.rawFragment != null || uri.port == 0 || uri.port > 65535 ||
                RelaySuffixes.isOfficialOrigin("wss://" + uri.rawAuthority) ||
                (!local && (BridgeClient.isLocalHost(uri.host) || uri.host.contains(':')))) return null
            val slot = obj.string("slot")?.takeIf(token::matches) ?: return null
            val phone = obj.string("phone")?.takeIf(token::matches) ?: return null
            BondEdge(URI(origin + ProtocolV1.WS_PATH).toURL(), slot, phone, endpoint(obj.string("match"), local))
        }.getOrNull()
    }

    private val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
    private val handle = encoder.encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(phone.toByteArray()))

    private fun observed(reply: String, kind: String, local: Boolean): InetSocketAddress? {
        if (reply.length !in 28..64 || !reply.startsWith("WA1.") || reply[26] != '.') return null
        val address = reply.drop(27)
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(phone.toByteArray(), "HmacSHA256"))
        val proof = encoder.encodeToString(mac.doFinal("$kind.$address".toByteArray()).copyOf(16))
        if (!java.security.MessageDigest.isEqual(reply.substring(4, 26).toByteArray(), proof.toByteArray())) return null
        return endpoint(address, local)
    }

    fun start(scope: CoroutineScope, context: Context?, local: Boolean, bond: RouteBond) {
        if (match != null) {
            scope.launch { runCatching { udp(match, local, bond) } }
            scope.launch { runCatching { tcp(match, local, bond) } }
        }
        scope.launch {
            val transport: EdgeHttp? = if (context != null && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) >= 7) {
                runCatching { SystemEdgeHttp(context, url) }.getOrNull()
            } else null
            try {
                while (isActive) {
                    runCatching { region(transport, bond) }
                    delay(1000)
                }
            } finally { transport?.close() }
        }
    }

    private suspend fun udp(at: InetSocketAddress, local: Boolean, bond: RouteBond) {
        DatagramSocket().use { socket ->
            runCatching { socket.receiveBufferSize = AUTO_SOCKET_BUFFER_BYTES }
            runCatching { socket.sendBufferSize = AUTO_SOCKET_BUFFER_BYTES }
            fun send(to: InetSocketAddress, text: String) {
                val bytes = text.toByteArray()
                socket.send(DatagramPacket(bytes, bytes.size, to))
            }
            val data = ByteArray(1201)
            fun receive(): DatagramPacket? = try {
                DatagramPacket(data, data.size).also(socket::receive).takeIf { it.length <= 1200 }
            } catch (_: SocketTimeoutException) { null }
            var suffix = ""
            var target: InetSocketAddress? = null
            socket.soTimeout = 150
            for (attempt in 1..24) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                send(at, "WM1.$handle$suffix")
                val packet = receive()?.takeIf { it.socketAddress == at } ?: continue
                val reply = String(data, 0, packet.length, Charsets.US_ASCII)
                if (reply.matches(Regex("WC1[.][A-Za-z0-9_-]{22}"))) suffix = reply.drop(3)
                if (suffix.isNotEmpty() && reply.startsWith("WA1.")) {
                    target = observed(reply, "udp", local) ?: return
                    break
                }
            }
            val peer = target ?: return
            socket.soTimeout = 250
            val lane = BondLane("udp") { text ->
                text.length <= 1200 && runCatching { send(peer, text) }.isSuccess
            }
            bond.up(lane)
            try {
                while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                    val packet = receive() ?: continue
                    if (packet.address != peer.address || packet.port != peer.port) continue
                    bond.receive(lane, String(data, 0, packet.length, Charsets.US_ASCII))
                }
            } finally { bond.down(lane) }
        }
    }

    private suspend fun tcp(at: InetSocketAddress, local: Boolean, bond: RouteBond) {
        val (port, peer) = Socket().use { observer ->
            observer.reuseAddress = true
            runCatching { observer.receiveBufferSize = AUTO_SOCKET_BUFFER_BYTES }
            runCatching { observer.sendBufferSize = AUTO_SOCKET_BUFFER_BYTES }
            observer.soTimeout = 5000
            observer.connect(at, 2500)
            observer.getOutputStream().write("WM1.$handle\n".toByteArray())
            val input = observer.getInputStream().buffered()
            val reply = input.line(64)
            if (input.read() != -1) return
            observer.localPort to (observed(reply, "tcp", local) ?: return)
        }
        TcpPunchCoordinator().use { coordinator ->
            val opened = coordinator.open(listOf(peer), localPort = port, parallelSockets = 1, timeoutMs = 3500)
            val socket = opened.socket ?: return
            socket.use {
                socket.tcpNoDelay = true; socket.soTimeout = 25000
                runCatching { socket.receiveBufferSize = AUTO_SOCKET_BUFFER_BYTES }
                runCatching { socket.sendBufferSize = AUTO_SOCKET_BUFFER_BYTES }
                val input = socket.getInputStream().buffered()
                val out = socket.getOutputStream()
                val packets = Channel<String>(128)
                val lane = BondLane("tcp") { it.length <= 65536 && packets.trySend(it).isSuccess }
                try {
                    coroutineScope {
                        launch { for (p in packets) out.write((p + "\n").toByteArray()) }
                        bond.up(lane)
                        try { while (isActive) bond.receive(lane, input.line(65536)) } finally { packets.close() }
                    }
                } finally { bond.down(lane) }
            }
        }
    }

    private suspend fun region(engine: EdgeHttp?, bond: RouteBond) = coroutineScope {
        val packets = Channel<String>(128)
        val lane = BondLane("region") { packets.trySend(it).isSuccess }
        fun transfer(raw: String?): String? {
            val c = engine?.open(url) ?: (url.openConnection() as HttpURLConnection)
            try {
                c.instanceFollowRedirects = false; c.useCaches = false
                c.connectTimeout = 4000; c.readTimeout = if (raw == null) 21000 else 5000
                c.setRequestProperty("Authorization", "Bearer $slot")
                if (raw != null) {
                    val bytes = raw.toByteArray()
                    c.requestMethod = "POST"; c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/octet-stream")
                    c.setFixedLengthStreamingMode(bytes.size)
                    c.outputStream.use { it.write(bytes) }
                }
                if (c.responseCode == 204) return null
                check(raw == null && c.responseCode == 200)
                return c.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        check(output.size() + n <= 10485760)
                        output.write(buf, 0, n)
                    }
                    output.toString("UTF-8")
                }
            } finally { c.disconnect() }
        }
        val sender = launch { for (p in packets) transfer(p) }
        bond.up(lane)
        try { while (isActive) transfer(null)?.let { bond.receive(lane, it) } }
        finally { packets.close(); sender.cancel(); bond.down(lane) }
    }
}

private interface EdgeHttp : AutoCloseable { fun open(url: URL): HttpURLConnection }

@RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
private class SystemEdgeHttp(context: Context, url: URL) : EdgeHttp {
    private val port = if (url.port == -1) 443 else url.port
    private val engine = android.net.http.HttpEngine.Builder(context.applicationContext)
        .setEnableQuic(true).setEnableHttp2(true).addQuicHint(url.host, port, port).build()
    override fun open(url: URL) = engine.openConnection(url) as HttpURLConnection
    override fun close() = engine.shutdown()
}
