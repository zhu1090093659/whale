package dev.dsh.whale.core

import java.net.InetAddress
import java.security.interfaces.ECPublicKey
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeClientErrorTransparencyTest {
    private fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun startServer(server: MockWebServer) {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    private fun lanOrigin(server: MockWebServer): String =
        server.url("/ios/v1").toString().replace("http://", "ws://")

    private fun httpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @Test fun http502UpgradeFailureSurfacesStatusInRetryingReason() = runBlocking {
        val server = MockWebServer()
        startServer(server)
        val scope = newScope()
        server.enqueue(MockResponse().setResponseCode(502).setBody("refused"))
        val client = BridgeClient(
            originProvider = { lanOrigin(server) },
            tokenProvider = { null },
            log = EventLog(),
            scope = scope,
            httpClient = httpClient(),
            policy = ReconnectPolicy(baseDelayMillis = 30_000, maximumDelayMillis = 30_000),
        )
        try {
            withTimeout(8_000) {
                client.start()
                val retrying = client.link.first { it is LinkState.Retrying } as LinkState.Retrying
                assertTrue("expected HTTP 502 in '${retrying.reason}'", retrying.reason.contains("502"))
                assertFalse(retrying.reason.contains("was cut off"))
            }
        } finally {
            client.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    @Test fun socketCloseReasonMarkerSurfacesInRetryingReason() = runBlocking {
        val server = MockWebServer()
        startServer(server)
        val scope = newScope()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.close(1000, "close-reason-marker")
                }
            }),
        )
        val client = BridgeClient(
            originProvider = { lanOrigin(server) },
            tokenProvider = { null },
            log = EventLog(),
            scope = scope,
            httpClient = httpClient(),
            policy = ReconnectPolicy(baseDelayMillis = 30_000, maximumDelayMillis = 30_000),
        )
        try {
            withTimeout(8_000) {
                client.start()
                val retrying = client.link.first { it is LinkState.Retrying } as LinkState.Retrying
                assertTrue("expected close reason in '${retrying.reason}'", retrying.reason.contains("close-reason-marker"))
                assertFalse(retrying.reason.contains("was cut off"))
            }
        } finally {
            client.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    @Test fun publicAeadRefusedSurfacesRefusalCode() = runBlocking {
        val server = MockWebServer()
        startServer(server)
        val scope = newScope()
        val upgradeRequest = AtomicReference<Request?>(null)
        val refusedOnce = AtomicBoolean(false)
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    upgradeRequest.compareAndSet(null, response.request)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val obj = WireJson.parseToJsonElement(text) as? JsonObject
                    if (obj?.string("t") == "aead.hi" && refusedOnce.compareAndSet(false, true)) {
                        webSocket.send("{\"t\":\"aead.refused\",\"code\":\"handshake-failed\"}")
                        webSocket.close(1008, "refused")
                    }
                }
            }),
        )
        val client = BridgeClient(
            originProvider = { lanOrigin(server) },
            tokenProvider = { "device-token-must-not-leak" },
            log = EventLog(),
            scope = scope,
            httpClient = httpClient(),
            policy = ReconnectPolicy(baseDelayMillis = 30_000, maximumDelayMillis = 30_000),
        )
        client.isPublicAeadHostOverride = { true }
        client.setPairingBootstrapToken("Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc")
        try {
            withTimeout(8_000) {
                client.start()
                val retrying = client.link.first { it is LinkState.Retrying } as LinkState.Retrying
                assertTrue("expected handshake-failed in '${retrying.reason}'", retrying.reason.contains("handshake-failed"))
                assertFalse(retrying.reason.contains("was cut off"))
            }
            val req = upgradeRequest.get()
            assertNotNull(req)
            assertEquals("/ios/v1", req!!.url.encodedPath)
            assertNull(req.url.encodedQuery)
            assertNull(req.url.encodedFragment)
            assertNull(req.header("Authorization"))
        } finally {
            client.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    @Test fun publicAeadWithoutSecretFailsImmediatelyWithPairingRequired() = runBlocking {
        val server = MockWebServer()
        startServer(server)
        val scope = newScope()
        val client = BridgeClient(
            originProvider = { lanOrigin(server) },
            tokenProvider = { null },
            log = EventLog(),
            scope = scope,
            httpClient = httpClient(),
            policy = ReconnectPolicy(baseDelayMillis = 30_000, maximumDelayMillis = 30_000),
        )
        client.isPublicAeadHostOverride = { true }
        try {
            withTimeout(8_000) {
                client.start()
                val retrying = client.link.first { it is LinkState.Retrying } as LinkState.Retrying
                assertTrue(retrying.reason.contains("pairing required"))
                assertFalse(retrying.reason.contains("was cut off"))
            }
            assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))
        } finally {
            client.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    @Test fun publicAeadHandshakeReachesLiveAndSealsHelloPingAndPong() = runBlocking {
        val server = MockWebServer()
        startServer(server)
        val scope = newScope()
        val secret = "Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc"
        val upgradeRequest = AtomicReference<Request?>(null)
        val confirmVerified = AtomicBoolean(false)
        val serverError = AtomicReference<String?>(null)
        val pongLatch = CountDownLatch(1)

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                private var keys: AeadKeyMaterial? = null
                private var serverSender: AeadSender? = null
                private var serverReceiver: AeadReceiver? = null

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    upgradeRequest.compareAndSet(null, response.request)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        val outer = WireJson.parseToJsonElement(text) as JsonObject
                        when (outer.string("t")) {
                            "aead.hi" -> {
                                val clientEpk = AeadCrypto.base64UrlDecode(outer.string("epk")!!)!!
                                val clientNonce = AeadCrypto.base64UrlDecode(outer.string("n")!!)!!
                                if (outer.string("rid") != AeadCrypto.aeadRoutingId(secret)) {
                                    throw AssertionError("unexpected rid ${outer.string("rid")}")
                                }
                                val kp = AeadCrypto.generateKeyPair()
                                val pubR = AeadCrypto.publicKeyBytes(kp.public as ECPublicKey)
                                val nonceR = ByteArray(16) { (it + 1).toByte() }
                                val shared = AeadCrypto.sharedSecret(kp.private, clientEpk)
                                val k = AeadCrypto.deriveAeadKeys(shared, secret, clientEpk, pubR, clientNonce, nonceR)
                                keys = k
                                serverSender = AeadSender(k.s2cKey, AeadCrypto.DIRECTION_S2C, k.transcript)
                                serverReceiver = AeadReceiver(k.c2sKey, AeadCrypto.DIRECTION_C2S, k.transcript)
                                val accept = buildJsonObject {
                                    put("t", "aead.accept")
                                    put("v", 1)
                                    put("epk", AeadCrypto.base64UrlEncode(pubR))
                                    put("n", AeadCrypto.base64UrlEncode(nonceR))
                                    put("cr", AeadCrypto.base64UrlEncode(k.confirmResponder))
                                }.toString()
                                webSocket.send(accept)
                            }
                            "aead.confirm" -> {
                                val ci = AeadCrypto.base64UrlDecode(outer.string("ci")!!)!!
                                val k = keys ?: throw AssertionError("confirm before accept")
                                if (!AeadCrypto.constantTimeEquals(ci, k.confirmInitiator)) {
                                    throw AssertionError("confirm ci mismatch")
                                }
                                confirmVerified.set(true)
                            }
                            "aead" -> {
                                if (!confirmVerified.get()) throw AssertionError("sealed frame before aead.confirm")
                                if (outer.size != 2) throw AssertionError("unexpected outer keys: $outer")
                                val sealed = AeadCrypto.base64UrlDecode(outer.string("d")!!)!!
                                val opened = serverReceiver!!.open(sealed)
                                if (opened !is AeadReceiver.OpenResult.Opened) throw AssertionError("cannot open sealed frame: $opened")
                                val plain = String(opened.plaintext, Charsets.UTF_8)
                                val inner = WireJson.parseToJsonElement(plain) as JsonObject
                                when (inner.string("t")) {
                                    "req" -> {
                                        if (inner.string("m") != "hello") throw AssertionError("expected hello req, got $plain")
                                        val id = inner.long("id")!!
                                        val resInner = "{\"t\":\"res\",\"id\":" + id + ",\"ok\":true,\"r\":{\"auth\":\"paired\",\"proto\":1,\"minor\":22,\"capabilities\":[]}}"
                                        sendSealed(webSocket, serverSender!!, resInner)
                                        sendSealed(webSocket, serverSender!!, Envelope.ping(12345.5))
                                    }
                                    "pong" -> {
                                        val pong = Envelope.decode(plain) as ServerFrame.Pong
                                        if (pong.timestamp == 12345.5) pongLatch.countDown()
                                    }
                                    else -> throw AssertionError("unexpected inner frame from client: $plain")
                                }
                            }
                            else -> throw AssertionError("unexpected non-AEAD outer frame from client: $text")
                        }
                    } catch (error: Throwable) {
                        serverError.compareAndSet(null, error.message ?: error.javaClass.simpleName)
                        webSocket.close(1011, "test server failure")
                    }
                }
            }),
        )

        val client = BridgeClient(
            originProvider = { server.url("/ios/v1").toString() },
            tokenProvider = { "device-token-must-not-be-header" },
            log = EventLog(),
            scope = scope,
            httpClient = httpClient(),
            policy = ReconnectPolicy(baseDelayMillis = 200, maximumDelayMillis = 2_000),
        )
        client.isPublicAeadHostOverride = { true }
        client.setPairingBootstrapToken(secret)
        try {
            withTimeout(8_000) {
                client.start()
                val live = client.link.first { it is LinkState.Live } as LinkState.Live
                assertTrue("expected paired Live over deviceToken-hash-free bootstrap secret, serverError=${serverError.get()}", live.paired)
            }
            assertTrue("client must answer inner ping with sealed pong", pongLatch.await(4, TimeUnit.SECONDS))
            assertNull("server side error: ${serverError.get()}", serverError.get())
            val req = upgradeRequest.get()
            assertNotNull(req)
            assertEquals("/ios/v1", req!!.url.encodedPath)
            assertNull(req.url.encodedQuery)
            assertNull(req.url.encodedFragment)
            assertNull(req.header("Authorization"))
        } finally {
            client.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    private fun sendSealed(webSocket: WebSocket, sender: AeadSender, innerText: String) {
        val sealed = sender.sealText(innerText)
        val wire = buildJsonObject {
            put("t", "aead")
            put("d", AeadCrypto.base64UrlEncode(sealed))
        }.toString()
        webSocket.send(wire)
    }
}
