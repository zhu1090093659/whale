package dev.dsh.whale.core

import java.net.InetSocketAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AutomaticDirectTest {
    @Test fun lateProbeAndFreshReceiptsKeepOneVerifiedUdpPath() {
        val lane = BondTiming(udp = true)
        assertEquals(false, lane.receipt(1, 2))
        lane.sentProbe(1, 100)
        lane.sentProbe(2, 500)
        assertEquals(true, lane.pong(1, 600))
        assertEquals(false, lane.pong(1, 620))
        assertEquals(1500L, lane.repairAfter)
        assertEquals(true, lane.receipt(650, 750))
        assertEquals(false, lane.pong(2, 760))
        assertEquals(750L, lane.last)
        assertEquals(450L, lane.rtt)
        assertEquals(false, lane.probeDue(8749))
        assertEquals(true, lane.probeDue(8750))
    }

    @Test fun requireThreeElapsedChecksAndRejectStaleOrUnrelatedSamples() {
        val lane = BondTiming(udp = true)
        lane.sentProbe(1, 80)
        assertEquals(true, lane.pong(1, 100))
        assertEquals(250L, lane.repairAfter)
        for (t in listOf(8100L, 9100L, 10100L)) {
            assertEquals(true, lane.probeDue(t))
            lane.sentProbe(t, t)
        }
        assertEquals(false, lane.suspect(11099))
        assertEquals(true, lane.suspect(11100))
        assertEquals(false, lane.pong(8100, 11101))
        assertEquals(false, lane.pong(42, 11101))
        assertEquals(false, lane.receipt(8000, 11101))
        assertEquals(true, lane.pong(10100, 11102))
        assertEquals(false, lane.suspect(11103))
        assertEquals(true, lane.repairAfter in 251L..1500L)
    }

    @Test fun onlyTheUnpinnedRelayAeadHandshakeOffersDiscovery() = kotlinx.coroutines.test.runTest {
        var pinned: String? = null
        val client = BridgeClient({ "wss://relay.test" }, { null }, EventLog(), backgroundScope,
            pinnedOriginProvider = { pinned }, allowLoopbackCandidates = true)
        client.loopbackStunPort = 3478
        fun offers(relayAead: Boolean, secureSession: Boolean = false) =
            client.clientHelloPayload(secureSession, relayAead).array("cap").orEmpty()
                .count { it.stringOrNull == ProtocolV1.Capability.AUTO_DIRECT }
        assertEquals(0, offers(false))
        assertEquals(0, offers(false, secureSession = true))
        assertEquals(1, offers(true))
        pinned = "wss://relay.test"
        assertEquals(0, offers(true))
        client.stop()
    }

    @Test fun discoveryOnlyAcceptsLiteralAddressesInTheNegotiatedScope() {
        fun peer(text: String, kind: String = "wan", fixture: Boolean = false) = autoPeer(text, emptyList(), kind, fixture)
        assertNotNull(peer("8.8.8.8"))
        assertNotNull(peer("2606:4700:4700::1111", "v6"))
        for (bad in listOf("localhost", "127.0.0.1", "127.1", "0.0.0.0", "192.168.1.1", "172.16.2.1",
            "10.0.0.1", "100.99.0.1", "169.254.169.254", "198.19.0.3", "203.0.113.5", "224.0.0.1",
            "008.8.8.8", "８.８.８.８", "8.8.8.8:5123", "2606:4700:4700::1111")) assertNull(bad, peer(bad))
        for (bad in listOf("::", "::1", "fd00::1", "fe80::2", "ff02::3", "::ffff:7f00:1", "2001:db8::1",
            "2606:4700:4700::1111%eth0", "2002:7f00:1::1", "8.8.8.8")) assertNull(bad, peer(bad, "v6"))
        assertNull(peer("192.168.1.1", "lan")) // No matching interface.
        assertNotNull(peer("127.0.0.1", fixture = true))
        assertNull(peer("8.8.8.8", fixture = true))
    }

    @Test fun discoveryRejectsAmbiguousMappingsAndInvalidFingerprints() {
        val endpoint = InetSocketAddress("8.8.8.8", 7711)
        val signed = buildStunBindingResponsePacket(ByteArray(12), endpoint)
        val plain = signed.copyOf(signed.size - 8).also { it[3] = 12 }
        assertEquals(endpoint, parseStunDatagram(plain, discovery = true)?.mappedAddress)
        assertEquals(endpoint, parseStunDatagram(signed, discovery = true)?.mappedAddress)
        signed[signed.lastIndex] = (signed.last().toInt() xor 1).toByte()
        assertNull(parseStunDatagram(signed, discovery = true))
        val duplicate = (plain + plain.copyOfRange(20, plain.size)).also { it[3] = 24 }
        assertNull(parseStunDatagram(duplicate, discovery = true))
        plain[21] = STUN_ATTR_MAPPED_ADDRESS.toByte()
        assertNull(parseStunDatagram(plain, discovery = true))
    }

    @Test fun directPacketsAreBoundedAndOnlyReleaseCompleteInOrderBodies() {
        val reader = AutoPieces()
        val block = "a".repeat(1024)
        assertNull(reader.accept("9.1.2.end.body", 0))
        assertNull(reader.accept("9.1.2.changed", 1))
        assertNull(reader.accept("9.0.3.$block", 2))
        assertEquals(block + "end.body", reader.accept("9.0.2.$block", 3))
        for (bad in listOf("+1.0.1.x", "1.-1.1.x", "1.0.01.x", "1.2.2.x", "1.0.1.",
            "1.0.1.${block}x", "1.0.2.x", "1.64.65.x")) assertNull(reader.accept(bad, 4))
        for (n in 1..8) assertNull(reader.accept("$n.0.2.$block", 10))
        assertNull(reader.accept("9.0.2.$block", 11))
        assertNull(reader.accept("9.1.2.not-admitted", 12))
        assertNull(reader.accept("1.1.2.expired", 2011))
        assertEquals(block + "expired", reader.accept("1.0.2.$block", 2012))
        for (i in 63 downTo 1) assertNull(reader.accept("42.$i.64.$block", 5000))
        assertEquals(AUTO_PACKET_LIMIT, reader.accept("42.0.64.$block", 5000)?.length)
    }

    @Test fun initialUdpPunchingUsesProgressiveFastBurstAndKeepsPendingProbes() {
        val lane = BondTiming(udp = true)
        var clock = 1000L
        assertEquals("first probe immediate", true, lane.probeDue(clock))
        lane.sentProbe(1L, clock)
        val expectedIntervals = listOf(40L, 60L, 100L, 150L, 250L, 400L, 600L)
        expectedIntervals.forEachIndexed { index, interval ->
            assertEquals("probe #${index + 1} too early", false, lane.probeDue(clock + interval - 1))
            assertEquals("probe #${index + 1} due", true, lane.probeDue(clock + interval))
            clock += interval
            lane.sentProbe((index + 2).toLong(), clock)
        }
        assertEquals("probe #8 too early", false, lane.probeDue(clock + 799))
        assertEquals("probe #8 due", true, lane.probeDue(clock + 800))
        // First probe remains matched inside the 8-slot handshake window.
        assertEquals(true, lane.pong(1L, clock + 10))
    }

    @Test fun natMappingSelectorPrefersConsistentAndPredictsLinearSymmetricDelta() {
        val ip = java.net.InetAddress.getByName("203.0.113.10")
        val cone = chooseNatMappedEndpoint(listOf(InetSocketAddress(ip, 40000), InetSocketAddress(ip, 40000)))
        assertEquals(40000, cone?.port)
        val linear = chooseNatMappedEndpoint(listOf(InetSocketAddress(ip, 40000), InetSocketAddress(ip, 40002)))
        assertEquals(40004, linear?.port)
        val nonLinear = chooseNatMappedEndpoint(listOf(InetSocketAddress(ip, 40000), InetSocketAddress(ip, 40020)))
        assertEquals(40020, nonLinear?.port)
    }

    @Test fun parseCustomStunServersValidatesDeduplicatesAndBlocksLoopbackByDefault() {
        val parsed = parseCustomStunServers(
            "stun.example.com, STUN.example.com:3478, stun2.example.com:19302\n" +
                "127.0.0.1:3478 localhost https://bad.example bad:0 bad:99999 a/b user@host stun3.example.com:3478",
        )
        assertEquals(
            listOf(
                StunEndpoint("stun.example.com", 3478),
                StunEndpoint("stun2.example.com", 19302),
                StunEndpoint("stun3.example.com", 3478),
            ),
            parsed,
        )
        assertEquals(
            listOf(StunEndpoint("127.0.0.1", 3478)),
            parseCustomStunServers("127.0.0.1:3478", allowLoopback = true),
        )
    }

    @Test fun classifyNatMappingDistinguishesConeLinearAndRandomSymmetric() {
        val ip1 = java.net.InetAddress.getByName("203.0.113.10")
        val ip2 = java.net.InetAddress.getByName("203.0.113.11")
        assertEquals(NatMappingBehavior.UNKNOWN, classifyNatMapping(emptyList()).behavior)
        assertEquals(NatMappingBehavior.SINGLE_SAMPLE, classifyNatMapping(listOf(InetSocketAddress(ip1, 40000))).behavior)
        val cone = classifyNatMapping(listOf(InetSocketAddress(ip1, 40000), InetSocketAddress(ip1, 40000)))
        assertEquals(NatMappingBehavior.CONE, cone.behavior)
        assertEquals(40000, cone.endpoint?.port)
        val linear = classifyNatMapping(listOf(InetSocketAddress(ip1, 40000), InetSocketAddress(ip1, 40003)))
        assertEquals(NatMappingBehavior.LINEAR_SYMMETRIC, linear.behavior)
        assertEquals(40006, linear.endpoint?.port)
        val randomPort = classifyNatMapping(listOf(InetSocketAddress(ip1, 40000), InetSocketAddress(ip1, 40020)))
        assertEquals(NatMappingBehavior.RANDOM_SYMMETRIC, randomPort.behavior)
        assertNull(randomPort.endpoint)
        val diffIp = classifyNatMapping(listOf(InetSocketAddress(ip1, 40000), InetSocketAddress(ip2, 40000)))
        assertEquals(NatMappingBehavior.RANDOM_SYMMETRIC, diffIp.behavior)
        assertNull(diffIp.endpoint)
    }

    @Test fun stunDnsCacheRespectsTtlAndNetworkGeneration() {
        val cache = StunDnsCache(ttlMs = 1_000L)
        val ip = java.net.InetAddress.getByName("203.0.113.10")
        cache.put(networkGeneration = 1L, host = "stun.example.com", address = ip, nowMs = 100L)
        assertEquals(ip, cache.get(1L, "STUN.EXAMPLE.COM", 900L))
        assertNull(cache.get(2L, "stun.example.com", 900L))
        assertNull(cache.get(1L, "stun.example.com", 1_200L))
    }

    @Test fun directDiagnosticLogLineIsStrictlyRedacted() {
        val line = DirectDiagnostic(DirectStatusCode.SYMMETRIC_NAT_BACKOFF, NatMappingBehavior.RANDOM_SYMMETRIC).logLine()
        assertEquals("direct: code=symmetric-nat-backoff nat=random-symmetric", line)
        assertEquals(1, line.count { it == ':' })
        assertEquals(false, line.any { it.isDigit() })
    }

    @Test fun lowPowerModeExtendsSteadyUdpKeepaliveToTwentySeconds() {
        val lane = BondTiming(udp = true)
        lane.sentProbe(1L, 1_000L)
        assertEquals(true, lane.pong(1L, 1_050L))
        assertEquals(false, lane.probeDue(9_049L, lowPower = false))
        assertEquals(true, lane.probeDue(9_050L, lowPower = false))
        assertEquals(false, lane.probeDue(21_049L, lowPower = true))
        assertEquals(true, lane.probeDue(21_050L, lowPower = true))
    }
}
