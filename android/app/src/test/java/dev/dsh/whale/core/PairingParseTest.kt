package dev.dsh.whale.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingParseTest {
    @Test fun jsonWithBothUrlAndOriginKeepsLanFirstAndRelayFallback() {
        val relay = "wss://0123456789abcdef.dsh-market.com"
        val raw = """{"token":"boot-token","url":"ws://192.168.31.220:50813/ios/v1?token=secret","origin":"$relay"}"""
        val parsed = BootstrapToken.parse(raw)
        assertNotNull(parsed)
        parsed!!
        assertEquals("boot-token", parsed.token)
        assertEquals("ws://192.168.31.220:50813", parsed.origin)
        assertEquals(relay, parsed.relayOrigin)
        assertEquals(listOf("ws://192.168.31.220:50813"), parsed.directOrigins)
        assertEquals(listOf(0, 3), parsed.candidates.map { it.tier })
        assertTrue(parsed.candidates.all { "secret" !in it.origin && "?" !in it.origin })
    }

    @Test fun loopbackUrlFallsBackToRelayWhenOriginPresent() {
        val relay = "wss://0123456789abcdef.relay.chatwithai.icu"
        val raw = """{"token":"boot-token","url":"ws://127.0.0.1:8099/ios/v1?token=t","origin":"$relay"}"""
        val parsed = BootstrapToken.parse(raw)!!
        assertEquals(relay, parsed.origin)
        assertEquals(relay, parsed.relayOrigin)
        assertTrue(parsed.directOrigins.isEmpty())
        assertEquals(listOf(3), parsed.candidates.map { it.tier })
    }

    @Test fun urlOnlyOriginOnlyAndLegacyInputsRemainCompatible() {
        val urlOnly = BootstrapToken.parse("""{"token":"t1","url":"http://192.168.1.8:9000/ios/v1?token=x"}""")!!
        assertEquals("ws://192.168.1.8:9000", urlOnly.origin)
        assertNull(urlOnly.relayOrigin)
        assertEquals(listOf(0), urlOnly.candidates.map { it.tier })

        val originOnly = BootstrapToken.parse("""{"token":"t2","origin":"wss://0123456789abcdef.dsh-market.com"}""")!!
        assertEquals("wss://0123456789abcdef.dsh-market.com", originOnly.origin)
        assertEquals(listOf(3), originOnly.candidates.map { it.tier })

        val manualUrl = BootstrapToken.parse("ws://192.168.1.9:7777/ios/v1?token=manual-token")!!
        assertEquals("manual-token", manualUrl.token)
        assertEquals("ws://192.168.1.9:7777", manualUrl.origin)
        assertEquals(listOf(0), manualUrl.candidates.map { it.tier })

        val bare = BootstrapToken.parse("hand-entered-token")!!
        assertEquals("hand-entered-token", bare.token)
        assertNull(bare.origin)
        assertNull(BootstrapToken.parse("   "))
        assertNull(BootstrapToken.parse("bad token with spaces"))
    }

    @Test fun structuredCandidatesAreValidatedAndOrderedWithoutLosingLegacyFallback() {
        val now = System.currentTimeMillis()
        val wan = RouteCandidate(
            origin = "wss://203.0.113.10:443",
            tier = 1,
            candidateType = CandidateType.HOST,
            addressFamily = AddressFamily.IPV4,
            transport = TransportKind.TCP,
            carrier = CarrierKind.WEBSOCKET,
            tcpMode = TcpMode.PASSIVE,
            expiresAt = now + 30_000,
        )
        val direct = RouteCandidate.legacyAuto("ws://192.168.1.40:8080")!!
        val relay = RouteCandidate.legacyRelay("wss://0123456789abcdef.dsh-market.com")!!
        val selection = RouteSelection.select(
            nowMs = now,
            localCapabilities = setOf(ProtocolV1.Capability.TRANSPORT_P2P),
            candidates = listOf(wan, direct, relay),
        )
        assertEquals("valid candidates must not be skipped", emptyList<SkippedCandidate>(), selection.skipped)
        assertEquals(listOf(0, 1, 3), selection.orderedEligible.map { it.tier })
        val raw = buildString {
            append("{\"token\":\"tok\",")
            append("\"url\":\"ws://192.168.1.40:8080/ios/v1?token=x\",")
            append("\"origin\":\"wss://0123456789abcdef.dsh-market.com\",")
            append("\"candidates\":[")
            append(wan.toJson().toString())
            append(""",{"candidateId":"bad-tier","candidateType":"host","addressFamily":"ipv4","transport":"tcp","carrier":"websocket","tcpMode":"passive","tier":1,"origin":"ws://192.168.1.99:8080"}""")
            append("]}")
        }
        val json = WireJson.parseToJsonElement(raw) as kotlinx.serialization.json.JsonObject
        val structured = json.array("candidates")!!.mapNotNull { element ->
            (element as? kotlinx.serialization.json.JsonObject)?.let(RouteCandidate::fromJson)
        }
        assertEquals(1, structured.size)
        val fromRaw = RouteSelection.select(
            nowMs = now,
            localCapabilities = setOf(ProtocolV1.Capability.TRANSPORT_P2P),
            candidates = structured + direct + relay,
        )
        assertEquals(3, fromRaw.orderedEligible.size)
        val parsed = BootstrapToken.parse(raw)!!
        assertEquals("tok", parsed.token)
        assertEquals(3, parsed.candidates.size)
        assertEquals(listOf(0, 1, 3), parsed.candidates.map { it.tier })
        assertFalse(parsed.candidates.any { it.origin == "ws://192.168.1.99:8080" })
    }
}
