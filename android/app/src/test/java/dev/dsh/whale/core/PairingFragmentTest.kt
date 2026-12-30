package dev.dsh.whale.core

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingFragmentTest {
    @Test fun encryptedPublicLinkKeepsPrivateLanAndCountsOfficialFallback() {
        val url = "wss://8957f5eb13560cdc.dsh-market.com/ios/v1#token=sample&lan="
        val parsed = BootstrapToken.parse(url + "ws%3A%2F%2F192.168.1.7%3A8099")!!
        assertEquals(listOf("ws://192.168.1.7:8099"), parsed.directOrigins)
        assertEquals(parsed.directOrigins.first(), parsed.origin)
        assertEquals("wss://8957f5eb13560cdc.dsh-market.com", parsed.relayOrigin)
        assertTrue(RelaySuffixes.isOfficialOrigin(parsed.relayOrigin))
        assertEquals("sample", parsed.token)
        for (invalid in listOf("ws://127.0.0.1:8099", "ws://0.0.0.0:88", "ws://192.168.1.8:90/path",
                "ws://192.168.1.8:90?secret", "ws://10.example.org:80", "wss://other.example.org:443")) {
            assertTrue(BootstrapToken.parse(url + invalid)!!.directOrigins.isEmpty())
        }
    }

    @Test fun publicOnlyCustomQrIsAFallbackButDoesNotReclassifyAManualAddress() {
        val qr = BootstrapToken.parse("wss://relay.example.com/ios/v1#token=sample")!!
        assertEquals("wss://relay.example.com", qr.relayOrigin)
        assertEquals(listOf(3), qr.candidates.map { it.tier })
        assertTrue(qr.directOrigins.isEmpty())
        assertTrue(!RelaySuffixes.isOfficialOrigin(qr.relayOrigin))
        val manual = BootstrapToken.parse("wss://pc.example.org/ios/v1?token=sample")!!
        assertEquals(listOf(1), manual.candidates.map { it.tier })
        assertNull(manual.relayOrigin)
    }

    @Test fun fragmentTokenUrlParsesTokenAndCleanOrigin() {
        val input = "wss://1bb8b6dd3624a967.dsh-market.com/ios/v1#token=Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc"
        val parsed = BootstrapToken.parse(input)
        assertNotNull(parsed)
        val result = parsed!!
        assertEquals("Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc", result.token)
        assertEquals("wss://1bb8b6dd3624a967.dsh-market.com", result.origin)
        assertNull(result.relayOrigin)
        val originUri = URI.create(result.origin!!)
        assertTrue(originUri.rawPath.isNullOrEmpty())
        assertNull(originUri.rawQuery)
        assertNull(originUri.rawFragment)
        assertEquals(null, originUri.path.takeIf { it.isNotEmpty() })
    }

    @Test fun fragmentTokenSupportsPercentEncodingAndExtraFragmentKeys() {
        val input = "wss://relay.example.com/ios/v1#foo=bar&token=abc%2Bdef%3D%3D%20x&z=1"
        val parsed = BootstrapToken.parse(input)!!
        assertEquals("abc+def== x", parsed.token)
        assertEquals("wss://relay.example.com", parsed.origin)
    }

    @Test fun queryTokenWinsOverFragmentAndEmptyQueryFallsBackToFragment() {
        val both = BootstrapToken.parse("wss://relay.example.com/ios/v1?token=query-tok#token=frag-tok")!!
        assertEquals("query-tok", both.token)
        assertEquals("wss://relay.example.com", both.origin)

        val emptyQuery = BootstrapToken.parse("wss://relay.example.com/ios/v1?token=#token=frag-tok")!!
        assertEquals("frag-tok", emptyQuery.token)
    }

    @Test fun lanQueryTokenUrlStillWorks() {
        val parsed = BootstrapToken.parse("http://192.168.1.20:8080/ios/v1?token=lan-token-123")!!
        assertEquals("lan-token-123", parsed.token)
        assertEquals("ws://192.168.1.20:8080", parsed.origin)
        val loopback = BootstrapToken.parse("ws://127.0.0.1:8080/ios/v1?token=local-tok")!!
        assertEquals("local-tok", loopback.token)
        assertNull(loopback.origin)
    }

    @Test fun bareTokenAndJsonBranchesRemainCompatible() {
        val bare = BootstrapToken.parse("Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc")!!
        assertEquals("Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc", bare.token)
        assertNull(bare.origin)

        val json = BootstrapToken.parse("""{"token":"json-tok","url":"wss://dial.example.com/ios/v1#token=ignored","origin":"wss://relay.example.com"}""")!!
        assertEquals("json-tok", json.token)
        assertEquals("wss://relay.example.com", json.origin)
        assertEquals("wss://relay.example.com", json.relayOrigin)

        val jsonDialOnly = BootstrapToken.parse("""{"token":"json-tok2","url":"https://dial.example.com/ios/v1?token=q"}""")!!
        assertEquals("json-tok2", jsonDialOnly.token)
        assertEquals("wss://dial.example.com", jsonDialOnly.origin)
        assertNull(jsonDialOnly.relayOrigin)
    }

    @Test fun urlsWithoutTokenReturnNull() {
        assertNull(BootstrapToken.parse("https://example.com/"))
        assertNull(BootstrapToken.parse("wss://1bb8b6dd3624a967.dsh-market.com/ios/v1#other=x"))
        assertNull(BootstrapToken.parse("wss://1bb8b6dd3624a967.dsh-market.com/ios/v1#token="))
        assertNull(BootstrapToken.parse("wss://1bb8b6dd3624a967.dsh-market.com/ios/v1"))
        assertNull(BootstrapToken.parse("   "))
    }
}
