package dev.dsh.whale.core

import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeClientForegroundTest {
    private fun httpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(0, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    private fun startHost(server: MockWebServer, onHeartbeat: (WebSocket, JsonObject) -> Unit): AtomicReference<String?> {
        val serverError = AtomicReference<String?>(null)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val frame = WireJson.parseToJsonElement(text) as JsonObject
                    when (frame.string("t")) {
                        "req" -> {
                            if (frame.string("m") != "hello") throw AssertionError("unexpected request $text")
                            val id = frame.long("id")
                            webSocket.send("{\"t\":\"res\",\"id\":$id,\"ok\":true,\"r\":{\"auth\":\"paired\",\"proto\":1,\"minor\":22,\"capabilities\":[]}}")
                        }
                        "ping" -> onHeartbeat(webSocket, frame)
                        "pong" -> Unit
                        else -> throw AssertionError("unexpected frame $text")
                    }
                } catch (error: Throwable) {
                    serverError.compareAndSet(null, error.message ?: error.javaClass.simpleName)
                    webSocket.close(1011, "test-host-failure")
                }
            }
        }))
        return serverError
    }

    private fun client(
        server: MockWebServer,
        scope: CoroutineScope,
        tickMillis: Long = 60_000,
        probeMillis: Long = 60_000,
        dropMillis: Long = 60_000,
        foregroundDeadlineMillis: Long = 60_000,
        foregroundAwayMillis: Long = 60_000,
        policy: ReconnectPolicy = ReconnectPolicy(baseDelayMillis = 30_000, maximumDelayMillis = 30_000),
    ): BridgeClient = BridgeClient(
        originProvider = { "ws://127.0.0.1:${server.port}/ios/v1" },
        tokenProvider = { null },
        log = EventLog(),
        scope = scope,
        httpClient = httpClient(),
        policy = policy,
        livenessTickMillis = tickMillis,
        livenessProbeMillis = probeMillis,
        livenessDropMillis = dropMillis,
        foregroundProbeDeadlineMillis = foregroundDeadlineMillis,
        foregroundReconnectAwayMillis = foregroundAwayMillis,
    )

    @Test fun backgroundKeepsSendingPingsSoTheHostDoesNotExpireAHealthySocket() = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val pings = AtomicInteger()
        val serverError = startHost(server) { webSocket, frame ->
            pings.incrementAndGet()
            webSocket.send("{\"t\":\"pong\",\"ts\":${frame.long("ts")}}")
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = client(
            server, scope,
            tickMillis = 20,
            probeMillis = 40,
            dropMillis = 200,
        )
        try {
            withTimeout(3_000) {
                bridge.start()
                bridge.link.first { it is LinkState.Live }
            }
            bridge.appBackgrounded()
            pings.set(0)
            withTimeout(1_000) {
                while (pings.get() == 0) delay(10)
            }
            delay(120)
            assertTrue("backgrounded client stopped probing", pings.get() > 0)
            assertTrue("healthy background socket was dropped: ${bridge.link.value}", bridge.link.value is LinkState.Live)
            assertNull("test host failed: ${serverError.get()}", serverError.get())
        } finally {
            bridge.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    @Test fun backgroundTrafficProvesTheSocketIsHealthyEvenAfterALongAbsence() = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val pings = AtomicInteger()
        val error = startHost(server) { webSocket, frame ->
            webSocket.send("{\"t\":\"pong\",\"ts\":${frame.long("ts")}}")
            pings.incrementAndGet()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = client(server, scope, tickMillis = 20, probeMillis = 40, dropMillis = 900, foregroundAwayMillis = 150)
        try {
            bridge.start()
            withTimeout(3_000) { bridge.link.first { it is LinkState.Live } }
            val original = bridge.route.value!!.connectionGeneration
            bridge.appBackgrounded()
            withTimeout(2_000) { while (pings.get() < 5) delay(10) }
            bridge.appForegrounded()
            withTimeout(2_000) { while (pings.get() < 7) delay(10) }
            assertTrue(bridge.route.value?.connectionGeneration == original)
            assertNull(error.get())
        } finally {
            bridge.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    private fun gatewayRecovery(
        attempts: Int,
        wake: suspend (BridgeClient) -> Unit,
    ) = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.enqueue(MockResponse().setResponseCode(530).setBody("private upstream details"))
        val error = startHost(server) { _, _ -> }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = BridgeClient(
            originProvider = { "ws://127.0.0.1:${server.port}" },
            tokenProvider = { "paired-fixture" },
            log = EventLog(), scope = scope, httpClient = httpClient(),
            routeBook = RouteBook(backoffBaseMs = 60_000, backoffMaxMs = 60_000, jitter = { it }),
            policy = ReconnectPolicy(baseDelayMillis = 20, maximumAttempts = attempts),
            foregroundReconnectAwayMillis = 0,
        )
        try {
            bridge.start()
            withTimeout(5_000) {
                val failure = bridge.link.first { it is LinkState.Failed || (it is LinkState.Retrying && it.delayMillis > 30_000) }
                assertTrue((failure is LinkState.Failed) == (attempts == 0))
                assertTrue(failure.gatewayStatus == 530)
                assertTrue("private upstream details" !in failure.toString() && "Expected HTTP 101" !in failure.toString())
                wake(bridge)
                bridge.link.first { it == LinkState.Live(paired = true) }
            }
            assertTrue(server.requestCount == 2)
            assertNull(error.get())
        } finally {
            bridge.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    @Test fun manualRetrySkipsTheSecondAddressWait() = gatewayRecovery(1) { it.reconnectNow("test") }

    @Test fun foregroundRecoversGatewayAfterRetryLimit() = gatewayRecovery(0) {
        it.appBackgrounded()
        it.appForegrounded()
    }

    @Test fun newNetworkRecoversGatewayAfterRetryLimit() = gatewayRecovery(0) {
        it.notifyNetworkGeneration(2, available = false)
        assertNull(withTimeoutOrNull(150) { it.link.first { state -> state !is LinkState.Failed } })
        it.notifyNetworkGeneration(3)
    }

    @Test fun nonGatewayFailureAlsoWakesOnNewNetworkAfterRetryLimit() = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        // First socket immediately closes cleanly before hello completes; retry limit is 0.
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.close(1001, "transient restart")
            }
        }))
        val error = startHost(server) { _, _ -> }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = BridgeClient(
            originProvider = { "ws://127.0.0.1:${server.port}" },
            tokenProvider = { "paired-fixture" },
            log = EventLog(), scope = scope, httpClient = httpClient(),
            policy = ReconnectPolicy(baseDelayMillis = 20, maximumAttempts = 0),
        )
        try {
            bridge.start()
            withTimeout(5_000) {
                bridge.link.first { it is LinkState.Failed }
                bridge.notifyNetworkGeneration(2, available = true)
                bridge.link.first { it == LinkState.Live(paired = true) }
            }
            assertTrue(server.requestCount == 2)
            assertNull(error.get())
        } finally {
            bridge.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    @Test fun selfHostedPublicWssRelayOffersAutoDirect() = kotlinx.coroutines.test.runTest {
        val client = BridgeClient(
            originProvider = { "wss://relay.example.org" },
            tokenProvider = { "paired-token" },
            log = EventLog(), scope = backgroundScope,
            allowLoopbackCandidates = true,
        )
        client.loopbackStunPort = 3478
        val caps = client.clientHelloPayload(secureSession = false, relayAead = true).array("cap").orEmpty()
            .mapNotNull { it.stringOrNull }
        assertTrue(ProtocolV1.Capability.AUTO_DIRECT in caps)
        client.stop()
    }

    @Test fun stableConnectionRestoresRetryBudgetAfterADialFailure() = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        server.enqueue(MockResponse().setResponseCode(503))
        val pings = AtomicInteger()
        val error = startHost(server) { socket, frame ->
            if (pings.incrementAndGet() == 7) socket.close(1011, "new interruption")
            else socket.send("{\"t\":\"pong\",\"ts\":${frame.long("ts")}}")
        }
        startHost(server) { socket, frame -> socket.send("{\"t\":\"pong\",\"ts\":${frame.long("ts")}}") }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = client(
            server, scope, tickMillis = 20, probeMillis = 60, dropMillis = 350,
            policy = ReconnectPolicy(baseDelayMillis = 30, maximumAttempts = 1),
        )
        try {
            bridge.start()
            withTimeout(5_000) {
                bridge.link.first { it is LinkState.Live }
                bridge.link.first { it !is LinkState.Live }
                bridge.link.first { it is LinkState.Live || it is LinkState.Failed }
            }
            assertTrue(bridge.link.value is LinkState.Live)
            assertTrue(server.requestCount == 3)
            assertNull(error.get())
        } finally {
            bridge.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    @Test fun returningFromBriefBackgroundDropsASocketThatNeverAnswersTheProbe() = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        startHost(server) { _, _ -> Unit }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = client(
            server, scope,
            foregroundDeadlineMillis = 80,
        )
        try {
            withTimeout(3_000) {
                bridge.start()
                bridge.link.first { it is LinkState.Live }
            }
            bridge.appBackgrounded()
            bridge.appForegrounded()
            val afterProbe = withTimeoutOrNull(1_200) { bridge.link.first { it !is LinkState.Live } }
            assertNotNull("stale Live socket survived the foreground probe", afterProbe)
        } finally {
            bridge.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    @Test fun returningAfterASuspensionForcesAFreshSocket() = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        startHost(server) { _, _ -> Unit }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = client(server, scope, foregroundAwayMillis = 30)
        try {
            withTimeout(3_000) {
                bridge.start()
                bridge.link.first { it is LinkState.Live }
            }
            bridge.appBackgrounded()
            delay(80)
            bridge.appForegrounded()
            val afterResume = withTimeoutOrNull(1_200) { bridge.link.first { it !is LinkState.Live } }
            assertNotNull("long-backgrounded socket was reused instead of rebuilt", afterResume)
        } finally {
            bridge.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }
}
