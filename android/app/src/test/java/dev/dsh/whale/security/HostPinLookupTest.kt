package dev.dsh.whale.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostPinLookupTest {

    private val shared = "wss://relay.example.com:8848"
    private val pinA = PinnedHostSecurity("pk-A", "host-A", true, shared, "devA")
    private val pinB = PinnedHostSecurity("pk-B", "host-B", true, shared, "devB")
    private val records = linkedMapOf("a" to pinA, "b" to pinB)

    @Test fun sharedOriginPinsNeverCrossMatchAcrossDevicesOrAnonymousQueries() {
        assertEquals(pinA, HostPinLookup.find(records, shared, "devA", null)?.value)
        assertEquals(pinB, HostPinLookup.find(records, shared, "devB", null)?.value)
        assertEquals(pinA, HostPinLookup.find(records, shared, null, "host-A")?.value)
        assertEquals(pinB, HostPinLookup.find(records, shared, null, "host-B")?.value)

        // Anonymous / unknown-device lookup on shared origin must NOT borrow another host's pin.
        assertNull(HostPinLookup.find(records, shared, null, null))
        assertNull(HostPinLookup.find(records, shared, "dev-unknown", null))
        assertEquals("explicit host-B identity selects only host-B pin, never host-A", pinB, HostPinLookup.find(records, shared, "devA", "host-B")?.value)
        assertFalse(HostPinLookup.find(records, shared, "devA", "host-B")?.value === pinA)
        assertNull(HostPinLookup.find(records, shared, null, "host-C"))
        assertNull(HostPinLookup.find(records, "wss://other.example.com", null, null))
    }

    @Test fun rePairedSameHostIdentityFindsPinWithNewDeviceId() {
        val found = HostPinLookup.find(records, shared, "devNew", "host-A")?.value
        assertEquals(pinA, found)
        assertNotNull(found)
    }

    @Test fun originOnlyLegacyPinMatchesOriginOnlyQueriesAndPinMatchesIsStrict() {
        val legacy = mapOf("l" to PinnedHostSecurity(null, null, false, "wss://legacy.example.com", null))
        assertNotNull(HostPinLookup.find(legacy, "wss://legacy.example.com", null, null))
        assertNull(HostPinLookup.find(legacy, "wss://other.example.com", null, null))
        // Identity-bound pin never matches by bare origin in pinMatches either.
        assertFalse(HostPinLookup.pinMatches(pinA, shared, null, null))
        assertTrue(HostPinLookup.pinMatches(pinA, shared, "devA", null))
        assertTrue(HostPinLookup.pinMatches(pinA, shared, null, "host-A"))
        assertFalse(HostPinLookup.pinMatches(pinA, shared, "devB", "host-A"))
        assertFalse(HostPinLookup.pinMatches(pinB, shared, "devA", "host-B"))
        assertTrue(HostPinLookup.pinMatches(legacy.values.first(), "wss://legacy.example.com", "devAny", null))
    }
}