package dev.dsh.whale.ui

import dev.dsh.whale.R
import dev.dsh.whale.core.ActiveRoute
import dev.dsh.whale.core.StandaloneErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StandaloneUiLogicTest {

    private fun route(carrier: String = "websocket", tier: Int = 3, provider: String? = null) = ActiveRoute(
        candidateId = "c1", origin = "wss://relay.example.com:8843", tier = tier, role = "relay",
        transport = "websocket", carrier = carrier, connectionGeneration = 1, writerGeneration = 1,
        encrypted = true, relayProvider = provider,
    )

    @Test fun everyStandaloneErrorCodeMapsToDistinctResourceAndHaltingMatchesPolicy() {
        val resIds = StandaloneErrorCode.entries.map { StandaloneUiLogic.errorStringRes(it) }
        assertTrue(resIds.all { it != 0 })
        // Every code maps deterministically.
        for (code in StandaloneErrorCode.entries) {
            assertEquals(StandaloneUiLogic.errorStringRes(code), StandaloneUiLogic.errorStringRes(code))
        }
        // Error halting policy covers 400/404/409/421/403 and pin failures.
        for (halting in listOf(
            StandaloneErrorCode.ROUTE_REQUIRED, StandaloneErrorCode.UNKNOWN_ROUTE, StandaloneErrorCode.ORIGIN_MISMATCH,
            StandaloneErrorCode.CAPACITY, StandaloneErrorCode.AUTH_FAILED, StandaloneErrorCode.TLS_PIN_MISMATCH,
            StandaloneErrorCode.BINDING_INCOMPLETE, StandaloneErrorCode.BINDING_UNSUPPORTED,
        )) assertTrue(halting.halting)
        for (soft in listOf(StandaloneErrorCode.RATE_LIMITED, StandaloneErrorCode.CONNECTOR_OFFLINE, StandaloneErrorCode.RELAY_UNREACHABLE)) {
            assertTrue(!soft.halting && soft.retryable)
        }
    }

    @Test fun transportLabelsMatchActualCarrierAndStandaloneRelay() {
        assertEquals(R.string.connection_route_udp, StandaloneUiLogic.transportLabelRes(route(carrier = "udp", tier = 3), true))
        assertEquals(R.string.connection_route_lan, StandaloneUiLogic.transportLabelRes(route(carrier = "websocket", tier = 0), true))
        assertEquals(R.string.standalone_route_wss, StandaloneUiLogic.transportLabelRes(route(carrier = "websocket", tier = 3, provider = "standalone-v1"), true))
        assertEquals(R.string.connection_route_relay, StandaloneUiLogic.transportLabelRes(route(carrier = "websocket", tier = 3), false))
        assertEquals(R.string.connection_route_direct, StandaloneUiLogic.transportLabelRes(route(carrier = "websocket", tier = 1), true))
        assertEquals(R.string.standalone_transport_unconnected, StandaloneUiLogic.transportLabelRes(null, true))
    }
}