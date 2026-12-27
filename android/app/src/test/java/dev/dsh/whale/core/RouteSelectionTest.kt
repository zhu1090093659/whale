package dev.dsh.whale.core

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSelectionTest {
    private fun lan(id: String = "lan-1", origin: String = "ws://192.168.31.220:50813", expiresAt: Long? = null) = RouteCandidate(
        origin = origin,
        tier = 0,
        candidateType = CandidateType.HOST,
        addressFamily = AddressFamily.IPV4,
        transport = TransportKind.TCP,
        carrier = CarrierKind.WEBSOCKET,
        tcpMode = TcpMode.PASSIVE,
        candidateId = id,
        expiresAt = expiresAt,
    )

    private fun relay(origin: String = "wss://0123456789abcdef.dsh-market.com:443") = RouteCandidate(
        origin = origin,
        tier = 3,
        candidateType = CandidateType.RELAY,
        addressFamily = AddressFamily.ANY,
        transport = TransportKind.TCP,
        carrier = CarrierKind.WEBSOCKET,
        tcpMode = TcpMode.PASSIVE,
        candidateId = stableCandidateId(CandidateType.RELAY, AddressFamily.ANY, TransportKind.TCP, CarrierKind.WEBSOCKET, TcpMode.PASSIVE, origin, 3),
    )

    private val caps = setOf("transport.p2p.v1")

    @Test fun strictJsonValidationRejectsInvalidTiersCombinationsAndOrigins() {
        val valid = lan()
        assertEquals(valid, RouteCandidate.fromJson(valid.toJson()))

        val mismatch = JsonObject(valid.toJson() + ("tier" to JsonPrimitive(1)))
        assertNull(RouteCandidate.fromJson(mismatch))

        val badCombos = listOf(
            lan().toJson() + ("transport" to JsonPrimitive("udp")) + ("carrier" to JsonPrimitive("websocket")) + ("tier" to JsonPrimitive(2)),
            lan().toJson() + ("transport" to JsonPrimitive("tcp")) + ("carrier" to JsonPrimitive("quic")),
        )
        for (map in badCombos) assertNull(RouteCandidate.fromJson(JsonObject(map)))

        val udpQuIc = buildJsonObject {
            put("candidateId", "udp-q")
            put("candidateType", "host")
            put("addressFamily", "ipv4")
            put("transport", "udp")
            put("carrier", "quic")
            put("tcpMode", JsonNull)
            put("tier", 2)
            put("origin", "wss://203.0.113.50:443")
        }
        val quicCandidate = RouteCandidate.fromJson(udpQuIc)
        assertNotNull(quicCandidate)
        assertEquals(2, quicCandidate!!.tier)
        val selected = RouteSelection.select(System.currentTimeMillis(), caps, null, listOf(quicCandidate, relay()))
        assertEquals(listOf(relay().candidateId), selected.orderedEligible.map { it.candidateId })
        assertTrue(selected.skipped.any { it.reason == SkipReason.UNIMPLEMENTED_TRANSPORT })

        for (badOrigin in listOf(
            "ws://192.168.31.220:50813/ios/v1",
            "ws://192.168.31.220:50813?token=x",
            "ws://user:pass@192.168.31.220:50813",
            "http://192.168.31.220:50813",
            "ws://192.168.31.220",
            "ws://192.168.31.220:0",
        )) {
            val obj = buildJsonObject {
                put("candidateId", "id-origin")
                put("candidateType", "host")
                put("addressFamily", "ipv4")
                put("transport", "tcp")
                put("carrier", "websocket")
                put("tcpMode", "passive")
                put("tier", 0)
                put("origin", badOrigin)
            }
            assertNull("expected rejected origin: $badOrigin", RouteCandidate.fromJson(obj))
        }
        val publicCleartext = buildJsonObject {
            put("candidateId", "wan-ws")
            put("candidateType", "host")
            put("addressFamily", "ipv4")
            put("transport", "tcp")
            put("carrier", "websocket")
            put("tcpMode", "passive")
            put("tier", 1)
            put("origin", "ws://203.0.113.10:8080")
        }
        assertNull(RouteCandidate.fromJson(publicCleartext))
    }

    @Test fun canonicalPreferenceIsLanThenWanTcpThenRelayAndNeverQuicOrSrflx() {
        val now = System.currentTimeMillis()
        val wanTcp = RouteCandidate(
            origin = "wss://203.0.113.20:443", tier = 1, candidateType = CandidateType.HOST,
            addressFamily = AddressFamily.IPV4, transport = TransportKind.TCP, carrier = CarrierKind.WEBSOCKET, tcpMode = TcpMode.PASSIVE,
        )
        val quic = RouteCandidate(
            origin = "wss://203.0.113.21:443", tier = 2, candidateType = CandidateType.HOST,
            addressFamily = AddressFamily.IPV4, transport = TransportKind.UDP, carrier = CarrierKind.QUIC, tcpMode = null,
        )
        val srflx = RouteCandidate(
            origin = "wss://203.0.113.22:443", tier = 1, candidateType = CandidateType.SERVER_REFLEXIVE,
            addressFamily = AddressFamily.IPV4, transport = TransportKind.TCP, carrier = CarrierKind.WEBSOCKET, tcpMode = TcpMode.PASSIVE,
        )
        val unordered = listOf(relay(), quic, srflx, wanTcp, lan())
        val result = RouteSelection.select(now, caps, caps, unordered, activeCandidateId = relay().candidateId)
        assertEquals(listOf(0, 1, 3), result.orderedEligible.map { it.tier })
        assertEquals(2, result.skipped.size)

        val unnegotiated = RouteSelection.select(now, emptySet(), caps, listOf(lan(), relay()))
        assertTrue(unnegotiated.orderedEligible.none { it.source != "legacy" })
    }

    @Test fun activeRelayDoesNotBeatLanButActivePreferredWithinSameTier() {
        val now = System.currentTimeMillis()
        val otherLan = lan("lan-2", "ws://192.168.31.221:50813")
        val activeRelay = relay()
        val result = RouteSelection.select(now, caps, null, listOf(activeRelay, lan("lan-1"), otherLan), activeCandidateId = activeRelay.candidateId)
        assertEquals(0, result.orderedEligible.first().tier)

        val sameTier = RouteSelection.select(now, caps, null, listOf(otherLan, lan("lan-1")), activeCandidateId = otherLan.candidateId)
        assertEquals(otherLan.candidateId, sameTier.orderedEligible.first().candidateId)
    }

    @Test fun expiryLoopbackLanContextPinnedOverrideAndBackoffAreRespected() {
        val now = 10_000L
        val expired = lan("expired", expiresAt = now)
        val fresh = lan("fresh", origin = "ws://192.168.32.10:8080", expiresAt = now + 1_000)
        val loopback = RouteCandidate(
            origin = "ws://127.0.0.1:8080", tier = 0, candidateType = CandidateType.HOST,
            addressFamily = AddressFamily.IPV4, transport = TransportKind.TCP, carrier = CarrierKind.WEBSOCKET, tcpMode = TcpMode.PASSIVE,
        )
        val result = RouteSelection.select(now, caps, null, listOf(expired, fresh, loopback), backoffUntilMs = mapOf("fresh" to now + 500))
        assertEquals(listOf(SkipReason.EXPIRED), result.skipped.filter { it.candidateId == "expired" }.map { it.reason })
        assertTrue(result.skipped.any { it.candidateId == "fresh" && it.reason == SkipReason.BACKOFF_ACTIVE })
        assertTrue(result.skipped.any { it.reason == SkipReason.LOOPBACK_NOT_ALLOWED })

        val pinned = RouteSelection.select(now, caps, null, listOf(fresh, relay()), pinnedOverrideOrigin = "ws://127.0.0.1:9999")
        assertEquals(listOf("ws://127.0.0.1:9999"), pinned.orderedEligible.map { it.origin })
    }

    @Test fun lanCandidateWaitsForLanOrVpnContext() {
        val now = 10_000L
        val withoutContext = RouteSelection.select(now, caps, null, listOf(lan()), lanContextAvailable = false)
        assertTrue(withoutContext.orderedEligible.isEmpty())
        assertEquals(listOf(SkipReason.LAN_NOT_ELIGIBLE), withoutContext.skipped.map { it.reason })

        val withContext = RouteSelection.select(now, caps, null, listOf(lan()), lanContextAvailable = true)
        assertEquals(listOf("lan-1"), withContext.orderedEligible.map { it.candidateId })
    }

    @Test fun dedupMergesEquivalentOriginsAndDropsConflictingGroups() {
        val base = lan("id-a")
        val duplicateOrigin = base.copy(candidateId = "id-b", expiresAt = 50_000)
        val laterExpiry = base.copy(candidateId = "id-c", expiresAt = 20_000)
        val merged = RouteSelection.deduplicate(listOf(laterExpiry, duplicateOrigin))
        assertEquals(1, merged.size)
        assertEquals(50_000L, merged.first().expiresAt)

        val inband = base.copy(candidateId = "inband", source = "inband", expiresAt = 10_000)
        val verified = base.copy(candidateId = "verified", source = "structured", expiresAt = 60_000, bundleGeneration = 2)
        val verifiedMerged = RouteSelection.deduplicate(listOf(inband, verified))
        assertEquals(1, verifiedMerged.size)
        assertEquals("verified", verifiedMerged.single().candidateId)
        assertEquals(60_000L, verifiedMerged.single().expiresAt)

        val conflictA = lan("conflict-a", "ws://192.168.40.2:8080")
        val conflictB = conflictA.copy(candidateId = "conflict-b", tier = 1)
        val conflictDropped = RouteSelection.deduplicate(listOf(conflictA, conflictB))
        assertTrue(conflictDropped.isEmpty())
    }

    @Test fun bundleRequiresPositiveGenerationClockWindowAndBoundedSizeAndRejectsWildcard() {
        val now = 1_800_000_000_000L
        val lan = lan()
        fun bundle(
            generation: Long = 1L,
            issuedAt: Long = now,
            expiresAt: Long = now + 60_000L,
            candidatesJson: String = listOf(lan.toJson().toString()).joinToString(",", "[", "]"),
        ) = buildJsonObject {
            put("version", 1)
            put("hostIdentity", "a".repeat(43))
            put("bootId", "B".repeat(22))
            put("generation", generation)
            put("issuedAt", issuedAt)
            put("expiresAt", expiresAt)
            put("candidates", WireJson.parseToJsonElement(candidatesJson))
        }

        val accepted = RouteCandidate.fromBundle(bundle(), now)
        assertNotNull(accepted)
        assertEquals(1, accepted!!.size)
        assertEquals(now + 60_000L, accepted.first().expiresAt)
        assertNull(RouteCandidate.fromBundle(bundle(generation = 0L), now))
        assertNull(RouteCandidate.fromBundle(bundle(issuedAt = now + 30_001L, expiresAt = now + 90_000L), now))
        assertNull(RouteCandidate.fromBundle(bundle(expiresAt = now), now))
        val tooMany = "[" + List(33) { lan.toJson().toString() }.joinToString(",") + "]"
        assertNull(RouteCandidate.fromBundle(bundle(candidatesJson = tooMany), now))

        val wildcard = buildJsonObject {
            put("candidateId", "wild")
            put("candidateType", "host")
            put("addressFamily", "ipv4")
            put("transport", "tcp")
            put("carrier", "websocket")
            put("tcpMode", "passive")
            put("tier", 1)
            put("origin", "wss://0.0.0.0:443")
        }
        assertNull(RouteCandidate.fromJson(wildcard))
    }
}
