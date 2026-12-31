package dev.dsh.whale.core

import dev.dsh.whale.security.Flight1Message
import dev.dsh.whale.security.Flight2Message
import dev.dsh.whale.security.PinnedHostSecurity
import dev.dsh.whale.security.SecureDerivedKeys
import dev.dsh.whale.security.SecureRecordCodec
import dev.dsh.whale.security.SecureSession
import dev.dsh.whale.security.SecureSessionRole
import dev.dsh.whale.security.SecureSessionStore
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 2B 路由集成测试：走 BridgeClient 真实 dialBestCandidate / routeRacer / upgradeProbeLoop /
 * rendezvousLoop 主路径。不 mock BridgeClient 内部状态，不扩展生产功能。
 */
class ConnectivityBridgeTest {

    private data class TestKey(
        val privateKey: PrivateKey,
        val publicKey: PublicKey,
        val spkiDer: ByteArray,
        val spkiBase64Url: String,
        val identity: String,
        val digest: ByteArray,
    )

    companion object {
        private fun newP256Key(): TestKey {
            val pair = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val spki = pair.public.encoded
            val digest = MessageDigest.getInstance("SHA-256").digest(spki)
            return TestKey(
                privateKey = pair.private,
                publicKey = pair.public,
                spkiDer = spki,
                spkiBase64Url = SecureSession.base64UrlEncode(spki),
                identity = SecureSession.base64UrlEncode(digest),
                digest = digest,
            )
    }

    private fun randomBytes(size: Int): ByteArray = ByteArray(size).also { SecureRandom().nextBytes(it) }

    private fun randomScalar(): ByteArray {
        val scalar = ByteArray(32)
        do {
            SecureRandom().nextBytes(scalar)
        } while (!SecureSession.isP256Scalar(scalar))
        return scalar
    }

    private fun okFrame(id: Long, result: JsonObject): String = buildJsonObject {
        put("t", "res")
        put("id", id)
        put("ok", true)
        put("r", result)
    }.toString()

    private fun isWsecFrame(data: ByteArray, msgType: Int): Boolean =
        data.size >= 6 &&
            data[0] == 0x57.toByte() && data[1] == 0x53.toByte() &&
            data[2] == 0x45.toByte() && data[3] == 0x43.toByte() &&
            data[4] == SecureSession.SECURE_SESSION_VERSION.toByte() &&
            data[5].toInt() == msgType
    }

    private class InMemorySecureStore : SecureSessionStore {
        private val pins = ConcurrentHashMap<String, PinnedHostSecurity>()
        private val tokens = ConcurrentHashMap<String, ReadTokenCredential>()

        override fun loadPin(origin: String?, deviceId: String?, hostIdentity: String?): PinnedHostSecurity? =
            pins.values.firstOrNull { pin ->
                val compatible = (hostIdentity == null || pin.hostIdentity == null || pin.hostIdentity == hostIdentity) &&
                    (deviceId.isNullOrBlank() || deviceId == "unknown" || pin.deviceId == null || pin.deviceId == deviceId)
                if (!compatible) return@firstOrNull false
                (hostIdentity != null && pin.hostIdentity == hostIdentity) ||
                    (!deviceId.isNullOrBlank() && deviceId != "unknown" && pin.deviceId == deviceId) ||
                    (origin != null && pin.origin != null &&
                        runCatching { BridgeClient.normalizeOrigin(origin) == BridgeClient.normalizeOrigin(pin.origin) }.getOrDefault(false))
            }

        override fun savePin(pin: PinnedHostSecurity, resetSecurePinned: Boolean): PinnedHostSecurity {
            val key = "${pin.hostIdentity ?: "no-id"}|${pin.deviceId ?: "no-device"}"
            val existing = pins[key]
            val merged = pin.copy(
                hostPublicKey = pin.hostPublicKey ?: existing?.hostPublicKey,
                hostIdentity = pin.hostIdentity ?: existing?.hostIdentity,
                securePinned = if (resetSecurePinned) pin.securePinned else (existing?.securePinned == true || pin.securePinned),
                origin = pin.origin ?: existing?.origin,
            )
            pins[key] = merged
            return merged
        }

        override fun loadReadToken(hostIdentity: String, nowMs: Long): ReadTokenCredential? =
            tokens[hostIdentity]?.takeIf { it.isUsableAt(nowMs) }

        override fun saveReadToken(credential: ReadTokenCredential) {
            tokens[credential.hostIdentity] = credential
        }

        override fun clearReadToken(hostIdentity: String) {
            tokens.remove(hostIdentity)
        }
    }

    private class ConnectionState(val webSocket: WebSocket) {
        val plaintextMethods = CopyOnWriteArrayList<String>()
        val encryptedMethods = CopyOnWriteArrayList<String>()
        var codec: SecureRecordCodec? = null
        @Volatile var hostActive: Boolean = false
        var nonceS: ByteArray? = null
        var transcriptHash: ByteArray? = null
        var sessionId: String? = null
        var derived: SecureDerivedKeys? = null
    }

    private class TestHost(
        val marker: String,
        val hostKey: TestKey = newP256Key(),
        val clientKey: TestKey = newP256Key(),
        val expectedDeviceId: String = "connectivity-device",
        val capabilities: Set<String> = setOf(ProtocolV1.Capability.TRANSPORT_P2P),
        val auth: String = "paired",
        val announceHostIdentity: Boolean = false,
        val includeHostPublicKey: Boolean = false,
        val transportBootId: String? = null,
        val transportGeneration: Long? = null,
    ) {
        val server = MockWebServer()
        val connections = ConcurrentHashMap<WebSocket, ConnectionState>()
        val allConnections = CopyOnWriteArrayList<ConnectionState>()
        val plaintextMethods = CopyOnWriteArrayList<String>()
        val encryptedMethods = CopyOnWriteArrayList<String>()
        val businessMethods = CopyOnWriteArrayList<String>()
        val rendezvousPayloads = CopyOnWriteArrayList<JsonObject>()
        val hostErrors = CopyOnWriteArrayList<String>()
        val flight1Count = AtomicInteger()
        val flight3VerifiedCount = AtomicInteger()
        val closedSocketCount = AtomicInteger()
        val helloCount = AtomicInteger()
        val helloIds = LinkedBlockingQueue<Long>()
        val helloGate = AtomicReference<CountDownLatch?>(null)
        val lateHelloReleased = AtomicInteger()
        val readTokenValue: String = SecureSession.base64UrlEncode(randomBytes(32))

        // 返回 true 表示测试已接管该请求（立即或稍后 reply）；false 走默认应答。
        var onEncryptedRequest: ((String, Long, JsonObject, (JsonObject) -> Unit, WebSocket) -> Boolean)? = null
        var onPlaintextRequest: ((String, Long, JsonObject, WebSocket) -> Boolean)? = null

        fun start(socketCount: Int = 24): TestHost {
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            repeat(socketCount) { enqueueSocket() }
            return this
        }

        fun enqueueSocket() {
            server.enqueue(MockResponse().withWebSocketUpgrade(Listener()))
        }

        fun origin(): String = BridgeClient.normalizeOrigin("http://127.0.0.1:${server.port}/")

        private fun helloResult(): JsonObject = buildJsonObject {
            put("proto", ProtocolV1.PROTO)
            put("minor", 23)
            put("server", marker)
            put("resume", "snapshot")
            put("auth", auth)
            putJsonArray("capabilities") { capabilities.forEach { add(JsonPrimitive(it)) } }
            if (includeHostPublicKey) put("hostPublicKey", hostKey.spkiBase64Url)
            if (announceHostIdentity || transportBootId != null || transportGeneration != null) {
                putJsonObject("transport") {
                    if (announceHostIdentity) put("hostIdentity", hostKey.identity)
                    transportBootId?.let { put("bootId", it) }
                    transportGeneration?.let { put("generation", it) }
                }
            }
        }

        private fun defaultBusinessResult(method: String): JsonObject = buildJsonObject {
            put("via", marker)
            put("method", method)
        }

        private inner class Listener : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val state = ConnectionState(webSocket)
                connections[webSocket] = state
                allConnections.add(state)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val state = connections[webSocket] ?: return
                try {
                    val obj = WireJson.parseToJsonElement(text) as? JsonObject ?: return
                    when (obj.string("t")) {
                        "ping" -> webSocket.send(Envelope.pong(System.currentTimeMillis().toDouble()))
                        "req" -> {
                            val id = obj.long("id") ?: return
                            val method = obj.string("m") ?: return
                            state.plaintextMethods.add(method)
                            plaintextMethods.add(method)
                            if (method != ProtocolV1.Method.HELLO) businessMethods.add(method)
                            val payload = obj.obj("p") ?: buildJsonObject {}
                            if (method == ProtocolV1.Method.HELLO) {
                                helloCount.incrementAndGet()
                                helloIds.offer(id)
                                val gate = helloGate.get()
                                if (gate != null) {
                                    gate.await(8, TimeUnit.SECONDS)
                                    if (gate.count == 0L) lateHelloReleased.incrementAndGet()
                                }
                                webSocket.send(okFrame(id, helloResult()))
                            } else {
                                val handled = onPlaintextRequest?.invoke(method, id, payload, webSocket) ?: false
                                if (!handled) webSocket.send(okFrame(id, defaultBusinessResult(method)))
                            }
                        }
                    }
                } catch (error: Throwable) {
                    hostErrors.add("text: ${error.javaClass.simpleName}: ${error.message}")
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val state = connections[webSocket] ?: return
                val data = bytes.toByteArray()
                try {
                    when {
                        !state.hostActive && isWsecFrame(data, SecureSession.MSG_CLIENT_HELLO) -> {
                            flight1Count.incrementAndGet()
                            val flight1: Flight1Message = SecureSession.parseFlight1(data)
                            if (flight1.deviceId != expectedDeviceId) {
                                hostErrors.add("unexpected deviceId ${flight1.deviceId}")
                                webSocket.close(SecureSession.CLOSE_POLICY_VIOLATION, "device mismatch")
                                return
                            }
                            val ephScalar = randomScalar()
                            val hostPoint = SecureSession.p256PublicPointFromScalar(ephScalar)
                            val z = try {
                                SecureSession.computeP256EcdhZ(ephScalar, flight1.clientEphPoint)
                            } finally {
                                ephScalar.fill(0)
                            }
                            val nonceS = randomBytes(32)
                            val transcript = SecureSession.computeSecureTranscript(
                                hostKey.digest, flight1.deviceId, flight1.nonceC, nonceS,
                                flight1.clientEphPoint, hostPoint, clientKey.spkiDer,
                            )
                            val derived = SecureSession.deriveSecureSessionKeys(
                                z, flight1.nonceC, nonceS, transcript.transcriptHash,
                            )
                            z.fill(0)
                            val serverSig = SecureSession.signRawEs256(
                                hostKey.privateKey,
                                SecureSession.serverAuthSigningMessage(transcript.transcriptHash),
                            )
                            val serverConfirm = SecureSession.computeServerConfirm(
                                derived.kConfirmS, transcript.transcriptHash,
                            )
                            val flight2 = SecureSession.buildFlight2(
                                Flight2Message(nonceS, hostPoint, serverSig, serverConfirm),
                            )
                            state.nonceS = nonceS
                            state.transcriptHash = transcript.transcriptHash
                            state.sessionId = transcript.sessionId
                            state.derived = derived
                            webSocket.send(flight2.toByteString())
                        }
                        !state.hostActive && isWsecFrame(data, SecureSession.MSG_CLIENT_FINISH) -> {
                            val transcriptHash = state.transcriptHash
                            val derived = state.derived
                            val sessionId = state.sessionId
                            if (transcriptHash == null || derived == null || sessionId == null) {
                                hostErrors.add("Flight 3 arrived before Flight 1")
                                return
                            }
                            val flight3 = SecureSession.parseFlight3(data)
                            val sigOk = SecureSession.verifyRawEs256(
                                clientKey.publicKey,
                                SecureSession.clientAuthSigningMessage(transcriptHash),
                                flight3.clientSig,
                            )
                            val expectedConfirm = SecureSession.computeClientConfirm(derived.kConfirmC, transcriptHash)
                            val confirmOk = SecureSession.bytesEqualConstantTime(flight3.clientConfirm, expectedConfirm)
                            if (!sigOk || !confirmOk) {
                                hostErrors.add("Flight 3 verification failed sig=$sigOk confirm=$confirmOk")
                                webSocket.close(SecureSession.CLOSE_POLICY_VIOLATION, "client auth failed")
                                return
                            }
                            val codec = SecureRecordCodec(
                                role = SecureSessionRole.HOST,
                                sessionId = sessionId,
                                kC2S = derived.kC2S,
                                kS2C = derived.kS2C,
                                ivC2S = derived.ivC2S,
                                ivS2C = derived.ivS2C,
                            )
                            derived.wipe()
                            state.derived = null
                            state.codec = codec
                            state.hostActive = true
                            flight3VerifiedCount.incrementAndGet()
                        }
                        state.hostActive -> {
                            val codec = state.codec ?: return
                            val inner = codec.openText(data)
                            val obj = WireJson.parseToJsonElement(inner) as? JsonObject ?: return
                            when (obj.string("t")) {
                                "ping" -> webSocket.send(
                                    codec.sealJSONText(Envelope.pong(System.currentTimeMillis().toDouble())).toByteString(),
                                )
                                "req" -> {
                                    val id = obj.long("id") ?: return
                                    val method = obj.string("m") ?: return
                                    val payload = obj.obj("p") ?: buildJsonObject {}
                                    state.encryptedMethods.add(method)
                                    encryptedMethods.add(method)
                                    if (method != ProtocolV1.Method.HELLO) businessMethods.add(method)
                                    if (method == ProtocolV1.Method.TRANSPORT_RENDEZVOUS) rendezvousPayloads.add(payload)
                                    val reply: (JsonObject) -> Unit = { result ->
                                        webSocket.send(codec.sealJSONText(okFrame(id, result)).toByteString())
                                    }
                                    val handled = onEncryptedRequest?.invoke(method, id, payload, reply, webSocket) ?: false
                                    if (!handled) {
                                        if (method == ProtocolV1.Method.TRANSPORT_RENDEZVOUS) {
                                            reply(
                                                buildJsonObject {
                                                    put("version", 1)
                                                    put("hostIdentity", hostKey.identity)
                                                    put("readToken", readTokenValue)
                                                    put("readTokenExpiresAt", System.currentTimeMillis() + 3_600_000L)
                                                },
                                            )
                                        } else {
                                            reply(defaultBusinessResult(method))
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (error: Throwable) {
                    hostErrors.add("binary: ${error.javaClass.simpleName}: ${error.message}")
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closedSocketCount.incrementAndGet()
                connections.remove(webSocket)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                closedSocketCount.incrementAndGet()
                connections.remove(webSocket)
            }
        }

        fun close() {
            connections.values.forEach { runCatching { it.codec?.close() } }
            runCatching { server.shutdown() }
        }
    }

    private class Harness : CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default) {
        private val clients = mutableListOf<BridgeClient>()
        private val scopes = mutableListOf<CoroutineScope>()
        private val hosts = mutableListOf<TestHost>()
        private val httpServers = mutableListOf<MockWebServer>()
        private val httpClients = mutableListOf<OkHttpClient>()

        fun host(
            marker: String,
            capabilities: Set<String> = setOf(ProtocolV1.Capability.TRANSPORT_P2P),
            hostKey: TestKey = newP256Key(),
            clientKey: TestKey,
            deviceId: String = "connectivity-device",
            announceHostIdentity: Boolean = false,
            includeHostPublicKey: Boolean = false,
            transportBootId: String? = null,
            transportGeneration: Long? = null,
            socketCount: Int = 24,
        ): TestHost = TestHost(
            marker = marker,
            hostKey = hostKey,
            clientKey = clientKey,
            expectedDeviceId = deviceId,
            capabilities = capabilities,
            announceHostIdentity = announceHostIdentity,
            includeHostPublicKey = includeHostPublicKey,
            transportBootId = transportBootId,
            transportGeneration = transportGeneration,
        ).start(socketCount).also { hosts.add(it) }

        fun httpServer(): MockWebServer = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }.also { httpServers.add(it) }

        fun mappedHttpClient(hostMap: Map<String, String> = emptyMap()): OkHttpClient =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val mappedHost = hostMap[request.url.host] ?: return@addInterceptor chain.proceed(request)
                    val url = request.url.newBuilder().host(mappedHost).build()
                    chain.proceed(request.newBuilder().url(url).build())
                }
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build()
                .also { httpClients.add(it) }

        fun client(
            origin: String,
            candidates: (() -> List<RouteCandidate>)? = null,
            token: String? = null,
            log: EventLog = EventLog(),
            maxAttempts: Int = 20,
            requestTimeoutMs: Long = 3_000L,
            dialAttemptTimeoutMs: Long = 3_000L,
            probeTimeoutMs: Long = 3_000L,
            upgradeInitialMs: Long = 150L,
            upgradeRetryMs: Long = 200L,
            upgradeCooldownMs: Long = 100L,
            handoverSettleMs: Long = 20L,
            material: SecureClientMaterial? = null,
            store: SecureSessionStore? = null,
            httpClient: OkHttpClient? = null,
            racer: RouteRacer = RouteRacer(maxInFlight = 4, staggerMs = 20L, tierGraceMs = 150L, attemptTimeoutMs = 5_000L),
            routeBook: RouteBook = RouteBook(),
            networkGenerationProvider: (() -> Long)? = null,
            lanContextAvailableProvider: (() -> Boolean)? = null,
            rendezvousBaseUrlProvider: (() -> String?)? = null,
            rendezvousLoopTickMs: Long = 1_000L,
            relayFallbackAfterMs: Long? = null,
        ): BridgeClient {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes.add(it) }
            return BridgeClient(
                originProvider = { origin },
                tokenProvider = { token },
                log = log,
                scope = scope,
                httpClient = httpClient ?: mappedHttpClient(),
                policy = ReconnectPolicy(
                    baseDelayMillis = 40, maximumDelayMillis = 120, multiplier = 1.0,
                    jitterFraction = 0.0, maximumAttempts = maxAttempts,
                ),
                requestTimeoutMillis = requestTimeoutMs,
                candidateProvider = candidates,
                dialAttemptTimeoutMillis = dialAttemptTimeoutMs,
                probeTimeoutMillis = probeTimeoutMs,
                upgradeInitialDelayMillis = upgradeInitialMs,
                upgradeRetryDelayMillis = upgradeRetryMs,
                upgradeCooldownMillis = upgradeCooldownMs,
                handoverSettleMillis = handoverSettleMs,
                allowLoopbackCandidates = true,
                secureMaterialProvider = if (material != null) ({ material }) else null,
                secureStore = store,
                routeBook = routeBook,
                routeRacer = racer,
                networkGenerationProvider = networkGenerationProvider,
                lanContextAvailableProvider = lanContextAvailableProvider,
                rendezvousBaseUrlProvider = rendezvousBaseUrlProvider,
                rendezvousHttpClient = mappedHttpClient(),
                rendezvousLoopTickMillis = rendezvousLoopTickMs,
                relayFallbackAfterMillis = relayFallbackAfterMs,
            ).also { clients.add(it) }
        }

        fun close() {
            clients.forEach { runCatching { it.stop() } }
            scopes.forEach { runCatching { it.cancel() } }
            hosts.forEach { it.close() }
            httpServers.forEach { runCatching { it.shutdown() } }
            httpClients.forEach { runCatching { it.dispatcher.cancelAll() } }
            cancel()
        }
    }

    private fun integrationTest(body: suspend Harness.() -> Unit) = runBlocking(Dispatchers.Default) {
        val harness = Harness()
        try {
            harness.body()
        } finally {
            harness.close()
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 8_000L, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(25)
        }
    }

    private fun secureMaterial(deviceId: String, key: TestKey) = SecureClientMaterial(
        deviceId = deviceId,
        devicePublicKeySpki = key.spkiDer,
        signer = SecureSession.jcaSigner(key.privateKey),
    )

    private fun signBundle(
        hostKey: TestKey,
        bootId: String,
        generation: Long,
        nonce: String,
        issuedAt: Long,
        expiresAt: Long,
        candidates: List<JsonObject>,
        capabilities: List<String> = listOf(ProtocolV1.Capability.TRANSPORT_P2P),
    ): JsonObject {
        val unsigned = buildJsonObject {
            put("version", 1)
            put("hostIdentity", hostKey.identity)
            put("hostPublicKey", hostKey.spkiBase64Url)
            put("bootId", bootId)
            put("generation", generation)
            put("nonce", nonce)
            put("issuedAt", issuedAt)
            put("expiresAt", expiresAt)
            put("capabilities", JsonArray(capabilities.map { JsonPrimitive(it) }))
            put("candidates", JsonArray(candidates))
        }
        val prefix = RendezvousBundleVerifier.SIGNING_DOMAIN_PREFIX.toByteArray(StandardCharsets.US_ASCII)
        val sig = SecureSession.signRawEs256(hostKey.privateKey, prefix + RendezvousBundleVerifier.unsignedJcs(unsigned))
        val signed = JsonObject(unsigned + ("sig" to JsonPrimitive(SecureSession.base64UrlEncode(sig))))
        // 测试夹具自验，保证进入 BridgeClient 的是协议合法且签名有效的 bundle。
        RendezvousBundleVerifier.verifySignedBundle(
            signed, hostKey.identity, hostKey.identity, System.currentTimeMillis(),
        )
        return signed
    }

    private fun envelopeBody(bundle: JsonObject): String = buildJsonObject { put("bundle", bundle) }.toString()

    // 1. 构造器默认参数兼容

    @Test fun newConstructorParametersAllHaveSourceCompatibleDefaults() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val minimal = BridgeClient(
                originProvider = { "ws://127.0.0.1:1" },
                tokenProvider = { null },
                log = EventLog(),
                scope = scope,
            )
            assertNotNull(minimal.routeBook)
            assertNotNull(minimal.routeRacer)
            assertEquals(1L, minimal.currentNetworkGeneration())
            assertEquals(0L, minimal.unknownWriteCount)

            // BridgeClientRoutingTest 旧有具名调用子集（不含任何 Wave 2B 新参数）仍可直接编译。
            val legacyNamed = BridgeClient(
                originProvider = { "ws://127.0.0.1:1" },
                tokenProvider = { "token" },
                log = EventLog(),
                scope = scope,
                policy = ReconnectPolicy(baseDelayMillis = 30, maximumDelayMillis = 100),
                requestTimeoutMillis = 2_500,
                candidateProvider = { emptyList() },
                pinnedOriginProvider = { null },
                dialAttemptTimeoutMillis = 1_500,
                probeTimeoutMillis = 1_500,
                upgradeInitialDelayMillis = 200,
                upgradeRetryDelayMillis = 300,
                upgradeCooldownMillis = 150,
            )
            assertNull(legacyNamed.route.value)
            assertEquals(1L, legacyNamed.currentNetworkGeneration())

            val defaultRacer = RouteRacer()
            assertNotNull(defaultRacer)
            assertFalse(BridgeClient.isBusinessWriteMethod(ProtocolV1.Method.SESSION_LIST))
            assertTrue(BridgeClient.isBusinessWriteMethod(ProtocolV1.Method.SESSION_PROMPT))
        } finally {
            scope.cancel()
        }
    }

    @Test fun imageReadsShareTwoSlotsWithoutBlockingControlOrCrossingAReconnect() = integrationTest {
        val host = host("photos", clientKey = newP256Key())
        val replies = LinkedBlockingQueue<() -> Unit>()
        val byId = ProtocolV1.Method.SESSION_ATTACHMENT
        val byPath = ProtocolV1.Method.SESSION_ATTACHMENT_PATH
        host.onPlaintextRequest = { method, id, _, socket ->
            if (method == byId || method == byPath) {
                replies.offer { socket.send(okFrame(id, buildJsonObject { put("photo", true) })) }
            } else false
        }
        val client = client(host.origin())
        client.start()
        awaitTrue { client.currentWriterLease() != null }
        val writer = client.currentWriterLease()!!
        fun image(method: String) = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.request(method) } }
        val first = image(byId)
        val second = image(byPath)
        val cancelled = image(byPath)
        val third = image(byId)
        cancelled.cancel()
        val abandoned = image(byPath)
        // This answer is a barrier: the host has processed all frames sent before this ordinary request.
        val titles = ProtocolV1.Method.SESSION_TITLES
        assertEquals("photos", client.request(titles).string("via"))
        assertEquals(listOf(byId, byPath, titles), host.businessMethods.toList())
        replies.remove().invoke()
        assertTrue(first.await().isSuccess)
        awaitTrue { replies.size == 2 }
        assertEquals(listOf(byId, byPath, titles, byId), host.businessMethods.toList())
        client.reconnectNow("image test")
        awaitTrue { (client.currentWriterLease()?.writerGeneration ?: 0) > writer.writerGeneration }
        assertTrue(second.await().isFailure)
        assertTrue(third.await().isFailure)
        assertTrue(abandoned.await().isFailure)
        assertEquals("photos", client.request(titles).string("via"))
        assertEquals(1, host.businessMethods.count { it == byPath })
        assertEquals(0L, client.unknownWriteCount)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun silentReadsExpireAtOneBudgetAndProgressNeverGrantsAThird() = integrationTest {
        val host = host("deadlines", clientKey = newP256Key())
        val history = ProtocolV1.Method.SESSION_HISTORY
        host.onPlaintextRequest = { method, _, _, _ -> method == history }
        val client = client(host.origin(), requestTimeoutMs = 15_000L)
        client.start()
        awaitTrue { client.currentWriterLease() != null }
        // Only the request deadlines use virtual time. The real socket can still deliver a control response.
        val clock = kotlinx.coroutines.test.TestCoroutineScheduler()
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(clock)
        fun read() = async(dispatcher, start = CoroutineStart.UNDISPATCHED) { runCatching { client.request(history) } }
        val silent = read()
        awaitTrue { host.businessMethods.contains(history) }
        clock.advanceTimeBy(15_001)
        assertTrue(silent.isCompleted)
        assertTrue(silent.await().exceptionOrNull() is BridgeRequestFailure.Timeout)
        val busy = read()
        client.request(ProtocolV1.Method.SESSION_TITLES)
        clock.advanceTimeBy(15_001)
        assertFalse(busy.isCompleted)
        client.request(ProtocolV1.Method.SESSION_TITLES)
        clock.advanceTimeBy(15_000)
        assertTrue(busy.isCompleted)
        assertTrue(busy.await().exceptionOrNull() is BridgeRequestFailure.Timeout)
        assertEquals(2, host.businessMethods.count { it == history })
    }

    @Test fun busySocketGivesOneSlowHistoryReadMoreTimeButNeverReplaysAWrite() = integrationTest {
        val host = host("busy", clientKey = newP256Key())
        val history = ProtocolV1.Method.SESSION_HISTORY
        val prompt = ProtocolV1.Method.SESSION_PROMPT
        val replies = LinkedBlockingQueue<() -> Unit>()
        host.onPlaintextRequest = { method, id, _, socket ->
            when (method) {
                history -> replies.offer { socket.send(okFrame(id, buildJsonObject { put("via", "late") })) }
                prompt -> true
                else -> false
            }
        }
        val client = client(host.origin(), requestTimeoutMs = 800L)
        client.start()
        awaitTrue { client.currentWriterLease() != null }
        val result = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.request(history) } }
        val write = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.request(prompt) } }
        // Receiving this answer proves progress; the later write timing out marks the first budget.
        assertEquals("busy", client.request(ProtocolV1.Method.SESSION_TITLES).string("via"))
        assertTrue(write.await().exceptionOrNull() is BridgeRequestFailure.Timeout)
        replies.remove().invoke()
        assertEquals("late", result.await().getOrThrow().string("via"))
        assertEquals(1, host.businessMethods.count { it == history })
        assertEquals(1, host.businessMethods.count { it == prompt })
        assertEquals(1L, client.unknownWriteCount)
    }

    // 2. 旧代次清理：networkGeneration 推进清理非活跃候选退避

    @Test fun networkGenerationAdvanceClearsStaleCandidateBackoff() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val book = RouteBook(backoffBaseMs = 10_000L, backoffMaxMs = 30_000L, jitter = { it })
            val client = BridgeClient(
                originProvider = { "ws://127.0.0.1:1" },
                tokenProvider = { null },
                log = EventLog(),
                scope = scope,
                routeBook = book,
            )
            val now = System.currentTimeMillis()
            book.recordAddressFailure("stale-candidate", 1L, now)
            book.recordAddressFailure("stale-candidate", 1L, now)
            assertTrue(book.backoffUntilMap(now).containsKey("stale-candidate"))
            assertEquals(2, book.healthOf("stale-candidate")!!.consecutiveAddressFailures)

            client.notifyNetworkGeneration(2L)
            assertEquals(2L, client.currentNetworkGeneration())
            val health = book.healthOf("stale-candidate")!!
            assertEquals(0, health.consecutiveAddressFailures)
            assertEquals(0L, health.backoffUntilMs)
            assertFalse(book.backoffUntilMap(System.currentTimeMillis()).containsKey("stale-candidate"))

            // 同代通知幂等，不会误推进代次。
            client.notifyNetworkGeneration(2L)
            assertEquals(2L, client.currentNetworkGeneration())
        } finally {
            scope.cancel()
        }
    }

    // 3. 换网迟到回调：旧代次竞速在途探测被取消，迟到 hello 回调绝不提交

    @Test fun networkGenerationChangeDuringDialRejectsLateHelloCallback() = integrationTest {
        val clientKey = newP256Key()
        val gen1Lan = host(marker = "gen1-lan", clientKey = clientKey)
        val gen2Lan = host(marker = "gen2-lan", clientKey = clientKey)
        val gate = CountDownLatch(1)
        gen1Lan.helloGate.set(gate)

        val netGen = AtomicLong(1L)
        val gen1Candidate = RouteCandidate.legacyDirect(gen1Lan.origin())!!
        val gen2Candidate = RouteCandidate.legacyDirect(gen2Lan.origin())!!
        val client = client(
            origin = gen1Lan.origin(),
            candidates = { if (netGen.get() == 1L) listOf(gen1Candidate) else listOf(gen2Candidate) },
            networkGenerationProvider = { netGen.get() },
            racer = RouteRacer(maxInFlight = 4, staggerMs = 10L, tierGraceMs = 100L, attemptTimeoutMs = 8_000L),
            dialAttemptTimeoutMs = 8_000L,
        )
        client.start()

        // 确认第 1 代 LAN 的 hello 已到达宿主且宿主尚未应答（竞速仍在途）。
        val firstGenHelloId = withTimeout(5_000) { gen1Lan.helloIds.poll(5, TimeUnit.SECONDS) }
        assertNotNull(firstGenHelloId)
        assertNull(client.route.value)

        netGen.set(2L)
        client.notifyNetworkGeneration(2L)

        val routeOnGen2 = withTimeout(8_000) { client.route.first { it != null } }!!
        assertEquals(gen2Candidate.candidateId, routeOnGen2.candidateId)
        assertEquals(gen2Lan.origin(), routeOnGen2.origin)
        val leaseOnGen2 = client.currentWriterLease()!!
        assertEquals(leaseOnGen2.connectionGeneration, routeOnGen2.connectionGeneration)
        assertEquals(leaseOnGen2.candidateId, routeOnGen2.candidateId)

        // 释放第 1 代宿主迟到应答：客户端旧 socket 已被 RouteRacer/performHandshake 清理。
        gate.countDown()
        awaitTrue(3_000) { gen1Lan.lateHelloReleased.get() >= 1 || gen1Lan.closedSocketCount.get() >= 1 }
        delay(400)
        assertEquals(gen2Candidate.candidateId, client.route.value!!.candidateId)
        assertEquals(gen2Lan.origin(), client.route.value!!.origin)
        assertEquals(leaseOnGen2.connectionGeneration, client.route.value!!.connectionGeneration)
        assertTrue(gen1Lan.businessMethods.isEmpty())
        assertTrue(gen2Lan.plaintextMethods.contains(ProtocolV1.Method.HELLO))
        assertEquals("gen2-lan", client.request(ProtocolV1.Method.SESSION_LIST).string("via"))
        client.stop()
        assertEquals(LinkState.Closed, client.link.value)
    }

    // 4. Relay 配置刷新 / announcement 路径不强制从直连 LAN 切回 Relay

    @Test fun relayRouteRefreshDoesNotForceSwitchBackFromDirectLan() = integrationTest {
        val clientKey = newP256Key()
        val lan = host(marker = "direct-lan", clientKey = clientKey)
        val oldRelay = host(marker = "old-relay", clientKey = clientKey)
        val newRelay = host(marker = "new-relay", clientKey = clientKey)
        val lanCandidate = RouteCandidate.legacyDirect(lan.origin())!!
        val oldRelayCandidate = RouteCandidate.legacyRelay(oldRelay.origin())!!
        val newRelayCandidate = RouteCandidate.legacyRelay(newRelay.origin())!!

        val candidates = AtomicReference(listOf(lanCandidate, oldRelayCandidate))
        val client = client(
            origin = newRelay.origin(),
            candidates = { candidates.get() },
            upgradeInitialMs = 80L,
            upgradeRetryMs = 100L,
        )
        val observedLinks = CopyOnWriteArrayList<LinkState>()
        val linkJob = launch { client.link.collect { observedLinks.add(it) } }
        try {
            client.start()
            val initialRoute = withTimeout(6_000) { client.route.first { it != null } }!!
            assertEquals(0, initialRoute.tier)
            assertEquals(lan.origin(), initialRoute.origin)
            val initialLease = client.currentWriterLease()!!
            assertEquals(0, oldRelay.server.requestCount)

            // 模拟 AndroidServices.adoptRelayOrigin 对 tier-3 兜底配置刷新后的通知。
            candidates.set(listOf(lanCandidate, newRelayCandidate))
            client.notifyRouteConfigurationChanged()
            client.notifyRouteConfigurationChanged()
            delay(700)

            assertEquals(lanCandidate.candidateId, client.route.value!!.candidateId)
            assertEquals(initialRoute.connectionGeneration, client.route.value!!.connectionGeneration)
            assertEquals(initialLease.writerGeneration, client.currentWriterLease()!!.writerGeneration)
            assertEquals(LinkState.Live(true), client.link.value)
            assertEquals("direct-lan", client.request(ProtocolV1.Method.SESSION_LIST).string("via"))
            assertEquals(0, newRelay.server.requestCount)
            assertEquals(0, oldRelay.server.requestCount)
            assertTrue(observedLinks.filter { it !is LinkState.Idle && it !is LinkState.Connecting }.all { it is LinkState.Live && it.paired })
        } finally {
            linkJob.cancel()
        }
    }

    // 5. LAN 优先于 Relay（结构化候选走 routeRacer），Relay 仅在直连失败/超时兜底后启动

    @Test fun structuredLanBeatsRelayInRacerAndRelayStaysUndialed() = integrationTest {
        val clientKey = newP256Key()
        val log = EventLog()
        val lanHost = "192.168.88.10"
        val lan = host(marker = "structured-lan", clientKey = clientKey)
        val relay = host(marker = "structured-relay", clientKey = clientKey)
        val lanPort = lan.server.port
        val lanCandidate = RouteCandidate(
            origin = "ws://$lanHost:$lanPort",
            tier = 0,
            addressFamily = AddressFamily.IPV4,
            candidateId = "structured-lan-1",
        )
        val relayCandidate = RouteCandidate.legacyRelay(relay.origin())!!
        val customHttp = mappedHttpClient(mapOf(lanHost to "127.0.0.1"))

        val client = client(
            origin = relay.origin(),
            candidates = { listOf(relayCandidate, lanCandidate) },
            log = log,
            httpClient = customHttp,
            lanContextAvailableProvider = { true },
            upgradeInitialMs = 30_000L,
        )
        client.start()
        val active = withTimeout(8_000) { client.route.first { it != null } }!!
        assertEquals("route=$active logs=${log.records.value.joinToString(" | ") { "${it.tag}:${it.message}" }}", 0, active.tier)
        assertEquals("structured-lan-1", active.candidateId)
        assertEquals(0, relay.server.requestCount)
        assertEquals("structured-lan", client.request(ProtocolV1.Method.SESSION_LIST).string("via"))
    }

    @Test fun relayIsLastFallbackWhenLanFailsOrStallsBeyondFallbackDelay() = integrationTest {
        val clientKey = newP256Key()
        // 场景 A：LAN 拒绝 WebSocket 升级（503），relay 最后兜底。
        val lanFailServer = MockWebServer().also { it.start(InetAddress.getByName("127.0.0.1"), 0) }
        try {
            lanFailServer.enqueue(MockResponse().setResponseCode(503))
            lanFailServer.enqueue(MockResponse().setResponseCode(503))
            val relay = host(marker = "fallback-relay-a", clientKey = clientKey)
            val lanCandidate = RouteCandidate.legacyDirect(
                BridgeClient.normalizeOrigin("http://127.0.0.1:${lanFailServer.port}/"),
            )!!
            val client = client(
                origin = relay.origin(),
                candidates = { listOf(lanCandidate, RouteCandidate.legacyRelay(relay.origin())!!) },
                racer = RouteRacer(maxInFlight = 4, staggerMs = 20L, tierGraceMs = 150L, attemptTimeoutMs = 3_000L),
                upgradeInitialMs = 30_000L,
            )
            client.start()
            val active = withTimeout(8_000) { client.route.first { it != null } }!!
            assertEquals(3, active.tier)
            assertEquals("fallback-relay-a", client.request(ProtocolV1.Method.SESSION_LIST).string("via"))
            assertTrue(lanFailServer.requestCount >= 1)
            client.stop()
        } finally {
            runCatching { lanFailServer.shutdown() }
        }

        // 场景 B：LAN hello 挂起不答，relayFallbackAfterMs 到期后才并发启动 Relay 兜底。
        val stalledLan = host(marker = "stalled-lan", clientKey = clientKey)
        val gate = CountDownLatch(1)
        stalledLan.helloGate.set(gate)
        val fallbackRelay = host(marker = "fallback-relay-b", clientKey = clientKey)
        try {
            val client = client(
                origin = fallbackRelay.origin(),
                candidates = {
                    listOf(
                        RouteCandidate.legacyDirect(stalledLan.origin())!!,
                        RouteCandidate.legacyRelay(fallbackRelay.origin())!!,
                    )
                },
                relayFallbackAfterMs = 400L,
                upgradeInitialMs = 30_000L,
            )
            client.start()
            val active = withTimeout(8_000) { client.route.first { it != null } }!!
            assertEquals(3, active.tier)
            assertEquals("fallback-relay-b", client.request(ProtocolV1.Method.SESSION_LIST).string("via"))
            gate.countDown()
            client.stop()
        } finally {
            gate.countDown()
        }
    }

    // 6. 同代续约不中断活跃会话 + stop() 干净退出 rendezvous loop

    @Test fun sameGenerationRendezvousRenewalKeepsActiveSessionUntouchedAndStopExitsLoop() = integrationTest {
        val deviceId = "renew-device-1"
        val clientKey = newP256Key()
        val hostKey = newP256Key()
        val bootId = SecureSession.base64UrlEncode(randomBytes(16))
        val nonce1 = SecureSession.base64UrlEncode(randomBytes(16))
        val nonce2 = SecureSession.base64UrlEncode(randomBytes(16))
        val t0 = System.currentTimeMillis()

        // bundle1 剩余寿命略大于 20s 阈值，使 BridgeClient rendezvousRefreshDelay 落在 5~6.5s 区间，
        // 单测无需长时间等待即可观察到第二次 GET 的同代 Renewed。
        val bundle1 = signBundle(
            hostKey = hostKey, bootId = bootId, generation = 1L, nonce = nonce1,
            issuedAt = t0 - 40_000L, expiresAt = t0 + 21_500L, candidates = emptyList(),
        )
        val now2 = System.currentTimeMillis()
        val bundle2 = signBundle(
            hostKey = hostKey, bootId = bootId, generation = 1L, nonce = nonce2,
            issuedAt = t0 - 20_000L, expiresAt = t0 + 80_000L, candidates = emptyList(),
        )
        assertTrue(now2 < t0 + 20_000L)

        // 独立验证这两个 bundle 在 BundleTracker 语义上确为同代 Renewed（epoch 不变）而非 Equivocation。
        val verifierTracker = RendezvousBundleTracker(hostKey.identity)
        val v1 = RendezvousBundleVerifier.verifySignedBundle(
            bundle1, hostKey.identity, hostKey.identity, System.currentTimeMillis(),
        )
        val v2 = RendezvousBundleVerifier.verifySignedBundle(
            bundle2, hostKey.identity, hostKey.identity, System.currentTimeMillis(),
        )
        verifierTracker.accept(v1, System.currentTimeMillis())
        val epochAfterFirst = verifierTracker.catalogEpoch
        val renewalApply = verifierTracker.accept(v2, System.currentTimeMillis())
        assertTrue("expected Renewed but got $renewalApply", renewalApply is BundleApplyResult.Renewed)
        assertEquals(epochAfterFirst, verifierTracker.catalogEpoch)

        val rendezvousServer = MockWebServer()
        val servedGetCount = AtomicInteger()
        rendezvousServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val index = servedGetCount.incrementAndGet()
                return MockResponse().setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody(envelopeBody(if (index == 1) bundle1 else bundle2))
            }
        }
        rendezvousServer.start(InetAddress.getByName("127.0.0.1"), 0)

        val lanHost = host(
            marker = "renew-lan",
            capabilities = setOf(
                ProtocolV1.Capability.TRANSPORT_P2P,
                ProtocolV1.Capability.SECURE_SESSION,
                ProtocolV1.Capability.TRANSPORT_RENDEZVOUS,
            ),
            hostKey = hostKey,
            clientKey = clientKey,
            deviceId = deviceId,
            announceHostIdentity = true,
            includeHostPublicKey = true,
        )
        val store = InMemorySecureStore()
        val lanOrigin = lanHost.origin()
        val client = client(
            origin = lanOrigin,
            candidates = { listOf(RouteCandidate.legacyDirect(lanOrigin)!!) },
            material = secureMaterial(deviceId, clientKey),
            store = store,
            rendezvousBaseUrlProvider = { "http://127.0.0.1:${rendezvousServer.port}" },
            rendezvousLoopTickMs = 1_000L,
        )

        val links = CopyOnWriteArrayList<LinkState>()
        val linkJob = launch { client.link.collect { links.add(it) } }
        try {
            client.start()
            withTimeout(8_000) { client.secureActive.first { it } }
            val initialRoute = client.route.value!!
            val initialLease = client.currentWriterLease()!!
            links.clear()

            // 等待第二次 GET 完成同代续约并被 BridgeClient 应用（Applied 日志由 rendezvousLoop 记录）。
            awaitTrue(18_000) { rendezvousServer.requestCount >= 2 }
            // 给 loop 足够时间完成 handleRendezvousResult 与 publishRendezvousCandidates。
            awaitTrue(3_000) { store.loadReadToken(hostKey.identity, System.currentTimeMillis()) != null }
            delay(300)

            assertEquals(2, rendezvousServer.requestCount)
            val requests = listOf(
                rendezvousServer.takeRequest(2, TimeUnit.SECONDS),
                rendezvousServer.takeRequest(2, TimeUnit.SECONDS),
            )
            requests.forEach { recorded ->
                assertNotNull(recorded)
                assertEquals("/rendezvous/v1/bundles/${hostKey.identity}", recorded!!.path)
                assertEquals("Bearer ${lanHost.readTokenValue}", recorded.getHeader("Authorization"))
            }

            // 活跃连接、writer lease、secure 握手次数均未因续约改变。
            assertEquals(initialRoute.connectionGeneration, client.route.value!!.connectionGeneration)
            assertEquals(initialRoute.candidateId, client.route.value!!.candidateId)
            assertEquals(initialLease.writerGeneration, client.currentWriterLease()!!.writerGeneration)
            assertEquals(1, lanHost.flight3VerifiedCount.get())
            assertTrue(lanHost.hostErrors.isEmpty())
            assertFalse(lanHost.plaintextMethods.contains(ProtocolV1.Method.TRANSPORT_RENDEZVOUS))
            assertTrue(lanHost.encryptedMethods.contains(ProtocolV1.Method.TRANSPORT_RENDEZVOUS))
            assertTrue(links.all { it is LinkState.Live && it.paired })
            assertEquals("renew-lan", client.request(ProtocolV1.Method.SESSION_LIST).string("via"))

            // rendezvous loop 退出条件：stop() 后取消协程与挂起 receive/HTTP 请求，不再产生新 GET。
            client.stop()
            assertEquals(LinkState.Closed, client.link.value)
            delay(500)
            assertEquals(2, rendezvousServer.requestCount)
        } finally {
            linkJob.cancel()
            runCatching { rendezvousServer.shutdown() }
        }
    }

    // 7. Rendezvous 候选驱动 racer：GET 拉回的签名候选进入 orderedCandidates 并被 routeRacer 竞速胜出

    @Test fun rendezvousFetchedCandidateDrivesRacerAndSecureHandoverFromRelay() = integrationTest {
        val deviceId = "rv-race-device"
        val log = EventLog()
        val clientKey = newP256Key()
        val hostKey = newP256Key()
        val bootId = SecureSession.base64UrlEncode(randomBytes(16))
        val lanDnsHost = "192.168.77.20"

        val relay = host(
            marker = "rv-relay",
            capabilities = setOf(
                ProtocolV1.Capability.TRANSPORT_P2P,
                ProtocolV1.Capability.SECURE_SESSION,
                ProtocolV1.Capability.TRANSPORT_RENDEZVOUS,
            ),
            hostKey = hostKey,
            clientKey = clientKey,
            deviceId = deviceId,
            announceHostIdentity = true,
            includeHostPublicKey = true,
        )
        val lan = host(
            marker = "rv-lan",
            capabilities = setOf(
                ProtocolV1.Capability.TRANSPORT_P2P,
                ProtocolV1.Capability.SECURE_SESSION,
                ProtocolV1.Capability.TRANSPORT_RENDEZVOUS,
            ),
            hostKey = hostKey,
            clientKey = clientKey,
            deviceId = deviceId,
            announceHostIdentity = true,
            includeHostPublicKey = true,
            transportBootId = bootId,
            transportGeneration = 1L,
        )
        val lanPort = lan.server.port
        val lanOrigin = "ws://$lanDnsHost:$lanPort"
        val signedLanCandidate = buildJsonObject {
            put("candidateId", "rv-lan-cand-1")
            put("candidateType", "host")
            put("addressFamily", "ipv4")
            put("transport", "tcp")
            put("carrier", "websocket")
            put("tcpMode", "passive")
            put("tier", 0)
            put("origin", lanOrigin)
        }
        val nonce = SecureSession.base64UrlEncode(randomBytes(16))

        val rendezvousServer = MockWebServer()
        var responseBody = run {
            val now = System.currentTimeMillis()
            val signed = signBundle(
                hostKey = hostKey, bootId = bootId, generation = 1L, nonce = nonce,
                issuedAt = now, expiresAt = now + 90_000L,
                candidates = listOf(signedLanCandidate),
            )
            envelopeBody(signed)
        }
        rendezvousServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody(responseBody)
            }
        }
        rendezvousServer.start(InetAddress.getByName("127.0.0.1"), 0)

        val store = InMemorySecureStore()
        val relayCandidate = RouteCandidate.legacyRelay(relay.origin())!!
        // candidateProvider 只提供 Relay；LAN 候选只能来自 Rendezvous GET。
        val client = client(
            origin = relay.origin(),
            candidates = { listOf(relayCandidate) },
            log = log,
            material = secureMaterial(deviceId, clientKey),
            store = store,
            httpClient = mappedHttpClient(mapOf(lanDnsHost to "127.0.0.1")),
            lanContextAvailableProvider = { true },
            rendezvousBaseUrlProvider = { "http://127.0.0.1:${rendezvousServer.port}" },
            rendezvousLoopTickMs = 1_000L,
            upgradeInitialMs = 100L,
            upgradeRetryMs = 150L,
            upgradeCooldownMs = 100L,
        )

        client.start()
        try {
            val initial = withTimeout(8_000) { client.route.first { it != null } }!!
            assertEquals(3, initial.tier)
            assertEquals(relayCandidate.candidateId, initial.candidateId)

            val upgraded = withTimeoutOrNull(20_000) {
                client.route.first { it?.candidateId == "rv-lan-cand-1" && it.tier == 0 }
            } ?: throw AssertionError("Rendezvous upgrade timed out; requests=${rendezvousServer.requestCount}; logs=${log.records.value.joinToString(" | ") { "${it.tag}:${it.message}" }}")
            assertEquals(lanOrigin, upgraded.origin)
            assertEquals("lan", upgraded.role)
            withTimeout(5_000) { client.secureActive.first { it } }
            assertTrue(client.isSecureSessionActive)

            // 证明 LAN 候选由 BridgeClient 的 routeRacer/probeRaceCandidate 探测胜出（RouteBook 记录同代 probe 成功）。
            assertTrue(client.routeBook.wasProbedOnNetwork("rv-lan-cand-1", 1L))
            assertTrue(rendezvousServer.requestCount >= 1)
            assertTrue(lan.flight3VerifiedCount.get() >= 1)
            assertTrue(lan.plaintextMethods.toList() == listOf(ProtocolV1.Method.HELLO))
            assertEquals("rv-lan", client.request(ProtocolV1.Method.SESSION_LIST).string("via"))
            val lease = client.currentWriterLease()!!
            assertEquals(upgraded.candidateId, lease.candidateId)
            assertEquals(upgraded.writerGeneration, lease.writerGeneration)
            assertTrue(lease.writerGeneration > initial.writerGeneration)
            assertTrue(lan.hostErrors.isEmpty())

            val closedBeforeRevoke = lan.closedSocketCount.get()
            val revokedNow = System.currentTimeMillis()
            responseBody = envelopeBody(signBundle(
                hostKey = hostKey, bootId = bootId, generation = 2L,
                nonce = SecureSession.base64UrlEncode(randomBytes(16)),
                issuedAt = revokedNow, expiresAt = revokedNow + 90_000L,
                candidates = emptyList(),
            ))
            client.notifyRouteConfigurationChanged()
            val revoked = runCatching {
                awaitTrue(10_000) { lan.closedSocketCount.get() > closedBeforeRevoke }
            }.isSuccess
            assertTrue("directory revoke timed out; requests=${rendezvousServer.requestCount}; logs=${log.records.value.joinToString(" | ") { "${it.tag}:${it.message}" }}", revoked)
            withTimeout(10_000) { client.route.first { it?.candidateId == relayCandidate.candidateId } }
            val writesAfterRevoke = lan.businessMethods.count { it == ProtocolV1.Method.SESSION_LIST }
            assertEquals("rv-relay", client.request(ProtocolV1.Method.SESSION_LIST).string("via"))
            assertEquals(writesAfterRevoke, lan.businessMethods.count { it == ProtocolV1.Method.SESSION_LIST })
        } finally {
            client.stop()
            runCatching { rendezvousServer.shutdown() }
        }
    }

    // 8. 安全 handover：probe 安全握手完成后才交接；在途业务写阻塞交接；单写者切换

    @Test fun secureHandoverBlocksOnPendingWriteThenCommitsSingleWriter() = integrationTest {
        val deviceId = "handover-device"
        val clientKey = newP256Key()
        val sharedHostKey = newP256Key()
        val secureCaps = setOf(
            ProtocolV1.Capability.TRANSPORT_P2P,
            ProtocolV1.Capability.SECURE_SESSION,
        )
        val relay = host(
            marker = "ho-relay",
            capabilities = secureCaps,
            hostKey = sharedHostKey,
            clientKey = clientKey,
            deviceId = deviceId,
            includeHostPublicKey = true,
        )
        val lan = host(
            marker = "ho-lan",
            capabilities = secureCaps,
            hostKey = sharedHostKey,
            clientKey = clientKey,
            deviceId = deviceId,
            includeHostPublicKey = true,
        )

        val relayPrompts = LinkedBlockingQueue<Pair<Long, (JsonObject) -> Unit>>()
        relay.onEncryptedRequest = { method, id, _, reply, _ ->
            if (method == ProtocolV1.Method.SESSION_PROMPT) {
                relayPrompts.offer(id to reply)
                true
            } else {
                false
            }
        }

        val relayCandidate = RouteCandidate.legacyRelay(relay.origin())!!
        val lanCandidate = RouteCandidate.legacyDirect(lan.origin())!!
        val candidates = AtomicReference(listOf(relayCandidate))
        val client = client(
            origin = relay.origin(),
            candidates = { candidates.get() },
            material = secureMaterial(deviceId, clientKey),
            store = InMemorySecureStore(),
            maxAttempts = 10,
            upgradeInitialMs = 100L,
            upgradeRetryMs = 200L,
            upgradeCooldownMs = 100L,
            handoverSettleMs = 30L,
        )

        val links = CopyOnWriteArrayList<LinkState>()
        val linkJob = launch { client.link.collect { links.add(it) } }
        var promptCall: kotlinx.coroutines.Deferred<JsonObject>? = null
        try {
            client.start()
            withTimeout(8_000) { client.route.first { it?.tier == 3 } }
            withTimeout(8_000) { client.secureActive.first { it } }
            val relayLease = client.currentWriterLease()!!
            links.clear()

            // 先在 Relay 发一笔未完成的业务写，再放行 LAN 候选进入升级探测。
            promptCall = async {
                client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "pending-handover") })
            }
            val (promptId, replyOnRelay) = withTimeout(5_000) { relayPrompts.poll(5, TimeUnit.SECONDS) }!!
            assertNotNull(promptId)

            candidates.set(listOf(lanCandidate, relayCandidate))
            client.notifyRouteConfigurationChanged()

            awaitTrue(8_000) { lan.flight3VerifiedCount.get() >= 1 }
            delay(500)
            assertEquals(3, client.route.value!!.tier)
            assertEquals(relayCandidate.candidateId, client.route.value!!.candidateId)
            assertEquals(relayLease.writerGeneration, client.currentWriterLease()!!.writerGeneration)
            assertFalse(promptCall!!.isCompleted)
            assertEquals(0, lan.businessMethods.count { it == ProtocolV1.Method.SESSION_PROMPT })

            // 放行旧连接上的业务写；完成后才允许交接，交接后新写只走新 writer。
            replyOnRelay(buildJsonObject { put("via", "relay-answered") })
            val promptResult = withTimeout(5_000) { promptCall!!.await() }
            assertEquals("relay-answered", promptResult.string("via"))

            val upgraded = withTimeout(10_000) { client.route.first { it?.tier == 0 } }!!
            assertEquals(lanCandidate.candidateId, upgraded.candidateId)
            assertEquals(0, upgraded.tier)
            withTimeout(5_000) { client.secureActive.first { it } }
            val lanLease = client.currentWriterLease()!!
            assertEquals(lanCandidate.candidateId, lanLease.candidateId)
            assertEquals(upgraded.connectionGeneration, lanLease.connectionGeneration)
            assertEquals(upgraded.writerGeneration, lanLease.writerGeneration)
            assertTrue(lanLease.writerGeneration > relayLease.writerGeneration)
            awaitTrue(3_000) { relay.closedSocketCount.get() >= 1 }
            assertTrue(links.all { it is LinkState.Live && it.paired })

            val lanAnswer = client.request(ProtocolV1.Method.SESSION_SET_MODEL, buildJsonObject { put("model", "m1") })
            assertEquals("ho-lan", lanAnswer.string("via"))
            assertEquals(0, relay.businessMethods.count { it == ProtocolV1.Method.SESSION_SET_MODEL })
            assertEquals(1, lan.businessMethods.count { it == ProtocolV1.Method.SESSION_SET_MODEL })
            assertTrue(lan.hostErrors.isEmpty())
            assertTrue(relay.hostErrors.isEmpty())
        } finally {
            promptCall?.cancel()
            linkJob.cancel()
        }
    }

    // 9. 未知写：安全会话上 timeout / 断连各只计一次，重连后绝不重放到新 writer

    @Test fun secureUnknownWriteCountedOnceAndNeverReplayedOnReconnect() = integrationTest {
        val deviceId = "unknown-write-device"
        val clientKey = newP256Key()
        val secureCaps = setOf(ProtocolV1.Capability.SECURE_SESSION)
        val lan = host(
            marker = "unknown-lan",
            capabilities = secureCaps,
            clientKey = clientKey,
            deviceId = deviceId,
            includeHostPublicKey = true,
        )
        val promptAttempts = AtomicInteger()
        val dropPrompts = AtomicBoolean(false)
        lan.onEncryptedRequest = { method, _, _, _, webSocket ->
            if (method == ProtocolV1.Method.SESSION_PROMPT) {
                promptAttempts.incrementAndGet()
                if (dropPrompts.get()) webSocket.close(1011, "drop before answer")
                true
            } else {
                false
            }
        }

        val lanCandidate = RouteCandidate.legacyDirect(lan.origin())!!
        val client = client(
            origin = lan.origin(),
            candidates = { listOf(lanCandidate) },
            material = secureMaterial(deviceId, clientKey),
            store = InMemorySecureStore(),
            maxAttempts = 10,
            requestTimeoutMs = 800L,
            upgradeInitialMs = 30_000L,
        )

        client.start()
        try {
            withTimeout(8_000) { client.secureActive.first { it } }
            val firstLease = client.currentWriterLease()!!

            // 超时未知写：计 1 次，不重发；随后 reconnectNow 也不把旧请求重放到新连接。
            val timeoutResult = runCatching {
                client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "timeout-write") })
            }
            assertEquals(BridgeRequestFailure.Timeout::class, timeoutResult.exceptionOrNull()!!::class)
            assertEquals(1L, client.unknownWriteCount)

            client.reconnectNow("unknown write reconnect")
            awaitTrue(8_000) {
                client.currentWriterLease()?.let { it.writerGeneration > firstLease.writerGeneration } == true &&
                    client.isSecureSessionActive
            }
            delay(400)
            assertEquals(1L, client.unknownWriteCount)
            assertEquals(1, promptAttempts.get())

            // 断连未知写：failPending 与取消/关闭路径不重复计数，新连接上同样不重放。
            dropPrompts.set(true)
            val secondLease = client.currentWriterLease()!!
            val dropResult = runCatching {
                client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "drop-write") })
            }
            assertEquals(BridgeRequestFailure.Disconnected::class, dropResult.exceptionOrNull()!!::class)
            assertEquals(2L, client.unknownWriteCount)

            awaitTrue(8_000) {
                client.currentWriterLease()?.let { it.writerGeneration > secondLease.writerGeneration } == true &&
                    client.isSecureSessionActive
            }
            delay(400)
            assertEquals(2L, client.unknownWriteCount)
            assertEquals(2, promptAttempts.get())
            assertTrue(lan.businessMethods.all { it == ProtocolV1.Method.SESSION_PROMPT })
        } finally {
            client.stop()
        }
    }
}
