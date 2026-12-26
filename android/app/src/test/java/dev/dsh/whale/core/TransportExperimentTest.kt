package dev.dsh.whale.core

import android.app.Application
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import javax.net.SocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TransportExperimentTest {
    private val loopback: InetAddress get() = InetAddress.getByName("127.0.0.1")

    private data class InboxEntry(val bytes: ByteArray, val from: InetSocketAddress)

    private class UdpInbox(private val socket: DatagramSocket) {
        private val queue = LinkedBlockingQueue<InboxEntry>()
        @Volatile private var running = true
        private val thread = Thread {
            val buffer = ByteArray(65_535)
            while (running && !socket.isClosed) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    queue.offer(
                        InboxEntry(
                            packet.data.copyOfRange(packet.offset, packet.offset + packet.length),
                            InetSocketAddress(packet.address, packet.port),
                        )
                    )
                } catch (_: Throwable) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun nextMatching(timeoutMs: Long, predicate: (InboxEntry) -> Boolean): InboxEntry? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return null
                val item = queue.poll(remaining, TimeUnit.MILLISECONDS) ?: return null
                if (predicate(item)) return item
            }
        }

        fun next(timeoutMs: Long): InboxEntry? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)

        fun close() {
            running = false
            runCatching { socket.close() }
            thread.join(1_000)
        }
    }

    private class RejectingReuseSocket : Socket() {
        @Volatile var fakeClosed: Boolean = false

        override fun setReuseAddress(on: Boolean) {
            throw SocketException("SO_REUSEADDR unsupported")
        }

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val deadline = System.currentTimeMillis() + 60_000L
            while (!fakeClosed && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(10L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (fakeClosed) throw SocketException("Socket closed")
        }

        override fun close() {
            fakeClosed = true
            runCatching { super.close() }
        }
    }

    @Test
    fun routeSocketFactoryBindsLocalAddressAndOkHttpUsesIt() = runBlocking {
        withTimeout(8_000L) {
            ServerSocket(0, 8, loopback).use { server ->
                server.soTimeout = 2_000
                val factory = RouteSocketFactory(
                    localAddress = loopback,
                    connectTimeoutMs = 2_000,
                )
                val clientSocket = factory.createSocket(loopback, server.localPort)
                val accepted = server.accept()
                try {
                    assertTrue(clientSocket.isConnected)
                    assertTrue(clientSocket.localAddress.isLoopbackAddress)
                    assertEquals(server.localPort, clientSocket.port)
                } finally {
                    clientSocket.close()
                    accepted.close()
                }

                val freeLocalPort = ServerSocket(0, 1, loopback).use { it.localPort }
                val explicitBind = RouteSocketFactory(
                    localAddress = loopback,
                    localPort = freeLocalPort,
                    connectTimeoutMs = 2_000,
                )
                val bound = explicitBind.createBoundSocket(InetSocketAddress(loopback, server.localPort))
                val acceptedBound = server.accept()
                try {
                    assertEquals(freeLocalPort, bound.localPort)
                } finally {
                    bound.close()
                    acceptedBound.close()
                }
            }

            MockWebServer().use { webServer ->
                webServer.enqueue(MockResponse().setBody("whale-ok"))
                val factory = RouteSocketFactory(connectTimeoutMs = 2_000)
                val client: OkHttpClient = factory.okHttpClientBuilder(OkHttpClient.Builder().build()).build()
                assertTrue(client.socketFactory === factory)
                client.newCall(Request.Builder().url(webServer.url("/ios/v1")).build()).execute().use { response ->
                    assertEquals(200, response.code)
                    assertEquals("whale-ok", response.body?.string())
                }
                assertEquals("/ios/v1", webServer.takeRequest(2, TimeUnit.SECONDS)?.path)
            }

            val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
            assertThrows(IOException::class.java) {
                RouteSocketFactory(connectTimeoutMs = 500).createSocket(loopback, closedPort)
            }
        }
        Unit
    }

    @Test
    fun tcpPunchOnlyAnnouncesAfterCapabilityIntersectionAndRealSuccess() = runBlocking {
        withTimeout(8_000L) {
            ServerSocket(0, 16, loopback).use { server ->
                server.soTimeout = 500
                val running = java.util.concurrent.atomic.AtomicBoolean(true)
                val acceptor = Thread {
                    while (running.get() && !server.isClosed) {
                        try {
                            server.accept().close()
                        } catch (_: Throwable) {
                        }
                    }
                }.apply {
                    isDaemon = true
                    start()
                }
                val coordinator = TcpPunchCoordinator()
                try {
                    coordinator.updateCapabilityIntersection(
                        localCapabilities = setOf(TCP_SIMOPEN_CAPABILITY, "other"),
                        peerCapabilities = setOf(TCP_SIMOPEN_CAPABILITY),
                    )
                    assertTrue(coordinator.simopenCapabilityIntersected)
                    assertTrue(coordinator.announcedCapabilities().isEmpty())

                    val result = coordinator.open(
                        targets = listOf(InetSocketAddress(loopback, server.localPort)),
                        localAddress = loopback,
                        parallelSockets = 2,
                        timeoutMs = 2_000,
                    )
                    assertEquals(TcpPunchStatus.VERIFIED, result.status)
                    assertTrue(result.verified)
                    assertEquals("tcp", result.transport)
                    assertTrue(result.boundSocketCount >= 1)
                    assertNotNull(result.rttMs)
                    val openSocket = result.socket
                    openSocket?.close()

                    assertEquals(setOf(TCP_SIMOPEN_CAPABILITY), coordinator.announcedCapabilities())
                    assertFalse("transport.quic.v1" in coordinator.announcedCapabilities())
                    assertFalse("transport.nat-hole-punch.v1" in coordinator.announcedCapabilities())

                    coordinator.updateCapabilityIntersection(
                        localCapabilities = setOf(TCP_SIMOPEN_CAPABILITY),
                        peerCapabilities = setOf("other"),
                    )
                    assertFalse(coordinator.simopenCapabilityIntersected)
                    assertTrue(coordinator.announcedCapabilities().isEmpty())

                    coordinator.updateCapabilityIntersection(
                        localCapabilities = setOf(TCP_SIMOPEN_CAPABILITY),
                        peerCapabilities = setOf(TCP_SIMOPEN_CAPABILITY),
                    )
                    assertEquals(setOf(TCP_SIMOPEN_CAPABILITY), coordinator.announcedCapabilities())
                    coordinator.setGeneration(coordinator.generation + 1L)
                    assertFalse(coordinator.isSimopenVerified())
                    assertTrue(coordinator.announcedCapabilities().isEmpty())
                } finally {
                    coordinator.close()
                    running.set(false)
                    acceptor.join(1_000)
                }
            }
        }
        Unit
    }

    @Test
    fun tcpPunchBoundedTimeoutReuseFallbackConnectFailureAndGenerationCancel() = runBlocking {
        withTimeout(10_000L) {
            val created = java.util.Collections.synchronizedList(ArrayList<RejectingReuseSocket>())
            val timeoutCoordinator = TcpPunchCoordinator(socketProvider = {
                RejectingReuseSocket().also { created.add(it) }
            })
            timeoutCoordinator.updateCapabilityIntersection(setOf(TCP_SIMOPEN_CAPABILITY), setOf(TCP_SIMOPEN_CAPABILITY))
            try {
                val started = System.currentTimeMillis()
                val result = timeoutCoordinator.open(
                    targets = listOf(InetSocketAddress(loopback, 9)),
                    localAddress = loopback,
                    parallelSockets = 3,
                    timeoutMs = 180,
                )
                assertTrue(System.currentTimeMillis() - started < 2_000L)
                assertEquals(TcpPunchStatus.TIMEOUT, result.status)
                assertEquals("timeout", result.reason)
                assertFalse(result.reuseAddressSupported)
                assertNull(result.socket)
                assertTrue(created.isNotEmpty())
                assertTrue(created.all { it.fakeClosed })
                assertTrue(timeoutCoordinator.announcedCapabilities().isEmpty())

                val pending = async(Dispatchers.IO) {
                    timeoutCoordinator.open(
                        targets = listOf(InetSocketAddress(loopback, 9)),
                        localAddress = loopback,
                        timeoutMs = 5_000,
                    )
                }
                assertTrue(awaitCondition { timeoutCoordinator.activeAttemptCount >= 1 })
                val oldGen = timeoutCoordinator.generation
                timeoutCoordinator.setGeneration(oldGen + 1L)
                val cancelled = withTimeout(2_000L) { pending.await() }
                assertEquals(TcpPunchStatus.CANCELLED, cancelled.status)
                assertEquals("generation-cancelled", cancelled.reason)
                assertNull(cancelled.socket)
                assertEquals(0, timeoutCoordinator.activeAttemptCount)
            } finally {
                timeoutCoordinator.close()
            }

            val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
            val refusedCoordinator = TcpPunchCoordinator()
            try {
                val refused = refusedCoordinator.punch(InetSocketAddress(loopback, closedPort), timeoutMs = 2_000)
                assertFalse(refused.verified)
                assertNull(refused.socket)
                assertTrue(refused.status == TcpPunchStatus.FAILED || refused.status == TcpPunchStatus.TIMEOUT)
                assertTrue(refusedCoordinator.announcedCapabilities().isEmpty())
            } finally {
                refusedCoordinator.close()
            }
        }
        Unit
    }

    @Test
    fun whlpWireMatchesNodeByteLayoutAndRejectsMalformedFrames() {
        val cookie = ByteArray(32) { (it + 1).toByte() }
        val check = encodeUdpPunchPacket(UdpPunchPacketKind.CHECK, cookie)
        val echo = encodeUdpPunchPacket(UdpPunchPacketKind.ECHO, cookie)
        assertEquals(40, check.size)
        assertTrue(byteArrayOf(0x57, 0x48, 0x4C, 0x50).contentEquals(check.copyOfRange(0, 4)))
        assertEquals(1, check[4].toInt() and 0xFF)
        assertEquals(1, check[5].toInt() and 0xFF)
        assertEquals(0, check[6].toInt() and 0xFF)
        assertEquals(0, check[7].toInt() and 0xFF)
        assertTrue(cookie.contentEquals(check.copyOfRange(8, 40)))
        assertEquals(2, echo[4].toInt() and 0xFF)
        assertEquals(UdpPunchPacket(UdpPunchPacketKind.CHECK, cookie), parseUdpPunchPacket(check))
        assertEquals(UdpPunchPacket(UdpPunchPacketKind.ECHO, cookie), parseUdpPunchPacket(echo))

        assertThrows(IllegalArgumentException::class.java) {
            encodeUdpPunchPacket(UdpPunchPacketKind.CHECK, ByteArray(31))
        }
        assertThrows(IllegalArgumentException::class.java) {
            encodeUdpPunchPacket(UdpPunchPacketKind.CHECK, ByteArray(33))
        }
        assertNull(parseUdpPunchPacket(ByteArray(39)))
        assertNull(parseUdpPunchPacket(ByteArray(41)))
        assertNull(parseUdpPunchPacket(ByteArray(32)))
        for ((offset, value) in listOf(0 to 0x58, 4 to 0, 4 to 3, 4 to 255, 5 to 0, 5 to 2, 6 to 1, 7 to 1)) {
            val bad = check.copyOf()
            bad[offset] = value.toByte()
            assertNull("expected malformed WHLP rejected at $offset=$value", parseUdpPunchPacket(bad))
        }
    }

    @Test
    fun stunCodecRoundTripsIpv4Ipv6AndDetectsFingerprintTampering() {
        val tx = ByteArray(12) { (it * 3 + 1).toByte() }
        val cookie = ByteArray(32) { (it + 7).toByte() }
        val request = buildStunBindingRequestPacket(tx, cookie, fingerprint = true)
        assertEquals(0x0001, testU16At(request, 0))
        assertEquals(0x2112A442L, testU32At(request, 4))
        assertTrue(request.size > 20)
        val cookieAttr = testFindAttr(request, 0xC001)
        assertTrue(cookie.contentEquals(cookieAttr))
        assertEquals(request.size - 8, testLastAttrOffset(request))

        val v4 = buildStunBindingResponsePacket(tx, InetSocketAddress(loopback, 45_678))
        val parsed4 = parseStunDatagram(v4)
        assertNotNull(parsed4)
        assertEquals(STUN_TYPE_BINDING_SUCCESS, parsed4!!.type)
        assertEquals(45_678, parsed4.mappedAddress?.port)
        assertEquals("127.0.0.1", parsed4.mappedAddress?.address?.hostAddress)
        assertTrue(parsed4.hasFingerprint && parsed4.fingerprintValid)

        val v6Address = InetAddress.getByName("2001:db8::1")
        val v6 = buildStunBindingResponsePacket(tx, InetSocketAddress(v6Address, 443))
        val parsed6 = parseStunDatagram(v6)
        assertEquals(443, parsed6?.mappedAddress?.port)
        assertEquals(16, parsed6?.mappedAddress?.address?.address?.size)

        val tampered = v4.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        assertNull(parseStunDatagram(tampered))

        val badLength = v4.copyOf()
        testU16(badLength, 2, 12)
        assertNull(parseStunDatagram(badLength))
    }

    @Test
    fun stunBindingUsesSameSocketAndRejectsWrongSourceTxAndFingerprint() = runBlocking {
        withTimeout(10_000L) {
            val serverSocket = DatagramSocket(InetSocketAddress(loopback, 0))
            val wrongSourceSocket = DatagramSocket(InetSocketAddress(loopback, 0))
            val silentSocket = DatagramSocket(InetSocketAddress(loopback, 0))
            val inbox = UdpInbox(serverSocket)
            val silentInbox = UdpInbox(silentSocket)
            val client = UdpPunchClient(
                bindAddress = loopback,
                keepAliveIntervalMs = 0L,
            )
            try {
                val bound = client.bind()
                assertEquals(bound.port, client.localEndpoint()?.port)
                val tx = ByteArray(12) { (it + 11).toByte() }
                val cookie = ByteArray(32) { (it + 40).toByte() }
                val serverEndpoint = InetSocketAddress(loopback, serverSocket.localPort)
                val deferred = async(Dispatchers.IO) {
                    client.queryStunBinding(serverEndpoint, timeoutMs = 3_000, punchCookie = cookie, transactionId = tx)
                }
                val requestEntry = inbox.nextMatching(2_000) { it.from.port == bound.port && it.bytes.size >= 20 }
                assertNotNull(requestEntry)
                assertEquals(0x0001, testU16At(requestEntry!!.bytes, 0))
                assertTrue(testFindAttr(requestEntry.bytes, 0xC001)?.contentEquals(cookie) == true)

                val wrongSource = UdpInbox(wrongSourceSocket)
                try {
                    val fromAttacker = buildTestStunSuccess(tx, InetSocketAddress(loopback, 12_345), cookie)
                    sendUdp(wrongSourceSocket, fromAttacker, bound.port)
                    wrongSource.close()

                    val wrongTx = tx.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
                    sendUdp(serverSocket, buildTestStunSuccess(wrongTx, InetSocketAddress(loopback, 12_345), cookie), bound.port)
                    val badFp = buildTestStunSuccess(tx, InetSocketAddress(loopback, 12_345), cookie, corruptFingerprint = true)
                    sendUdp(serverSocket, badFp, bound.port)
                    Thread.sleep(120L)
                    assertFalse(deferred.isCompleted)

                    val mappedFromRequest = requestEntry.from
                    val validResponse = buildTestStunSuccess(tx, mappedFromRequest, cookie)
                    sendUdp(serverSocket, validResponse, bound.port)
                    val result = withTimeout(3_000L) { deferred.await() }
                    assertTrue(result is StunBindingResult.Success)
                    val success = result as StunBindingResult.Success
                    assertEquals(mappedFromRequest.port, success.mappedAddress.port)
                    assertEquals(bound.port, success.mappedAddress.port)
                    assertTrue(cookie.contentEquals(success.echoedPunchCookie))
                    assertEquals(bound.port, client.localEndpoint()?.port)
                } finally {
                    wrongSource.close()
                }

                val timeoutResult = client.queryStunBinding(
                    InetSocketAddress(loopback, silentSocket.localPort),
                    timeoutMs = 200,
                )
                assertEquals(StunBindingResult.Timeout, timeoutResult)
                assertEquals(0, client.pendingStunQueryCount)
                assertNotNull(silentInbox.nextMatching(2_000) { testU16At(it.bytes, 0) == 0x0001 })

                val errDeferred = async(Dispatchers.IO) {
                    client.queryStunBinding(InetSocketAddress(loopback, silentSocket.localPort), timeoutMs = 2_000)
                }
                val errReq = silentInbox.nextMatching(2_000) { testU16At(it.bytes, 0) == 0x0001 }
                assertNotNull(errReq)
                sendUdp(silentSocket, buildTestStunError(errReq!!.bytes.copyOfRange(8, 20), 420, "Unknown Attribute"), bound.port)
                val errResult = withTimeout(2_000L) { errDeferred.await() }
                assertTrue(errResult is StunBindingResult.ErrorResponse)
                assertEquals(420, (errResult as StunBindingResult.ErrorResponse).code)
            } finally {
                client.close()
                inbox.close()
                silentInbox.close()
            }
        }
        Unit
    }

    @Test
    fun udpPunchVerifiesOnlyExactTargetCookieAndSourceAndAutoEchoesOnSameSocket() = runBlocking {
        withTimeout(10_000L) {
            val peerSocket = DatagramSocket(InetSocketAddress(loopback, 0))
            val attackerSocket = DatagramSocket(InetSocketAddress(loopback, 0))
            val peerInbox = UdpInbox(peerSocket)
            val attackerInbox = UdpInbox(attackerSocket)
            val client = UdpPunchClient(
                bindAddress = loopback,
                checkIntervalMs = 60L,
                keepAliveIntervalMs = 0L,
            )
            try {
                val local = client.bind()
                val peerTarget = InetSocketAddress(loopback, peerSocket.localPort)
                val deferred = async(Dispatchers.IO) {
                    client.punch(peerTarget, timeoutMs = 3_000, intervalMs = 60)
                }
                val checkEntry = peerInbox.nextMatching(2_000) { parseUdpPunchPacket(it.bytes)?.kind == UdpPunchPacketKind.CHECK }
                assertNotNull(checkEntry)
                assertEquals(local.port, checkEntry!!.from.port)
                val cookie = parseUdpPunchPacket(checkEntry.bytes)!!.cookie

                val wrongCookie = ByteArray(32) { 0x5A }
                sendUdp(peerSocket, encodeUdpPunchPacket(UdpPunchPacketKind.ECHO, wrongCookie), local.port)
                sendUdp(attackerSocket, encodeUdpPunchPacket(UdpPunchPacketKind.ECHO, cookie), local.port)
                val badVersion = encodeUdpPunchPacket(UdpPunchPacketKind.ECHO, cookie).also { it[5] = 2 }
                sendUdp(peerSocket, badVersion, local.port)
                Thread.sleep(150L)
                assertFalse(deferred.isCompleted)
                assertEquals(1, client.pendingAttemptCount)
                assertTrue(client.verifiedTargets().isEmpty())

                sendUdp(peerSocket, encodeUdpPunchPacket(UdpPunchPacketKind.ECHO, cookie), local.port)
                val verified = withTimeout(2_000L) { deferred.await() }
                assertEquals(UdpPunchStatus.VERIFIED, verified.status)
                assertEquals("udp", verified.transport)
                assertTrue(verified.experimental)
                assertEquals(peerTarget.port, verified.target.port)
                assertNotNull(verified.rttMs)
                assertEquals(1, client.verifiedTargets().size)
                assertEquals(local.port, client.localEndpoint()?.port)
                assertTrue(client.cancel(peerTarget))
                assertTrue(client.verifiedTargets().isEmpty())
            } finally {
                client.close()
                peerInbox.close()
                attackerInbox.close()
            }

            val peerA = UdpPunchClient(bindAddress = loopback, keepAliveIntervalMs = 0L, autoEcho = true)
            val peerB = UdpPunchClient(bindAddress = loopback, keepAliveIntervalMs = 0L, autoEcho = true)
            try {
                val boundA = peerA.bind()
                val boundB = peerB.bind()
                val result = peerA.punch(InetSocketAddress(loopback, boundB.port), timeoutMs = 2_000, intervalMs = 50)
                assertEquals(UdpPunchStatus.VERIFIED, result.status)
                assertEquals(boundA.port, peerA.localEndpoint()?.port)
                assertEquals(boundB.port, peerB.localEndpoint()?.port)
                assertTrue(peerA.capabilities.isEmpty())
            } finally {
                peerA.close()
                peerB.close()
            }
        }
        Unit
    }

    @Test
    fun udpPunchSupportsGoRawCookieAndStunCookieEchoWithoutAdvertisingQuic() = runBlocking {
        withTimeout(10_000L) {
            val goStyleServer = DatagramSocket(InetSocketAddress(loopback, 0))
            val inbox = UdpInbox(goStyleServer)
            val authorizedCookie = ByteArray(32) { (it + 100).toByte() }
            val allowedPortHolder = java.util.concurrent.atomic.AtomicInteger(0)
            val responder = Thread {
                while (!goStyleServer.isClosed) {
                    val entry = inbox.pollBlocking() ?: continue
                    if (entry.from.port != allowedPortHolder.get()) continue
                    val packet = entry.bytes
                    when {
                        packet.size == 32 && packet.contentEquals(authorizedCookie) -> {
                            sendUdp(goStyleServer, packet, entry.from.port)
                        }
                        packet.size >= 20 && (packet[4].toInt() and 0xFF) == 0x21 -> {
                            val parsed = parseStunDatagram(packet)
                            val cookieAttr = parsed?.punchCookie
                            if (parsed?.type == STUN_TYPE_BINDING_REQUEST && cookieAttr != null && cookieAttr.contentEquals(authorizedCookie)) {
                                val response = buildTestStunSuccess(
                                    parsed.transactionId,
                                    InetSocketAddress(loopback, entry.from.port),
                                    cookieAttr,
                                )
                                sendUdp(goStyleServer, response, entry.from.port)
                            }
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val client = UdpPunchClient(bindAddress = loopback, keepAliveIntervalMs = 0L)
            try {
                val local = client.bind()
                allowedPortHolder.set(local.port)
                val target = InetSocketAddress(loopback, goStyleServer.localPort)
                val rawResult = client.punch(
                    target,
                    cookie = authorizedCookie,
                    wireFormat = UdpPunchWireFormat.RAW_COOKIE,
                    timeoutMs = 2_000,
                    intervalMs = 60,
                )
                assertEquals(UdpPunchStatus.VERIFIED, rawResult.status)

                val stunResult = client.punch(
                    target,
                    cookie = authorizedCookie,
                    wireFormat = UdpPunchWireFormat.STUN_COOKIE,
                    timeoutMs = 2_000,
                    intervalMs = 60,
                    force = true,
                )
                assertEquals(UdpPunchStatus.VERIFIED, stunResult.status)

                val badCookie = ByteArray(32) { (it + 1).toByte() }
                val rejected = client.punch(
                    target,
                    cookie = badCookie,
                    wireFormat = UdpPunchWireFormat.RAW_COOKIE,
                    timeoutMs = 250,
                    intervalMs = 50,
                    force = true,
                )
                assertEquals(UdpPunchStatus.TIMEOUT, rejected.status)
                assertEquals("timeout", rejected.reason)
                assertTrue(client.capabilities.isEmpty())
                assertFalse("transport.quic.v1" in client.capabilities)
                assertFalse("transport.nat-hole-punch.v1" in client.capabilities)
            } finally {
                client.close()
                inbox.close()
                runCatching { responder.join(1_000) }
            }
        }
        Unit
    }

    @Test
    fun udpPunchTimeoutGenerationCancelCoroutineCancelAndCloseCleanUp() = runBlocking {
        withTimeout(12_000L) {
            val silentSocket = DatagramSocket(InetSocketAddress(loopback, 0))
            val client = UdpPunchClient(
                bindAddress = loopback,
                checkIntervalMs = 50L,
                keepAliveIntervalMs = 0L,
            )
            try {
                client.bind()
                val target = InetSocketAddress(loopback, silentSocket.localPort)
                val timeout = client.punch(target, timeoutMs = 220, intervalMs = 50)
                assertEquals(UdpPunchStatus.TIMEOUT, timeout.status)
                assertEquals("timeout", timeout.reason)
                assertEquals(0, client.pendingAttemptCount)
                assertTrue(client.verifiedTargets().isEmpty())

                val pending = async(Dispatchers.IO) { client.punch(target, timeoutMs = 5_000, intervalMs = 50) }
                assertTrue(awaitCondition { client.pendingAttemptCount == 1 })
                client.setGeneration(2L)
                val genCancelled = withTimeout(2_000L) { pending.await() }
                assertEquals(UdpPunchStatus.CANCELLED, genCancelled.status)
                assertEquals("generation-cancelled", genCancelled.reason)
                assertEquals(2L, client.generation)
                assertEquals(0, client.pendingAttemptCount)

                val staleGen = client.punch(target, generation = 1L, timeoutMs = 500, force = true)
                assertEquals(UdpPunchStatus.CANCELLED, staleGen.status)
                assertEquals("generation-cancelled", staleGen.reason)

                val coroutineJob = launch(Dispatchers.IO) { client.punch(target, timeoutMs = 5_000, intervalMs = 50) }
                assertTrue(awaitCondition { client.pendingAttemptCount == 1 })
                coroutineJob.cancelAndJoin()
                assertEquals(0, client.pendingAttemptCount)

                val closeJob = async(Dispatchers.IO) { client.punch(target, timeoutMs = 5_000, intervalMs = 50) }
                assertTrue(awaitCondition { client.pendingAttemptCount == 1 })
                client.close()
                val closedResult = withTimeout(2_000L) { closeJob.await() }
                assertEquals(UdpPunchStatus.CANCELLED, closedResult.status)
                assertEquals("closed", closedResult.reason)
                assertTrue(client.closed)
                assertThrows(IllegalStateException::class.java) {
                    runBlocking { client.bind() }
                }
                assertThrows(IllegalArgumentException::class.java) {
                    val fresh = UdpPunchClient(bindAddress = loopback)
                    try {
                        fresh.setGeneration(2L)
                        fresh.setGeneration(1L)
                    } finally {
                        fresh.close()
                    }
                }
            } finally {
                client.close()
                silentSocket.close()
            }
        }
        Unit
    }

    @Test
    fun udpPunchKeepaliveRunsOnSameSocketAndStopsOnGenerationAdvance() = runBlocking {
        withTimeout(8_000L) {
            val peerSocket = DatagramSocket(InetSocketAddress(loopback, 0))
            val inbox = UdpInbox(peerSocket)
            val seenCookies = java.util.Collections.synchronizedList(ArrayList<String>())
            val responder = Thread {
                while (!peerSocket.isClosed) {
                    val entry = inbox.pollBlocking() ?: continue
                    val whlp = parseUdpPunchPacket(entry.bytes)
                    if (whlp?.kind == UdpPunchPacketKind.CHECK) {
                        seenCookies.add(whlp.cookie.joinToString("") { "%02x".format(it.toInt() and 0xFF) })
                        sendUdp(peerSocket, encodeUdpPunchPacket(UdpPunchPacketKind.ECHO, whlp.cookie), entry.from.port)
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val client = UdpPunchClient(
                bindAddress = loopback,
                checkIntervalMs = 40L,
                keepAliveIntervalMs = 100L,
            )
            try {
                val local = client.bind()
                val target = InetSocketAddress(loopback, peerSocket.localPort)
                val first = client.punch(target, timeoutMs = 2_000, intervalMs = 40)
                assertEquals(UdpPunchStatus.VERIFIED, first.status)
                val pair0 = client.verifiedTargets().single()
                assertTrue(awaitCondition(2_500L) {
                    val current = client.verifiedTargets().firstOrNull()
                    current != null && current.lastEchoAtMs > pair0.lastEchoAtMs && seenCookies.size >= 3
                })
                assertEquals(local.port, client.localEndpoint()?.port)
                val distinctCookies = seenCookies.distinct()
                assertTrue(distinctCookies.size >= 2)

                client.setGeneration(pair0.generation + 1L)
                assertTrue(client.verifiedTargets().isEmpty())
                val countAfterCancel = seenCookies.size
                Thread.sleep(260L)
                assertEquals(countAfterCancel, seenCookies.size)
            } finally {
                client.close()
                inbox.close()
                runCatching { responder.join(1_000) }
            }
        }
        Unit
    }

    private suspend fun awaitCondition(timeoutMs: Long = 2_000L, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            delay(20L)
        }
        return condition()
    }

    private fun UdpInbox.pollBlocking(): InboxEntry? {
        val deadline = System.currentTimeMillis() + 500L
        while (System.currentTimeMillis() < deadline) {
            val item = next(100L)
            if (item != null) return item
        }
        return next(500L)
    }

    private fun sendUdp(socket: DatagramSocket, bytes: ByteArray, port: Int) {
        socket.send(DatagramPacket(bytes, bytes.size, loopback, port))
    }

    private fun buildTestStunSuccess(
        tx: ByteArray,
        mapped: InetSocketAddress,
        echoCookie: ByteArray? = null,
        corruptFingerprint: Boolean = false,
    ): ByteArray {
        val rawIp = mapped.address?.address ?: loopback.address
        val mappedValue = ByteArray(8)
        mappedValue[0] = 0
        mappedValue[1] = 1
        testU16(mappedValue, 2, mapped.port xor 0x2112)
        for (i in 0..3) {
            mappedValue[4 + i] = (rawIp[i].toInt() xor ((0x2112A442 ushr ((3 - i) * 8)) and 0xFF)).toByte()
        }
        val attrs = ArrayList<Pair<Int, ByteArray>>()
        attrs.add(0x0020 to mappedValue)
        if (echoCookie != null) attrs.add(0xC001 to echoCookie)
        val body = packAttrs(attrs)
        val withHeader = ByteArray(20 + body.size)
        testU16(withHeader, 0, 0x0101)
        testU16(withHeader, 2, body.size + 8)
        testU32(withHeader, 4, 0x2112A442L)
        tx.copyInto(withHeader, 8)
        body.copyInto(withHeader, 20)
        val fp = ByteArray(8)
        testU16(fp, 0, 0x8028)
        testU16(fp, 2, 4)
        val crc = CRC32().apply { update(withHeader) }.value xor 0x5354554E
        testU32(fp, 4, if (corruptFingerprint) (crc xor 1L) else crc)
        return withHeader + fp
    }

    private fun buildTestStunError(tx: ByteArray, code: Int, reason: String): ByteArray {
        val reasonBytes = reason.toByteArray(StandardCharsets.UTF_8)
        val value = ByteArray(4 + reasonBytes.size)
        value[2] = (code / 100).toByte()
        value[3] = (code % 100).toByte()
        reasonBytes.copyInto(value, 4)
        val body = packAttrs(listOf(0x0009 to value))
        val headerAndBody = ByteArray(20 + body.size)
        testU16(headerAndBody, 0, 0x0111)
        testU16(headerAndBody, 2, body.size + 8)
        testU32(headerAndBody, 4, 0x2112A442L)
        tx.copyInto(headerAndBody, 8)
        body.copyInto(headerAndBody, 20)
        val fp = ByteArray(8)
        testU16(fp, 0, 0x8028)
        testU16(fp, 2, 4)
        testU32(fp, 4, (CRC32().apply { update(headerAndBody) }.value xor 0x5354554E))
        return headerAndBody + fp
    }

    private fun packAttrs(attrs: List<Pair<Int, ByteArray>>): ByteArray {
        val buffer = ByteBuffer.allocate(attrs.sumOf { 4 + ((it.second.size + 3) and -4) }).order(ByteOrder.BIG_ENDIAN)
        for ((type, value) in attrs) {
            buffer.putShort(type.toShort())
            buffer.putShort(value.size.toShort())
            buffer.put(value)
            val pad = (4 - (value.size % 4)) % 4
            repeat(pad) { buffer.put(0) }
        }
        return buffer.array()
    }

    private fun testU16(out: ByteArray, offset: Int, value: Int) {
        out[offset] = ((value ushr 8) and 0xFF).toByte()
        out[offset + 1] = (value and 0xFF).toByte()
    }

    private fun testU32(out: ByteArray, offset: Int, value: Long) {
        out[offset] = ((value ushr 24) and 0xFF).toByte()
        out[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        out[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        out[offset + 3] = (value and 0xFF).toByte()
    }

    private fun testU16At(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun testU32At(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)

    private fun testLastAttrOffset(bytes: ByteArray): Int {
        val end = 20 + testU16At(bytes, 2)
        return end - 8
    }

    private fun testFindAttr(bytes: ByteArray, wantedType: Int): ByteArray? {
        if (bytes.size < 20) return null
        val end = 20 + testU16At(bytes, 2)
        if (end != bytes.size) return null
        var offset = 20
        while (offset < end) {
            if (offset + 4 > end) return null
            val type = testU16At(bytes, offset)
            val length = testU16At(bytes, offset + 2)
            val next = offset + 4 + ((length + 3) and -4)
            if (next > end) return null
            if (type == wantedType) return bytes.copyOfRange(offset + 4, offset + 4 + length)
            offset = next
        }
        return null
    }
}
