package dev.dsh.whale.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val AUTO_PACKET_LIMIT = 64 * 1024

internal fun publicAutoIP(ip: InetAddress): Boolean {
    val b = ip.address.map { it.toInt() and 255 }
    if (ip is Inet6Address) return b[0] in 32..63 && !(b[0] == 32 && (b[1] == 2 ||
        (b[1] == 1 && ((b[2] == 0 && b[3] == 0) || (b[2] == 13 && b[3] == 184))))) && !(b[0] == 63 && b[1] == 255)
    val (a, second, third) = b
    return ip is Inet4Address && !ip.isLoopbackAddress && !ip.isSiteLocalAddress && !ip.isLinkLocalAddress &&
        a in 1..223 && !(a == 100 && second in 64..127) &&
        !(a == 192 && ((second == 0 && third in listOf(0, 2)) || (second == 88 && third == 99))) &&
        !(a == 198 && (second in 18..19 || (second == 51 && third == 100))) &&
        !(a == 203 && second == 0 && third == 113)
}

internal fun autoPeer(raw: String, local: List<InterfaceAddress>, kind: String, fixture: Boolean): InetAddress? {
    if (raw.length !in 2..45) return null
    if (kind == "v6") {
        if (fixture || !raw.matches(Regex("[0-9a-fA-F:]+")) || !raw.contains(':')) return null
        return runCatching { InetAddress.getByName(raw) }.getOrNull()?.takeIf { it is Inet6Address && publicAutoIP(it) }
    }
    if (!raw.all { it in '0'..'9' || it == '.' } || !isIpv4Literal(raw)) return null
    val ip = InetAddress.getByAddress(raw.split('.').map { it.toInt().toByte() }.toByteArray())
    if (fixture) return ip.takeIf { raw == "127.0.0.1" && kind == "wan" }
    if (kind == "wan") return ip.takeIf { publicAutoIP(it) }
    if (kind != "lan" || !ip.isSiteLocalAddress || local.any { it.address == ip }) return null
    fun word(addr: InetAddress): Int = addr.address.fold(0) { n, b -> (n shl 8) or (b.toInt() and 255) }
    return ip.takeIf { local.any { iface ->
        val bits = iface.networkPrefixLength.toInt()
        if (iface.address !is Inet4Address || bits !in 8..30 || iface.broadcast == ip) false
        else {
            val mask = -1 shl (32 - bits)
            val id = word(ip)
            ((id xor word(iface.address)) and mask) == 0 && (id and mask.inv()) != 0
        }
    } }
}

// Slots are ephemeral routing hints. Even fully assembled packets must pass the existing bond MAC.
internal class AutoPieces {
    private class SetOfParts(val birth: Long, val parts: Array<String?>, var used: Int = 0)
    private val open = mutableMapOf<Long, SetOfParts>()
    fun accept(frame: String, now: Long): String? {
        val f = frame.split('.', limit = 4)
        if (f.size != 4) return null
        val n = f[0].toLongOrNull()?.takeIf { it in 1..999_999_999_999_999L && it.toString() == f[0] } ?: return null
        val count = f[2].toIntOrNull()?.takeIf { it in 1..64 && it.toString() == f[2] } ?: return null
        val index = f[1].toIntOrNull()?.takeIf { it in 0 until count && it.toString() == f[1] } ?: return null
        val body = f[3]
        if (body.length !in 1..1024 || (index < count - 1 && body.length != 1024)) return null
        if (count == 1) return body
        open.entries.removeAll { now - it.value.birth > 2000 }
        if (open.size >= 8 && n !in open) return null
        val set = open.getOrPut(n) { SetOfParts(now, arrayOfNulls(count)) }
        if (set.parts.size != count || set.parts[index] != null) return null
        set.parts[index] = body
        if (++set.used != count) return null
        open.remove(n)
        return set.parts.joinToString("")
    }
}

internal class AutomaticDirect(
    private val fixture: Int?,
    private val allowed: () -> Boolean,
    private val keepVerified: () -> Boolean,
    private val wifi: () -> Boolean,
    private val generation: () -> Long,
    private val exchange: suspend (JsonObject) -> JsonObject,
) {
    private fun clock() = System.nanoTime() / 1_000_000
    private fun interfaces() = NetworkInterface.getNetworkInterfaces().toList().filter {
        it.isUp && !it.isLoopback && !it.isPointToPoint && !it.isVirtual
    }.flatMap { it.interfaceAddresses }

    suspend fun run(mode: String, bond: RouteBond) {
        var backoff = 5
        while (currentCoroutineContext().isActive && !bond.detached) {
            if (!allowed()) { backoff = 5; delay(1000); continue }
            val network = generation()
            val started = clock()
            var established = false
            for (kind in if (mode == "lan") listOf("lan") else listOf("lan", "v6", "wan")) {
                if (!allowed() || generation() != network || bond.detached) break
                try {
                    if (attempt(kind, network, bond)) { established = true; break }
                } catch (cancel: CancellationException) { currentCoroutineContext().ensureActive() }
                catch (_: Exception) { /* No path on this interface. The paired socket remains live. */ }
            }
            // An established mapping that went stale can be replaced without another cold backoff.
            val until = if (established) started + 5000 else clock() + backoff * 1000L
            while (allowed() && !bond.detached && generation() == network && clock() < until) delay(1000)
            backoff = if (established || generation() != network) 5 else minOf(120, backoff * 2)
        }
    }

    private suspend fun observe(socket: DatagramSocket, network: Long): InetSocketAddress? {
        val target = if (fixture != null) InetSocketAddress("127.0.0.1", fixture) else {
            val host = InetAddress.getAllByName("stun.cloudflare.com").firstOrNull { it is Inet4Address && publicAutoIP(it) } ?: return null
            InetSocketAddress(host, 3478)
        }
        val tx = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val query = buildStunBindingRequestPacket(tx)
        val input = ByteArray(1201)
        socket.soTimeout = 300
        val started = clock()
        for (attempt in 0..4) {
            currentCoroutineContext().ensureActive()
            if (!allowed() || generation() != network || clock() - started > 1600) break
            if (attempt == 0 || attempt == 2) socket.send(DatagramPacket(query, query.size, target))
            val reply = DatagramPacket(input, input.size)
            try { socket.receive(reply) } catch (_: SocketTimeoutException) { continue }
            if (reply.socketAddress != target || reply.length > 1200) continue
            val parsed = parseStunDatagram(input.copyOf(reply.length), discovery = true) ?: continue
            if (parsed.type != STUN_TYPE_BINDING_SUCCESS || !parsed.transactionId.contentEquals(tx)) continue
            val mapped = parsed.mappedAddress ?: continue
            if (mapped.port >= 1024 && mapped.address is Inet4Address &&
                autoPeer(mapped.address.hostAddress ?: continue, emptyList(), "wan", fixture != null) != null) return mapped
        }
        return null
    }

    private suspend fun attempt(kind: String, network: Long, bond: RouteBond): Boolean {
        if (fixture != null && kind != "wan") return false
        val local = if (kind == "wan") emptyList() else interfaces()
        if (kind == "lan" && (!wifi() || local.none { it.address is Inet4Address && it.address.isSiteLocalAddress })) return false
        val bind = when {
            kind == "v6" -> local.map { it.address }.firstOrNull { it is Inet6Address && publicAutoIP(it) } ?: return false
            fixture != null -> InetAddress.getByName("127.0.0.1")
            else -> InetAddress.getByName("0.0.0.0")
        }
        DatagramSocket(InetSocketAddress(bind, 0)).use { socket ->
            val mapped = when (kind) {
                "wan" -> observe(socket, network) ?: return false
                "v6" -> InetSocketAddress(bind, socket.localPort)
                else -> null
            }
            if (network != generation() || !allowed()) return false
            val answer = exchange(buildJsonObject {
                put("kind", kind)
                if (mapped != null) {
                    put("ip", mapped.address.hostAddress?.substringBefore('%'))
                    put("port", mapped.port)
                }
            })
            val port = answer.int("port")?.takeIf { it in 1024..65535 } ?: return false
            val slot = answer.string("slot")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{22}")) } ?: return false
            val ips = if (kind == "lan") answer.array("addresses").orEmpty().take(8).mapNotNull { (it as? JsonPrimitive)?.content }
                else listOfNotNull(answer.string("ip"))
            val target = ips.firstNotNullOfOrNull { autoPeer(it, local, kind, fixture != null) } ?: return false
            if (network != generation() || !allowed()) return false
            socket.connect(target, port)
            socket.soTimeout = 300
            val prefix = "D1.$slot."
            val parts = AutoPieces()
            var serial = 0L
            val lane = BondLane("udp", AUTO_PACKET_LIMIT, retire = socket::close) { packet ->
                packet.length <= AUTO_PACKET_LIMIT && runCatching {
                    val count = (packet.length + 1023) / 1024
                    val id = ++serial
                    repeat(count) { i ->
                        val body = packet.substring(1024 * i, minOf(packet.length, 1024 * (i + 1)))
                        val bytes = "$prefix$id.$i.$count.$body".toByteArray(Charsets.US_ASCII)
                        socket.send(DatagramPacket(bytes, bytes.size))
                    }
                }.isSuccess
            }
            val buf = ByteArray(1201)
            bond.up(lane)
            try {
                while (currentCoroutineContext().isActive && generation() == network &&
                    (allowed() || bond.detached || (lane.last != 0L && keepVerified()))
                ) {
                    val now = clock()
                    val last = lane.last
                    if ((last == 0L && now - lane.born > 2700) || (last > 0 && now - last > 24000)) break
                    val reply = DatagramPacket(buf, buf.size)
                    try { socket.receive(reply) } catch (_: SocketTimeoutException) { continue }
                    catch (_: java.net.SocketException) { break }
                    if (reply.length > 1200) continue
                    val frame = String(buf, 0, reply.length, Charsets.US_ASCII)
                    if (frame.startsWith(prefix)) parts.accept(frame.drop(prefix.length), now)?.let { bond.receive(lane, it) }
                }
            } finally { bond.down(lane) }
            return lane.last != 0L
        }
    }
}
