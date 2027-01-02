package dev.dsh.whale

import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.PairingOutcome
import dev.dsh.whale.core.StandaloneRelay
import dev.dsh.whale.core.StandaloneRelayBinding
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.security.DeviceSignerKind
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val routeA: String = StandaloneRelay.encodeBase64Url(ByteArray(16) { it.toByte() })
private val routeB: String = StandaloneRelay.encodeBase64Url(ByteArray(16) { (it + 20).toByte() })
private val pinA: String = StandaloneRelay.encodeBase64Url(ByteArray(32) { (it + 1).toByte() })

class PairingAttemptStandaloneTest {
    private class FakeStandaloneHost {
        val bindingA = StandaloneRelayBinding("standalone-v1", "wss://shared.example.org:8443", routeA, pinA)
        val bindingB = StandaloneRelayBinding("standalone-v1", "wss://shared.example.org:8443", routeB, null)

        var origin = bindingA.publicOrigin
        var directOrigins = emptyList<String>()
        var relayOrigin: String? = bindingA.publicOrigin
        var rawStandalone: List<String?>? = listOf("standalone-v1", bindingA.publicOrigin, routeA, pinA)
        var credential: DeviceCredential? = DeviceCredential("token-A", "dev-A", "p256", bindingA.publicOrigin, relayProvider = "standalone-v1", publicOrigin = bindingA.publicOrigin, routeId = routeA, relayPin = pinA)
        var storeOrigin = bindingA.publicOrigin
        var selectedSessionId: String? = "session-A"
        var activeHostId: String? = "host-A"
        var ledgerIds = setOf("host-A")
        var restoreCount = 0
        var pairCalls = 0
        var prepareCount = 0
        var failPairWith: Throwable? = null
        var onPairedHook: (() -> Unit)? = null

        fun snapshotValue() = PairingHostSnapshot(
            routes = RouteSnapshot(origin, directOrigins, relayOrigin, rawStandalone),
            credential = credential,
            storeOrigin = storeOrigin,
            selectedSessionId = selectedSessionId,
            activeHostId = activeHostId,
            ledgerHostIds = ledgerIds,
        )

        val hooks = object : PairingAttemptHooks {
            override fun snapshot() = snapshotValue()
            override fun isLivePaired() = true
            override fun setPairingBootstrapToken(token: String?) {
            }
            override fun applyPairingRoute(parsed: BootstrapToken) {
                val b = parsed.standalone!!
                origin = b.publicOrigin
                relayOrigin = b.publicOrigin
                directOrigins = parsed.directOrigins
                rawStandalone = listOf(b.relayProvider, b.publicOrigin, b.routeId, b.relayPin)
                credential = null
                storeOrigin = origin
                activeHostId = null
            }
            override suspend fun awaitLive(timeoutMillis: Long) = LinkState.Live(false)
            override suspend fun preparePairing(parsed: BootstrapToken) { prepareCount++ }
            override suspend fun pair(rawToken: String): PairingOutcome {
                pairCalls++
                failPairWith?.let { throw it }
                return PairingOutcome("token-B", "dev-B", DeviceSignerKind.KEYSTORE)
            }
            override fun persistPairedCredential(outcome: PairingOutcome) {
                credential = DeviceCredential(outcome.deviceToken, outcome.deviceId, "p256", origin)
            }
            override suspend fun onPaired(outcome: PairingOutcome, relayOrigin: String?) {
                ledgerIds = ledgerIds + "host-B"
                activeHostId = "host-B"
                onPairedHook?.invoke()
            }
            override fun reconnectAfterPairing() {}
            override fun restore(snapshot: PairingHostSnapshot) {
                restoreCount++
                origin = snapshot.routes.origin
                directOrigins = snapshot.routes.directOrigins
                relayOrigin = snapshot.routes.relayOrigin
                rawStandalone = snapshot.routes.rawStandalone
                credential = snapshot.credential
                storeOrigin = snapshot.storeOrigin
                selectedSessionId = snapshot.selectedSessionId
                activeHostId = snapshot.activeHostId
                ledgerIds = snapshot.ledgerHostIds
            }
        }
    }

    @Test fun failedStandalonePairingRestoresOriginalHostTokenPinAndRouteSnapshot() = runTest {
        val h = FakeStandaloneHost()
        h.failPairWith = IOException("simulated transport failure with token=do-not-leak")
        val target = BootstrapToken(token = "ticket-B", origin = h.bindingB.publicOrigin, relayOrigin = h.bindingB.publicOrigin, standalone = h.bindingB)
        val err = runCatching { runPairingAttempt(target.token, target, "already", h.hooks) }.exceptionOrNull()
        assertTrue(err is IOException)
        assertEquals(1, h.restoreCount)
        assertEquals(1, h.pairCalls)
        assertEquals(h.bindingA.publicOrigin, h.origin)
        assertEquals(listOf("standalone-v1", h.bindingA.publicOrigin, routeA, pinA), h.rawStandalone)
        assertEquals("token-A", h.credential?.deviceToken)
        assertEquals(routeA, h.credential?.routeId)
        assertEquals("host-A", h.activeHostId)
        assertEquals(setOf("host-A"), h.ledgerIds)
        assertEquals("session-A", h.selectedSessionId)
    }

    @Test fun identityConflictThrownAfterPartialLedgerMutationRollsBackTokenAndHost() = runTest {
        val h = FakeStandaloneHost()
        h.onPairedHook = {
            h.credential = DeviceCredential("token-OVERWRITTEN", "dev-X", "p256", h.origin)
            throw dev.dsh.whale.core.StandaloneBindingException(
                dev.dsh.whale.core.StandaloneFailureInfo(dev.dsh.whale.core.StandaloneErrorCode.IDENTITY_CONFLICT),
            )
        }
        val target = BootstrapToken(token = "ticket-B", origin = h.bindingB.publicOrigin, relayOrigin = h.bindingB.publicOrigin, standalone = h.bindingB)
        val err = runCatching { runPairingAttempt(target.token, target, "already", h.hooks) }.exceptionOrNull()
        assertTrue(err is dev.dsh.whale.core.StandaloneBindingException)
        assertEquals(1, h.restoreCount)
        assertEquals("token-A", h.credential?.deviceToken)
        assertEquals("host-A", h.activeHostId)
        assertEquals(setOf("host-A"), h.ledgerIds)
        assertEquals(h.bindingA.publicOrigin, h.origin)
        assertEquals(listOf("standalone-v1", h.bindingA.publicOrigin, routeA, pinA), h.rawStandalone)
    }
    @Test fun gatewayHttp404FailureDuringBootstrapRestoresPreviousStandaloneHost() = runTest {
        val h = FakeStandaloneHost()
        val baseHooks = h.hooks
        val hooks = object : PairingAttemptHooks by baseHooks {
            override suspend fun awaitLive(timeoutMillis: Long): LinkState.Live {
                throw PairingLinkUnavailable(404, "unknown-route")
            }
        }
        val target = BootstrapToken(token = "ticket-B", origin = h.bindingB.publicOrigin, relayOrigin = h.bindingB.publicOrigin, standalone = h.bindingB)
        val err = runCatching { runPairingAttempt(target.token, target, "already", hooks) }.exceptionOrNull()
        assertTrue(err is PairingLinkUnavailable)
        assertEquals(404, (err as PairingLinkUnavailable).gatewayStatus)
        assertEquals(0, h.pairCalls)
        assertEquals(h.bindingA.publicOrigin, h.origin)
        assertEquals("token-A", h.credential?.deviceToken)
        assertEquals(listOf("standalone-v1", h.bindingA.publicOrigin, routeA, pinA), h.rawStandalone)
    }
}