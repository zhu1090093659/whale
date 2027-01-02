package dev.dsh.whale.core

import java.net.InetAddress
import java.security.interfaces.ECPublicKey
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import dev.dsh.whale.security.PinnedHostSecurity
import dev.dsh.whale.security.SecureSessionStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeClientStandaloneTest {

    private class MemoryPinStore : SecureSessionStore {
        override fun loadPin(origin: String?, deviceId: String?, hostIdentity: String?): PinnedHostSecurity? = null
        override fun savePin(pin: PinnedHostSecurity, resetSecurePinned: Boolean): PinnedHostSecurity = pin
        override fun loadReadToken(hostIdentity: String, nowMs: Long): ReadTokenCredential? = null
        override fun saveReadToken(credential: ReadTokenCredential) {}
        override fun clearReadToken(hostIdentity: String) {}
    }

    private class AeadProbeServer(
        private val expectedSecret: String,
        private val authOnHello: String = "unpaired",
        private val helloCaps: Set<String> = emptySet(),
        private val includeOfficialRelayAnnouncement: Boolean = false,
    ) {
        val server = MockWebServer()
        val upgrades = LinkedBlockingQueue<Request>()
        val helloCapsSeen = LinkedBlockingQueue<List<String>>()
        val rawInnerFrames = LinkedBlockingQueue<String>()
        val methodsInCompletionOrder = LinkedBlockingQueue<String>()
        val serverErrors = LinkedBlockingQueue<String>()
        val sawPlaintextOnWire = AtomicBoolean(false)
        val bigPromptLengths = LinkedBlockingQueue<Int>()

        fun start(): AeadProbeServer {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().withWebSocketUpgrade(listener()))
            server.enqueue(MockResponse().withWebSocketUpgrade(listener()))
            server.enqueue(MockResponse().withWebSocketUpgrade(listener()))
            return this
        }

        private fun listener() = object : WebSocketListener() {
            private var sender: AeadSender? = null
            private var receiver: AeadReceiver? = null
            private var keys: AeadKeyMaterial? = null
            private var confirmOk = false
            private val assembler = FramePacketAssembler()

            override fun onOpen(webSocket: WebSocket, response: Response) {
                upgrades.offer(response.request)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val outer = WireJson.parseToJsonElement(text) as? JsonObject ?: run {
                        sawPlaintextOnWire.set(true)
                        throw AssertionError("non-JSON outer frame on AEAD socket")
                    }
                    when (outer.string("t")) {
                        "aead.hi" -> {
                            val clientEpk = AeadCrypto.base64UrlDecode(outer.string("epk")!!)!!
                            val clientNonce = AeadCrypto.base64UrlDecode(outer.string("n")!!)!!
                            if (outer.string("rid") != AeadCrypto.aeadRoutingId(expectedSecret)) {
                                throw AssertionError("aead rid mismatch")
                            }
                            val kp = AeadCrypto.generateKeyPair()
                            val pubR = AeadCrypto.publicKeyBytes(kp.public as ECPublicKey)
                            val nonceR = ByteArray(16) { (it * 3 + 7).toByte() }
                            val shared = AeadCrypto.sharedSecret(kp.private, clientEpk)
                            val k = AeadCrypto.deriveAeadKeys(shared, expectedSecret, clientEpk, pubR, clientNonce, nonceR)
                            keys = k
                            sender = AeadSender(k.s2cKey, AeadCrypto.DIRECTION_S2C, k.transcript)
                            receiver = AeadReceiver(k.c2sKey, AeadCrypto.DIRECTION_C2S, k.transcript)
                            webSocket.send(
                                buildJsonObject {
                                    put("t", "aead.accept")
                                    put("v", 1)
                                    put("epk", AeadCrypto.base64UrlEncode(pubR))
                                    put("n", AeadCrypto.base64UrlEncode(nonceR))
                                    put("cr", AeadCrypto.base64UrlEncode(k.confirmResponder))
                                }.toString(),
                            )
                        }
                        "aead.confirm" -> {
                            val ci = AeadCrypto.base64UrlDecode(outer.string("ci")!!)!!
                            val k = keys ?: throw AssertionError("confirm before keys")
                            if (!AeadCrypto.constantTimeEquals(ci, k.confirmInitiator)) throw AssertionError("ci mismatch")
                            confirmOk = true
                        }
                        "aead" -> {
                            if (!confirmOk) throw AssertionError("sealed data before confirm")
                            val sealed = AeadCrypto.base64UrlDecode(outer.string("d")!!)!!
                            val opened = receiver!!.open(sealed)
                            if (opened !is AeadReceiver.OpenResult.Opened) throw AssertionError("open failed")
                            val innerText = String(opened.plaintext, Charsets.UTF_8)
                            rawInnerFrames.offer(innerText)
                            val complete = assembler.accept(innerText)
                            if (complete == null) return
                            val inner = WireJson.parseToJsonElement(complete) as JsonObject
                            when (inner.string("t")) {
                                "req" -> {
                                    val id = inner.long("id")!!
                                    val m = inner.string("m") ?: ""
                                    methodsInCompletionOrder.offer(m)
                                    if (m == ProtocolV1.Method.HELLO) {
                                        val cap = inner.obj("p")?.array("cap")?.mapNotNull { it.stringOrNull }.orEmpty()
                                        helloCapsSeen.offer(cap)
                                        val res = buildJsonObject {
                                            put("t", "res")
                                            put("id", id)
                                            put("ok", true)
                                            putJsonObject("r") {
                                                put("proto", 1)
                                                put("minor", 23)
                                                put("auth", authOnHello)
                                                putJsonArray("capabilities") { helloCaps.forEach { add(JsonPrimitive(it)) } }
                                                if (includeOfficialRelayAnnouncement) {
                                                    putJsonObject("relay") { put("origin", "wss://dddddddddddddddd.dsh-market.com") }
                                                }
                                            }
                                        }.toString()
                                        sendSealed(webSocket, sender!!, res)
                                    } else if (m == ProtocolV1.Method.SESSION_PROMPT) {
                                        val len = inner.obj("p")?.string("text")?.length ?: 0
                                        bigPromptLengths.offer(len)
                                        sendSealed(
                                            webSocket,
                                            sender!!,
                                            buildJsonObject {
                                                put("t", "res"); put("id", id); put("ok", true)
                                                putJsonObject("r") { put("received", len) }
                                            }.toString(),
                                        )
                                    } else {
                                        sendSealed(
                                            webSocket,
                                            sender!!,
                                            buildJsonObject {
                                                put("t", "res"); put("id", id); put("ok", true)
                                                putJsonObject("r") { put("ok", true) }
                                            }.toString(),
                                        )
                                    }
                                }
                                "ping" -> sendSealed(webSocket, sender!!, Envelope.pong(1.0))
                            }
                        }
                        else -> {
                            sawPlaintextOnWire.set(true)
                            throw AssertionError("unexpected outer frame type on AEAD socket")
                        }
                    }
                } catch (t: Throwable) {
                    serverErrors.offer(t.message ?: t.javaClass.simpleName)
                    runCatching { webSocket.close(1011, "test error") }
                }
            }

            private fun sendSealed(ws: WebSocket, s: AeadSender, plain: String) {
                val wire = buildJsonObject {
                    put("t", "aead")
                    put("d", AeadCrypto.base64UrlEncode(s.sealText(plain)))
                }.toString()
                ws.send(wire)
            }
        }

        fun close() { runCatching { server.shutdown() } }
    }

    private fun baseHttpClient(mapHosts: Map<String, MockWebServer>, trap: MockWebServer): OkHttpClient =
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val original = chain.request()
                val host = original.url.host.lowercase()
                val target = mapHosts[host]
                    ?: if (host.endsWith(".dsh-market.com") || host.endsWith(".relay.chatwithai.icu")) trap else null
                if (target != null) {
                    val newUrl = original.url.newBuilder().scheme("http").host("127.0.0.1").port(target.port).build()
                    chain.proceed(original.newBuilder().url(newUrl).build())
                } else {
                    chain.proceed(original)
                }
            }
            .build()

    private fun scope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun routeId(seed: Int): String =
        StandaloneRelay.encodeBase64Url(ByteArray(16) { ((it + seed) and 0xff).toByte() })

    private fun makeStandaloneClient(
        scope: CoroutineScope,
        httpClient: OkHttpClient,
        binding: StandaloneRelayBinding,
        bootstrapToken: String?,
        pairedToken: String? = null,
        policy: ReconnectPolicy = ReconnectPolicy(baseDelayMillis = 100, maximumDelayMillis = 500, maximumAttempts = 8),
    ): BridgeClient = BridgeClient(
        originProvider = { binding.publicOrigin },
        tokenProvider = { pairedToken },
        log = EventLog(),
        scope = scope,
        httpClient = httpClient,
        policy = policy,
        candidateProvider = {
            // Intentionally include official junk + unbound LAN to prove standalone pool replaces them.
            listOfNotNull(
                RouteCandidate.legacyRelay("wss://eeeeeeeeeeeeeeee.dsh-market.com"),
                RouteCandidate.legacyDirect("ws://192.168.77.77:9999"),
            ) + standaloneCandidates(binding, null)
        },
        credentialProvider = {
            pairedToken?.let {
                dev.dsh.whale.security.DeviceCredential(
                    it, "dev-1", "android-keystore", binding.publicOrigin,
                    relayProvider = binding.relayProvider, publicOrigin = binding.publicOrigin, routeId = binding.routeId,
                )
            }
        },
        secureStore = MemoryPinStore(),
        officialRouteAllowed = { false },
        standaloneProvider = { StandaloneSessionState.Active(binding, null) },
        upgradeInitialDelayMillis = 60_000L,
        upgradeRetryDelayMillis = 60_000L,
        relayFallbackAfterMillis = 5_000L,
    ).also { if (bootstrapToken != null) it.setPairingBootstrapToken(bootstrapToken) }

    @Test fun standaloneWssUpgradeSendsSingleRouteHeaderCleanPathForcedAeadAndDeclaresSchedule() = runBlocking {
        val relay = AeadProbeServer("boot-secret-1", authOnHello = "unpaired", helloCaps = setOf(ProtocolV1.Capability.FRAME_PACKET)).start()
        val trap = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val scope = scope()
        val binding = StandaloneRelayBinding("standalone-v1", "wss://relay.example.test:8443", routeId(1)).validated()
        val http = baseHttpClient(mapOf("relay.example.test" to relay.server), trap)
        val client = makeStandaloneClient(scope, http, binding, bootstrapToken = "boot-secret-1")
        try {
            client.start()
            val live = withTimeout(8_000) { client.link.first { it is LinkState.Live } as LinkState.Live }
            assertFalse(live.paired)
            val wireReq = relay.server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("wire path", "/ios/v1", wireReq.path)
            assertNull("query must be stripped", wireReq.requestUrl?.query)
            assertEquals(listOf(binding.routeId), wireReq.headers.values(StandaloneRelay.ROUTE_HEADER))
            assertNull("Authorization bearer must never be sent on AEAD", wireReq.getHeader("Authorization"))
            val caps = relay.helloCapsSeen.poll(3, TimeUnit.SECONDS)
            assertTrue(caps!!.contains(ProtocolV1.Capability.RELAY_SCHEDULE))
            assertTrue(caps.contains(ProtocolV1.Capability.FRAME_PACKET))
            assertFalse(relay.sawPlaintextOnWire.get())
            assertTrue("server errors: ${relay.serverErrors}", relay.serverErrors.isEmpty())
            assertEquals(0, trap.requestCount)
        } finally {
            client.stop(); scope.cancel(); relay.close(); trap.shutdown()
        }
    }

    @Test fun officialPoolEntriesAndGrantAreNeverUsedOnStandaloneSession() = runBlocking {
        val relay = AeadProbeServer(
            "boot-secret-2", authOnHello = "unpaired",
            helloCaps = setOf(ProtocolV1.Capability.FRAME_PACKET, "relay.tier.v1"),
            includeOfficialRelayAnnouncement = true,
        ).start()
        val trap = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val scope = scope()
        val binding = StandaloneRelayBinding("standalone-v1", "wss://relay.example.test:8443", routeId(2)).validated()
        val http = baseHttpClient(mapOf("relay.example.test" to relay.server), trap)
        val client = makeStandaloneClient(scope, http, binding, bootstrapToken = "boot-secret-2")
        try {
            client.start()
            withTimeout(8_000) { client.link.first { it is LinkState.Live } }
            val wireReq = relay.server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals(listOf(binding.routeId), wireReq.headers.values(StandaloneRelay.ROUTE_HEADER))
            try {
                client.request(ProtocolV1.Method.RELAY_GRANT, buildJsonObject { put("grant", "should-never-send") })
                throw AssertionError("relay.grant must be blocked on standalone session")
            } catch (_: BridgeRequestFailure.NotSent) {
            }
            assertFalse("relay.grant must never reach host on standalone", relay.methodsInCompletionOrder.contains(ProtocolV1.Method.RELAY_GRANT))
            assertEquals("official trap server must receive zero requests", 0, trap.requestCount)
        } finally {
            client.stop(); scope.cancel(); relay.close(); trap.shutdown()
        }
    }

    @Test fun lanHintInStandaloneForcesAeadAndOmitsRouteHeaderAndAuthorization() = runBlocking {
        val lanSecret = "lan-boot-secret"
        val lanServer = AeadProbeServer(lanSecret, authOnHello = "unpaired", helloCaps = emptySet()).start()
        val relayServer = AeadProbeServer(lanSecret, authOnHello = "unpaired", helloCaps = emptySet()).start()
        val trap = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val scope = scope()
        val binding = StandaloneRelayBinding("standalone-v1", "wss://relay.example.test:8443", routeId(3)).validated()
        val lanOrigin = "ws://192.168.99.50:8080"
        val http = baseHttpClient(
            mapOf("relay.example.test" to relayServer.server, "192.168.99.50" to lanServer.server),
            trap,
        )
        val client = BridgeClient(
            originProvider = { binding.publicOrigin },
            tokenProvider = { null },
            log = EventLog(),
            scope = scope,
            httpClient = http,
            candidateProvider = { standaloneCandidates(binding, lanOrigin) },
            secureStore = MemoryPinStore(),
            officialRouteAllowed = { false },
            standaloneProvider = { StandaloneSessionState.Active(binding, lanOrigin) },
            upgradeInitialDelayMillis = 60_000L,
            relayFallbackAfterMillis = 6_000L,
        )
        client.setPairingBootstrapToken(lanSecret)
        try {
            client.start()
            val live = withTimeout(8_000) { client.link.first { it is LinkState.Live } as LinkState.Live }
            assertFalse(live.paired)
            val wireReq = lanServer.server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("ws LAN candidate must dial /ios/v1 clean path", "/ios/v1", wireReq.path)
            assertTrue("route header forbidden on LAN direct", wireReq.headers.values(StandaloneRelay.ROUTE_HEADER).isEmpty())
            assertNull("no bearer header on LAN", wireReq.getHeader("Authorization"))
            assertFalse("LAN socket must use frame-level AEAD (saw aead.hi, no plaintext)", lanServer.sawPlaintextOnWire.get())
            assertTrue(lanServer.serverErrors.isEmpty())
            assertTrue("LAN tier 0 should win before relay", client.route.value?.tier == 0)
            assertEquals(0, relayServer.server.requestCount)
        } finally {
            client.stop(); scope.cancel(); lanServer.close(); relayServer.close(); trap.shutdown()
        }
    }

    @Test fun negotiatedUplinkSendsRawPacketsAndRoundTripsLargePrompt() = runBlocking {
        val deviceToken = "paired-dev-token-sched"
        val relay = AeadProbeServer(
            AeadCrypto.sha256Hex(deviceToken), authOnHello = "paired",
            helloCaps = setOf(ProtocolV1.Capability.FRAME_PACKET, ProtocolV1.Capability.RELAY_SCHEDULE),
        ).start()
        val trap = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val scope = scope()
        val binding = StandaloneRelayBinding("standalone-v1", "wss://relay.example.test:8443", routeId(4)).validated()
        val http = baseHttpClient(mapOf("relay.example.test" to relay.server), trap)
        val client = makeStandaloneClient(scope, http, binding, bootstrapToken = null, pairedToken = deviceToken)
        try {
            client.start()
            val live = withTimeout(8_000) { client.link.first { it is LinkState.Live } as LinkState.Live }
            assertTrue(live.paired)
            withTimeout(3_000) { while (client.route.value?.scheduleActive != true) delay(20) }
            assertEquals("standalone-v1", client.route.value?.relayProvider)
            val promptText = "P-🐋-".repeat(40_000)
            val reply = withTimeout(12_000) {
                client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", promptText) })
            }
            assertEquals(promptText.length.toLong(), reply.long("received"))
            assertEquals(promptText.length, relay.bigPromptLengths.poll(3, TimeUnit.SECONDS))
            val pktFrames = relay.rawInnerFrames.filter { it.startsWith("{\"t\":\"pkt\",\"v\":1,") }
            assertTrue("expected multiple raw pkt fragments on uplink, saw ${pktFrames.size}", pktFrames.size >= 3)
            assertTrue(pktFrames.all { (WireJson.parseToJsonElement(it) as JsonObject).string("e") == "raw" })
            assertTrue("server errors: ${relay.serverErrors}", relay.serverErrors.isEmpty())
            assertEquals(0, trap.requestCount)
        } finally {
            client.stop(); scope.cancel(); relay.close(); trap.shutdown()
        }
    }
    @Test fun unechoedScheduleCapabilityFallsBackToUnfragmentedUplinkWithoutChangingProvider() = runBlocking {
        val deviceToken = "paired-dev-token-nosched"
        val relay = AeadProbeServer(
            AeadCrypto.sha256Hex(deviceToken), authOnHello = "paired",
            helloCaps = setOf(ProtocolV1.Capability.FRAME_PACKET),
        ).start()
        val trap = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val scope = scope()
        val binding = StandaloneRelayBinding("standalone-v1", "wss://relay.example.test:8443", routeId(5)).validated()
        val http = baseHttpClient(mapOf("relay.example.test" to relay.server), trap)
        val client = makeStandaloneClient(scope, http, binding, bootstrapToken = null, pairedToken = deviceToken)
        try {
            client.start()
            withTimeout(8_000) { client.link.first { it is LinkState.Live } }
            assertFalse(client.route.value?.scheduleActive == true)
            assertEquals("standalone-v1", client.route.value?.relayProvider)
            // Two individually valid images fit the inner JSON budget but not one sealed carrier message.
            val data = "A".repeat(4 * 1024 * 1024)
            val oversized = buildJsonObject {
                put("text", "review")
                putJsonArray("attachments") {
                    repeat(2) { add(buildJsonObject { put("mediaType", "image/jpeg"); put("data", data) }) }
                }
            }
            val failure = runCatching { client.request(ProtocolV1.Method.SESSION_PROMPT, oversized) }.exceptionOrNull()
            assertEquals(ProtocolV1.Code.FRAME_TOO_LARGE, (failure as? BridgeRequestFailure.Refused)?.failure?.code)
            assertTrue(relay.bigPromptLengths.isEmpty())
            val promptText = "q".repeat(150_000)
            val reply = withTimeout(10_000) {
                client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", promptText) })
            }
            assertEquals(promptText.length.toLong(), reply.long("received"))
            assertEquals(1, relay.upgrades.size)
            assertEquals(listOf(promptText.length), relay.bigPromptLengths.toList())
            assertTrue("no pkt frames may be sent when schedule not echoed",
                relay.rawInnerFrames.none { it.startsWith("{\"t\":\"pkt\"") })
            assertTrue(relay.helloCapsSeen.poll(1, TimeUnit.SECONDS)!!.contains(ProtocolV1.Capability.RELAY_SCHEDULE))
        } finally {
            client.stop(); scope.cancel(); relay.close(); trap.shutdown()
        }
    }
    @Test fun nonStandaloneSessionNeverDeclaresRelayScheduleCapability() = runBlocking {
        val server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val scope = scope()
        // Non-standalone legacy loopback origin without AEAD; capture hello.cap plaintext.
        val capsQueue = LinkedBlockingQueue<List<String>>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = WireJson.parseToJsonElement(text) as JsonObject
                if (obj.string("m") == ProtocolV1.Method.HELLO) {
                    capsQueue.offer(obj.obj("p")!!.array("cap")!!.mapNotNull { it.stringOrNull })
                    webSocket.send(
                        buildJsonObject {
                            put("t", "res"); put("id", obj.long("id")); put("ok", true)
                            putJsonObject("r") {
                                put("proto", 1); put("minor", 23); put("auth", "paired")
                                putJsonArray("capabilities") {
                                    add(JsonPrimitive(ProtocolV1.Capability.FRAME_PACKET))
                                    add(JsonPrimitive(ProtocolV1.Capability.RELAY_SCHEDULE))
                                }
                            }
                        }.toString(),
                    )
                }
            }
        }))
        val client = BridgeClient(
            originProvider = { "ws://127.0.0.1:${server.port}" },
            tokenProvider = { "legacy-token" },
            log = EventLog(),
            scope = scope,
            httpClient = baseHttpClient(emptyMap(), MockWebServer()),
            credentialProvider = { dev.dsh.whale.security.DeviceCredential("legacy-token", "d1", "k") },
            standaloneProvider = { StandaloneSessionState.Disabled },
            upgradeInitialDelayMillis = 60_000L,
        )
        try {
            client.start()
            withTimeout(8_000) { client.link.first { it is LinkState.Live } }
            val caps = withTimeout(3_000) { while (capsQueue.isEmpty()) delay(10); capsQueue.poll() }
            assertTrue("legacy must still declare frame.packet.v1", caps.contains(ProtocolV1.Capability.FRAME_PACKET))
            assertFalse("legacy non-standalone must NOT declare relay.schedule.v1", caps.contains(ProtocolV1.Capability.RELAY_SCHEDULE))
            assertFalse(client.route.value?.scheduleActive == true)
        } finally {
            client.stop(); scope.cancel(); runCatching { server.shutdown() }
        }
    }

    @Test fun httpUpgradeRejectionsMapToHaltingOrBackoffAndNeverFallBackToOfficial() = runBlocking {
        data class Case(val status: Int, val body: String, val expectedCode: StandaloneErrorCode, val halting: Boolean)
        val cases = listOf(
            Case(400, "{\"error\":\"route-required\"}", StandaloneErrorCode.ROUTE_REQUIRED, true),
            Case(404, "{\"error\":\"unknown-route\"}", StandaloneErrorCode.UNKNOWN_ROUTE, true),
            Case(421, "{\"error\":\"origin-mismatch\"}", StandaloneErrorCode.ORIGIN_MISMATCH, true),
            Case(409, "{\"error\":\"capacity\"}", StandaloneErrorCode.CAPACITY, true),
            Case(403, "{\"error\":\"auth-failed\"}", StandaloneErrorCode.AUTH_FAILED, true),
            Case(429, "{\"error\":\"rate-limited\",\"retryAfterMs\":4000}", StandaloneErrorCode.RATE_LIMITED, false),
            Case(502, "{\"error\":\"connector-offline\"}", StandaloneErrorCode.CONNECTOR_OFFLINE, false),
        )
        for (c in cases) {
            val server = MockWebServer()
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            repeat(6) { server.enqueue(MockResponse().setResponseCode(c.status).setBody(c.body)) }
            val trap = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
            val scope = scope()
            val binding = StandaloneRelayBinding("standalone-v1", "wss://relay.example.test:8443", routeId(c.status)).validated()
            val http = baseHttpClient(mapOf("relay.example.test" to server), trap)
            val client = makeStandaloneClient(scope, http, binding, bootstrapToken = "tok", policy = ReconnectPolicy(baseDelayMillis = 50, maximumDelayMillis = 100, maximumAttempts = 8))
            try {
                client.start()
                if (c.halting) {
                    val failed = withTimeout(6_000) { client.link.first { it is LinkState.Failed } as LinkState.Failed }
                    assertEquals("case ${c.status} status", c.status, failed.gatewayStatus)
                    assertEquals(c.expectedCode, client.standaloneFailure.value?.code)
                    delay(300)
                    assertEquals("halting case ${c.status} must not auto-redial", 1, server.requestCount)
                    assertEquals("halting case ${c.status} must keep Failed", client.link.value, failed)
                } else {
                    val retrying = withTimeout(6_000) { client.link.first { it is LinkState.Retrying } as LinkState.Retrying }
                    assertEquals(c.expectedCode, client.standaloneFailure.value?.code)
                    if (c.status == 429) assertTrue("429 backoff must honor retryAfterMs", retrying.delayMillis >= 4_000L)
                    assertEquals("no extra dial during backoff for ${c.status}", 1, server.requestCount)
                }
                assertEquals("official trap must never be dialed for ${c.status}", 0, trap.requestCount)
            } finally {
                client.stop(); scope.cancel(); runCatching { server.shutdown() }; runCatching { trap.shutdown() }
            }
        }
    }

    @Test fun blockedStandaloneStateRefusesAnyDialAndUnpairedPairedHelloIsCredentialFailure() = runBlocking {
        val trap = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        val scope1 = scope()
        val binding = StandaloneRelayBinding("standalone-v1", "wss://relay.example.test:8443", routeId(9)).validated()
        val blockedClient = BridgeClient(
            originProvider = { binding.publicOrigin },
            tokenProvider = { "tok" },
            log = EventLog(),
            scope = scope1,
            httpClient = baseHttpClient(mapOf("relay.example.test" to trap), trap),
            standaloneProvider = { StandaloneSessionState.Blocked(StandaloneFailureInfo(StandaloneErrorCode.BINDING_INCOMPLETE)) },
        )
        try {
            blockedClient.start()
            delay(150)
            assertTrue(blockedClient.link.value is LinkState.Failed)
            assertEquals(StandaloneErrorCode.BINDING_INCOMPLETE, blockedClient.standaloneFailure.value?.code)
            assertEquals(0, trap.requestCount)
        } finally { blockedClient.stop(); scope1.cancel() }

        // Reconnect with paired device token where host answers auth=unpaired -> credential failure, not Live(unpaired).
        val deviceToken = "paired-device-token-xyz"
        val server = AeadProbeServer(
            AeadCrypto.sha256Hex(deviceToken), authOnHello = "unpaired", helloCaps = emptySet(),
        ).start()
        val scope2 = scope()
        val client2 = makeStandaloneClient(scope2, baseHttpClient(mapOf("relay.example.test" to server.server), trap), binding, bootstrapToken = null, pairedToken = deviceToken)
        try {
            client2.start()
            val failed = withTimeout(8_000) { client2.link.first { it is LinkState.Failed } }
            assertNotNull(failed)
            assertTrue(client2.link.value !is LinkState.Live)
        } finally {
            client2.stop(); scope2.cancel(); server.close(); trap.shutdown()
        }
    }
}
