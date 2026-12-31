package dev.dsh.whale.core

import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteBondStabilityTest {
    private val keyBytes = ByteArray(32) { 7 }
    private val keySpec = SecretKeySpec(keyBytes, "HmacSHA256")
    private val offer = buildJsonObject {
        put("key", Base64.getUrlEncoder().withoutPadding().encodeToString(keyBytes))
    }

    private fun hostPacket(kind: String, n: Long, body: String = ""): String {
        val signer = Mac.getInstance("HmacSHA256").apply { init(keySpec) }
        val tag = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.doFinal("H.$kind.$n.$body".toByteArray()))
        return "W1.$kind.$n.$tag.$body"
    }

    private fun pingIdOf(raw: String): Long = raw.split('.', limit = 5)[2].toLong()

    private suspend fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            delay(10)
        }
        assertTrue("condition not met within ${timeoutMs}ms", predicate())
    }

    @Test fun verifiedInboundW1RefreshesActivityWhileForgedFrameDoesNot() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val activityCount = AtomicInteger()
        val lastPrimaryPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw ->
                if (raw.startsWith("W1.p.")) lastPrimaryPing.set(pingIdOf(raw))
                true
            },
            deliver = {}, fail = {}, report = { _, _ -> },
            onActivity = { activityCount.incrementAndGet() },
        )
        try {
            bond.start()
            waitUntil { lastPrimaryPing.get() > 0L }
            bond.primaryReceive("W1.r.${lastPrimaryPing.get()}.${"A".repeat(43)}.")
            delay(80)
            assertEquals(0, activityCount.get())
            bond.primaryReceive(hostPacket("r", lastPrimaryPing.get()))
            waitUntil { activityCount.get() >= 1 }
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun directUdpBeatsSlightlyFasterPrimaryAndSplitsLargeFramesWhenReliableExists() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val primarySends = mutableListOf<String>()
        val udpSends = mutableListOf<String>()
        val lastPrimaryPing = java.util.concurrent.atomic.AtomicLong()
        val lastUdpPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw ->
                if (raw.startsWith("W1.p.")) lastPrimaryPing.set(pingIdOf(raw))
                if (raw.startsWith("W1.d.")) synchronized(primarySends) { primarySends.add(raw) }
                true
            },
            deliver = {}, fail = {}, report = { _, _ -> },
        )
        val udpLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = true) { raw ->
            if (raw.startsWith("W1.p.")) lastUdpPing.set(pingIdOf(raw))
            if (raw.startsWith("W1.d.")) synchronized(udpSends) { udpSends.add(raw) }
            true
        }
        try {
            bond.start()
            waitUntil { lastPrimaryPing.get() > 0L }
            bond.receive(BondLane("primary", send = { true }), hostPacket("r", 9999)) // ignored
            bond.primaryReceive(hostPacket("r", lastPrimaryPing.get()))
            bond.up(udpLane)
            waitUntil { lastUdpPing.get() > 0L }
            delay(20)
            bond.receive(udpLane, hostPacket("r", lastUdpPing.get()))
            waitUntil { bond.warm && bond.hasRecentDirectActivity() }

            // Small frame prefers LAN UDP even with similar/slightly higher RTT.
            assertTrue(bond.send("{\"small\":true}"))
            waitUntil { synchronized(udpSends) { udpSends.size == 1 } }
            assertEquals(0, synchronized(primarySends) { primarySends.size })

            // Frame > 12 KiB routes over healthy reliable primary instead of heavy UDP fragmentation.
            val largePayload = "{\"big\":\"" + "x".repeat(13_000) + "\"}"
            assertTrue(bond.send(largePayload))
            waitUntil { synchronized(primarySends) { primarySends.size == 1 } }
            assertEquals(1, synchronized(udpSends) { udpSends.size })
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun lanUdpConfirmationRetiresRedundantWanUdpLane() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wanRetired = AtomicBoolean(false)
        val wanPing = java.util.concurrent.atomic.AtomicLong()
        val lanPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { true }, deliver = {}, fail = {}, report = { _, _ -> },
        )
        val wanLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = false,
            retire = { wanRetired.set(true) }) { raw ->
            if (raw.startsWith("W1.p.")) wanPing.set(pingIdOf(raw))
            true
        }
        val lanLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = true) { raw ->
            if (raw.startsWith("W1.p.")) lanPing.set(pingIdOf(raw))
            true
        }
        try {
            bond.start()
            bond.up(wanLane)
            waitUntil { wanPing.get() > 0L }
            bond.receive(wanLane, hostPacket("r", wanPing.get()))
            bond.up(lanLane)
            waitUntil { lanPing.get() > 0L }
            bond.receive(lanLane, hostPacket("r", lanPing.get()))
            waitUntil { wanRetired.get() }
            assertTrue(wanRetired.get())
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun burstOver512InboundFramesNeverDropsControlOrDisconnects() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val delivered = AtomicInteger()
        val failed = AtomicBoolean(false)
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { true },
            deliver = { delivered.incrementAndGet() },
            fail = { failed.set(true) },
            report = { _, _ -> },
        )
        try {
            bond.start()
            for (seq in 1L..600L) {
                bond.primaryReceive(hostPacket("d", seq, "{\"seq\":$seq}"))
            }
            waitUntil(timeoutMs = 3_000L) { delivered.get() == 600 }
            assertEquals(false, failed.get())
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun udpCongestionControlGrowsOnAckSplitsToReliableAndNeverBlocksWhenAlone() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val primarySends = mutableListOf<String>()
        val udpSends = mutableListOf<String>()
        val diagnostics = java.util.concurrent.CopyOnWriteArrayList<DirectDiagnostic>()
        val lastPrimaryPing = java.util.concurrent.atomic.AtomicLong()
        val lastUdpPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw ->
                if (raw.startsWith("W1.p.")) lastPrimaryPing.set(pingIdOf(raw))
                if (raw.startsWith("W1.d.")) synchronized(primarySends) { primarySends.add(raw) }
                true
            },
            deliver = {}, fail = {}, report = { _, _ -> },
            onDiagnostic = { diagnostics.add(it) },
        )
        val udpLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = true) { raw ->
            if (raw.startsWith("W1.p.")) lastUdpPing.set(pingIdOf(raw))
            if (raw.startsWith("W1.d.")) synchronized(udpSends) { udpSends.add(raw) }
            true
        }
        try {
            bond.start()
            waitUntil { lastPrimaryPing.get() > 0L }
            bond.primaryReceive(hostPacket("r", lastPrimaryPing.get()))
            bond.up(udpLane)
            waitUntil { lastUdpPing.get() > 0L }
            bond.receive(udpLane, hostPacket("r", lastUdpPing.get()))
            waitUntil { bond.warm }

            // Repeated forged UDP frames report AUTH_REJECTED even after the lane is warm.
            repeat(3) { bond.receive(udpLane, "W1.r.1.${"A".repeat(43)}.") }
            waitUntil { diagnostics.any { it.code == DirectStatusCode.AUTH_REJECTED } }

            // Send enough small frames to exceed the initial 24 KiB cwnd.
            val payload = "{\"m\":\"" + "a".repeat(9_000) + "\"}"
            repeat(4) { assertTrue(bond.send(payload)) }
            bond.flushForTest()
            waitUntil { synchronized(primarySends) { primarySends.isNotEmpty() } }
            assertTrue(diagnostics.any { it.code == DirectStatusCode.UDP_CONGESTED })

            // Acking a UDP frame reduces inflight and grows cwnd and emits UDP_ACTIVE.
            val cwndBefore = udpLane.cwndBytes
            val firstUdpSeq = synchronized(udpSends) { udpSends.first() }.split('.', limit = 5)[2].toLong()
            bond.receive(udpLane, hostPacket("a", firstUdpSeq))
            bond.flushForTest()
            assertTrue(udpLane.cwndBytes > cwndBefore)
            assertTrue(diagnostics.any { it.code == DirectStatusCode.UDP_ACTIVE })

            // When only UDP remains, congestion never blocks sends.
            assertTrue(bond.primaryLost())
            bond.flushForTest()
            val udpCountBefore = synchronized(udpSends) { udpSends.size }
            assertTrue(bond.send(payload))
            bond.flushForTest()
            assertTrue(synchronized(udpSends) { udpSends.size > udpCountBefore })
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun reliableSignalingPathSurvivesPrimaryLossWhenRegionLaneIsHealthy() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val lastPrimaryPing = java.util.concurrent.atomic.AtomicLong()
        val lastRegionPing = java.util.concurrent.atomic.AtomicLong()
        val lastUdpPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw ->
                if (raw.startsWith("W1.p.")) lastPrimaryPing.set(pingIdOf(raw))
                true
            },
            deliver = {}, fail = {}, report = { _, _ -> },
        )
        val udpLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = false) { raw ->
            if (raw.startsWith("W1.p.")) lastUdpPing.set(pingIdOf(raw))
            true
        }
        val regionLane = BondLane(kind = "region") { raw ->
            if (raw.startsWith("W1.p.")) lastRegionPing.set(pingIdOf(raw))
            true
        }
        try {
            bond.start()
            waitUntil { lastPrimaryPing.get() > 0L }
            bond.primaryReceive(hostPacket("r", lastPrimaryPing.get()))
            bond.up(udpLane)
            waitUntil { lastUdpPing.get() > 0L }
            bond.receive(udpLane, hostPacket("r", lastUdpPing.get()))
            waitUntil { bond.warm }

            // Only UDP remains after primary drops -> no reliable signaling path.
            assertTrue(bond.primaryLost())
            bond.flushForTest()
            assertEquals(false, bond.hasReliableSignalingPath())
            assertEquals(false, bond.reliableSignalingReady)

            // Bringing up a healthy region lane restores reliable signaling even while detached.
            bond.up(regionLane)
            waitUntil { lastRegionPing.get() > 0L }
            bond.receive(regionLane, hostPacket("r", lastRegionPing.get()))
            bond.flushForTest()
            assertEquals(true, bond.hasReliableSignalingPath())
            assertEquals(true, bond.reliableSignalingReady)
        } finally {
            bond.close()
            scope.cancel()
        }
    }
}
