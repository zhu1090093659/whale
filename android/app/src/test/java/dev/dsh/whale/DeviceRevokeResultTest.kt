package dev.dsh.whale

import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.ops.OpsMethod
import dev.dsh.whale.ops.OpsTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DeviceRevokeResultTest {

    private class FakeOpsTransport(
        private val response: JsonObject? = null,
        private val error: Throwable? = null,
        linkState: LinkState = LinkState.Live(paired = true),
        caps: Set<String> = setOf("host.ops.v1"),
    ) : OpsTransport {
        override val capabilities = MutableStateFlow(caps)
        override val link = MutableStateFlow(linkState)
        override val signals: Flow<BridgeSignal> = emptyFlow()
        var requestCount = 0
            private set
        var lastMethod: String? = null
            private set
        var lastPayload: JsonObject? = null
            private set

        override suspend fun requestElement(method: String, payload: JsonObject): JsonElement {
            requestCount += 1
            lastMethod = method
            lastPayload = payload
            error?.let { throw it }
            return response ?: JsonObject(emptyMap())
        }
    }

    @Test fun explicitRevokedTrueSucceedsInSingleRequest() = runBlocking {
        val transport = FakeOpsTransport(buildJsonObject { put("revoked", true); put("ok", false) })
        val result = performDeviceRevoke(transport, "dev-1")
        assertEquals(true, result.first)
        assertNull(result.second)
        assertEquals(1, transport.requestCount)
        assertEquals(OpsMethod.DEVICES_REVOKE, transport.lastMethod)
        assertEquals("dev-1", transport.lastPayload?.get("deviceId")?.toString()?.trim('"'))
    }

    @Test fun okTrueWithRevokedFalseFailsWithoutRetry() = runBlocking {
        val transport = FakeOpsTransport(buildJsonObject { put("ok", true); put("revoked", false) })
        val result = performDeviceRevoke(transport, "dev-2")
        assertFalse(result.first)
        assertNotNull(result.second)
        assertEquals(1, transport.requestCount)
    }

    @Test fun onlyOkTrueOrMissingRevokedFails() = runBlocking {
        val onlyOk = FakeOpsTransport(buildJsonObject { put("ok", true) })
        val onlyOkResult = performDeviceRevoke(onlyOk, "dev-3")
        assertFalse(onlyOkResult.first)
        assertNotNull(onlyOkResult.second)
        assertEquals(1, onlyOk.requestCount)

        val empty = FakeOpsTransport(buildJsonObject { })
        val emptyResult = performDeviceRevoke(empty, "dev-4")
        assertFalse(emptyResult.first)
        assertNotNull(emptyResult.second)
        assertEquals(1, empty.requestCount)

        assertFalse(deviceRevokeConfirmed(buildJsonObject { put("revoked", 1) }))
        assertTrue(deviceRevokeConfirmed(buildJsonObject { put("revoked", true) }))
    }

    @Test fun transportErrorReturnsFailureCodeWithoutRetry() = runBlocking {
        val refused = FakeOpsTransport(error = BridgeFailure("revoke-denied", "denied"))
        val refusedResult = performDeviceRevoke(refused, "dev-5")
        assertFalse(refusedResult.first)
        assertEquals("revoke-denied", refusedResult.second)
        assertEquals(1, refused.requestCount)

        val generic = FakeOpsTransport(error = IllegalStateException("boom"))
        val genericResult = performDeviceRevoke(generic, "dev-6")
        assertFalse(genericResult.first)
        assertEquals("revoke-failed", genericResult.second)
        assertEquals(1, generic.requestCount)
    }

    @Test fun cancellationPropagatesWithoutRetry() = runBlocking {
        val cancelling = FakeOpsTransport(error = CancellationException("cancelled"))
        try {
            performDeviceRevoke(cancelling, "dev-7")
            fail("Expected CancellationException to propagate")
        } catch (cancel: CancellationException) {
            assertEquals("cancelled", cancel.message)
        }
        assertEquals(1, cancelling.requestCount)
    }

    @Test fun unavailableLinkOrCapabilitySkipsRequest() = runBlocking {
        assertFalse(performDeviceRevoke(null, "dev-8").first)

        val deadLink = FakeOpsTransport(buildJsonObject { put("revoked", true) }, linkState = LinkState.Live(paired = false))
        assertFalse(performDeviceRevoke(deadLink, "dev-9").first)
        assertEquals(0, deadLink.requestCount)

        val noCap = FakeOpsTransport(buildJsonObject { put("revoked", true) }, caps = setOf("jobs.v1"))
        assertFalse(performDeviceRevoke(noCap, "dev-10").first)
        assertEquals(0, noCap.requestCount)
    }
}
