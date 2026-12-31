package dev.dsh.whale.core

import kotlin.math.abs

/** Owned by one bond lane. Only the socket reader also observes the last proof of a round trip. */
internal class BondTiming(private val udp: Boolean) {
    private val probes = ArrayDeque<Pair<Long, Long>>()
    private var deviation = 0L
    @Volatile var last = 0L
        private set
    var rtt = 0L
        private set

    val repairAfter: Long get() = if (udp) (rtt + maxOf(100L, 4 * deviation)).coerceIn(250L, 1500L)
        else maxOf(250L, 3 * rtt)

    fun sentProbe(id: Long, now: Long) {
        if (!udp) probes.clear()
        if (probes.size == 4) probes.removeFirst()
        probes.addLast(id to now)
    }

    fun probeDue(now: Long): Boolean {
        val interval = when {
            !udp -> if (last == 0L) 1000L else 10_000L
            last == 0L -> if (probes.size < 4) 400L else 1000L
            probes.isEmpty() -> 8000L
            probes.size < 3 -> maxOf(1000L, repairAfter)
            else -> 3000L
        }
        return now - (probes.lastOrNull()?.second ?: last) >= interval
    }

    fun suspect(now: Long) = udp && last != 0L && probes.size >= 3 &&
        now - probes[2].second >= maxOf(1000L, repairAfter)

    fun pong(id: Long, now: Long): Boolean {
        val sent = probes.firstOrNull { it.first == id }?.second ?: return false
        return confirm(sent, now)
    }

    // A receipt must not bootstrap a path. Call only for an unrepaired packet on its original lane.
    fun receipt(sent: Long, now: Long) = udp && last != 0L && confirm(sent, now)

    private fun confirm(sent: Long, now: Long): Boolean {
        val elapsed = now - sent
        if (elapsed < 0 || (udp && elapsed > 3000)) return false
        val sample = maxOf(1L, elapsed)
        if (!udp || rtt == 0L) {
            rtt = sample
            deviation = sample / 2
        } else {
            deviation = (3 * deviation + abs(rtt - sample) + 2) / 4
            rtt = (7 * rtt + sample + 4) / 8
        }
        probes.clear()
        last = now
        return true
    }
}
