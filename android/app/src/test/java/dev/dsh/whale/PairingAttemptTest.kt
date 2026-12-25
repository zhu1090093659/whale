package dev.dsh.whale

import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.PairingOutcome
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.security.DeviceSignerKind
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingAttemptTest {
    private class FakePairingHost {
        var origin = "ws://192.168.1.10:8080"
        var directOrigins = listOf("ws://192.168.1.10:8080", "ws://wan-a.example:8080")
        var relayOrigin: String? = "wss://relay-a.example"
        var credential: DeviceCredential? = DeviceCredential("token-A", "dev-A", "p256", relayOrigin)
        var storeOrigin = "ws://192.168.1.10:8080"
        var selectedSessionId: String? = "session-A"
        var activeHostId: String? = "host-A"
        var ledgerIds = setOf("host-A")
        var liveLink: LinkState = LinkState.Live(paired = true)
        var targetLivePaired = false
        var failDuringApplyRoute = false
        var pairImpl: suspend () -> PairingOutcome = { PairingOutcome("token-B", "dev-B", DeviceSignerKind.KEYSTORE) }
        var onPairedImpl: suspend () -> Unit = {}
        val pairEntered = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val bearerTokensOfferedOnTargetDial = mutableListOf<String?>()
        var restoreCount = 0
        var pairCalls = 0
        var reconnectedAfterPairing = false

        fun snapshotValue(): PairingHostSnapshot = PairingHostSnapshot(
            routes = RouteSnapshot(origin, directOrigins, relayOrigin),
            credential = credential,
            storeOrigin = storeOrigin,
            selectedSessionId = selectedSessionId,
            activeHostId = activeHostId,
            ledgerHostIds = ledgerIds,
        )

        val hooks = object : PairingAttemptHooks {
            override fun snapshot(): PairingHostSnapshot {
                events.add("snapshot")
                return snapshotValue()
            }
            override fun isLivePaired(): Boolean = (liveLink as? LinkState.Live)?.paired == true
            override fun applyPairingRoute(parsed: BootstrapToken) {
                events.add("applyRoute")
                directOrigins = parsed.directOrigins
                relayOrigin = parsed.relayOrigin
                parsed.origin?.let { origin = it }
                if (failDuringApplyRoute) throw IOException("switch failed mid-apply")
                credential = null
                storeOrigin = origin
                liveLink = LinkState.Live(paired = false)
                bearerTokensOfferedOnTargetDial.add(credential?.deviceToken)
            }
            override suspend fun awaitLive(timeoutMillis: Long): LinkState.Live {
                events.add("awaitLive")
                liveLink = LinkState.Live(targetLivePaired)
                return LinkState.Live(targetLivePaired)
            }
            override suspend fun preparePairing(relayOrigin: String?) { events.add("prepare") }
            override suspend fun pair(rawToken: String): PairingOutcome {
                pairCalls += 1
                pairEntered.complete(Unit)
                return pairImpl()
            }
            override fun persistPairedCredential(outcome: PairingOutcome) {
                credential = DeviceCredential(outcome.deviceToken, outcome.deviceId, outcome.signerKind.wireName, origin)
            }
            override suspend fun onPaired(outcome: PairingOutcome, relayOrigin: String?) = onPairedImpl()
            override fun reconnectAfterPairing() { reconnectedAfterPairing = true }
            override fun restore(snapshot: PairingHostSnapshot) {
                events.add("restore")
                restoreCount += 1
                origin = snapshot.routes.origin
                directOrigins = snapshot.routes.directOrigins
                relayOrigin = snapshot.routes.relayOrigin
                credential = snapshot.credential
                storeOrigin = snapshot.storeOrigin
                selectedSessionId = snapshot.selectedSessionId
                activeHostId = snapshot.activeHostId
                ledgerIds = snapshot.ledgerHostIds
                liveLink = LinkState.Live(credential != null)
            }
        }
    }

    private val parsedB = BootstrapToken(
        token = "raw-b-token",
        origin = "ws://192.168.1.20:8080",
        relayOrigin = "wss://relay-b.example",
        candidates = listOf(
            dev.dsh.whale.core.RouteCandidate.legacyDirect("ws://192.168.1.20:8080")!!,
            dev.dsh.whale.core.RouteCandidate.legacyRelay("wss://relay-b.example")!!,
        ),
    )

    private fun assertBackOnHostA(h: FakePairingHost) {
        assertEquals("ws://192.168.1.10:8080", h.origin)
        assertEquals(listOf("ws://192.168.1.10:8080", "ws://wan-a.example:8080"), h.directOrigins)
        assertEquals("wss://relay-a.example", h.relayOrigin)
        assertEquals("token-A", h.credential?.deviceToken)
        assertEquals("ws://192.168.1.10:8080", h.storeOrigin)
        assertEquals("session-A", h.selectedSessionId)
        assertEquals("host-A", h.activeHostId)
        assertEquals(setOf("host-A"), h.ledgerIds)
        assertEquals(1, h.restoreCount)
        assertTrue(h.bearerTokensOfferedOnTargetDial.isNotEmpty())
        assertTrue(h.bearerTokensOfferedOnTargetDial.none { it != null })
    }

    @Test fun snapshotPrecedesRouteMutationAndAlreadyPairedRestoresEverything() = runTest {
        val h = FakePairingHost()
        h.targetLivePaired = true
        val error = runCatching { runPairingAttempt(parsedB.token, parsedB, "already paired", h.hooks) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals("already paired", error?.message)
        assertEquals("snapshot", h.events.first())
        assertTrue(h.events.indexOf("snapshot") < h.events.indexOf("applyRoute"))
        assertBackOnHostA(h)
        assertEquals(0, h.pairCalls)
    }

    @Test fun alreadyPairedWithoutRouteChangeRefusesWithoutTouchingRoutesOrStores() = runTest {
        val h = FakePairingHost()
        val bare = BootstrapToken("bare-token")
        val error = runCatching { runPairingAttempt("bare-token", bare, "already paired", h.hooks) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals(listOf("snapshot"), h.events)
        assertEquals(0, h.restoreCount)
        assertEquals(0, h.pairCalls)
        assertEquals("token-A", h.credential?.deviceToken)
        assertEquals("ws://192.168.1.10:8080", h.origin)
    }

    @Test fun failureDuringApplyRouteStillRestoresSnapshot() = runTest {
        val h = FakePairingHost()
        h.failDuringApplyRoute = true
        val error = runCatching { runPairingAttempt(parsedB.token, parsedB, "already paired", h.hooks) }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(1, h.restoreCount)
        assertEquals("token-A", h.credential?.deviceToken)
        assertEquals("ws://192.168.1.10:8080", h.origin)
        assertEquals("ws://192.168.1.10:8080", h.storeOrigin)
    }

    @Test fun pairExceptionAndOnPairedExceptionRestoreRoutesCredentialAndLedger() = runTest {
        val pairFail = FakePairingHost()
        pairFail.pairImpl = { throw IOException("pair.begin failed") }
        val pairError = runCatching { runPairingAttempt(parsedB.token, parsedB, "already paired", pairFail.hooks) }.exceptionOrNull()
        assertTrue(pairError is IOException)
        assertBackOnHostA(pairFail)

        val followUpFail = FakePairingHost()
        followUpFail.onPairedImpl = {
            followUpFail.ledgerIds = followUpFail.ledgerIds + "host-B"
            followUpFail.activeHostId = "host-B"
            throw IllegalStateException("ledger quota")
        }
        val followError = runCatching { runPairingAttempt(parsedB.token, parsedB, "already paired", followUpFail.hooks) }.exceptionOrNull()
        assertTrue(followError is IllegalStateException)
        assertNotNull(followUpFail.credential)
        assertBackOnHostA(followUpFail)
    }

    @Test fun cancellationDuringPairRestoresSnapshotUnderCancelledJob() = runBlocking {
        withTimeout(5_000) {
            val h = FakePairingHost()
            h.pairImpl = {
                awaitCancellation()
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val job = scope.launch { runPairingAttempt(parsedB.token, parsedB, "already paired", h.hooks) }
            withTimeout(3_000) { h.pairEntered.await() }
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertBackOnHostA(h)
        }
    }

    @Test fun successfulPairingKeepsNewRouteAndCredentialWithoutRestoring() = runTest {
        val h = FakePairingHost()
        runPairingAttempt(parsedB.token, parsedB, "already paired", h.hooks)
        assertEquals(0, h.restoreCount)
        assertEquals("ws://192.168.1.20:8080", h.origin)
        assertEquals("token-B", h.credential?.deviceToken)
        assertEquals(1, h.pairCalls)
        assertTrue(h.reconnectedAfterPairing)
        assertTrue(h.bearerTokensOfferedOnTargetDial.none { it == "token-A" })
        assertFalse(h.restoreCount > 0)
    }
}

