package dev.dsh.whale.ui.ops

import dev.dsh.whale.core.BridgeFailure
import dev.dsh.whale.core.BridgeSignal
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.ops.DeviceSummary
import dev.dsh.whale.ops.DiagnosticsOpsStore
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

class DiagnosticsSelfRevokeTest {
    private class RevokeFakeTransport(
        var devicesReply: JsonObject,
        var revokeReply: JsonObject? = buildJsonObject { put("revoked", true) },
        var revokeError: Throwable? = null,
    ) : OpsTransport {
        override val capabilities = MutableStateFlow(setOf("host.ops.v1"))
        override val link = MutableStateFlow<LinkState>(LinkState.Live(paired = true))
        override val signals: Flow<BridgeSignal> = emptyFlow()
        val methods = mutableListOf<String>()

        override suspend fun requestElement(method: String, payload: JsonObject): JsonElement {
            methods.add(method)
            when (method) {
                OpsMethod.DEVICES_LIST -> return devicesReply
                OpsMethod.DEVICES_REVOKE -> {
                    revokeError?.let { throw it }
                    return revokeReply ?: JsonObject(emptyMap())
                }
                else -> return JsonObject(emptyMap())
            }
        }
    }

    private fun deviceJson(id: String, current: Boolean) = buildJsonObject {
        put("deviceId", id)
        put("fingerprint", "fp-$id")
        put("current", current)
    }

    private fun devicesBody(vararg rows: JsonObject) = buildJsonObject {
        put("devices", kotlinx.serialization.json.JsonArray(rows.toList()))
    }


    @Test fun selfRevokeConfirmedRunsCleanupOnceAndDoesNotRefreshDevices() = runBlocking {
        val transport = RevokeFakeTransport(devicesReply = devicesBody(deviceJson("self-1", true), deviceJson("other-1", false)))
        val store = DiagnosticsOpsStore(transport)
        store.loadDevices()
        val target = store.state.value.devices.single { it.isCurrent }
        transport.methods.clear()
        var cleanupCalls = 0

        val effect = performDiagnosticsRevoke(target, store, onSelfRevoked = { cleanupCalls++ })

        assertEquals(DiagnosticsRevokeEffect.SELF_REVOKED_CLEANED_UP, effect)
        assertEquals(1, cleanupCalls)
        assertTrue(store.state.value.selfRevoked)
        assertEquals(listOf(OpsMethod.DEVICES_REVOKE), transport.methods)
        assertTrue(store.state.value.devices.none { it.deviceId == "self-1" })
    }

    @Test fun nonCurrentRevokeConfirmedOnlyRefreshesDevicesWithoutCleanup() = runBlocking {
        val transport = RevokeFakeTransport(devicesReply = devicesBody(deviceJson("self-1", true), deviceJson("other-1", false)))
        val store = DiagnosticsOpsStore(transport)
        store.loadDevices()
        val target = store.state.value.devices.single { it.deviceId == "other-1" }
        // After revoke the host roster no longer lists other-1.
        transport.devicesReply = devicesBody(deviceJson("self-1", true))
        transport.methods.clear()
        var cleanupCalls = 0

        val effect = performDiagnosticsRevoke(target, store, onSelfRevoked = { cleanupCalls++ })

        assertEquals(DiagnosticsRevokeEffect.OTHER_DEVICE_REFRESHED, effect)
        assertEquals(0, cleanupCalls)
        assertFalse(store.state.value.selfRevoked)
        assertEquals(listOf(OpsMethod.DEVICES_REVOKE, OpsMethod.DEVICES_LIST), transport.methods)
        assertEquals(listOf("self-1"), store.state.value.devices.map { it.deviceId })
    }

    @Test fun revokedFalseTimeoutAndDisconnectNeverRunCleanup() = runBlocking {
        // 1) Explicit revoked:false (e.g. device not on roster).
        val refusedTransport = RevokeFakeTransport(
            devicesReply = devicesBody(deviceJson("self-1", true)),
            revokeReply = buildJsonObject { put("revoked", false) },
        )
        val refusedStore = DiagnosticsOpsStore(refusedTransport)
        refusedStore.loadDevices()
        var cleanupCalls = 0
        assertEquals(
            DiagnosticsRevokeEffect.NOT_REVOKED,
            performDiagnosticsRevoke(refusedStore.state.value.devices.single(), refusedStore, onSelfRevoked = { cleanupCalls++ }),
        )
        assertEquals(0, cleanupCalls)
        assertFalse(refusedStore.state.value.selfRevoked)

        // 2) Timeout / socket closed around reply (host never confirmed revoked:true to caller).
        for (error in listOf(IllegalStateException("request timed out"), BridgeFailure("disconnected", "socket closed"))) {
            val t = RevokeFakeTransport(devicesReply = devicesBody(deviceJson("self-1", true)), revokeError = error)
            val s = DiagnosticsOpsStore(t)
            s.loadDevices()
            assertEquals(
                DiagnosticsRevokeEffect.NOT_REVOKED,
                performDiagnosticsRevoke(s.state.value.devices.single(), s, onSelfRevoked = { cleanupCalls++ }),
            )
            assertFalse(s.state.value.selfRevoked)
            assertNotNull(s.state.value.revokeError)
        }
        assertEquals(0, cleanupCalls)

        // 3) Cancellation propagates and never cleans up.
        val cancelT = RevokeFakeTransport(devicesReply = devicesBody(deviceJson("self-1", true)), revokeError = CancellationException("cancelled"))
        val cancelS = DiagnosticsOpsStore(cancelT)
        cancelS.loadDevices()
        try {
            performDiagnosticsRevoke(cancelS.state.value.devices.single(), cancelS, onSelfRevoked = { cleanupCalls++ })
            fail("Expected CancellationException")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(0, cleanupCalls)
        assertNull(cancelS.state.value.revokeNotice)
    }

    @Test fun missingServicesFallbackIsSafeNoOp() {
        assertFalse(forgetActivePairedHostAfterSelfRevoke(null))
    }
}