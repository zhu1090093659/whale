package dev.dsh.whale.core

import java.util.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectQuicTest {
    @Test fun slotIsSentOnlyToTheNativeH3DesktopEndpoint() {
        assertTrue(DirectTarget.directResponse("h3", 200, "whale-v1"))
        for (p in listOf("h2", "http/1.1", "quic", null)) assertFalse(DirectTarget.directResponse(p, 200, "whale-v1"))
        assertFalse(DirectTarget.directResponse("h3", 302, "whale-v1"))
        assertFalse(DirectTarget.directResponse("h3", 200, null))
    }
    @Test fun endpointIsAnOriginAndNeverContainsTheSlot() {
        val slot = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
        fun parse(origin: String, credential: String = slot) = DirectTarget.parse(buildJsonObject {
            put("origin", origin); put("slot", credential)
        }, false)
        val endpoint = checkNotNull(parse("https://direct.example.org:7443"))
        assertEquals("https://direct.example.org:7443/ios/v1", endpoint.uri.toString())
        assertEquals("WQ1 /ios/v1 $slot", endpoint.preface)
        for (bad in listOf("http://host.example", "https://a@host.example", "https://127.0.0.1:7443",
            "https://host.example/ios/v1", "https://host.example?token=x", "https://host.example#fragment")) assertNull(parse(bad))
        assertNull(parse("https://direct.example.org", "short"))
    }
}
