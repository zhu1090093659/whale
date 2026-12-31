package dev.dsh.whale.core

import android.content.Context
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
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
    val kind: String, val datagramLimit: Int = 1200, val retire: (() -> Unit)? = null, val send: (String) -> Boolean,
) {
    val born = System.nanoTime() / 1_000_000
    var seenProbe = false
    val timing = BondTiming(kind == "udp")
    val last get() = timing.last
    val rtt get() = timing.rtt
    var avoid = 0L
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
) : AutoCloseable {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]) + Dispatchers.IO)
    private val primary = BondLane("primary", send = primarySend)
    private val key = SecretKeySpec(Base64.getUrlDecoder().decode(requireNotNull(offer.string("key"))).also { require(it.size == 32) }, "HmacSHA256")
    private val edges = offer.array("edges").orEmpty().take(3).mapNotNull { BondEdge.parse(it as? JsonObject, localTest) }
    private val direct = DirectTarget.parse(offer.obj("direct"), localTest)
    private val autoMode = offer.string("auto")?.takeIf { !standby && (it == "lan" || it == "all") }
    private val queue = Channel<() -> Unit>(512)
    private val lanes = mutableSetOf(primary)
    private class Pending(val raw: String, val start: Long, var lane: BondLane, var at: Long = start, var repaired: Boolean = false)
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
    private fun now() = System.nanoTime() / 1_000_000
    private fun mac(dir: String, kind: String, n: Long, data: String): String {
        val signer = Mac.getInstance("HmacSHA256").apply { init(key) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(signer.doFinal("$dir.$kind.$n.$data".toByteArray()))
    }
    private fun packet(kind: String, n: Long, data: String = ""): String =
        "W1.$kind.$n.${mac("C", kind, n, data)}.$data"
    fun start() {
        scope.launch {
            try {
                probe(primary)
                for (event in queue) event()
            } catch (error: Exception) { if (isActive) fail() }
        }
        // A full burst must not permanently stop receipts, repairs and expiry checks.
        scope.launch { while (isActive) { delay(100); queue.send(::tick) } }
        if (direct != null) directDialer?.start(scope, direct, this)
        if (automatic != null && autoMode != null) scope.launch { automatic.run(autoMode, this@RouteBond) }
        for (edge in edges) edge.start(scope, context, localTest, this)
    }
    fun up(lane: BondLane) { queue.trySend { lanes.add(lane); probe(lane) } }
    fun down(lane: BondLane) { queue.trySend { lanes.remove(lane) } }
    fun primaryLost(): Boolean {
        if (!warm) return false
        detached = true
        return queue.trySend { lanes.remove(primary); tick() }.isSuccess
    }
    fun primaryReceive(raw: String) = receive(primary, raw)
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
        if ((kind == "d") != data.isNotEmpty() || fields[3].length != 43 ||
            !MessageDigest.isEqual(fields[3].toByteArray(), mac("H", kind, n, data).toByteArray())) return
        when (kind) {
            "p" -> {
                lane.send(packet("r", n))
                if (lane !== primary && lane.last == 0L && !lane.seenProbe) { lane.seenProbe = true; probe(lane) }
            }
            "r" -> if (lane.timing.pong(n, now())) {
                if (lane !== primary) warm = true
            }
            "a" -> waiting.remove(n)?.let {
                used -= it.raw.length
                if (!it.repaired && it.lane === lane) lane.timing.receipt(it.at, now())
                report(lane.kind, lane.rtt)
            }
            "d" -> {
                if (n >= next + 256 || !data.startsWith("{")) return
                if (n >= next && n !in buffered) {
                    used += data.length
                    if (used > 24 * 1024 * 1024) return fail()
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
    private fun probe(lane: BondLane) {
        val id = ++ping
        lane.timing.sentProbe(id, now())
        lane.send(packet("p", id))
    }
    private fun best(raw: String, except: BondLane? = null): BondLane? {
        val now = now()
        if (standby && except !== primary && primary in lanes && primary.avoid <= now) return primary
        return lanes.filter { it !== except && (it === primary || it.last != 0L && now - it.last < 25000) &&
            (it.kind != "udp" || raw.length <= it.datagramLimit) && (it.kind != "tcp" || raw.length <= 65536)
        }.minByOrNull { lane ->
            (lane.rtt.takeIf { it > 0 } ?: 500L) + (if (lane.avoid > now || lane.timing.suspect(now)) 10000 else 0) +
                when (lane.kind) { "primary" -> 5; "region" -> 10; "quic" -> -2; else -> 0 }
        }
    }
    fun send(text: String): Boolean = queue.trySend {
        val n = ++outgoing
        val raw = packet("d", n, text)
        used += raw.length
        if (waiting.size >= 256 || used > 24 * 1024 * 1024) return@trySend fail()
        var lane = best(raw) ?: return@trySend fail()
        if (!lane.send(raw)) {
            lane = best(raw, lane) ?: return@trySend fail()
            if (!lane.send(raw)) return@trySend fail()
        }
        waiting[n] = Pending(raw, now(), lane)
    }.isSuccess
    private fun tick() {
        val now = now()
        val canExchange = !detached && primary in lanes && primary.last != 0L && now - primary.last <= 15_000
        lanes.removeAll { lane ->
            if (canExchange && lane.retire != null && lane.timing.suspect(now) && now - lane.last >= 12_000) {
                lane.retire.invoke()
                true
            } else (lane.kind == "udp" || lane.kind == "tcp") && now - maxOf(lane.last, lane.born) > 30_000
        }
        for (lane in lanes) if (lane.timing.probeDue(now)) probe(lane)
        warm = best("", primary) != null
        if (primary !in lanes && !warm) return fail()
        var localRepairs = 4
        for (entry in waiting.values) {
            if (now - entry.start > 12000) return fail()
            val current = entry.lane
            if (current in lanes) {
                if (now - entry.at < current.timing.repairAfter) continue
                // Repair an isolated loss on UDP once, without amplifying a burst of fragments.
                if (!entry.repaired && current.kind == "udp" && entry.raw.length <= 1024 && localRepairs > 0 &&
                    current.avoid <= now && !current.timing.suspect(now) && current.send(entry.raw)
                ) {
                    entry.at = now; entry.repaired = true; localRepairs--; continue
                }
            }
            val other = best(entry.raw, entry.lane) ?: if (now - entry.at >= 1200) best(entry.raw) else null
            if (other == null) continue
            if (other !== current) current.avoid = now + 10000
            if (other.send(entry.raw)) { entry.lane = other; entry.at = now; entry.repaired = true }
        }
    }
    override fun close() { warm = false; queue.cancel(); scope.cancel() }
}
