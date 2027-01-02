package dev.dsh.whale

import android.app.Application
import android.content.Context
import dev.dsh.whale.account.HostLedgerException
import dev.dsh.whale.account.HostQuotaException
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.StandaloneRelay
import dev.dsh.whale.core.StandaloneSessionState
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.long
import dev.dsh.whale.core.parseOrThrow
import dev.dsh.whale.core.string
import dev.dsh.whale.host.HostDeepLinks
import dev.dsh.whale.security.DeviceSignerKind
import java.net.InetAddress
import java.security.Provider
import java.security.Security
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import java.security.spec.AlgorithmParameterSpec
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AndroidServicesSwitchSafetyTest {



    private inner class PlainWsServer(private val marker: String) {
        val server = MockWebServer()
        val sockets = CopyOnWriteArrayList<WebSocket>()
        val promptRequests = LinkedBlockingQueue<Pair<Long, WebSocket>>()
        val presetRequests = LinkedBlockingQueue<Pair<Long, WebSocket>>()

        fun start(): PlainWsServer {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = wsResponse()
            }
            return this
        }

        private fun wsResponse(): MockResponse = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sockets.add(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = runCatching { WireJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
                if (obj.string("t") != "req") return
                val id = obj.long("id") ?: return
                when (val method = obj.string("m")) {
                    ProtocolV1.Method.HELLO -> webSocket.send(
                        buildJsonObject {
                            put("t", "res")
                            put("id", id)
                            put("ok", true)
                            put("r", buildJsonObject {
                                put("proto", 1)
                                put("minor", 23)
                                put("server", "switch-safety")
                                put("resume", "snapshot")
                                put("auth", "paired")
                                putJsonArray("capabilities") {}
                            })
                        }.toString(),
                    )
                    ProtocolV1.Method.SESSION_PROMPT -> promptRequests.offer(id to webSocket)
                    ProtocolV1.Method.PRESETS_LIST -> presetRequests.offer(id to webSocket)
                    else -> webSocket.send(okFrame(id, buildJsonObject { put("via", marker) }))
                }
            }
        })

        fun origin(): String = BridgeClient.normalizeOrigin("http://127.0.0.1:" + server.port + "/")


        fun shutdown() {
            sockets.forEach { runCatching { it.cancel() } }
            runCatching { server.shutdown() }
        }
    }

    private val servers = mutableListOf<PlainWsServer>()
    private var keyStoreProvider: Provider? = null

    @Before fun setUp() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("whale.host.v1", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("whale.domain.v1", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("whale.account.v1", Context.MODE_PRIVATE).edit().clear().commit()
        val p = object : Provider("AndroidKeyStore", 1.0, "test") {
            init {
                put("KeyStore.AndroidKeyStore", "org.bouncycastle.jcajce.provider.keystore.bc.BcKeyStoreSpi\$Std")
                put("KeyGenerator.AES", FixedAesGenerator::class.java.name)
            }
        }
        Security.addProvider(p)
        keyStoreProvider = p
    }

    @After fun tearDown() {
        servers.forEach { it.shutdown() }
        servers.clear()
        keyStoreProvider?.let { Security.removeProvider(it.name) }
        keyStoreProvider = null
    }

    private fun okFrame(id: Long, result: JsonObject): String = buildJsonObject {
        put("t", "res"); put("id", id); put("ok", true); put("r", result)
    }.toString()

    private fun server(marker: String): PlainWsServer = PlainWsServer(marker).start().also { servers.add(it) }

    private fun legacyHost(id: String, origin: String, deviceId: String, relay: String? = null) = PairedHost(
        id = id, alias = id, origin = origin, relayOrigin = relay, deviceId = deviceId,
        pairedAtEpochSeconds = 100, lastUsedAtEpochSeconds = 100, vaultHostId = "vh-" + id,
    )

    private fun standaloneHost(id: String, publicOrigin: String, routeId: String, deviceId: String) = PairedHost(
        id = id, alias = id, origin = publicOrigin, relayOrigin = publicOrigin, deviceId = deviceId,
        pairedAtEpochSeconds = 100, lastUsedAtEpochSeconds = 100, vaultHostId = "vh-" + id,
        relayProvider = "standalone-v1", publicOrigin = publicOrigin, routeId = routeId,
    )

    private fun newServices(): Pair<CoreContainer, AndroidServices> {
        val app = RuntimeEnvironment.getApplication()
        val core = CoreContainer(app, allowLoopbackCandidatesForTesting = true)
        val services = AndroidServices(app, core)
        return core to services
    }

    private suspend fun activateAndDial(services: AndroidServices, host: PairedHost) {
        assertTrue(services.selectHost(host.id))
        withTimeout(10_000) {
            services.core.bridge.link.first { it is LinkState.Live && it.paired }
        }
    }


    @Test fun pendingWritesBlockSelectHostToOfficialAndStandaloneAndKeepOfficialQuota() = runBlocking {
        val localServer = server("lan-a")
        val localOrigin = localServer.origin()
        val officialOrigin = "wss://8957f5eb13560cdc.dsh-market.com"
        val official2Origin = "wss://relay.chatwithai.icu"
        val official3Origin = "wss://eu.dsh-market.com"
        val hLocal = legacyHost("host-local-a", localOrigin, "dev-local-a")
        val hOff1 = legacyHost("host-off-1", officialOrigin, "dev-off-1", officialOrigin)
        val hOff2 = legacyHost("host-off-2", official2Origin, "dev-off-2", official2Origin)
        val hOff3 = legacyHost("host-off-3", official3Origin, "dev-off-3", official3Origin)
        val routeA = StandaloneRelay.encodeBase64Url(ByteArray(16) { it.toByte() })
        val routeB = StandaloneRelay.encodeBase64Url(ByteArray(16) { (it + 50).toByte() })
        val hStandaloneB = standaloneHost("host-standalone-b", "wss://203.0.113.50:8443", routeA, "dev-sb")
        val hStandaloneC = standaloneHost("host-standalone-c", "wss://203.0.113.60:8443", routeB, "dev-sc")

        val (core, services) = newServices()
        try {
            // Official 2-host cap intact; pure personal relay entries remain addable beyond it.
            services.hosts.add(hOff1, "token-off-1")
            services.hosts.add(hOff2, "token-off-2")
            var quotaBlocked = false
            try {
                services.hosts.add(hOff3, "token-off-3")
            } catch (e: HostQuotaException) {
                quotaBlocked = true
            }
            assertTrue("third official host must still be rejected by official quota", quotaBlocked)
            services.hosts.add(hStandaloneB, "token-sb")
            services.hosts.add(hStandaloneC, "token-sc")
            services.hosts.add(hLocal, "token-local-a")

            activateAndDial(services, hLocal)
            assertEquals("token-local-a", core.credentials.load()?.deviceToken)
            assertEquals(localOrigin, core.origin)

            // A genuinely in-flight read RPC does NOT trip the unconfirmed-write guard.
            val readJob = async { core.bridge.request(ProtocolV1.Method.PRESETS_LIST) }
            val pendingPreset = withContext(Dispatchers.IO) { localServer.presetRequests.poll(5, TimeUnit.SECONDS) }
            assertNotNull("presets.list must be in flight on server", pendingPreset)
            assertFalse(core.bridge.hasPendingWrites())
            pendingPreset!!.second.send(okFrame(pendingPreset.first, buildJsonObject {}))
            readJob.await()
            assertFalse(core.bridge.hasPendingWrites())

            val promptCall = async {
                core.bridge.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "write-1") })
            }
            try {
                withTimeout(5_000) { while (!core.bridge.hasPendingWrites()) delay(20) }

                // From local -> official, local -> standalone, local -> other local all refused with notice.
                assertFalse(services.selectHost(hOff1.id))
                assertFalse(services.selectHost(hStandaloneB.id))
                assertFalse(services.selectHost(hStandaloneC.id))
                assertEquals(R.string.host_switch_pending_writes, services.hostSwitchBlockedNotice.value)

                assertEquals(hLocal.id, services.hosts.activeId)
                assertEquals(localOrigin, core.origin)
                assertEquals("token-local-a", core.credentials.load()?.deviceToken)
                assertEquals("token-local-a", services.hosts.token(hLocal.id))

                // preparePairing also blocks before any route/ticket/store change, for standalone and legacy.
                val qr = "wss://203.0.113.90:8443/ios/v1#token=" +
                    StandaloneRelay.encodeBase64Url(ByteArray(32) { 9 }) +
                    "&relay=standalone-v1&route=" + StandaloneRelay.encodeBase64Url(ByteArray(16) { it.toByte() })
                val standaloneTicket = BootstrapToken.parseOrThrow(qr)
                val legacyTicket = BootstrapToken(token = "legacy-tok", origin = "ws://192.168.1.99:8099")
                val hooks = services.pairingAttemptHooks()

                val standaloneErr = runCatching { hooks.preparePairing(standaloneTicket) }.exceptionOrNull()
                assertTrue(standaloneErr is PendingWritesBlockSwitchException)
                val legacyErr = runCatching { hooks.preparePairing(legacyTicket) }.exceptionOrNull()
                assertTrue(legacyErr is PendingWritesBlockSwitchException)

                val attemptResult = runCatching {
                    runPairingAttempt(qr, standaloneTicket, "already", hooks)
                }.exceptionOrNull()
                assertTrue(attemptResult is PendingWritesBlockSwitchException)
                assertTrue(core.standaloneState is StandaloneSessionState.Disabled)
                assertEquals(localOrigin, core.origin)
                assertEquals("token-local-a", core.credentials.load()?.deviceToken)
                assertEquals(hLocal.id, services.hosts.activeId)

                // Deep links to another host must not be delivered to current host while switch refused.
                val sessionLink = HostDeepLinks.sessionUrl("s-target", hostId = hStandaloneB.id)!!
                assertEquals("whale://root", services.routeExternalDeepLink(sessionLink))
                val answerLink = HostDeepLinks.sessionUrl("s-target", hostId = hStandaloneB.id, questionKey = "q1")!!
                assertEquals("whale://root", services.routeExternalDeepLink(answerLink))
                assertEquals("whale://root", services.routeExternalDeepLink("whale://session?s=1&hostId=missing-id"))
                assertEquals(hLocal.id, services.hosts.activeId)
                assertNull(services.session.state.value.pendingDeepLink)
                assertFalse(services.openSessionOnHost(hStandaloneB.id, "s-target"))
                assertNull(services.session.state.value.pendingDeepLink)
                services.clearHostSwitchBlockedNotice()
                assertNull(services.hostSwitchBlockedNotice.value)
            } finally {
                promptCall.cancel()
            }
        } finally {
            core.bridge.stop()
            core.scope.cancel()
        }
    }

    @Test fun returnToPreviousHostBlockedUntilWriteSettlesThenWorks() = runBlocking {
        val serverA = server("host-a")
        val serverB = server("host-b")
        val hA = legacyHost("host-a-local", serverA.origin(), "dev-a-local")
        val hB = legacyHost("host-b-local", serverB.origin(), "dev-b-local")
        val (core, services) = newServices()
        try {
            services.hosts.add(hA, "token-a")
            services.hosts.add(hB, "token-b")
            activateAndDial(services, hA)
            assertEquals(hA.id, services.hosts.activeId)
            activateAndDial(services, hB)
            assertEquals(hB.id, services.hosts.activeId)
            assertEquals("token-a", services.hosts.token(hA.id))
            assertTrue(services.canReturnToPreviousHost())

            val promptB = async {
                core.bridge.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "on-b") })
            }
            try {
                withTimeout(5_000) { while (!core.bridge.hasPendingWrites()) delay(20) }
                assertFalse(services.returnToPreviousHost())
                assertEquals(hB.id, services.hosts.activeId)
                assertEquals(serverB.origin(), core.origin)
                assertTrue("previous host must stay available after refused return", services.canReturnToPreviousHost())
                assertEquals(R.string.host_switch_pending_writes, services.hostSwitchBlockedNotice.value)

                assertFalse(services.openSessionOnHost(hA.id, "s-should-not-open"))
                assertNull(services.session.state.value.pendingDeepLink)

                // Answer the write on host B -> guard clears and returning to previous host works again.
                val item = withContext(Dispatchers.IO) { serverB.promptRequests.poll(5, TimeUnit.SECONDS) }
                assertNotNull(item)
                item!!.second.send(
                    buildJsonObject {
                        put("t", "res"); put("id", item.first); put("ok", true)
                        put("r", buildJsonObject { put("done", true) })
                    }.toString(),
                )
                promptB.await()
                withTimeout(5_000) { while (core.bridge.hasPendingWrites()) delay(20) }

                assertTrue(services.returnToPreviousHost())
                assertEquals(hA.id, services.hosts.activeId)
                assertEquals(serverA.origin(), core.origin)
                assertEquals("token-a", core.credentials.load()?.deviceToken)
            } finally {
                promptB.cancel()
            }
        } finally {
            core.bridge.stop()
            core.scope.cancel()
        }
    }

    @Test fun rememberPairingCloudCancellationAndFailureKeepNewActiveLedgerRouteAndTokenTogether() = runBlocking {
        val localServer = server("prev-host")
        val localOrigin = localServer.origin()
        val hPrev = legacyHost("host-prev", localOrigin, "dev-prev")
        val routeB = StandaloneRelay.encodeBase64Url(ByteArray(16) { (it + 70).toByte() })
        val binding = dev.dsh.whale.core.StandaloneRelayBinding(
            "standalone-v1", "wss://203.0.113.77:8443", routeB,
        ).validated()
        val outcome = dev.dsh.whale.core.PairingOutcome(
            deviceToken = "device-token-new-standalone",
            deviceId = "dev-new-standalone",
            signerKind = DeviceSignerKind.KEYSTORE,
        )

        val (core, services) = newServices()
        try {
            services.hosts.add(hPrev, "token-prev")
            assertTrue(services.selectHost(hPrev.id))
            assertEquals(hPrev.id, services.hosts.activeId)
            assertEquals(localOrigin, core.origin)

            // Simulate active pairing route on core (as beginPairingRoute does before pair handshake).
            core.applyStandaloneRoute(binding, null)
            core.credentials.save(
                dev.dsh.whale.security.DeviceCredential(
                    outcome.deviceToken, outcome.deviceId, outcome.signerKind.wireName, binding.publicOrigin,
                    relayProvider = binding.relayProvider, publicOrigin = binding.publicOrigin, routeId = binding.routeId,
                ),
            )

            // Case 1: cloud vault sync throws CancellationException.
            services.pairingVaultSaveForTest = { throw CancellationException("cloud sync cancelled by user") }
            services.rememberPairing(outcome, binding.publicOrigin)
            val newHostId = services.hosts.activeId
            assertNotNull(newHostId)
            val newRow = services.hosts.active!!
            assertEquals(binding, newRow.standaloneBindingOrNull())
            assertEquals(binding.publicOrigin, core.origin)
            assertTrue(core.standaloneState is StandaloneSessionState.Active)
            assertEquals(outcome.deviceToken, services.hosts.token(newHostId!!))
            assertEquals(outcome.deviceToken, core.credentials.load()?.deviceToken)
            assertEquals(binding.publicOrigin, core.credentials.load()?.publicOrigin)

            // Case 2: outer caller coroutine cancelled DURING cloud vault upload (after local ledger commit).
            val prevHost2 = legacyHost("host-prev-2", localOrigin, "dev-prev-2")
            services.hosts.add(prevHost2, "token-prev-2")
            assertTrue(services.selectHost(prevHost2.id))
            assertEquals(prevHost2.id, services.hosts.activeId)

            val binding2 = binding.copy(routeId = StandaloneRelay.encodeBase64Url(ByteArray(16) { (it + 99).toByte() })).validated()
            val outcome2 = outcome.copy(deviceToken = "device-token-newer", deviceId = "dev-newer")
            core.applyStandaloneRoute(binding2, null)
            val resultSignal = CompletableDeferred<Boolean>()
            lateinit var callerJob: Job
            services.pairingVaultSaveForTest = {
                callerJob.cancel() // cancel caller coroutine while cloud sync is in flight
                delay(30)
            }
            callerJob = CoroutineScope(Dispatchers.Default).launch(start = CoroutineStart.LAZY) {
                var ok = false
                try {
                    services.rememberPairing(outcome2, binding2.publicOrigin)
                    ok = true
                } catch (cancel: CancellationException) {
                    ok = false
                } finally {
                    resultSignal.complete(ok)
                }
            }
            callerJob.start()
            assertTrue("rememberPairing must complete local commit without rethrowing cloud cancellation",
                withTimeout(5_000) { resultSignal.await() })

            assertNotNull(services.hosts.active)
            assertEquals(binding2, services.hosts.active!!.standaloneBindingOrNull())
            assertEquals(binding2.publicOrigin, core.origin)
            assertEquals(outcome2.deviceToken, services.hosts.token(services.hosts.active!!.id))
            assertEquals(outcome2.deviceToken, core.credentials.load()?.deviceToken)
            assertEquals(binding2.publicOrigin, core.credentials.load()?.publicOrigin)
        } finally {
            services.pairingVaultSaveForTest = null
            core.bridge.stop()
            core.scope.cancel()
        }
    }

    @Test fun runPairingAttemptDoesNotRestoreOldSnapshotWhenPostCommitCloudSyncCancelled() = runBlocking {
        var restoreCalled = false
        val committed = mutableListOf<String>()
        var aligned = 0
        val hooks = object : PairingAttemptHooks {
            override fun snapshot() = PairingHostSnapshot(
                routes = dev.dsh.whale.RouteSnapshot("wss://old.example.test", emptyList(), null, null),
                credential = null, storeOrigin = "wss://old.example.test", selectedSessionId = null, activeHostId = "old-id",
            )
            override fun isLivePaired() = false
            override fun setPairingBootstrapToken(token: String?) = Unit
            override fun applyPairingRoute(parsed: BootstrapToken) = Unit
            override suspend fun awaitLive(timeoutMillis: Long) = LinkState.Live(paired = false)
            override suspend fun preparePairing(parsed: BootstrapToken) = Unit
            override suspend fun pair(rawToken: String) = dev.dsh.whale.core.PairingOutcome(
                "tok-new", "dev-new", DeviceSignerKind.KEYSTORE,
            )
            override fun persistPairedCredential(outcome: dev.dsh.whale.core.PairingOutcome) = Unit
            override suspend fun onPaired(outcome: dev.dsh.whale.core.PairingOutcome, relayOrigin: String?) {
                commitLocalPairingBeforeCloudSync(
                    persistLocal = { committed += "local" },
                    alignRouteAndCredentials = { aligned++ },
                    syncCloudVault = { throw CancellationException("cancelled cloud sync") },
                    onCloudSyncIssue = { committed += "cloud-issue" },
                )
            }
            override fun reconnectAfterPairing() = Unit
            override fun restore(snapshot: PairingHostSnapshot) { restoreCalled = true }
        }
        runPairingAttempt("tok-new", BootstrapToken(token = "tok-new", origin = "wss://new.example.test"), "dup", hooks)
        assertFalse("committed local pairing must never be rolled back by cloud sync cancellation", restoreCalled)
        assertEquals(listOf("local", "cloud-issue"), committed)
        assertTrue(aligned >= 2)
    }
}


class FixedAesGenerator : KeyGeneratorSpi() {
    override fun engineInit(random: SecureRandom?) = Unit
    override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) = Unit
    override fun engineInit(size: Int, random: SecureRandom?) = Unit
    override fun engineGenerateKey(): SecretKey =
        SecretKeySpec(ByteArray(32) { (it + 17).toByte() }, "AES")
}
