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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val AUTO_PACKET_LIMIT = 64 * 1024
internal const val AUTO_SOCKET_BUFFER_BYTES = 262_144
internal val DEFAULT_STUN_SERVERS: List<Pair<String, Int>> = listOf(
    "stun.cloudflare.com" to 3478,
    "stun.l.google.com" to 19302,
    "stun1.l.google.com" to 19302,
    "stun.miwifi.com" to 3478,
    "stun.chat.bilibili.com" to 3478,
    "stun.hitv.com" to 3478,
    "stun.douyucdn.cn" to 18000,
    "stun.nextcloud.com" to 443,
    "stun.voip.blackberry.com" to 3478,
    "stun.hot-chilli.net" to 3478,
    "stun.voipbuster.com" to 3478,
    "stun.sipnet.net" to 3478,
)
private val AUTO_BACKOFF_SECONDS = intArrayOf(3, 6, 12, 24, 45, 60)
private val WAN_SYMMETRIC_BACKOFF_SECONDS = intArrayOf(60, 180, 300)

internal fun chooseNatMappedEndpoint(samples: List<InetSocketAddress>): InetSocketAddress? {
    val classified = classifyNatMapping(samples)
    if (classified.endpoint != null) return classified.endpoint
    return samples.lastOrNull()
}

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

private data class StunObservationResult(
    val mapped: InetSocketAddress?,
    val behavior: NatMappingBehavior,
    val failureCode: DirectStatusCode? = null,
)

private data class AttemptResult(
    val established: Boolean,
    val failureCode: DirectStatusCode? = null,
    val natBehavior: NatMappingBehavior = NatMappingBehavior.UNKNOWN,
)

internal class AutomaticDirect(
    private val fixture: Int?,
    private val allowed: () -> Boolean,
    private val keepVerified: () -> Boolean,
    private val wifi: () -> Boolean,
    private val generation: () -> Long,
    private val exchange: suspend (JsonObject) -> JsonObject,
    private val relayStunHost: String? = null,
    private val customStunServers: () -> List<StunEndpoint> = { emptyList() },
    private val lowPowerMode: () -> Boolean = { false },
    private val onDiagnostic: (DirectDiagnostic) -> Unit = {},
) {
    private val dnsCache = StunDnsCache()
    private var wanSuppressNetwork = Long.MIN_VALUE
    private var wanSuppressUntilMs = 0L
    private var wanSymmetricStrikes = 0
    private var wanFailureStreak = 0
    private var lastNatBehavior = NatMappingBehavior.UNKNOWN

    private fun clock() = System.nanoTime() / 1_000_000
    private fun interfaces() = NetworkInterface.getNetworkInterfaces().toList().filter {
        it.isUp && !it.isLoopback && !it.isPointToPoint && !it.isVirtual
    }.flatMap { it.interfaceAddresses }

    private fun resetWanState(network: Long) {
        if (wanSuppressNetwork != network) {
            wanSuppressNetwork = network
            wanSuppressUntilMs = 0L
            wanSymmetricStrikes = 0
            wanFailureStreak = 0
            lastNatBehavior = NatMappingBehavior.UNKNOWN
            dnsCache.clear()
        }
    }

    private fun suppressWan(nowMs: Long) {
        val backoffSec = WAN_SYMMETRIC_BACKOFF_SECONDS[wanSymmetricStrikes.coerceIn(0, WAN_SYMMETRIC_BACKOFF_SECONDS.lastIndex)]
        wanSuppressUntilMs = nowMs + backoffSec * 1000L
        wanSymmetricStrikes = minOf(WAN_SYMMETRIC_BACKOFF_SECONDS.lastIndex, wanSymmetricStrikes + 1)
    }

    suspend fun run(mode: String, bond: RouteBond) {
        var attemptIndex = 0
        while (currentCoroutineContext().isActive && (!bond.detached || bond.reliableSignalingReady)) {
            if (!allowed()) { attemptIndex = 0; delay(500); continue }
            if (fixture == null && lowPowerMode()) {
                onDiagnostic(DirectDiagnostic(DirectStatusCode.LOW_POWER_PAUSED, lastNatBehavior))
                delay(1000)
                continue
            }
            val network = generation()
            resetWanState(network)
            val started = clock()
            onDiagnostic(DirectDiagnostic(DirectStatusCode.PROBING, lastNatBehavior))
            val outcome = if (fixture != null || mode == "lan") {
                // mode == "lan" (DSH_REMOTE_AUTO_DIRECT=lan) must never probe external STUN, even with a loopback fixture.
                val kind = if (mode == "lan") "lan" else "wan"
                try { attempt(kind, network, bond) }
                catch (cancel: CancellationException) { currentCoroutineContext().ensureActive(); AttemptResult(false) }
                catch (_: Exception) { AttemptResult(false, DirectStatusCode.PROBE_TIMEOUT) }
            } else {
                attemptParallel(network, bond)
            }
            val established = outcome.established
            if (!established && outcome.failureCode != null) {
                val behavior = if (outcome.natBehavior != NatMappingBehavior.UNKNOWN) outcome.natBehavior else lastNatBehavior
                onDiagnostic(DirectDiagnostic(outcome.failureCode, behavior))
            }
            // An established mapping that went stale can be replaced without another cold backoff.
            val waitSeconds = AUTO_BACKOFF_SECONDS[attemptIndex.coerceIn(0, AUTO_BACKOFF_SECONDS.lastIndex)]
            val until = if (established) started + 5000 else clock() + waitSeconds * 1000L
            while (allowed() && (!bond.detached || bond.reliableSignalingReady) && generation() == network && clock() < until) delay(200)
            attemptIndex = if (established || generation() != network) 0 else minOf(AUTO_BACKOFF_SECONDS.lastIndex, attemptIndex + 1)
        }
    }

    private suspend fun attemptParallel(network: Long, bond: RouteBond): AttemptResult = coroutineScope {
        val local = interfaces()
        val hasLan = wifi() && local.any { it.address is Inet4Address && it.address.isSiteLocalAddress }
        val hasV6 = local.any { it.address is Inet6Address && publicAutoIP(it.address) }
        val lanConfirmed = CompletableDeferred<Unit>()
        val anyEstablished = AtomicBoolean(false)
        val wanOutcome = AtomicReference<AttemptResult?>(null)
        val lanOutcome = AtomicReference<AttemptResult?>(null)
        val v6Outcome = AtomicReference<AttemptResult?>(null)
        val jobs = mutableListOf<kotlinx.coroutines.Job>()
        val v6Job: kotlinx.coroutines.Job?
        val wanJob: kotlinx.coroutines.Job?
        val lanJob = if (hasLan) {
            launch {
                val result = try {
                    attempt("lan", network, bond, onConfirmed = { lanConfirmed.complete(Unit) })
                } catch (cancel: CancellationException) {
                    currentCoroutineContext().ensureActive(); AttemptResult(false)
                } catch (_: Exception) { AttemptResult(false, DirectStatusCode.PROBE_TIMEOUT) }
                lanOutcome.set(result)
                if (result.established) anyEstablished.set(true)
            }.also(jobs::add)
        } else null
        v6Job = if (hasV6) {
            launch {
                if (hasLan && withTimeoutOrNull(150L) { lanConfirmed.await() } != null) return@launch
                delay(30L)
                if (lanConfirmed.isCompleted) return@launch
                val result = try { attempt("v6", network, bond) }
                catch (cancel: CancellationException) {
                    currentCoroutineContext().ensureActive(); AttemptResult(false)
                } catch (_: Exception) { AttemptResult(false, DirectStatusCode.PROBE_TIMEOUT) }
                v6Outcome.set(result)
                if (result.established) anyEstablished.set(true)
            }.also(jobs::add)
        } else null
        val wanSuppressed = clock() < wanSuppressUntilMs
        wanJob = if (wanSuppressed) {
            wanOutcome.set(AttemptResult(false, DirectStatusCode.SYMMETRIC_NAT_BACKOFF, lastNatBehavior))
            null
        } else {
            launch {
                val result = try {
                    attempt("wan", network, bond, lanGate = if (hasLan) lanConfirmed else null)
                } catch (cancel: CancellationException) {
                    currentCoroutineContext().ensureActive(); AttemptResult(false)
                } catch (_: Exception) { AttemptResult(false, DirectStatusCode.PROBE_TIMEOUT) }
                if (result.natBehavior != NatMappingBehavior.UNKNOWN) lastNatBehavior = result.natBehavior
                if (result.established) {
                    wanFailureStreak = 0
                    wanSymmetricStrikes = 0
                    wanSuppressUntilMs = 0L
                    anyEstablished.set(true)
                } else if (result.natBehavior == NatMappingBehavior.RANDOM_SYMMETRIC) {
                    suppressWan(clock())
                } else if (result.failureCode == DirectStatusCode.PROBE_TIMEOUT || result.failureCode == DirectStatusCode.UDP_SEND_FAILED) {
                    wanFailureStreak += 1
                    if (wanFailureStreak >= 3) {
                        wanFailureStreak = 0
                        suppressWan(clock())
                    }
                }
                wanOutcome.set(result)
            }.also(jobs::add)
        }
        if (lanJob != null) {
            launch {
                lanConfirmed.await()
                v6Job?.cancel()
                wanJob?.cancel()
            }
        }
        jobs.forEach { it.join() }
        if (anyEstablished.get()) return@coroutineScope AttemptResult(true, natBehavior = lastNatBehavior)
        val wan = wanOutcome.get()
        val lan = lanOutcome.get()
        val v6 = v6Outcome.get()
        val bestCode = wan?.failureCode
            ?: lan?.failureCode
            ?: v6?.failureCode
            ?: when {
                !hasLan -> DirectStatusCode.NO_LAN_CANDIDATE
                !hasV6 -> DirectStatusCode.NO_PUBLIC_IPV6
                else -> DirectStatusCode.PROBE_TIMEOUT
            }
        AttemptResult(false, bestCode, wan?.natBehavior ?: lastNatBehavior)
    }

    private suspend fun resolveStunTargets(network: Long): List<InetSocketAddress> {
        if (fixture != null) return listOf(InetSocketAddress("127.0.0.1", fixture))
        val candidates = buildList {
            for (custom in customStunServers()) add(custom.host to custom.port)
            relayStunHost?.takeIf { it.isNotBlank() && !isLoopbackHost(it) }?.let { add(it to 3478) }
            addAll(DEFAULT_STUN_SERVERS)
        }.distinctBy { "${it.first.lowercase()}:${it.second}" }
        val nowMs = clock()
        return coroutineScope {
            candidates.map { (host, port) ->
                async(Dispatchers.IO) {
                    dnsCache.get(network, host, nowMs)?.let { return@async InetSocketAddress(it, port) }
                    withTimeoutOrNull(1200L) {
                        runCatching {
                            InetAddress.getAllByName(host)
                                .firstOrNull { it is Inet4Address && publicAutoIP(it) }
                                ?.also { dnsCache.put(network, host, it, clock()) }
                                ?.let { InetSocketAddress(it, port) }
                        }.getOrNull()
                    }
                }
            }.awaitAll().filterNotNull().distinctBy { it.address.hostAddress }.take(12)
        }
    }

    private suspend fun observe(socket: DatagramSocket, network: Long): StunObservationResult {
        val targets = resolveStunTargets(network)
        if (targets.isEmpty()) {
            return StunObservationResult(null, NatMappingBehavior.UNKNOWN, DirectStatusCode.STUN_DNS_FAILED)
        }
        val pendingByTx = HashMap<InetSocketAddress, ByteArray>(targets.size)
        val packetsByTarget = HashMap<InetSocketAddress, DatagramPacket>(targets.size)
        val random = SecureRandom()
        for (target in targets) {
            val tx = ByteArray(12).also(random::nextBytes)
            val query = buildStunBindingRequestPacket(tx)
            pendingByTx[target] = tx
            packetsByTarget[target] = DatagramPacket(query, query.size, target)
        }
        val samples = ArrayList<InetSocketAddress>(2)
        val seenTargets = HashSet<InetSocketAddress>()
        val input = ByteArray(1201)
        socket.soTimeout = 150
        val started = clock()
        var firstSampleAt = 0L
        var resent1 = false
        var resent2 = false
        var sentCount = 0
        var sawUnroutable = false
        for (packet in packetsByTarget.values) {
            currentCoroutineContext().ensureActive()
            if (!allowed() || generation() != network) {
                return StunObservationResult(null, NatMappingBehavior.UNKNOWN, DirectStatusCode.STUN_TIMEOUT)
            }
            if (runCatching { socket.send(packet) }.isSuccess) sentCount++
        }
        if (sentCount == 0) {
            return StunObservationResult(null, NatMappingBehavior.UNKNOWN, DirectStatusCode.UDP_SEND_FAILED)
        }
        val maxWaitMs = if (fixture != null) 1600L else 2400L
        while (currentCoroutineContext().isActive && allowed() && generation() == network) {
            val now = clock()
            if (now - started > maxWaitMs) break
            if (firstSampleAt != 0L && now - firstSampleAt >= 200L) break
            if (!resent1 && now - started >= 300L) {
                resent1 = true
                for ((target, packet) in packetsByTarget) {
                    if (target !in seenTargets) runCatching { socket.send(packet) }
                }
            }
            if (!resent2 && now - started >= 900L) {
                resent2 = true
                for ((target, packet) in packetsByTarget) {
                    if (target !in seenTargets) runCatching { socket.send(packet) }
                }
            }
            val reply = DatagramPacket(input, input.size)
            try { socket.receive(reply) } catch (_: SocketTimeoutException) { continue }
            val source = reply.socketAddress as? InetSocketAddress ?: continue
            val expectedTx = pendingByTx[source] ?: continue
            if (source in seenTargets || reply.length > 1200) continue
            val parsed = parseStunDatagram(input.copyOf(reply.length), discovery = true) ?: continue
            if (parsed.type != STUN_TYPE_BINDING_SUCCESS || !parsed.transactionId.contentEquals(expectedTx)) continue
            val mapped = parsed.mappedAddress ?: continue
            val validPublic = mapped.port >= 1024 && mapped.address is Inet4Address &&
                autoPeer(mapped.address.hostAddress ?: "", emptyList(), "wan", fixture != null) != null
            if (!validPublic) {
                sawUnroutable = true
                continue
            }
            seenTargets.add(source)
            samples.add(mapped)
            if (fixture != null || samples.size >= 2) break
            firstSampleAt = clock()
        }
        if (samples.isEmpty()) {
            val code = if (sawUnroutable) DirectStatusCode.STUN_UNROUTABLE else DirectStatusCode.STUN_TIMEOUT
            return StunObservationResult(null, NatMappingBehavior.UNKNOWN, code)
        }
        val classified = classifyNatMapping(samples)
        if (classified.behavior == NatMappingBehavior.RANDOM_SYMMETRIC) {
            return StunObservationResult(null, NatMappingBehavior.RANDOM_SYMMETRIC, DirectStatusCode.SYMMETRIC_NAT_BACKOFF)
        }
        return StunObservationResult(classified.endpoint, classified.behavior, null)
    }

    private suspend fun attempt(
        kind: String,
        network: Long,
        bond: RouteBond,
        lanGate: CompletableDeferred<Unit>? = null,
        onConfirmed: (() -> Unit)? = null,
    ): AttemptResult {
        if (fixture != null && kind != "wan") return AttemptResult(false)
        val local = if (kind == "wan") emptyList() else interfaces()
        if (kind == "lan" && (!wifi() || local.none { it.address is Inet4Address && it.address.isSiteLocalAddress })) {
            return AttemptResult(false, DirectStatusCode.NO_LAN_CANDIDATE)
        }
        val bind = when {
            kind == "v6" -> local.map { it.address }.firstOrNull { it is Inet6Address && publicAutoIP(it) }
                ?: return AttemptResult(false, DirectStatusCode.NO_PUBLIC_IPV6)
            fixture != null -> InetAddress.getByName("127.0.0.1")
            else -> InetAddress.getByName("0.0.0.0")
        }
        DatagramSocket(InetSocketAddress(bind, 0)).use { socket ->
            runCatching { socket.receiveBufferSize = AUTO_SOCKET_BUFFER_BYTES }
            runCatching { socket.sendBufferSize = AUTO_SOCKET_BUFFER_BYTES }
            var natBehavior = NatMappingBehavior.UNKNOWN
            val mapped = when (kind) {
                "wan" -> {
                    val obs = observe(socket, network)
                    natBehavior = obs.behavior
                    obs.mapped ?: return AttemptResult(false, obs.failureCode, obs.behavior)
                }
                "v6" -> InetSocketAddress(bind, socket.localPort)
                else -> null
            }
            if (lanGate != null) {
                if (withTimeoutOrNull(150L) { lanGate.await() } != null) {
                    return AttemptResult(false, null, natBehavior)
                }
            }
            if (network != generation() || !allowed()) return AttemptResult(false, null, natBehavior)
            val answer = try {
                exchange(buildJsonObject {
                    put("kind", kind)
                    if (mapped != null) {
                        put("ip", mapped.address.hostAddress?.substringBefore('%'))
                        put("port", mapped.port)
                    }
                })
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return AttemptResult(false, DirectStatusCode.EXCHANGE_FAILED, natBehavior)
            }
            val port = answer.int("port")?.takeIf { it in 1024..65535 }
                ?: return AttemptResult(false, DirectStatusCode.EXCHANGE_FAILED, natBehavior)
            val slot = answer.string("slot")?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{22}")) }
                ?: return AttemptResult(false, DirectStatusCode.EXCHANGE_FAILED, natBehavior)
            val ips = if (kind == "lan") answer.array("addresses").orEmpty().take(8).mapNotNull { (it as? JsonPrimitive)?.content }
                else listOfNotNull(answer.string("ip"))
            val target = ips.firstNotNullOfOrNull { autoPeer(it, local, kind, fixture != null) }
                ?: return AttemptResult(false, if (kind == "lan") DirectStatusCode.NO_LAN_CANDIDATE else DirectStatusCode.STUN_UNROUTABLE, natBehavior)
            if (network != generation() || !allowed()) return AttemptResult(false, null, natBehavior)
            socket.soTimeout = 150
            val targetAddress = InetSocketAddress(target, port)
            val prefix = "D1.$slot."
            val parts = AutoPieces()
            var serial = 0L
            val outbound = Channel<String>(256)
            val sendAttempted = AtomicBoolean(false)
            val sendSucceeded = AtomicBoolean(false)
            val lane = BondLane(
                kind = "udp",
                datagramLimit = AUTO_PACKET_LIMIT,
                lan = kind == "lan",
                retire = { outbound.close(); runCatching { socket.close() } },
            ) { packet ->
                packet.length <= AUTO_PACKET_LIMIT && outbound.trySend(packet).isSuccess
            }
            val buf = ByteArray(1201)
            val notified = AtomicBoolean(false)
            var expired = false
            coroutineScope {
                val sender = launch(Dispatchers.IO) {
                    for (packet in outbound) {
                        sendAttempted.set(true)
                        val sent = runCatching {
                            val count = (packet.length + 1023) / 1024
                            val id = ++serial
                            for (i in 0 until count) {
                                val body = packet.substring(1024 * i, minOf(packet.length, 1024 * (i + 1)))
                                val bytes = "$prefix$id.$i.$count.$body".toByteArray(Charsets.US_ASCII)
                                socket.send(DatagramPacket(bytes, bytes.size, targetAddress))
                                // Gentle pacing for multi-fragment packets avoids overflowing Wi-Fi/router UDP queues.
                                if (count > 4 && (i and 3) == 3 && i + 1 < count) {
                                    delay(1)
                                }
                            }
                        }
                        if (sent.isSuccess) sendSucceeded.set(true)
                        if (sent.isFailure) {
                            outbound.close()
                            runCatching { socket.close() }
                            break
                        }
                    }
                }
                bond.up(lane)
                try {
                    while (currentCoroutineContext().isActive && generation() == network &&
                        (allowed() || bond.detached || (lane.last != 0L && keepVerified()))
                    ) {
                        val now = clock()
                        val last = lane.last
                        if (last > 0L && notified.compareAndSet(false, true)) onConfirmed?.invoke()
                        if (last == 0L && now - lane.born > 2700) break
                        if (last > 0 && now - last > 24000) { expired = true; break }
                        val reply = DatagramPacket(buf, buf.size)
                        try { socket.receive(reply) } catch (_: SocketTimeoutException) { continue }
                        catch (_: java.net.SocketException) { break }
                        if (reply.address != target || reply.port != port || reply.length > 1200) continue
                        val frame = String(buf, 0, reply.length, Charsets.US_ASCII)
                        if (frame.startsWith(prefix)) parts.accept(frame.drop(prefix.length), now)?.let { bond.receive(lane, it) }
                    }
                } finally {
                    outbound.close()
                    sender.cancel()
                    bond.down(lane)
                }
            }
            if (lane.last != 0L) {
                if (expired) onDiagnostic(DirectDiagnostic(DirectStatusCode.MAPPING_EXPIRED, natBehavior))
                return AttemptResult(true, natBehavior = natBehavior)
            }
            val code = if (sendAttempted.get() && !sendSucceeded.get()) DirectStatusCode.UDP_SEND_FAILED else DirectStatusCode.PROBE_TIMEOUT
            return AttemptResult(false, code, natBehavior)
        }
    }
}
