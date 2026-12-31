package dev.dsh.whale.core

import android.app.Application
import dev.dsh.whale.security.Flight2Message
import dev.dsh.whale.security.Flight1Message
import dev.dsh.whale.security.PinnedHostSecurity
import dev.dsh.whale.security.SecureRecordCodec
import dev.dsh.whale.security.SecureSession
import dev.dsh.whale.security.SecureSessionRole
import dev.dsh.whale.security.SecureSessionStore
import java.net.InetAddress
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SecureBridgeTest {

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

        private fun randomScalar(): ByteArray {
            val scalar = ByteArray(32)
            do {
                SecureRandom().nextBytes(scalar)
            } while (!SecureSession.isP256Scalar(scalar))
            return scalar
        }

        private fun randomReadToken(): String =
            SecureSession.base64UrlEncode(ByteArray(32).also { SecureRandom().nextBytes(it) })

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
        val savedReadTokenCalls = AtomicInteger()

        override fun loadPin(origin: String?, deviceId: String?, hostIdentity: String?): PinnedHostSecurity? =
            pins.values.firstOrNull { pin ->
                val compatible = (hostIdentity == null || pin.hostIdentity == null || pin.hostIdentity == hostIdentity) &&
                    (deviceId.isNullOrBlank() || deviceId == "unknown" || pin.deviceId == null || pin.deviceId == deviceId)
                if (!compatible) return@firstOrNull false
                (hostIdentity != null && pin.hostIdentity == hostIdentity) ||
                    (!deviceId.isNullOrBlank() && deviceId != "unknown" && pin.deviceId == deviceId) ||
                    (origin != null && pin.origin != null && sameOrigin(pin.origin, origin))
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
            savedReadTokenCalls.incrementAndGet()
            tokens[credential.hostIdentity] = credential
        }

        override fun clearReadToken(hostIdentity: String) {
            tokens.remove(hostIdentity)
        }

        fun seedPin(pin: PinnedHostSecurity) {
            pins["${pin.hostIdentity ?: "no-id"}|${pin.deviceId ?: "no-device"}"] = pin
        }

        companion object {
            fun sameOrigin(one: String, other: String): Boolean =
                runCatching { BridgeClient.normalizeOrigin(one) == BridgeClient.normalizeOrigin(other) }.getOrDefault(false)
        }
    }

    private class HostConnectionState(
        val webSocket: WebSocket,
    ) {
        val plaintextMethods = CopyOnWriteArrayList<String>()
        val encryptedMethods = CopyOnWriteArrayList<String>()
        val businessBeforeActive = CopyOnWriteArrayList<String>()
        var codec: SecureRecordCodec? = null
        @Volatile var hostActive: Boolean = false
        var nonceS: ByteArray? = null
        var transcriptHash: ByteArray? = null
        var sessionId: String? = null
        var derived: dev.dsh.whale.security.SecureDerivedKeys? = null
    }

    private class FakeHost(
        val marker: String,
        val hostKey: TestKey,
        val clientKey: TestKey,
        val expectedDeviceId: String,
        val capabilities: List<String>,
        val auth: String = "paired",
        val announceHostIdentity: Boolean = true,
        val includeHostPublicKey: Boolean = true,
        val tamperFlight2: Boolean = false,
        val answerRendezvous: Boolean = true,
    ) {
        val server = MockWebServer()
        val connections = ConcurrentHashMap<WebSocket, HostConnectionState>()
        val allConnections = CopyOnWriteArrayList<HostConnectionState>()
        val plaintextMethods = CopyOnWriteArrayList<String>()
        val encryptedMethods = CopyOnWriteArrayList<String>()
        val plaintextBusinessMethods = CopyOnWriteArrayList<String>()
        val rendezvousPayloads = CopyOnWriteArrayList<JsonObject>()
        val unexpectedBinaryFrames = AtomicInteger()
        val decryptFailures = AtomicInteger()
        val hostErrors = CopyOnWriteArrayList<String>()
        val flight1Count = AtomicInteger()
        val flight2SentCount = AtomicInteger()
        val flight3VerifiedCount = AtomicInteger()
        val activeCodecs = LinkedBlockingQueue<SecureRecordCodec>()
        val readTokenValue: String = randomReadToken()
        var onEncryptedRequest: ((String, Long, JsonObject, (JsonObject) -> Unit, WebSocket) -> Unit)? = null

        fun start(socketCount: Int = 1): FakeHost {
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
            if (announceHostIdentity) {
                putJsonObject("transport") { put("hostIdentity", hostKey.identity) }
            }
        }

        private fun defaultBusinessResult(method: String): JsonObject = buildJsonObject {
            put("via", marker)
            put("method", method)
        }

        private inner class Listener : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val state = HostConnectionState(webSocket)
                connections[webSocket] = state
                allConnections.add(state)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val state = connections[webSocket] ?: return
                try {
                    val obj = WireJson.parseToJsonElement(text) as? JsonObject ?: return
                    if (obj.string("t") == "ping") {
                        webSocket.send(Envelope.pong(System.currentTimeMillis().toDouble()))
                        return
                    }
                    if (obj.string("t") != "req") return
                    val id = obj.long("id") ?: return
                    val method = obj.string("m") ?: return
                    state.plaintextMethods.add(method)
                    plaintextMethods.add(method)
                    if (method == ProtocolV1.Method.HELLO) {
                        webSocket.send(okFrame(id, helloResult()))
                    } else {
                        plaintextBusinessMethods.add(method)
                        state.businessBeforeActive.add(method)
                        if (!state.hostActive) {
                            webSocket.send(okFrame(id, defaultBusinessResult(method)))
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
                            val nonceS = ByteArray(32).also { SecureRandom().nextBytes(it) }
                            val transcript = SecureSession.computeSecureTranscript(
                                hostKey.digest, flight1.deviceId, flight1.nonceC, nonceS,
                                flight1.clientEphPoint, hostPoint, clientKey.spkiDer,
                            )
                            val derived = SecureSession.deriveSecureSessionKeys(z, flight1.nonceC, nonceS, transcript.transcriptHash)
                            z.fill(0)
                            val signInput = if (tamperFlight2) ByteArray(32) else SecureSession.serverAuthSigningMessage(transcript.transcriptHash)
                            val serverSig = SecureSession.signRawEs256(hostKey.privateKey, signInput)
                            val serverConfirm = SecureSession.computeServerConfirm(derived.kConfirmS, transcript.transcriptHash)
                            val flight2 = SecureSession.buildFlight2(
                                Flight2Message(nonceS, hostPoint, serverSig, serverConfirm),
                            )
                            state.nonceS = nonceS
                            state.transcriptHash = transcript.transcriptHash
                            state.sessionId = transcript.sessionId
                            state.derived = derived
                            webSocket.send(flight2.toByteString())
                            flight2SentCount.incrementAndGet()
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
                            activeCodecs.offer(codec)
                        }
                        state.hostActive -> {
                            val codec = state.codec ?: return
                            val inner = try {
                                codec.openText(data)
                            } catch (_: Exception) {
                                decryptFailures.incrementAndGet()
                                webSocket.close(SecureSession.CLOSE_POLICY_VIOLATION, "bad record")
                                return
                            }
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
                                    if (method == ProtocolV1.Method.TRANSPORT_RENDEZVOUS) rendezvousPayloads.add(payload)
                                    val reply: (JsonObject) -> Unit = { result ->
                                        webSocket.send(codec.sealJSONText(okFrame(id, result)).toByteString())
                                    }
                                    val custom = onEncryptedRequest
                                    if (custom != null) {
                                        custom(method, id, payload, reply, webSocket)
                                    } else if (method == ProtocolV1.Method.TRANSPORT_RENDEZVOUS) {
                                        if (answerRendezvous) {
                                            reply(
                                                buildJsonObject {
                                                    put("version", 1)
                                                    put("hostIdentity", hostKey.identity)
                                                    put("readToken", readTokenValue)
                                                    put("readTokenExpiresAt", System.currentTimeMillis() + 3_600_000L)
                                                },
                                            )
                                        }
                                    } else {
                                        reply(defaultBusinessResult(method))
                                    }
                                }
                            }
                        }
                        else -> unexpectedBinaryFrames.incrementAndGet()
                    }
                } catch (error: Throwable) {
                    hostErrors.add("binary: ${error.javaClass.simpleName}: ${error.message}")
                }
            }
        }

        fun close() {
            connections.values.forEach { runCatching { it.codec?.close() } }
            runCatching { server.shutdown() }
        }
    }

    private class ClientHarness : CoroutineScope by CoroutineScope(SupervisorJob() + Dispatchers.Default) {
        private val clients = mutableListOf<BridgeClient>()
        private val scopes = mutableListOf<CoroutineScope>()
        private val hosts = mutableListOf<FakeHost>()

        fun host(
            marker: String,
            capabilities: List<String>,
            hostKey: TestKey = newP256Key(),
            clientKey: TestKey,
            deviceId: String,
            socketCount: Int = 1,
            tamperFlight2: Boolean = false,
            announceHostIdentity: Boolean = true,
            answerRendezvous: Boolean = true,
        ): FakeHost = FakeHost(
            marker = marker,
            hostKey = hostKey,
            clientKey = clientKey,
            expectedDeviceId = deviceId,
            capabilities = capabilities,
            tamperFlight2 = tamperFlight2,
            announceHostIdentity = announceHostIdentity,
            answerRendezvous = answerRendezvous,
        ).start(socketCount).also { hosts.add(it) }

        fun client(
            origin: String,
            material: SecureClientMaterial?,
            store: SecureSessionStore? = null,
            log: EventLog = EventLog(),
            token: String? = "device-token-plain-secret",
            maxAttempts: Int = 0,
            requestTimeoutMs: Long = 2_500L,
            candidates: (() -> List<RouteCandidate>)? = null,
            upgradeInitialMs: Long = 100L,
            upgradeRetryMs: Long = 200L,
            upgradeCooldownMs: Long = 100L,
        ): BridgeClient {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes.add(it) }
            return BridgeClient(
                originProvider = { origin },
                tokenProvider = { token },
                log = log,
                scope = scope,
                policy = ReconnectPolicy(
                    baseDelayMillis = 40, maximumDelayMillis = 80, multiplier = 1.0,
                    jitterFraction = 0.0, maximumAttempts = maxAttempts,
                ),
                requestTimeoutMillis = requestTimeoutMs,
                candidateProvider = candidates ?: { listOfNotNull(RouteCandidate.legacyDirect(origin)) },
                dialAttemptTimeoutMillis = 2_500L,
                probeTimeoutMillis = 2_500L,
                upgradeInitialDelayMillis = upgradeInitialMs,
                upgradeRetryDelayMillis = upgradeRetryMs,
                upgradeCooldownMillis = upgradeCooldownMs,
                handoverSettleMillis = 20L,
                allowLoopbackCandidates = true,
                secureMaterialProvider = { material },
                secureStore = store,
            ).also { clients.add(it) }
        }

        fun close() {
            clients.forEach { runCatching { it.stop() } }
            scopes.forEach { it.cancel() }
            hosts.forEach { it.close() }
            cancel()
        }
    }

    private fun secureTest(body: suspend ClientHarness.() -> Unit) = runBlocking(Dispatchers.Default) {
        val harness = ClientHarness()
        try {
            withTimeout(25_000) { harness.body() }
        } finally {
            harness.close()
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 6_000, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(25)
        }
    }

    private fun materialFor(deviceId: String, key: TestKey) = SecureClientMaterial(
        deviceId = deviceId,
        devicePublicKeySpki = key.spkiDer,
        signer = SecureSession.jcaSigner(key.privateKey),
    )

    private fun allLoggedText(log: EventLog): String = log.records.value.joinToString(" | ") { "${it.tag}:${it.message}" }

    @Test fun pairingBootstrapPinsHostKeyAndRejectsMismatchedIdentity() {
        val key = newP256Key()
        val valid = BootstrapToken.parse(
            """{"token":"pair-bootstrap-secret","url":"ws://127.0.0.1:18099/ios/v1","hostPublicKey":"${key.spkiBase64Url}","hostIdentity":"${key.identity}"}""",
        )
        assertNotNull(valid)
        assertEquals(key.spkiBase64Url, valid!!.hostPublicKey)
        assertEquals(key.identity, valid.hostIdentity)
        val mismatch = BootstrapToken.parse(
            """{"token":"pair-bootstrap-secret","hostPublicKey":"${key.spkiBase64Url}","hostIdentity":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"}""",
        )
        assertNull(mismatch)
    }

    @Test fun wsecFlightsActivateCiphertextBusinessAndPersistSecurePin() = secureTest {
        val deviceId = "device-secure-test-01"
        val clientKey = newP256Key()
        val host = host(
            marker = "secure-lan",
            capabilities = listOf(ProtocolV1.Capability.SECURE_SESSION, ProtocolV1.Capability.TRANSPORT_RENDEZVOUS),
            clientKey = clientKey,
            deviceId = deviceId,
        )
        val store = InMemorySecureStore()
        val log = EventLog()
        val client = client(
            origin = host.origin(),
            material = materialFor(deviceId, clientKey),
            store = store,
            log = log,
        )
        client.start()
        withTimeout(8_000) { client.link.first { it is LinkState.Live && it.paired } }
        withTimeout(8_000) { client.secureActive.first { it } }
        assertTrue(client.isSecureSessionActive)
        assertEquals(1, host.flight1Count.get())
        awaitTrue(5_000) { host.flight3VerifiedCount.get() == 1 }
        assertTrue(ProtocolV1.Capability.SECURE_SESSION in ProtocolV1.helloPayload(secureSession = true).stringList("cap"))

        val upgrade = host.server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/ios/v1", upgrade.path)
        assertEquals("Bearer device-token-plain-secret", upgrade.getHeader("Authorization"))

        val result = client.request(ProtocolV1.Method.SESSION_LIST)
        assertEquals("secure-lan", result.string("via"))
        assertTrue(ProtocolV1.Method.SESSION_LIST in host.encryptedMethods)
        assertEquals(listOf(ProtocolV1.Method.HELLO), host.plaintextMethods.toList())
        assertTrue(host.plaintextBusinessMethods.isEmpty())
        assertTrue(host.hostErrors.isEmpty())

        val pin = store.loadPin(origin = host.origin(), deviceId = deviceId, hostIdentity = host.hostKey.identity)
        assertNotNull(pin)
        assertTrue(pin!!.securePinned)
        assertEquals(host.hostKey.spkiBase64Url, pin.hostPublicKey)
        assertFalse(allLoggedText(log).contains("device-token-plain-secret"))
    }

    @Test fun invalidFlight2SignatureFailsClosedWithoutPlaintextFallback() = secureTest {
        val deviceId = "device-secure-test-02"
        val clientKey = newP256Key()
        val host = host(
            marker = "bad-flight2",
            capabilities = listOf(ProtocolV1.Capability.SECURE_SESSION),
            clientKey = clientKey,
            deviceId = deviceId,
            tamperFlight2 = true,
        )
        val client = client(origin = host.origin(), material = materialFor(deviceId, clientKey), maxAttempts = 0)
        client.start()
        val failed = withTimeout(8_000) { client.link.first { it is LinkState.Failed } }
        assertTrue(failed is LinkState.Failed)
        assertFalse(client.isSecureSessionActive)
        assertFalse(client.secureActive.value)
        assertEquals(0, host.flight3VerifiedCount.get())
        assertTrue(host.plaintextBusinessMethods.isEmpty())
        assertTrue(host.encryptedMethods.isEmpty())
        val failure = runCatching { client.request(ProtocolV1.Method.SESSION_LIST) }.exceptionOrNull()
        assertEquals(BridgeRequestFailure.NotConnected::class, failure?.let { it::class })
    }

    @Test fun legacyHostWithoutSecureCapabilityUsesPlaintextAndNeverGetsRendezvousRpc() = secureTest {
        val deviceId = "device-secure-test-03"
        val clientKey = newP256Key()
        val host = host(
            marker = "legacy-host",
            capabilities = emptyList(),
            clientKey = clientKey,
            deviceId = deviceId,
        )
        val client = client(origin = host.origin(), material = materialFor(deviceId, clientKey))
        client.start()
        withTimeout(8_000) { client.link.first { it is LinkState.Live && it.paired } }
        assertFalse(client.isSecureSessionActive)
        assertFalse(client.secureActive.value)
        assertTrue(client.hello.value!!.stringList("capabilities").isEmpty())
        val result = client.request(ProtocolV1.Method.SESSION_LIST)
        assertEquals("legacy-host", result.string("via"))
        assertEquals(0, host.flight1Count.get())
        assertTrue(host.encryptedMethods.isEmpty())
        assertTrue(ProtocolV1.Method.SESSION_LIST in host.plaintextMethods)

        val tokenFailure = runCatching { client.requestReadToken() }.exceptionOrNull()
        assertEquals(BridgeRequestFailure.NotSent::class, tokenFailure?.let { it::class })
        val rpcFailure = runCatching {
            client.request(ProtocolV1.Method.TRANSPORT_RENDEZVOUS, buildJsonObject { put("version", 1) })
        }.exceptionOrNull()
        assertEquals(BridgeRequestFailure.NotSent::class, rpcFailure?.let { it::class })
        assertFalse(ProtocolV1.Method.TRANSPORT_RENDEZVOUS in host.plaintextMethods)
        assertFalse(ProtocolV1.Method.TRANSPORT_RENDEZVOUS in host.encryptedMethods)
        assertEquals(0L, client.unknownWriteCount)
    }

    @Test fun securePinnedPairingRefusesLegacyPlaintextDowngrade() = secureTest {
        val deviceId = "device-secure-test-04"
        val clientKey = newP256Key()
        val key = newP256Key()
        val store = InMemorySecureStore()
        store.seedPin(
            PinnedHostSecurity(
                hostPublicKey = key.spkiBase64Url,
                hostIdentity = key.identity,
                securePinned = true,
                origin = "ws://127.0.0.1:1",
                deviceId = deviceId,
            ),
        )
        val host = host(
            marker = "downgrade-host",
            capabilities = emptyList(),
            hostKey = key,
            clientKey = clientKey,
            deviceId = deviceId,
        )
        val client = client(
            origin = host.origin(),
            material = materialFor(deviceId, clientKey),
            store = store,
            maxAttempts = 0,
        )
        client.start()
        withTimeout(8_000) { client.link.first { it is LinkState.Failed } }
        assertFalse(client.isSecureSessionActive)
        assertEquals(listOf(ProtocolV1.Method.HELLO), host.plaintextMethods.toList())
        assertTrue(host.plaintextBusinessMethods.isEmpty())
        assertEquals(0, host.flight1Count.get())
        assertEquals(true, store.loadPin(deviceId = deviceId, hostIdentity = key.identity)?.securePinned)
    }

    @Test fun pinnedHostIdentityMismatchAbortsBeforeFlight1() = secureTest {
        val deviceId = "device-secure-test-05"
        val clientKey = newP256Key()
        val pinnedKey = newP256Key()
        val otherKey = newP256Key()
        val store = InMemorySecureStore()
        store.seedPin(
            PinnedHostSecurity(
                hostPublicKey = pinnedKey.spkiBase64Url,
                hostIdentity = pinnedKey.identity,
                securePinned = true,
                origin = null,
                deviceId = deviceId,
            ),
        )
        val host = host(
            marker = "wrong-host-key",
            capabilities = listOf(ProtocolV1.Capability.SECURE_SESSION),
            hostKey = otherKey,
            clientKey = clientKey,
            deviceId = deviceId,
        )
        val client = client(
            origin = host.origin(),
            material = materialFor(deviceId, clientKey),
            store = store,
            maxAttempts = 0,
        )
        client.start()
        withTimeout(8_000) { client.link.first { it is LinkState.Failed } }
        assertEquals(0, host.flight1Count.get())
        assertFalse(client.isSecureSessionActive)
        assertTrue(host.plaintextBusinessMethods.isEmpty())
    }

    @Test fun encryptedRendezvousRpcValidatesCachesAndRedactsReadTokenInLogs() = secureTest {
        val deviceId = "device-secure-test-06"
        val clientKey = newP256Key()
        val host = host(
            marker = "rendezvous-host",
            capabilities = listOf(ProtocolV1.Capability.SECURE_SESSION, ProtocolV1.Capability.TRANSPORT_RENDEZVOUS),
            clientKey = clientKey,
            deviceId = deviceId,
        )
        val store = InMemorySecureStore()
        val log = EventLog()
        val client = client(
            origin = host.origin(),
            material = materialFor(deviceId, clientKey),
            store = store,
            log = log,
        )
        client.start()
        withTimeout(8_000) { client.secureActive.first { it } }

        val credential = client.requestReadToken(rotate = true)
        assertEquals(host.readTokenValue, credential.readToken)
        assertEquals(host.hostKey.identity, credential.hostIdentity)
        assertEquals(1, host.rendezvousPayloads.size)
        assertEquals(true, host.rendezvousPayloads.first().bool("rotate"))
        assertEquals(1L, host.rendezvousPayloads.first().long("version"))
        assertEquals(host.hostKey.identity, host.rendezvousPayloads.first().string("hostIdentity"))
        assertFalse(ProtocolV1.Method.TRANSPORT_RENDEZVOUS in host.plaintextMethods)
        assertTrue(ProtocolV1.Method.TRANSPORT_RENDEZVOUS in host.encryptedMethods)
        assertEquals(host.readTokenValue, store.loadReadToken(host.hostKey.identity)?.readToken)

        assertEquals(host.readTokenValue, client.readToken())
        assertEquals(1, host.rendezvousPayloads.size)
        assertTrue(store.savedReadTokenCalls.get() >= 1)

        val logged = allLoggedText(log)
        assertFalse(logged.contains(host.readTokenValue))
        assertFalse(logged.contains("device-token-plain-secret"))
        assertTrue(logged.contains("<redacted>"))
        assertTrue(host.hostErrors.isEmpty())
    }

    @Test fun rendezvousRpcIsNotSentWithoutCapabilityIntersectionEvenWhenSecureActive() = secureTest {
        val deviceId = "device-secure-test-07"
        val clientKey = newP256Key()
        val host = host(
            marker = "secure-no-rendezvous",
            capabilities = listOf(ProtocolV1.Capability.SECURE_SESSION),
            clientKey = clientKey,
            deviceId = deviceId,
        )
        val client = client(origin = host.origin(), material = materialFor(deviceId, clientKey))
        client.start()
        withTimeout(8_000) { client.secureActive.first { it } }
        assertTrue(client.isSecureSessionActive)
        val result = client.request(ProtocolV1.Method.SESSION_LIST)
        assertEquals("secure-no-rendezvous", result.string("via"))

        val failure = runCatching { client.requestReadToken() }.exceptionOrNull()
        assertEquals(BridgeRequestFailure.NotSent::class, failure?.let { it::class })
        assertTrue(host.rendezvousPayloads.isEmpty())
        assertFalse(ProtocolV1.Method.TRANSPORT_RENDEZVOUS in host.plaintextMethods)
        assertFalse(ProtocolV1.Method.TRANSPORT_RENDEZVOUS in host.encryptedMethods)
        assertEquals(0L, client.unknownWriteCount)
    }

    @Test fun eventLogRedactsSecretsInStructuredAndPlaintextEntries() {
        val log = EventLog()
        log.sent(
            buildJsonObject {
                put("token", "secret-token-value-1")
                putJsonObject("nested") {
                    put("deviceToken", "secret-device-token-2")
                    put("readToken", "secret-read-token-3")
                    put("grant", "secret-grant-4")
                    put("leaseSecret", "secret-lease-5")
                    put("kC2S", "secret-kc2s-6")
                }
            }.toString(),
        )
        log.received(
            """{"t":"res","id":1,"ok":true,"r":{"privateScalar":"secret-scalar-7","ephemeralPrivateScalar":"secret-eph-8"}}""",
        )
        log.write("LINK", "Authorization: Bearer secret-bearer-9 token=secret-kv-10 readToken=secret-rt-11")
        val text = allLoggedText(log)
        listOf(
            "secret-token-value-1", "secret-device-token-2", "secret-read-token-3",
            "secret-grant-4", "secret-lease-5", "secret-kc2s-6", "secret-scalar-7",
            "secret-eph-8", "secret-bearer-9", "secret-kv-10", "secret-rt-11",
        ).forEach { secret ->
            assertFalse("secret leaked into EventLog: $secret", text.contains(secret))
        }
        assertTrue(text.contains("<redacted>"))
    }

    @Test fun secureDirectProbeCompletesHandshakeBeforeHandoverAndEncryptsAfter() = secureTest {
        val deviceId = "device-secure-test-12"
        val clientKey = newP256Key()
        val relay = host(
            marker = "relay-legacy",
            capabilities = emptyList(),
            clientKey = clientKey,
            deviceId = deviceId,
        )
        val lan = host(
            marker = "lan-secure",
            capabilities = listOf(ProtocolV1.Capability.SECURE_SESSION, ProtocolV1.Capability.TRANSPORT_RENDEZVOUS),
            clientKey = clientKey,
            deviceId = deviceId,
        )
        val relayCandidate = RouteCandidate.legacyRelay(relay.origin())!!
        val lanCandidate = RouteCandidate.legacyDirect(lan.origin())!!
        val candidates = AtomicReference<List<RouteCandidate>>(listOf(relayCandidate))
        val log = EventLog()
        val client = client(
            origin = relay.origin(),
            material = materialFor(deviceId, clientKey),
            log = log,
            maxAttempts = 10,
            candidates = { candidates.get() },
            upgradeInitialMs = 120L,
            upgradeRetryMs = 200L,
            upgradeCooldownMs = 100L,
        )
        client.start()
        withTimeout(8_000) { client.route.first { it?.tier == 3 } }
        assertFalse(client.isSecureSessionActive)

        candidates.set(listOf(lanCandidate, relayCandidate))
        val upgraded = withTimeout(10_000) { client.route.first { it?.tier == 0 } }
        assertNotNull(upgraded)
        withTimeout(5_000) { client.secureActive.first { it } }
        assertTrue(client.isSecureSessionActive)
        assertEquals(listOf(ProtocolV1.Method.HELLO), lan.plaintextMethods.toList())
        assertTrue(lan.plaintextBusinessMethods.isEmpty())
        awaitTrue(5_000) { lan.flight3VerifiedCount.get() == 1 }

        val answer = client.request(ProtocolV1.Method.SESSION_LIST)
        assertEquals("lan-secure", answer.string("via"))
        assertTrue(ProtocolV1.Method.SESSION_LIST in lan.encryptedMethods)
        assertFalse(log.records.value.any { it.message.contains("secure handshake failed") })
    }

    @Test fun securePinnedRelayRefusesPlaintextDirectProbeDowngrade() = secureTest {
        val deviceId = "device-secure-test-13"
        val clientKey = newP256Key()
        val sharedHostKey = newP256Key()
        val relay = host(
            marker = "relay-secure",
            capabilities = listOf(ProtocolV1.Capability.SECURE_SESSION),
            hostKey = sharedHostKey,
            clientKey = clientKey,
            deviceId = deviceId,
        )
        val lan = host(
            marker = "lan-plain-downgrade",
            capabilities = emptyList(),
            hostKey = sharedHostKey,
            clientKey = clientKey,
            deviceId = deviceId,
            socketCount = 8,
        )
        val store = InMemorySecureStore()
        store.seedPin(
            PinnedHostSecurity(
                hostPublicKey = sharedHostKey.spkiBase64Url,
                hostIdentity = sharedHostKey.identity,
                securePinned = true,
                origin = relay.origin(),
                deviceId = deviceId,
            ),
        )
        val relayCandidate = RouteCandidate.legacyRelay(relay.origin())!!
        val lanCandidate = RouteCandidate.legacyDirect(lan.origin())!!
        val candidates = AtomicReference<List<RouteCandidate>>(listOf(relayCandidate))
        val client = client(
            origin = relay.origin(),
            material = materialFor(deviceId, clientKey),
            store = store,
            maxAttempts = 10,
            candidates = { candidates.get() },
            upgradeInitialMs = 100L,
            upgradeRetryMs = 150L,
        )
        client.start()
        withTimeout(8_000) { client.route.first { it?.tier == 3 } }
        withTimeout(8_000) { client.secureActive.first { it } }

        candidates.set(listOf(lanCandidate, relayCandidate))
        awaitTrue(5_000) { lan.flight1Count.get() >= 1 || lan.plaintextMethods.contains(ProtocolV1.Method.HELLO) }
        awaitTrue(5_000) { lan.allConnections.isNotEmpty() && lan.allConnections.any { !it.hostActive && it.plaintextMethods.isNotEmpty() } }
        delay(700)
        assertEquals(3, client.route.value?.tier)
        assertTrue(client.isSecureSessionActive)
        assertTrue(lan.plaintextMethods.isNotEmpty())
        assertTrue(lan.plaintextMethods.all { it == ProtocolV1.Method.HELLO })
        assertTrue(lan.plaintextBusinessMethods.isEmpty())
        assertTrue(lan.encryptedMethods.isEmpty())
        assertEquals(0, lan.flight3VerifiedCount.get())
    }

    @Test fun unknownWriteOnSecureTimeoutIsCountedOnceAndNeverReplayedAfterReconnect() = secureTest {
        val deviceId = "device-secure-test-14"
        val clientKey = newP256Key()
        val host = host(
            marker = "timeout-host",
            capabilities = listOf(ProtocolV1.Capability.SECURE_SESSION),
            clientKey = clientKey,
            deviceId = deviceId,
            socketCount = 2,
        )
        val promptSeen = CountDownLatch(1)
        host.onEncryptedRequest = { method, _, _, _, _ ->
            if (method == ProtocolV1.Method.SESSION_PROMPT) promptSeen.countDown()
        }
        val client = client(
            origin = host.origin(),
            material = materialFor(deviceId, clientKey),
            maxAttempts = 10,
            requestTimeoutMs = 800L,
        )
        client.start()
        withTimeout(8_000) { client.route.first { it != null } }
        withTimeout(8_000) { client.secureActive.first { it } }
        val firstGeneration = client.route.value!!.connectionGeneration

        val call = async {
            runCatching {
                client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "secure-in-flight-write") })
            }
        }
        assertTrue(promptSeen.await(4, TimeUnit.SECONDS))
        val outcome = withTimeout(4_000) { call.await() }
        assertEquals(BridgeRequestFailure.Timeout::class, outcome.exceptionOrNull()?.let { it::class })
        assertEquals(1L, client.unknownWriteCount)

        client.reconnectNow("test reconnect after unknown write")
        withTimeout(8_000) {
            client.route.first { it != null && it.connectionGeneration != firstGeneration }
        }
        withTimeout(8_000) { client.secureActive.first { it } }
        delay(500)
        assertEquals(1L, client.unknownWriteCount)
        assertEquals(1, host.encryptedMethods.count { it == ProtocolV1.Method.SESSION_PROMPT })
        assertTrue(host.plaintextMethods.none { it == ProtocolV1.Method.SESSION_PROMPT })
        assertTrue(host.hostErrors.isEmpty())
    }

    @Test fun unknownWriteOnSecureDisconnectFailsAsDisconnectedAndNotNotSent() = secureTest {
        val deviceId = "device-secure-test-15"
        val clientKey = newP256Key()
        val host = host(
            marker = "drop-host",
            capabilities = listOf(ProtocolV1.Capability.SECURE_SESSION),
            clientKey = clientKey,
            deviceId = deviceId,
            socketCount = 1,
        )
        val promptSeen = CountDownLatch(1)
        host.onEncryptedRequest = { method, _, _, _, ws ->
            if (method == ProtocolV1.Method.SESSION_PROMPT) {
                promptSeen.countDown()
                ws.close(1011, "drop before answer")
            }
        }
        val client = client(
            origin = host.origin(),
            material = materialFor(deviceId, clientKey),
            maxAttempts = 0,
            requestTimeoutMs = 5_000L,
        )
        client.start()
        withTimeout(8_000) { client.secureActive.first { it } }

        val call = async {
            runCatching {
                client.request(ProtocolV1.Method.SESSION_PROMPT, buildJsonObject { put("text", "dropped-write") })
            }.exceptionOrNull()
        }
        assertTrue("secure prompt did not reach host", promptSeen.await(4, TimeUnit.SECONDS))
        val failure = withTimeout(8_000) { call.await() }
        assertEquals(BridgeRequestFailure.Disconnected::class, failure?.let { it::class })
        assertEquals(1L, client.unknownWriteCount)
        assertEquals(1, host.encryptedMethods.count { it == ProtocolV1.Method.SESSION_PROMPT })
    }

    private fun JsonObject.stringList(key: String): List<String> =
        array(key)?.mapNotNull { it.stringOrNull } ?: emptyList()
}
