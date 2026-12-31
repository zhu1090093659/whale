package dev.dsh.whale.core

import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeClientRoutingTest {

    private fun okFrame(id: Long, result: JsonObject): String = buildJsonObject {
        put("t", "res")
        put("id", id)
        put("ok", true)
        put("r", result)
    }.toString()

    private inner class RecordingServer(val marker: String) {
        val server = MockWebServer()
        val sockets = CopyOnWriteArrayList<WebSocket>()
        val closedSockets = CopyOnWriteArrayList<WebSocket>()
        val methods = LinkedBlockingQueue<String>()
        val pendingPrompt = CompletableDeferred<Long>()
        var onPresets: ((Long, WebSocket) -> Unit)? = null
        var helloTransportHostId: String? = null
        var onPrompt: ((Long, WebSocket) -> Unit)? = null

        fun start(): RecordingServer {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            return this
        }

        fun origin(): String = BridgeClient.normalizeOrigin("http://127.0.0.1:${server.port}/")

        fun enqueueHello(
            auth: String = "paired",
            capabilities: Set<String> = setOf(ProtocolV1.Capability.TRANSPORT_P2P),
            respondHelloWithRefusal: Pair<String, String>? = null,
        ) {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    sockets.add(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val obj = runCatching { WireJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
                    if (obj.string("t") != "req") return
                    val id = obj.long("id") ?: return
                    val method = obj.string("m") ?: return
                    methods.offer(method)
                    if (method == ProtocolV1.Method.HELLO && respondHelloWithRefusal != null) {
                        webSocket.send(
                            buildJsonObject {
                                put("t", "res")
                                put("id", id)
                                put("ok", false)
                                putJsonObject("e") {
                                    put("code", respondHelloWithRefusal.first)
                                    put("msg", respondHelloWithRefusal.second)
                                }
                            }.toString(),
                        )
                        return
                    }
                    when (method) {
                        ProtocolV1.Method.HELLO -> {
                            val result = buildJsonObject {
                                put("proto", 1)
                                put("minor", 23)
                                put("server", "recording-bridge")
                                put("resume", "snapshot")
                                put("auth", auth)
                                putJsonArray("capabilities") { capabilities.forEach { add(JsonPrimitive(it)) } }
                                helloTransportHostId?.let { hostId ->
                                    putJsonObject("transport") { put("hostIdentity", hostId) }
                                }
                            }
                            webSocket.send(okFrame(id, result))
                        }
                        ProtocolV1.Method.PRESETS_LIST -> onPresets?.invoke(id, webSocket)
                        ProtocolV1.Method.SESSION_PROMPT -> {
                            val handler = onPrompt
                            if (handler != null) handler(id, webSocket)
                            else webSocket.send(okFrame(id, buildJsonObject { put("via", marker) }))
                        }
                        else -> webSocket.send(okFrame(id, buildJsonObject { put("via", marker) }))
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    closedSockets.add(webSocket)
                    sockets.remove(webSocket)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    closedSockets.add(webSocket)
                    sockets.remove(webSocket)
                }
            }))
        }

        fun enqueueHttpStatus(code: Int) {
            server.enqueue(MockResponse().setResponseCode(code))
        }

        fun shutdown() {
            sockets.forEach { runCatching { it.cancel() } }
            runCatching { server.shutdown() }
        }
    }

    private inner class Harness : CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default) {
        private val clients = mutableListOf<BridgeClient>()
        private val scopes = mutableListOf<CoroutineScope>()
        private val servers = mutableListOf<RecordingServer>()

        fun server(marker: String): RecordingServer = RecordingServer(marker).start().also { servers.add(it) }

        fun client(
            origin: () -> String,
            candidates: (() -> List<RouteCandidate>)? = null,
            token: () -> String? = { "device-token" },
            log: EventLog = EventLog(),
            maxAttempts: Int = 20,
            upgradeInitialDelayMs: Long = 200,
            upgradeRetryDelayMs: Long = 300,
            upgradeCooldownMs: Long = 150,
        ): BridgeClient {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes.add(it) }
            return BridgeClient(
                originProvider = origin,
                tokenProvider = token,
                log = log,
                scope = scope,
                policy = ReconnectPolicy(
                    baseDelayMillis = 30, maximumDelayMillis = 100, multiplier = 1.0,
                    jitterFraction = 0.0, maximumAttempts = maxAttempts,
                ),
                requestTimeoutMillis = 2_500,
                candidateProvider = candidates,
                allowLoopbackCandidates = true,
                dialAttemptTimeoutMillis = 1_500,
                probeTimeoutMillis = 1_500,
                upgradeInitialDelayMillis = upgradeInitialDelayMs,
                upgradeRetryDelayMillis = upgradeRetryDelayMs,
                upgradeCooldownMillis = upgradeCooldownMs,
            ).also { clients.add(it) }
        }

        fun close() {
            clients.forEach { runCatching { it.stop() } }
            scopes.forEach { it.cancel() }
            servers.forEach { it.shutdown() }
            cancel()
        }
    }

    private fun routingTest(body: suspend Harness.() -> Unit) = runBlocking(Dispatchers.Default) {
        val harness = Harness()
        try {
            harness.body()
        } finally {
            harness.close()
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 8_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(25)
        }
    }

    private fun lanCandidate(server: RecordingServer): RouteCandidate = RouteCandidate.legacyDirect(server.origin())!!
    private fun relayCandidate(server: RecordingServer): RouteCandidate = RouteCandidate.legacyRelay(server.origin())!!

    @Test fun modeFiltersNeverTurnAnUnavailablePathIntoAnImplicitFallback() {
        val lan = RouteCandidate.legacyDirect("ws://192.168.1.8:8099")!!
        val wan = RouteCandidate.legacyDirect("wss://direct.example.org:443")!!
        val relay = RouteCandidate.legacyRelay("wss://relay.example.org:443")!!
        val pool = listOf(lan, wan, relay)
        assertEquals(pool, pool.filter { RouteMode.AUTO.allows(it, null) })
        assertEquals(listOf(lan), pool.filter { RouteMode.LAN_ONLY.allows(it, null) })
        assertEquals(listOf(lan, wan), pool.filter { RouteMode.DIRECT_ONLY.allows(it, null) })
        assertEquals(listOf(relay), pool.filter { RouteMode.RELAY_ONLY.allows(it, null) })
        assertEquals(listOf(wan), pool.filter { RouteMode.CURRENT_ONLY.allows(it, wan.origin) })
        assertTrue(pool.none { RouteMode.CURRENT_ONLY.allows(it, null) })
    }

    @Test fun legacyOriginProviderApiStillWorksAndAdvertisesOnlyImplementedCapabilities() = routingTest {
        val host = server("legacy")
        host.enqueueHello()
        val client = client(origin = { "http://127.0.0.1:${host.server.port}/ios/v1" })
        client.start()
        withTimeout(5_000) { client.link.first { it is LinkState.Live && it.paired } }

        val upgradeRequest = host.server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/ios/v1", upgradeRequest.path)
        assertEquals("Bearer device-token", upgradeRequest.getHeader("Authorization"))
        assertNotNull(client.route.value)
        assertEquals(host.origin(), client.route.value!!.origin)
        assertTrue(ProtocolV1.Capability.TRANSPORT_P2P in ProtocolV1.clientCapabilities)
        assertFalse(ProtocolV1.clientCapabilities.any { "quic" in it || "nat-hole-punch" in it })
    }

    @Test fun coldStartDialsLanBeforeRelayEvenWhenProviderListsRelayFirst() = routingTest {
        val lan = server("lan")
        val relay = server("relay")
        lan.enqueueHello()
        relay.enqueueHello()
        val candidates = listOf(relayCandidate(relay), lanCandidate(lan))
        val client = client(origin = { relay.origin() }, candidates = { candidates })
        client.start()

        val active = withTimeout(5_000) { client.route.first { it != null } }!!
        assertEquals(0, active.tier)
        assertEquals("lan", active.role)
        assertEquals(lan.origin(), active.origin)
        assertEquals(0, relay.server.requestCount)

        val answer = client.request("session.list")
        assertEquals("lan", answer.string("via"))
        assertEquals(0, relay.server.requestCount)
    }

    @Test fun relayIsDialedLastOnlyAfterDirectCandidateFails() = routingTest {
        val lan = server("lan")
        val relay = server("relay")
        lan.enqueueHttpStatus(503)
        relay.enqueueHello()
        val client = client(
            origin = { relay.origin() },
            candidates = { listOf(lanCandidate(lan), relayCandidate(relay)) },
            upgradeInitialDelayMs = 30_000,
        )
        client.start()

        val active = withTimeout(5_000) { client.route.first { it != null } }!!
        assertEquals(3, active.tier)
        assertEquals("relay", active.role)
        val lanHttp = lan.server.takeRequest(2, TimeUnit.SECONDS)!!
        val relayHttp = relay.server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/ios/v1", lanHttp.path)
        assertEquals("/ios/v1", relayHttp.path)
        delay(150)
        assertEquals(1, lan.server.requestCount)
        assertEquals("relay", client.request("session.list").string("via"))
    }

    @Test fun newlyDiscoveredDirectRouteCanRecoverAnExhaustedGateway() = routingTest {
        val relay = server("relay")
        val lan = server("lan")
        relay.enqueueHttpStatus(530)
        lan.helloTransportHostId = "host-a"
        lan.enqueueHello()
        val client = client(
            origin = { relay.origin() }, candidates = { listOf(relayCandidate(relay)) }, maxAttempts = 0,
        )
        client.start()
        val failed = withTimeout(5_000) { client.link.first { it is LinkState.Failed } }
        assertEquals(530, failed.gatewayStatus)
        val discovered = lanCandidate(lan).copy(source = "bonjour", hostIdentity = "host-a")
        client.updateDiscoveredCandidates(listOf(discovered.copy(expiresAt = 1)))
        client.updateDiscoveredCandidates(listOf(discovered))
        withTimeout(5_000) { client.link.first { it == LinkState.Live(true) } }
        assertEquals("lan", client.request("session.list").string("via"))
        assertEquals(1, relay.server.requestCount)
        assertEquals(1, lan.server.requestCount)
    }

    @Test fun relayStaysLiveDuringProbeThenUpgradesAfterVerifiedDirectHandshake() = routingTest {
        val lan = server("lan")
        val relay = server("relay")
        lan.enqueueHttpStatus(503)
        lan.enqueueHello()
        relay.enqueueHello()
        val client = client(
            origin = { relay.origin() },
            candidates = { listOf(lanCandidate(lan), relayCandidate(relay)) },
            upgradeInitialDelayMs = 200,
            upgradeRetryDelayMs = 250,
            upgradeCooldownMs = 100,
        )
        val observedLinks = CopyOnWriteArrayList<LinkState>()
        val collectJob = launch { client.link.collect { observedLinks.add(it) } }
        client.start()
        try {
            val initial = withTimeout(5_000) { client.route.first { it != null } }!!
            assertEquals(3, initial.tier)
            assertEquals("relay", client.request("session.list").string("via"))

            val upgraded = withTimeout(8_000) { client.route.first { it?.tier == 0 } }!!
            assertEquals(lan.origin(), upgraded.origin)
            assertEquals("lan", upgraded.role)
            assertTrue(upgraded.writerGeneration > initial.writerGeneration)
            assertTrue(upgraded.connectionGeneration != initial.connectionGeneration)
            val firstLiveIndex = observedLinks.indexOfFirst { it is LinkState.Live && it.paired }
            assertTrue(firstLiveIndex >= 0)
            assertTrue(observedLinks.drop(firstLiveIndex + 1).all { it is LinkState.Live && it.paired })
            assertEquals("lan", client.request("session.list").string("via"))
            assertEquals(2, lan.server.requestCount)
            awaitTrue(3_000) { relay.closedSockets.isNotEmpty() }
            assertNotNull(lan.server.takeRequest(2, TimeUnit.SECONDS))
            val upgradedRequest = lan.server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("Bearer device-token", upgradedRequest?.getHeader("Authorization"))
            assertTrue(client.isConnected)
        } finally {
            collectJob.cancel()
        }
    }

    @Test fun unpairedOrIdentityMismatchedUpgradeProbeLeavesRelayAndWriterUntouched() = routingTest {
        val lan = server("lan")
        val relay = server("relay")
        lan.enqueueHttpStatus(503)
        repeat(6) { lan.enqueueHello(auth = "unpaired") }
        relay.enqueueHello()
        val unpairedProbeClient = client(
            origin = { relay.origin() },
            candidates = { listOf(lanCandidate(lan), relayCandidate(relay)) },
            upgradeInitialDelayMs = 150,
            upgradeRetryDelayMs = 200,
            upgradeCooldownMs = 100,
        )
        val links = CopyOnWriteArrayList<LinkState>()
        val linkJob = launch { unpairedProbeClient.link.collect { links.add(it) } }
        unpairedProbeClient.start()
        try {
            withTimeout(5_000) { unpairedProbeClient.route.first { it != null } }
            links.clear()
            awaitTrue(5_000) { lan.server.requestCount >= 2 }
            delay(600)
            assertEquals(3, unpairedProbeClient.route.value!!.tier)
            assertEquals(LinkState.Live(true), unpairedProbeClient.link.value)
            assertFalse(links.any { it !is LinkState.Live })
            assertEquals("relay", unpairedProbeClient.request("session.list").string("via"))
            assertEquals(2, lan.server.requestCount)
        } finally {
            linkJob.cancel()
        }

        relay.enqueueHello()
        val mismatchedLan = server("mismatched")
        mismatchedLan.enqueueHttpStatus(503)
        repeat(4) {
            mismatchedLan.helloTransportHostId = "host-B"
            mismatchedLan.enqueueHello(auth = "paired")
        }
        val trustedCandidate = lanCandidate(mismatchedLan).copy(hostIdentity = "host-A")
        val pinnedRelay = relayCandidate(relay)
        val secondClient = client(
            origin = { relay.origin() },
            candidates = { listOf(trustedCandidate, pinnedRelay) },
            upgradeInitialDelayMs = 150,
            upgradeRetryDelayMs = 200,
            upgradeCooldownMs = 100,
        )
        secondClient.start()
        withTimeout(5_000) { secondClient.route.first { it?.origin == relay.origin() } }
        awaitTrue(5_000) { mismatchedLan.server.requestCount >= 2 }
        delay(400)
        assertEquals(relay.origin(), secondClient.route.value!!.origin)
        assertEquals(3, secondClient.route.value!!.tier)
    }

    @Test fun credentialHttp401AndTokenInvalidDoNotCycleToRelay() = routingTest {
        val unauthorizedLan = server("lan401")
        val relay = server("relay-should-not-dial")
        repeat(3) { unauthorizedLan.enqueueHttpStatus(401) }
        relay.enqueueHello()
        val httpClient = client(
            origin = { relay.origin() },
            candidates = { listOf(lanCandidate(unauthorizedLan), relayCandidate(relay)) },
            maxAttempts = 1,
        )
        httpClient.start()
        val failed = withTimeout(5_000) { httpClient.link.first { it is LinkState.Failed } } as LinkState.Failed
        assertTrue(failed.reason.contains("credential"))
        assertEquals(null, failed.gatewayStatus)
        httpClient.notifyNetworkGeneration(2)
        httpClient.appBackgrounded()
        httpClient.appForegrounded()
        assertEquals(failed, httpClient.link.value)
        assertEquals(0, relay.server.requestCount)

        val refusedLan = server("lan-token-invalid")
        refusedLan.enqueueHello(respondHelloWithRefusal = ProtocolV1.Code.TOKEN_INVALID to "bad token")
        val tokenClient = client(
            origin = { relay.origin() },
            candidates = { listOf(lanCandidate(refusedLan), relayCandidate(relay)) },
            maxAttempts = 1,
        )
        tokenClient.start()
        withTimeout(5_000) { tokenClient.link.first { it is LinkState.Failed } }
        assertEquals(0, relay.server.requestCount)
    }

    @Test fun unpairedHelloStopsOnThatCandidateWithoutTryingRelay() = routingTest {
        val lan = server("unpaired-lan")
        val relay = server("relay")
        lan.enqueueHello(auth = "unpaired")
        relay.enqueueHello(auth = "paired")
        val client = client(
            origin = { relay.origin() },
            candidates = { listOf(relayCandidate(relay), lanCandidate(lan)) },
        )
        client.start()
        withTimeout(5_000) { client.link.first { it is LinkState.Live && !it.paired } }
        assertEquals(lan.origin(), client.route.value!!.origin)
        assertEquals(0, relay.server.requestCount)
    }

    @Test fun legacyP2pOnlyHostRunsPlaintextWithoutSecureSession() = routingTest {
        val lan = server("p2p-only-legacy")
        lan.enqueueHello(auth = "paired", capabilities = setOf(ProtocolV1.Capability.TRANSPORT_P2P))
        val client = client(origin = { lan.origin() }, candidates = { listOf(lanCandidate(lan)) })
        client.start()
        withTimeout(5_000) { client.link.first { it is LinkState.Live && it.paired } }
        val legacyCandidate = lanCandidate(lan)
        assertEquals(legacyCandidate.candidateId, client.route.value!!.candidateId)
        assertEquals("legacy", legacyCandidate.source)
        assertEquals("p2p-only-legacy", client.request("session.list").string("via"))
    }

    @Test fun coldStartUnpairedStructuredCandidateIsCredentialFailureAndNotRepolled() = routingTest {
        val lan = server("unpaired-structured")
        val relay = server("relay-not-dialed")
        val log = EventLog()
        repeat(4) { lan.enqueueHello(auth = "unpaired") }
        relay.enqueueHello()
        val structuredLan = lanCandidate(lan).copy(source = "inband")
        val client = client(
            origin = { relay.origin() },
            candidates = { listOf(structuredLan, relayCandidate(relay)) },
            log = log,
            maxAttempts = 1,
        )
        client.start()
        val terminal = withTimeout(5_000) { client.link.first { it is LinkState.Failed || it is LinkState.Live } }
        assertTrue("expected credential failure but was $terminal; logs=${log.records.value.joinToString(" | ") { "${it.tag}:${it.message}" }}", terminal is LinkState.Failed)
        delay(300)
        assertEquals(1, lan.server.requestCount)
        assertEquals(0, relay.server.requestCount)
    }

    @Test fun upgradingToDirectWaitsForASlowPresetReadOnTheRelay() = routingTest {
        val lan = server("direct")
        val relay = server("relay")
        lan.enqueueHttpStatus(503)
        repeat(4) { lan.enqueueHello() }
        relay.enqueueHello(capabilities = setOf(ProtocolV1.Capability.AGENTS))
        val pending = CompletableDeferred<Pair<Long, WebSocket>>()
        relay.onPresets = { id, socket -> pending.complete(id to socket) }
        val client = client(
            origin = { relay.origin() },
            candidates = { listOf(lanCandidate(lan), relayCandidate(relay)) },
            upgradeInitialDelayMs = 200, upgradeRetryDelayMs = 300, upgradeCooldownMs = 100,
        )
        client.start()
        withTimeout(5_000) { client.route.first { it?.tier == 3 } }
        val read = async { client.request(ProtocolV1.Method.PRESETS_LIST) }
        val (id, socket) = withTimeout(2_000) { pending.await() }
        awaitTrue(2_000) { lan.closedSockets.isNotEmpty() }
        assertFalse(read.isCompleted)
        assertEquals(3, client.route.value!!.tier)
        socket.send(okFrame(id, buildJsonObject { put("via", "relay") }))
        assertEquals("relay", read.await().string("via"))
        withTimeout(5_000) { client.route.first { it?.tier == 0 } }
        assertFalse(lan.methods.contains(ProtocolV1.Method.PRESETS_LIST))
    }

    @Test fun pendingBusinessWriteBlocksUpgradeAndIsNeverReplayedOnNewWriter() = routingTest {
        val lan = server("lan-upgrade")
        val relay = server("relay-prompt")
        lan.enqueueHttpStatus(503)
        repeat(4) { lan.enqueueHello() }
        relay.enqueueHello()
        relay.onPrompt = { id, _ -> relay.pendingPrompt.complete(id) }

        val client = client(
            origin = { relay.origin() },
            candidates = { listOf(lanCandidate(lan), relayCandidate(relay)) },
            upgradeInitialDelayMs = 150,
            upgradeRetryDelayMs = 250,
            upgradeCooldownMs = 100,
        )
        client.start()
        withTimeout(5_000) { client.route.first { it?.tier == 3 } }

        val promptCall = async { client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "hello") }) }
        try {
            val promptId = withTimeout(4_000) { relay.pendingPrompt.await() }
            assertFalse(client.selectRouteMode(RouteMode.LAN_ONLY))
            assertEquals(RouteMode.AUTO, client.routeMode.value)
            awaitTrue(5_000) { lan.server.requestCount >= 2 }
            delay(700)
            assertFalse(promptCall.isCompleted)
            assertEquals(3, client.route.value!!.tier)

            val relaySocket = relay.sockets.first()
            relaySocket.send(okFrame(promptId, buildJsonObject { put("via", "relay-prompt") }))
            val answer = withTimeout(3_000) { promptCall.await() }
            assertEquals("relay-prompt", answer.string("via"))

            withTimeout(8_000) { client.route.first { it?.tier == 0 } }
            assertEquals("lan-upgrade", client.request("session.list").string("via"))
            delay(300)
            val promptCountOnLan = lan.methods.filter { it == ProtocolV1.Method.SESSION_PROMPT }.size
            assertEquals(0, promptCountOnLan)
            assertEquals(client.route.value!!.candidateId, client.currentWriterLease()!!.candidateId)
        } finally {
            promptCall.cancel()
        }
    }

    @Test fun unknownWriteOnDroppedSocketIsReportedOnceAndNeverReplayedOnReconnect() = routingTest {
        val lan = server("dropping-lan")
        val promptAttempts = AtomicInteger(0)
        lan.onPrompt = { _, socket ->
            promptAttempts.incrementAndGet()
            socket.close(1011, "drop before answer")
        }
        repeat(3) { lan.enqueueHello() }
        val client = client(origin = { lan.origin() })
        client.start()
        withTimeout(5_000) { client.link.first { it is LinkState.Live && it.paired } }
        val firstWriter = client.currentWriterLease()!!

        val outcome = runCatching { client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "once") }) }
        assertFalse(outcome.isSuccess)
        assertEquals(BridgeRequestFailure.Disconnected::class, outcome.exceptionOrNull()!!::class)
        assertEquals(1L, client.unknownWriteCount)

        awaitTrue(5_000) {
            client.currentWriterLease()?.let { it.writerGeneration > firstWriter.writerGeneration } == true
        }
        delay(300)
        assertEquals(1, promptAttempts.get())
        assertEquals(1L, client.unknownWriteCount)
    }

    @Test fun duplicateCandidateOriginsAreDialedOncePerColdRound() = routingTest {
        val lan = server("dup-lan")
        val relay = server("dup-relay")
        repeat(4) { lan.enqueueHttpStatus(503) }
        relay.enqueueHello()
        val original = lanCandidate(lan)
        val sameOriginDifferentId = original.copy(candidateId = "duplicate-id-2")
        val client = client(
            origin = { relay.origin() },
            candidates = { listOf(original, sameOriginDifferentId, relayCandidate(relay)) },
            upgradeInitialDelayMs = 30_000,
        )
        client.start()
        withTimeout(5_000) { client.route.first { it?.tier == 3 } }
        delay(200)
        assertEquals(1, lan.server.requestCount)
        assertEquals(1, relay.server.requestCount)
    }

    @Test fun cancelledInFlightWriteIsUnknownOnceAndNeverReplayed() = routingTest {
        val host = server("cancel-write")
        host.enqueueHello()
        host.enqueueHello()
        host.onPrompt = { id, _ -> host.pendingPrompt.complete(id) }
        val client = client(origin = { host.origin() })
        client.start()
        withTimeout(5_000) { client.link.first { it is LinkState.Live && it.paired } }

        val call = async { client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "cancel-me") }) }
        try {
            withTimeout(4_000) { host.pendingPrompt.await() }
            call.cancel()
            awaitTrue(3_000) { client.unknownWriteCount == 1L }
            host.sockets.firstOrNull()?.close(1000, "late close")
            delay(300)
            assertEquals(1L, client.unknownWriteCount)
            assertEquals(1, host.methods.count { it == ProtocolV1.Method.SESSION_PROMPT })
        } finally {
            call.cancel()
        }
    }

    @Test fun unpairedLiveKeepsWriterInactiveAndGatesBusinessWritesWhileAllowingPreAuth() = routingTest {
        val host = server("unpaired-writer-gate")
        host.enqueueHello(auth = "unpaired")
        host.enqueueHello(auth = "paired")
        val client = client(origin = { host.origin() }, token = { null }, upgradeInitialDelayMs = 30_000)
        client.start()
        val initial = withTimeout(5_000) { client.link.first { it is LinkState.Live } } as LinkState.Live
        assertFalse(initial.paired)
        assertEquals(null, client.currentWriterLease())

        // Handshake hello already passed through the internal transmit path with writerActive=false.
        client.request(ProtocolV1.Method.HELLO)
        client.request(ProtocolV1.Method.PAIR_BEGIN, buildJsonObject { put("token", "bootstrap-token") })
        client.request(ProtocolV1.Method.PAIR_FINISH, buildJsonObject { put("devicePubKey", "pk"); put("signature", "sig") })
        assertTrue(host.methods.contains(ProtocolV1.Method.PAIR_BEGIN))
        assertTrue(host.methods.contains(ProtocolV1.Method.PAIR_FINISH))

        for (method in listOf(
            ProtocolV1.Method.SESSION_PROMPT,
            ProtocolV1.Method.SESSION_SET_MODEL,
            ProtocolV1.Method.SESSION_INTERRUPT,
        )) {
            val result = runCatching { client.request(method, buildJsonObject { put("sessionId", "s1") }) }
            assertEquals(BridgeRequestFailure.NotSent::class, result.exceptionOrNull()?.let { it::class })
        }
        assertFalse(host.methods.contains(ProtocolV1.Method.SESSION_PROMPT))
        assertFalse(host.methods.contains(ProtocolV1.Method.SESSION_SET_MODEL))
        assertFalse(host.methods.contains(ProtocolV1.Method.SESSION_INTERRUPT))
        assertEquals(0L, client.unknownWriteCount)

        client.reconnectNow("pairing finished")
        val paired = withTimeout(5_000) { client.link.first { it is LinkState.Live && it.paired } } as LinkState.Live
        assertTrue(paired.paired)
        assertNotNull(client.currentWriterLease())
        client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "after pair") })
        assertEquals(1, host.methods.count { it == ProtocolV1.Method.SESSION_PROMPT })
    }

    @Test fun stopWithAlreadySentPromptPendingFailsAsDisconnectedUnknownNotNotSent() = routingTest {
        val host = server("stop-inflight")
        host.enqueueHello()
        host.onPrompt = { id, _ -> host.pendingPrompt.complete(id) }
        val client = client(origin = { host.origin() })
        client.start()
        withTimeout(5_000) { client.link.first { it is LinkState.Live && it.paired } }

        val promptCall = async { client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "in flight") }) }
        try {
            withTimeout(4_000) { host.pendingPrompt.await() }
            client.stop()
            val failure = runCatching { withTimeout(3_000) { promptCall.await() } }.exceptionOrNull()
            assertEquals(BridgeRequestFailure.Disconnected::class, failure?.let { it::class })
            assertEquals(1L, client.unknownWriteCount)
        } finally {
            promptCall.cancel()
        }
    }

    @Test fun restartAfterClearingCredentialDoesNotExposePreviousLiveToPairingAwait() = routingTest {
        val host = server("same-route")
        host.enqueueHello(auth = "paired")
        var offeredToken: String? = "device-token"
        val client = client(
            origin = { "http://127.0.0.1:${host.server.port}/ios/v1" },
            token = { offeredToken },
        )
        client.start()
        withTimeout(5_000) { client.link.first { it is LinkState.Live && it.paired } }
        val firstRoute = client.route.value!!
        assertEquals("Bearer device-token", host.server.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Authorization"))

        val secondHelloReceived = CountDownLatch(1)
        val releaseSecondHello = CountDownLatch(1)
        host.server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = runCatching { WireJson.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
                if (obj.string("t") != "req" || obj.string("m") != ProtocolV1.Method.HELLO) return
                val id = obj.long("id") ?: return
                secondHelloReceived.countDown()
                releaseSecondHello.await(5, TimeUnit.SECONDS)
                val result = buildJsonObject {
                    put("proto", 1)
                    put("minor", 23)
                    put("server", "recording-bridge")
                    put("resume", "snapshot")
                    put("auth", "unpaired")
                    putJsonArray("capabilities") {}
                }
                webSocket.send(okFrame(id, result))
            }
        }))

        offeredToken = null
        client.restart()
        // Same StateFlow predicate used by PairingAttemptHooks.awaitLive.
        val awaited = async {
            withTimeout(5_000) { client.link.first { it is LinkState.Live } as LinkState.Live }
        }
        try {
            assertTrue(secondHelloReceived.await(5, TimeUnit.SECONDS))
            delay(100)
            assertFalse(awaited.isCompleted)
            releaseSecondHello.countDown()

            val live = awaited.await()
            assertFalse(live.paired)
            val secondRoute = client.route.value!!
            assertEquals(firstRoute.candidateId, secondRoute.candidateId)
            assertTrue(secondRoute.connectionGeneration != firstRoute.connectionGeneration)
            val secondUpgrade = host.server.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("/ios/v1", secondUpgrade.path)
            assertEquals(null, secondUpgrade.getHeader("Authorization"))
        } finally {
            releaseSecondHello.countDown()
            awaited.cancel()
        }
    }
}
