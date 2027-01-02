package dev.dsh.whale.core

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StandaloneRelayTest {

    private val routeA: String = StandaloneRelay.encodeBase64Url(ByteArray(16) { it.toByte() })
    private val routeB: String = StandaloneRelay.encodeBase64Url(ByteArray(16) { (it + 32).toByte() })
    private val pin1: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it * 3 + 1).toByte() })
    private val pin2: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it * 5 + 7).toByte() })

    private fun qr(
        authority: String = "relay.example.com:8848",
        fragment: String = "token=tok-one-time&relay=standalone-v1&route=$routeA",
        scheme: String = "wss",
        query: String? = null,
        path: String = "/ios/v1",
    ): String = scheme + "://" + authority + path + (query?.let { "?$it" } ?: "") + "#" + fragment

    private fun rejectedCode(raw: String): StandaloneErrorCode {
        val result = BootstrapToken.parseResult(raw)
        assertTrue("expected rejected standalone result, got $result", result is BootstrapTokenParseResult.Rejected)
        return (result as BootstrapTokenParseResult.Rejected).info.code
    }

    @Test fun publicOriginNormalizesDnsIdnIpv6And443AndRejectsForbiddenShapes() {
        assertEquals("wss://relay.example.com", StandaloneOrigin.normalizePublicOrigin("wss://RELAY.Example.COM:443"))
        assertEquals("wss://relay.example.com:8848", StandaloneOrigin.normalizePublicOrigin("wss://relay.example.com:8848"))
        assertEquals("wss://xn--bcher-kva.example", StandaloneOrigin.normalizePublicOrigin("wss://bücher.example"))
        assertEquals("wss://[2001:db8::1]:8848", StandaloneOrigin.normalizePublicOrigin("wss://[2001:0DB8:0:0:0:0:0:1]:8848"))
        assertEquals("wss://[2001:db8::]", StandaloneOrigin.normalizePublicOrigin("wss://[2001:DB8::]:443"))
        assertEquals("wss://[2001:db8::1:0:0:1]", StandaloneOrigin.normalizePublicOrigin("wss://[2001:DB8:0:0:1:0:0:1]:443"))
        assertEquals("wss://203.0.113.10:8848", StandaloneOrigin.normalizePublicOrigin("wss://203.0.113.10:8848"))

        val bad = listOf(
            "http://relay.example.com", "https://relay.example.com", "ws://relay.example.com",
            "wss://relay.example.com/", "wss://relay.example.com/ios/v1",
            "wss://relay.example.com?x=1", "wss://relay.example.com#frag", "wss://user:pw@relay.example.com",
            "wss://localhost", "wss://127.0.0.1", "wss://[::1]", "wss://0.0.0.0", "wss://[::]",
            "wss://[fe80::1%25eth0]", "wss://[fe80::1%eth0]", "wss://*.example.com",
            "wss://singlelabel", "wss://dsh-market.com", "wss://a.b.dsh-market.com",
            "wss://relay.chatwithai.icu", "wss://sub.relay.chatwithai.icu",
            "wss://dsh-market.com.", "wss://foo.dsh-market.com.",
            "wss://relay.example.com:0", "wss://relay.example.com:65536", "wss://relay.example.com:0443",
            "wss://relay.example.com:", "wss://01.2.3.4", "wss://999.1.1.1",
            "wss://" + "a".repeat(290) + ".example.com",
        )
        for (input in bad) {
            assertNull("must reject $input", StandaloneOrigin.normalizePublicOriginOrNull(input))
        }
        val label = "a".repeat(60)
        val longOk = "wss://$label.$label.$label.example.com"
        assertTrue(longOk.toByteArray().size <= 300)
        assertEquals(longOk, StandaloneOrigin.normalizePublicOrigin(longOk))
    }

    @Test fun validStandaloneQrParsesStrictFieldsAndBuildsOnlyBoundCandidates() {
        assertEquals(22, routeA.length)
        assertTrue(StandaloneRelay.isValidRouteId(routeA))
        val raw = qr("relay.example.com:8848", "token=tok-123&relay=standalone-v1&route=$routeA")
        val parsed = BootstrapToken.parse(raw)!!
        assertEquals("tok-123", parsed.token)
        assertEquals("standalone-v1", parsed.relayProvider)
        assertEquals("wss://relay.example.com:8848", parsed.publicOrigin)
        assertEquals(routeA, parsed.routeId)
        assertNull(parsed.relayPin)
        assertEquals("wss://relay.example.com:8848", parsed.relayOrigin)
        assertEquals("wss://relay.example.com:8848", parsed.origin)
        assertEquals(1, parsed.candidates.size)
        val relayCand = parsed.candidates.single()
        assertEquals(3, relayCand.tier)
        assertEquals(routeA, relayCand.routeId)
        assertEquals("standalone-v1", relayCand.relayProvider)
        assertFalse(RelaySuffixes.isOfficialOrigin(relayCand.origin))
        assertTrue(parsed.directOrigins.isEmpty())

        val lanEnc = java.net.URLEncoder.encode("ws://192.168.31.40:8099", "UTF-8")
        val ipQr = qr("[2001:db8::5]:9443", "token=tok2&relay=standalone-v1&route=$routeB&pin=$pin1&lan=$lanEnc")
        val ipParsed = BootstrapToken.parse(ipQr)!!
        assertEquals("wss://[2001:db8::5]:9443", ipParsed.publicOrigin)
        assertEquals(pin1, ipParsed.relayPin)
        assertEquals("ws://192.168.31.40:8099", ipParsed.origin)
        assertEquals("wss://[2001:db8::5]:9443", ipParsed.relayOrigin)
        assertEquals(listOf("ws://192.168.31.40:8099"), ipParsed.directOrigins)
        assertEquals(2, ipParsed.candidates.size)
        val lanCand = ipParsed.candidates.first { it.tier == 0 }
        assertNull("LAN direct candidate must not carry routeId", lanCand.routeId)
        assertEquals("standalone-v1", lanCand.relayProvider)

        val ipv4 = qr("203.0.113.77:8848", "token=t&relay=standalone-v1&route=$routeA&pin=$pin2")
        assertEquals(pin2, BootstrapToken.parse(ipv4)!!.relayPin)

        val badLan = qr("relay.example.com", "token=t&relay=standalone-v1&route=$routeA&lan=" +
            java.net.URLEncoder.encode("ws://127.0.0.1:8099", "UTF-8"))
        val badLanParsed = BootstrapToken.parse(badLan)!!
        assertTrue(badLanParsed.directOrigins.isEmpty())
        assertEquals(1, badLanParsed.candidates.size)
    }

    @Test fun standaloneQrStrictRejectionsNeverFallBackToLegacy() {
        assertEquals(StandaloneErrorCode.PIN_NOT_ALLOWED, rejectedCode(qr(fragment = "token=t&relay=standalone-v1&route=$routeA&pin=$pin1")))
        assertEquals(StandaloneErrorCode.INVALID_PIN, rejectedCode(qr("203.0.113.1:8848", "token=t&relay=standalone-v1&route=$routeA&pin=short")))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr("203.0.113.1:8848", "token=t&relay=standalone-v1&route=$routeA&pin=${pin1}=")))
        assertEquals(StandaloneErrorCode.INVALID_PIN, rejectedCode(qr("203.0.113.1:8848", "token=t&relay=standalone-v1&route=$routeA&pin=${"A".repeat(42)}!")))
        assertEquals(StandaloneErrorCode.INVALID_PIN, rejectedCode(qr("203.0.113.1:8848", "token=t&relay=standalone-v1&route=$routeA&pin=${pin1.dropLast(1)}B")))
        assertNotNull(BootstrapToken.parse(qr("203.0.113.1:8848", "token=t&relay=standalone-v1&route=$routeA&pin=$pin1")))

        assertEquals(StandaloneErrorCode.QR_QUERY_FORBIDDEN, rejectedCode(qr(query = "foo=bar")))
        assertEquals(StandaloneErrorCode.QR_QUERY_FORBIDDEN, rejectedCode("wss://relay.example.com/ios/v1?#token=t&relay=standalone-v1&route=$routeA"))
        assertEquals(StandaloneErrorCode.QR_QUERY_FORBIDDEN, rejectedCode("wss://relay.example.com:443/ios/v1?token=evil#token=t&relay=standalone-v1&route=$routeA"))

        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr(scheme = "ws")))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr(scheme = "http")))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr(path = "/")))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr(path = "/v1")))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr("user@relay.example.com")))

        assertEquals(StandaloneErrorCode.QR_VERSION_UNSUPPORTED, rejectedCode(qr(fragment = "token=t&relay=standalone-v2&route=$routeA")))
        assertEquals(StandaloneErrorCode.QR_VERSION_UNSUPPORTED, rejectedCode(qr(fragment = "token=t&relay=other&route=$routeA")))
        assertEquals(StandaloneErrorCode.QR_DUPLICATE_FIELD, rejectedCode(qr(fragment = "token=t&relay=standalone-v1&route=$routeA&route=$routeA")))
        assertEquals(StandaloneErrorCode.QR_DUPLICATE_FIELD, rejectedCode(qr(fragment = "token=t&token=t2&relay=standalone-v1&route=$routeA")))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr(fragment = "token=t&relay=standalone-v1&route=$routeA&foo=bar")))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr(fragment = "token=t&relay=standalone-v1&route=$routeA&extra")))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr(fragment = "token=t&relay=standalone-v1&route=$routeA&")))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr(fragment = "token=t&relay=standalone-v1&pin=&route=$routeA")))
        assertEquals(StandaloneErrorCode.QR_ROUTE_ORPHAN, rejectedCode(qr(fragment = "token=t&route=$routeA")))
        assertEquals(StandaloneErrorCode.QR_ROUTE_ORPHAN, rejectedCode(qr(fragment = "token=t&pin=$pin1")))
        assertEquals(StandaloneErrorCode.QR_ROUTE_MISSING, rejectedCode(qr(fragment = "token=t&relay=standalone-v1")))
        assertEquals(StandaloneErrorCode.QR_FIELD_INVALID, rejectedCode(qr(fragment = "token=t&relay=standalone-v1&route=tooshort")))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(qr(fragment = "relay=standalone-v1&route=$routeA")))
        assertEquals(StandaloneErrorCode.QR_FIELD_INVALID, rejectedCode(qr(fragment = "token=${"x".repeat(1025)}&relay=standalone-v1&route=$routeA")))
        assertNotNull(BootstrapToken.parse(qr(fragment = "token=${"x".repeat(1024)}&relay=standalone-v1&route=$routeA")))

        assertEquals(StandaloneErrorCode.INVALID_ORIGIN_OFFICIAL,
            rejectedCode(qr("abc.dsh-market.com", "token=t&relay=standalone-v1&route=$routeA")))
        assertEquals(StandaloneErrorCode.INVALID_ORIGIN_OFFICIAL,
            rejectedCode(qr("relay.chatwithai.icu", "token=t&relay=standalone-v1&route=$routeA")))
        assertEquals(StandaloneErrorCode.INVALID_ORIGIN,
            rejectedCode(qr("127.0.0.1:8848", "token=t&relay=standalone-v1&route=$routeA")))

        assertNull(BootstrapToken.parse(qr(fragment = "token=t&relay=standalone-v2&route=$routeA")))
        assertNull(BootstrapToken.parse(qr(fragment = "token=t&route=$routeA")))
        assertNull(BootstrapToken.parse(qr("relay.example.com", "token=t&relay=standalone-v1&route=${routeA}=")))
        assertEquals(StandaloneErrorCode.QR_DUPLICATE_FIELD,
            rejectedCode(qr(fragment = "token=t&%72elay=standalone-v1&relay=standalone-v1&route=$routeA")))

        assertNull(BootstrapToken.parse("""{"token":"t","origin":"wss://relay.example.com","relay":"standalone-v1"}"""))
        assertNull(BootstrapToken.parse("""{"token":"t","origin":"wss://relay.example.com","routeId":"$routeA"}"""))

        val legacy = BootstrapToken.parse("wss://relay.example.com/ios/v1#foo=bar&token=abc%2Bdef")!!
        assertEquals("abc+def", legacy.token)
        assertNull(legacy.standalone)
    }

    @Test fun queryMarkersOrphanQueryRouteAndMalformedUrisNeverFallIntoLegacyOrBareToken() {
        val base = "wss://relay.example.com/ios/v1"
        val queryOnly = "$base?token=qtok&relay=standalone-v1&route=$routeA"
        val queryPlusFrag = "$base?token=qtok&relay=standalone-v1&route=$routeA#token=ftok"
        val orphanQueryRoute = "$base?route=$routeA#token=ftok"
        val orphanQueryPin = "$base?pin=$pin1#token=ftok"
        val queryVersion = "$base?token=qtok&relay=standalone-v2&route=$routeA"
        val encodedQueryKey = "$base?%72oute=$routeA#token=ftok"
        val badEscapeFragment = "$base#token=%ZZ&relay=standalone-v1&route=$routeA"
        val trailingPercent = "$base#token=t%&relay=standalone-v1&route=$routeA"
        val badPortQuery = "wss://relay.example.com:bad/ios/v1?relay=standalone-v1&route=$routeA#token=t"
        val allBad = listOf(queryOnly, queryPlusFrag, orphanQueryRoute, orphanQueryPin, queryVersion, encodedQueryKey, badEscapeFragment, trailingPercent, badPortQuery)
        for (raw in allBad) {
            assertNull("must not parse as legacy or bare: $raw", BootstrapToken.parse(raw))
            val result = BootstrapToken.parseResult(raw)
            assertTrue("expected Rejected, got $result for $raw", result is BootstrapTokenParseResult.Rejected)
            try {
                BootstrapToken.parseOrThrow(raw)
                org.junit.Assert.fail("parseOrThrow must throw StandaloneFormatException for $raw")
            } catch (_: StandaloneFormatException) {
            }
        }
        assertEquals(StandaloneErrorCode.QR_QUERY_FORBIDDEN, rejectedCode(queryOnly))
        assertEquals(StandaloneErrorCode.QR_QUERY_FORBIDDEN, rejectedCode(orphanQueryRoute))
        assertEquals(StandaloneErrorCode.QR_INVALID, rejectedCode(badEscapeFragment))
        assertNull(BootstrapToken.parse("$base#token=%ZZ"))
        assertTrue(BootstrapToken.parseResult("$base#token=%ZZ") is BootstrapTokenParseResult.Unrecognized)
        assertTrue(BootstrapToken.parseResult("{broken json") is BootstrapTokenParseResult.Unrecognized)
        assertTrue(BootstrapToken.parseResult("[1,2") is BootstrapTokenParseResult.Unrecognized)
        assertTrue(BootstrapToken.parseResult("custom+relay://broken%ZZ") is BootstrapTokenParseResult.Unrecognized)
        assertNotNull(BootstrapToken.parse("plain-bare-token-without-url-scheme"))
    }
    @Test fun inspectStandaloneGroupDistinguishesAbsentValidAndCorrupt() {
        assertTrue(inspectStandaloneGroup(null, null, null, null) is StandaloneGroupInspection.Absent)
        assertTrue(inspectStandaloneGroup(null, "wss://relay.example.com", routeA, null) is StandaloneGroupInspection.Invalid)
        val partial = inspectStandaloneGroup("standalone-v1", "wss://relay.example.com", null, null)
        assertTrue(partial is StandaloneGroupInspection.Invalid)
        assertEquals(StandaloneErrorCode.BINDING_INCOMPLETE, (partial as StandaloneGroupInspection.Invalid).failure.code)
        val unknown = inspectStandaloneGroup("standalone-v2", "wss://relay.example.com", routeA, null)
        assertEquals(StandaloneErrorCode.BINDING_UNSUPPORTED, (unknown as StandaloneGroupInspection.Invalid).failure.code)
        val valid = inspectStandaloneGroup(
            "standalone-v1", "wss://relay.example.com:8443", routeA, null,
            origin = "ws://192.168.1.20:8080", relayOrigin = "wss://relay.example.com:8443",
        )
        assertTrue(valid is StandaloneGroupInspection.Valid)
        assertEquals("ws://192.168.1.20:8080", (valid as StandaloneGroupInspection.Valid).lanOrigin)
        assertTrue(inspectStandaloneGroup("standalone-v1", "wss://relay.example.com:8443", routeA, null, origin = "ws://192.168.1.20:8080", relayOrigin = "wss://other.example.com") is StandaloneGroupInspection.Invalid)
        assertTrue(inspectStandaloneGroup("standalone-v1", "wss://relay.example.com:8443", routeA, null, origin = "wss://stranger.example.org") is StandaloneGroupInspection.Invalid)
    }

    @Test fun candidateScopesKeepTwoRoutesOnSameOriginSeparate() {
        val b1 = StandaloneRelayBinding("standalone-v1", "wss://relay.example.com:8443", routeA).validated()
        val b2 = StandaloneRelayBinding("standalone-v1", "wss://relay.example.com:8443", routeB).validated()
        val c1 = standaloneCandidates(b1, "ws://192.168.1.9:8080")
        val c2 = standaloneCandidates(b2, "ws://192.168.1.9:8080")
        assertNotEquals(c1.first { it.tier == 3 }.candidateId, c2.first { it.tier == 3 }.candidateId)
        val selected = RouteSelection.select(
            nowMs = System.currentTimeMillis(),
            localCapabilities = setOf(ProtocolV1.Capability.TRANSPORT_P2P),
            candidates = c1 + c2,
        )
        assertEquals(2, selected.orderedEligible.count { it.tier == 3 })
        assertEquals(setOf(routeA, routeB), selected.orderedEligible.filter { it.tier == 3 }.map { it.routeId }.toSet())
        assertTrue(c1.all { !RelaySuffixes.isOfficialOrigin(it.origin) })
        assertTrue(c1.filter { it.tier == 3 }.all { it.routeId == routeA })
        assertTrue(c2.filter { it.tier == 3 }.all { it.routeId == routeB })
    }

    @Test fun httpErrorMappingHonorsContractAndRedactsToString() {
        val cases = listOf(
            Triple(400, "{\"error\":\"route-required\"}", StandaloneErrorCode.ROUTE_REQUIRED),
            Triple(400, null, StandaloneErrorCode.INVALID_PARAMS),
            Triple(404, "{\"error\":\"unknown-route\"}", StandaloneErrorCode.UNKNOWN_ROUTE),
            Triple(404, "{\"error\":\"unknown-id\"}", StandaloneErrorCode.UNKNOWN_ID),
            Triple(403, "{\"error\":\"auth-failed\"}", StandaloneErrorCode.AUTH_FAILED),
            Triple(403, "{\"error\":\"lease-stale\"}", StandaloneErrorCode.LEASE_STALE),
            Triple(409, "{\"error\":\"capacity\"}", StandaloneErrorCode.CAPACITY),
            Triple(409, "{\"error\":\"instance-mismatch\"}", StandaloneErrorCode.INSTANCE_MISMATCH),
            Triple(421, "{\"error\":\"origin-mismatch\"}", StandaloneErrorCode.ORIGIN_MISMATCH),
            Triple(429, "{\"error\":\"rate-limited\",\"retryAfterMs\":4000}", StandaloneErrorCode.RATE_LIMITED),
            Triple(502, "{\"error\":\"connector-offline\"}", StandaloneErrorCode.CONNECTOR_OFFLINE),
            Triple(302, "<html>redirect token=supersecret</html>", StandaloneErrorCode.REDIRECT_FORBIDDEN),
        )
        for ((status, body, expectedCode) in cases) {
            val info = StandaloneErrorCode.fromHttpBody(status, body)
            assertEquals("status $status", expectedCode, info.code)
            assertFalse("toString must never contain body text", info.toString().contains("supersecret"))
        }
        assertTrue(StandaloneErrorCode.fromHttpBody(400, "{\"error\":\"route-required\"}").code.halting)
        assertTrue(StandaloneErrorCode.fromHttpBody(404, "{\"error\":\"unknown-route\"}").code.halting)
        assertTrue(StandaloneErrorCode.fromHttpBody(421, "{\"error\":\"origin-mismatch\"}").code.halting)
        assertTrue(StandaloneErrorCode.fromHttpBody(409, "{\"error\":\"capacity\"}").code.halting)
        val limited = StandaloneErrorCode.fromHttpBody(429, "{\"error\":\"rate-limited\",\"retryAfterMs\":4000}")
        assertFalse(limited.code.halting)
        assertTrue(limited.code.retryable)
        assertEquals(4000L, limited.retryAfterMs)
        assertTrue(StandaloneErrorCode.fromHttpBody(502, "{\"error\":\"connector-offline\"}").code.retryable)

        val b = StandaloneRelayBinding("standalone-v1", "wss://relay.example.com:8848", routeA).validated()
        assertTrue(StandaloneOrigin.canAttachRouteHeader("wss://relay.example.com:8848", b))
        assertFalse(StandaloneOrigin.canAttachRouteHeader("wss://relay.example.com", b))
        assertFalse(StandaloneOrigin.canAttachRouteHeader("wss://other.example.com:8848", b))
        assertFalse(StandaloneOrigin.canAttachRouteHeader("ws://192.168.1.5:8080", b))
    }
}