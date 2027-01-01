package dev.dsh.whale.core

import android.content.Context
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

internal class BondLane(
    val kind: String,
    val datagramLimit: Int = 1200,
    val lan: Boolean = false,
    val retire: (() -> Unit)? = null,
    val send: (String) -> Boolean,
) {
    val born = System.nanoTime() / 1_000_000
    var seenProbe = false
    val timing = BondTiming(kind == "udp")
    val last get() = timing.last
    val rtt get() = timing.rtt
    var avoid = 0L
    var consecutiveAvoids = 0
    var inflightBytes = 0
    var cwndBytes = RouteBond.INITIAL_UDP_CWND_BYTES
    var authRejections = 0
}

// A clean transport close can remove only the primary lane; an authenticated alternate may keep the AEAD session.
// Policy or protocol failures must still end the whole session even when a direct lane happens to be warm.
internal fun primaryCloseAllowsAlternatePath(code: Int?): Boolean = when (code) {
    null, 1000, 1001, 1012, 1013, 4001, 4002 -> true
    else -> false
}

// Serializes both directions outside the writer lock. Never re-seal an outstanding request.
internal class RouteBond(
    parent: CoroutineScope, offer: JsonObject, private val context: Context?, private val localTest: Boolean,
    private val standby: Boolean,
    private val directDialer: DirectDialer?,
    primarySend: (String) -> Boolean, private val deliver: (String) -> Unit,
    private val fail: () -> Unit, private val report: (String, Long) -> Unit,
    private val automatic: AutomaticDirect? = null,
    private val onActivity: () -> Unit = {},
    private val lowPowerMode: () -> Boolean = { false },
    private val onDiagnostic: (DirectDiagnostic) -> Unit = {},
    private val onFailureReason: (String) -> Unit = {},
    private val waitingTimeoutMs: Long = WAITING_TIMEOUT_MS,
) : AutoCloseable {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]) + Dispatchers.IO)
    private val primary = BondLane("primary", send = primarySend)
    private val key = SecretKeySpec(Base64.getUrlDecoder().decode(requireNotNull(offer.string("key"))).also { require(it.size == 32) }, "HmacSHA256")
    private val edges = offer.array("edges").orEmpty().take(3).mapNotNull { BondEdge.parse(it as? JsonObject, localTest) }
    private val direct = DirectTarget.parse(offer.obj("direct"), localTest)
    private val autoMode = offer.string("auto")?.takeIf { !standby && (it == "lan" || it == "all") }
    // Unbounded control queue avoids silent event drops during bursts; payload memory remains bounded by waiting/used limits.
    private val queue = Channel<() -> Unit>(Channel.UNLIMITED)
    private val lanes = mutableSetOf(primary)
    private class Pending(val raw: String, var start: Long, var lane: BondLane, var at: Long = start, var repaired: Boolean = false)
    private val waiting = mutableMapOf<Long, Pending>()
    private val buffered = mutableMapOf<Long, String>()
    private var used = 0
    private var outgoing = 0L
    private var next = 1L
    private var ping = 0L
    @Volatile var warm = false
        private set
    @Volatile var detached = false
        private set
    @Volatile var reliableSignalingReady = false
        private set
    @Volatile private var lastVerifiedDirectAt = 0L
    private fun now() = System.nanoTime() / 1_000_000
    fun hasRecentDirectActivity(windowMs: Long = 15_000L): Boolean {
        val stamp = lastVerifiedDirectAt
        return stamp != 0L && now() - stamp < windowMs
    }
    fun hasReliableSignalingPath(nowMs: Long = now()): Boolean = lanes.any {
        it.kind != "udp" && it.last != 0L && nowMs - it.last <= 15_000L && it.avoid <= nowMs && !it.timing.suspect(nowMs)
    }
    private fun refreshReliableSignaling(nowMs: Long = now()) {
        reliableSignalingReady = hasReliableSignalingPath(nowMs)
    }
    private fun mac(dir: String, kind: String, n: Long, data: String): String {
        val signer = Mac.getInstance("HmacSHA256").apply { init(key) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(signer.doFinal("$dir.$kind.$n.$data".toByteArray()))
    }
    private fun packet(kind: String, n: Long, data: String = ""): String =
        "W1.$kind.$n.${mac("C", kind, n, data)}.$data"
    private fun failWith(reason: String) {
        onFailureReason(reason)
        fail()
    }
    fun start() {
        scope.launch {
            try {
                probe(primary)
                for (event in queue) event()
            } catch (error: Exception) { if (isActive) failWith("loop-${error.javaClass.simpleName}") }
        }
        // Faster tick improves loss recovery and direct-path handover responsiveness.
        scope.launch { while (isActive) { delay(50); queue.send(::tick) } }
        if (direct != null) directDialer?.start(scope, direct, this)
        if (automatic != null && autoMode != null) scope.launch {
            try { automatic.run(autoMode, this@RouteBond) }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Throwable) { /* Optional discovery must never kill the process or the primary link. */ }
        }
        for (edge in edges) edge.start(scope, context, localTest, this)
    }
    fun up(lane: BondLane) { queue.trySend { lanes.add(lane); probe(lane); refreshReliableSignaling() } }
    fun down(lane: BondLane) { queue.trySend { lane.inflightBytes = 0; lanes.remove(lane); refreshReliableSignaling() } }
    fun primaryLost(): Boolean {
        if (!warm) return false
        detached = true
        return queue.trySend { primary.inflightBytes = 0; lanes.remove(primary); tick() }.isSuccess
    }
    fun primaryReceive(raw: String) = receive(primary, raw)
    fun attach(lane: BondLane) = up(lane)
    fun receive(lane: BondLane, raw: String) {
        if (raw.length <= 10 * 1024 * 1024) queue.trySend { accept(lane, raw) }
    }
    private fun accept(lane: BondLane, raw: String) {
        if (lane !in lanes) return
        val fields = raw.split('.', limit = 5)
        if (fields.size != 5 || fields[0] != "W1") return
        val kind = fields[1]
        val n = fields[2].toLongOrNull()?.takeIf { it > 0 && it.toString() == fields[2] } ?: return
        val data = fields[4]
        val valid = (kind == "d") == data.isNotEmpty() && fields[3].length == 43 &&
            MessageDigest.isEqual(fields[3].toByteArray(), mac("H", kind, n, data).toByteArray())
        if (!valid) {
            if (lane.kind == "udp") {
                lane.authRejections++
                if (lane.last == 0L || lane.authRejections >= 3) {
                    onDiagnostic(DirectDiagnostic(DirectStatusCode.AUTH_REJECTED))
                }
            }
            return
        }
        val currentNow = now()
        onActivity()
        if (lane !== primary) lastVerifiedDirectAt = currentNow
        when (kind) {
            "p" -> {
                lane.send(packet("r", n))
                if (lane !== primary && lane.last == 0L && !lane.seenProbe) { lane.seenProbe = true; probe(lane) }
            }
            "r" -> if (lane.timing.pong(n, currentNow)) {
                lane.avoid = 0L
                lane.consecutiveAvoids = 0
                if (lane !== primary) {
                    warm = true
                    if (lane.lan && lane.kind == "udp") retireRedundantWanUdp(keep = lane)
                }
                refreshReliableSignaling(currentNow)
            }
            "a" -> waiting.remove(n)?.let {
                val ackedBytes = it.raw.length
                used -= ackedBytes
                it.lane.inflightBytes = (it.lane.inflightBytes - ackedBytes).coerceAtLeast(0)
                if (!it.repaired && it.lane === lane) {
                    lane.timing.receipt(it.at, currentNow)
                    lane.avoid = 0L
                    lane.consecutiveAvoids = 0
                    if (lane.kind == "udp") {
                        lane.cwndBytes = if (lane.cwndBytes < UDP_SSTHRESH_BYTES) {
                            minOf(MAX_UDP_CWND_BYTES, lane.cwndBytes + minOf(ackedBytes, 4_096))
                        } else {
                            minOf(MAX_UDP_CWND_BYTES, lane.cwndBytes + maxOf(1_024, (ackedBytes * 1_024) / lane.cwndBytes))
                        }
                    }
                }
                if (lane.kind == "udp") onDiagnostic(DirectDiagnostic(DirectStatusCode.UDP_ACTIVE))
                report(lane.kind, lane.rtt)
                refreshReliableSignaling(currentNow)
            }
            "d" -> {
                if (n >= next + 256 || !data.startsWith("{")) return
                if (n >= next && n !in buffered) {
                    used += data.length
                    if (used > 24 * 1024 * 1024) return failWith("recv-buffer-limit")
                    buffered[n] = data
                }
                lane.send(packet("a", n))
                while (scope.isActive) {
                    val text = buffered.remove(next) ?: break
                    next++; used -= text.length; deliver(text)
                }
            }
        }
    }
    private fun retireRedundantWanUdp(keep: BondLane) {
        val obsolete = lanes.filter { it !== keep && !it.lan && it.kind == "udp" && it.retire != null }
        for (lane in obsolete) {
            lane.inflightBytes = 0
            lanes.remove(lane)
            lane.retire?.invoke()
        }
    }
    private fun probe(lane: BondLane) {
        val id = ++ping
        lane.timing.sentProbe(id, now())
        lane.send(packet("p", id))
    }
    private fun laneWeight(lane: BondLane): Long = when (lane.kind) {
        "udp" -> if (lane.lan) -25L else -15L
        "quic" -> -15L
        "webrtc" -> -20L
        "tcp" -> -10L
        "region" -> 30L
        else -> 45L
    }
    private fun best(raw: String, except: BondLane? = null): BondLane? {
        val now = now()
        if (standby && except !== primary && primary in lanes && primary.avoid <= now) return primary
        val eligible = lanes.filter { it !== except && (it === primary || it.last != 0L && now - it.last < 25000) &&
            (it.kind != "udp" || raw.length <= it.datagramLimit) && (it.kind != "tcp" || raw.length <= 65536) &&
            (it.kind != "webrtc" || raw.length <= it.datagramLimit)
        }
        val hasHealthyReliable = eligible.any {
            it.kind != "udp" && it.avoid <= now && !it.timing.suspect(now)
        }
        val splitLarge = raw.length > LARGE_UDP_SPLIT_BYTES && hasHealthyReliable
        var congestedUdp = false
        val winner = eligible.minByOrNull { lane ->
            val largeUdpPenalty = if (splitLarge && lane.kind == "udp") 2000L else 0L
            val isCongested = hasHealthyReliable && lane.kind == "udp" && lane.inflightBytes + raw.length > lane.cwndBytes
            if (isCongested) congestedUdp = true
            val congestionPenalty = if (isCongested) 2000L else 0L
            (lane.rtt.takeIf { it > 0 } ?: 500L) +
                (if (lane.avoid > now || lane.timing.suspect(now)) 10000L else 0L) +
                largeUdpPenalty + congestionPenalty + laneWeight(lane)
        }
        if (congestedUdp && winner != null && winner.kind != "udp") {
            onDiagnostic(DirectDiagnostic(DirectStatusCode.UDP_CONGESTED))
        }
        return winner
    }
    fun send(text: String): Boolean = queue.trySend {
        val n = ++outgoing
        val raw = packet("d", n, text)
        used += raw.length
        if (waiting.size >= 256 || used > 24 * 1024 * 1024) return@trySend failWith("send-buffer-limit")
        var lane = best(raw) ?: return@trySend failWith("no-send-lane")
        if (!lane.send(raw)) {
            lane = best(raw, lane) ?: return@trySend failWith("no-send-lane")
            if (!lane.send(raw)) return@trySend failWith("no-send-lane")
        }
        lane.inflightBytes += raw.length
        waiting[n] = Pending(raw, now(), lane)
    }.isSuccess
    private fun tick() {
        val now = now()
        val canExchange = hasReliableSignalingPath(now)
        lanes.removeAll { lane ->
            if (lane.kind == "webrtc" && now - maxOf(lane.last, lane.born) > 45_000) {
                lane.inflightBytes = 0
                lane.retire?.invoke()
                true
            } else if (canExchange && lane.retire != null && lane.timing.suspect(now) && now - lane.last >= 12_000) {
                lane.inflightBytes = 0
                onDiagnostic(DirectDiagnostic(DirectStatusCode.MAPPING_EXPIRED))
                lane.retire.invoke()
                true
            } else if ((lane.kind == "udp" || lane.kind == "tcp") && now - maxOf(lane.last, lane.born) > 30_000) {
                lane.inflightBytes = 0
                if (lane.kind == "udp" && lane.last != 0L) {
                    onDiagnostic(DirectDiagnostic(DirectStatusCode.MAPPING_EXPIRED))
                }
                true
            } else false
        }
        refreshReliableSignaling(now)
        val lowPower = lowPowerMode()
        for (lane in lanes) if (lane.timing.probeDue(now, lowPower)) probe(lane)
        warm = best("", primary) != null
        if (primary !in lanes && !warm) return failWith("no-live-lane")
        var localRepairs = 4
        var localRepairBytes = LOCAL_REPAIR_BYTE_BUDGET
        for (entry in waiting.values) {
            if (now - entry.start > waitingTimeoutMs) {
                // A delayed receipt is congestion, not session death: a multi-megabyte frame can
                // hold the same ordered socket ahead of this acknowledgement. Move only the
                // already sealed W1 packet to primary when possible; otherwise keep retrying it.
                val fallback = primary.takeIf { it in lanes && it !== entry.lane }
                if (fallback != null && fallback.send(entry.raw)) {
                    val previous = entry.lane
                    if (previous in lanes) {
                        previous.inflightBytes = (previous.inflightBytes - entry.raw.length).coerceAtLeast(0)
                        previous.avoid = now + AVOID_BACKOFF_MS[previous.consecutiveAvoids.coerceIn(0, AVOID_BACKOFF_MS.lastIndex)]
                        previous.consecutiveAvoids = minOf(AVOID_BACKOFF_MS.lastIndex, previous.consecutiveAvoids + 1)
                    }
                    fallback.inflightBytes += entry.raw.length
                    entry.lane = fallback
                    entry.at = now
                    entry.start = now
                    entry.repaired = true
                    continue
                }
                entry.start = now
            }
            val current = entry.lane
            if (current in lanes) {
                if (now - entry.at < current.timing.repairAfter) continue
                // Repair isolated losses on healthy UDP up to 8 KiB with a per-tick byte cap.
                if (!entry.repaired && current.kind == "udp" && entry.raw.length <= LOCAL_REPAIR_PACKET_LIMIT &&
                    localRepairs > 0 && localRepairBytes >= entry.raw.length &&
                    current.avoid <= now && !current.timing.suspect(now) && current.send(entry.raw)
                ) {
                    current.cwndBytes = maxOf(MIN_UDP_CWND_BYTES, current.cwndBytes / 2)
                    entry.at = now; entry.repaired = true; localRepairs--; localRepairBytes -= entry.raw.length; continue
                }
            }
            val other = best(entry.raw, entry.lane) ?: if (now - entry.at >= 1200) best(entry.raw) else null
            if (other == null) continue
            if (other !== current) {
                if (current.kind == "udp") current.cwndBytes = maxOf(MIN_UDP_CWND_BYTES, current.cwndBytes / 2)
                val backoff = AVOID_BACKOFF_MS[current.consecutiveAvoids.coerceIn(0, AVOID_BACKOFF_MS.lastIndex)]
                current.consecutiveAvoids = minOf(AVOID_BACKOFF_MS.lastIndex, current.consecutiveAvoids + 1)
                current.avoid = now + backoff
                refreshReliableSignaling(now)
            }
            if (other.send(entry.raw)) {
                if (other !== current) {
                    current.inflightBytes = (current.inflightBytes - entry.raw.length).coerceAtLeast(0)
                    other.inflightBytes += entry.raw.length
                }
                if (other !== current) entry.start = now
                entry.lane = other; entry.at = now; itemRepaired(entry)
            }
        }
    }
    private fun itemRepaired(entry: Pending) {
        entry.repaired = true
    }
    internal suspend fun flushForTest() {
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        queue.send { done.complete(Unit) }
        done.await()
    }
    override fun close() { warm = false; reliableSignalingReady = false; queue.cancel(); scope.cancel() }

    companion object {
        const val LARGE_UDP_SPLIT_BYTES = 12_288
        const val LOCAL_REPAIR_PACKET_LIMIT = 8_192
        const val LOCAL_REPAIR_BYTE_BUDGET = 16_384
        const val WAITING_TIMEOUT_MS = 15_000L
        const val MIN_UDP_CWND_BYTES = 8 * 1024
        const val INITIAL_UDP_CWND_BYTES = 24 * 1024
        const val UDP_SSTHRESH_BYTES = 64 * 1024
        const val MAX_UDP_CWND_BYTES = 128 * 1024
        val AVOID_BACKOFF_MS = longArrayOf(1_500L, 3_000L, 6_000L, 10_000L)

        fun hasAlternatePaths(
            offer: JsonObject,
            localTest: Boolean,
            standby: Boolean,
            directDialer: DirectDialer?,
            allowAuto: Boolean,
            allowWebRtc: Boolean = false,
        ): Boolean {
            val hasEdges = offer.array("edges").orEmpty().take(3).any { BondEdge.parse(it as? JsonObject, localTest) != null }
            val hasDirect = directDialer != null && DirectTarget.parse(offer.obj("direct"), localTest) != null
            val auto = offer.string("auto")
            val hasAuto = allowAuto && !standby && (auto == "lan" || auto == "all")
            val hasWebRtc = allowWebRtc && offer["webrtc"]?.toString() == "true"
            return hasEdges || hasDirect || hasAuto || hasWebRtc
        }
    }
}
