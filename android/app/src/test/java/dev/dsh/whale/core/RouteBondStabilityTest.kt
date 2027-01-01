package dev.dsh.whale.core

import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import dev.dsh.whale.security.SecureSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteBondStabilityTest {
    private val keyBytes = ByteArray(32) { 7 }
    private val keySpec = SecretKeySpec(keyBytes, "HmacSHA256")
    private val offer = buildJsonObject {
        put("key", Base64.getUrlEncoder().withoutPadding().encodeToString(keyBytes))
    }

    private fun hostPacket(kind: String, n: Long, body: String = ""): String {
        val signer = Mac.getInstance("HmacSHA256").apply { init(keySpec) }
        val tag = Base64.getUrlEncoder().withoutPadding().encodeToString(signer.doFinal("H.$kind.$n.$body".toByteArray()))
        return "W1.$kind.$n.$tag.$body"
    }

    private fun pingIdOf(raw: String): Long = raw.split('.', limit = 5)[2].toLong()

    private suspend fun waitUntil(timeoutMs: Long = 2_000L, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            delay(10)
        }
        assertTrue("condition not met within ${timeoutMs}ms", predicate())
    }

    @Test fun verifiedInboundW1RefreshesActivityWhileForgedFrameDoesNot() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val activityCount = AtomicInteger()
        val lastPrimaryPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw ->
                if (raw.startsWith("W1.p.")) lastPrimaryPing.set(pingIdOf(raw))
                true
            },
            deliver = {}, fail = {}, report = { _, _ -> },
            onActivity = { activityCount.incrementAndGet() },
        )
        try {
            bond.start()
            waitUntil { lastPrimaryPing.get() > 0L }
            bond.primaryReceive("W1.r.${lastPrimaryPing.get()}.${"A".repeat(43)}.")
            delay(80)
            assertEquals(0, activityCount.get())
            bond.primaryReceive(hostPacket("r", lastPrimaryPing.get()))
            waitUntil { activityCount.get() >= 1 }
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun directUdpBeatsSlightlyFasterPrimaryAndSplitsLargeFramesWhenReliableExists() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val primarySends = mutableListOf<String>()
        val udpSends = mutableListOf<String>()
        val lastPrimaryPing = java.util.concurrent.atomic.AtomicLong()
        val lastUdpPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw ->
                if (raw.startsWith("W1.p.")) lastPrimaryPing.set(pingIdOf(raw))
                if (raw.startsWith("W1.d.")) synchronized(primarySends) { primarySends.add(raw) }
                true
            },
            deliver = {}, fail = {}, report = { _, _ -> },
        )
        val udpLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = true) { raw ->
            if (raw.startsWith("W1.p.")) lastUdpPing.set(pingIdOf(raw))
            if (raw.startsWith("W1.d.")) synchronized(udpSends) { udpSends.add(raw) }
            true
        }
        try {
            bond.start()
            waitUntil { lastPrimaryPing.get() > 0L }
            bond.receive(BondLane("primary", send = { true }), hostPacket("r", 9999)) // ignored
            bond.primaryReceive(hostPacket("r", lastPrimaryPing.get()))
            bond.up(udpLane)
            waitUntil { lastUdpPing.get() > 0L }
            delay(20)
            bond.receive(udpLane, hostPacket("r", lastUdpPing.get()))
            waitUntil { bond.warm && bond.hasRecentDirectActivity() }

            // Small frame prefers LAN UDP even with similar/slightly higher RTT.
            assertTrue(bond.send("{\"small\":true}"))
            waitUntil { synchronized(udpSends) { udpSends.size == 1 } }
            assertEquals(0, synchronized(primarySends) { primarySends.size })

            // Frame > 12 KiB routes over healthy reliable primary instead of heavy UDP fragmentation.
            val largePayload = "{\"big\":\"" + "x".repeat(13_000) + "\"}"
            assertTrue(bond.send(largePayload))
            waitUntil { synchronized(primarySends) { primarySends.size == 1 } }
            assertEquals(1, synchronized(udpSends) { udpSends.size })
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun lostUdpDeliveryFallsBackToPrimaryWithoutEndingTheSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val primarySends = mutableListOf<String>()
        val udpSends = mutableListOf<String>()
        val failed = AtomicBoolean(false)
        val lastPrimaryPing = java.util.concurrent.atomic.AtomicLong()
        val lastUdpPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw ->
                if (raw.startsWith("W1.p.")) lastPrimaryPing.set(pingIdOf(raw))
                if (raw.startsWith("W1.d.")) synchronized(primarySends) { primarySends.add(raw) }
                true
            },
            deliver = {}, fail = { failed.set(true) }, report = { _, _ -> },
            waitingTimeoutMs = 500L,
        )
        val udpLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = true) { raw ->
            if (raw.startsWith("W1.p.")) lastUdpPing.set(pingIdOf(raw))
            if (raw.startsWith("W1.d.")) synchronized(udpSends) { udpSends.add(raw) }
            true
        }
        try {
            bond.start()
            waitUntil { lastPrimaryPing.get() > 0L }
            bond.primaryReceive(hostPacket("r", lastPrimaryPing.get()))
            bond.up(udpLane)
            waitUntil { lastUdpPing.get() > 0L }
            bond.receive(udpLane, hostPacket("r", lastUdpPing.get()))
            waitUntil { bond.warm && bond.hasRecentDirectActivity() }

            assertTrue(bond.send("{\"preset\":true}"))
            waitUntil { synchronized(udpSends) { udpSends.isNotEmpty() } }
            // Drop the UDP copy. The same sealed W1 packet must move to live primary.
            waitUntil { synchronized(primarySends) { primarySends.isNotEmpty() } }
            val sent = synchronized(primarySends) { primarySends.first() }
            val sequence = sent.split('.', limit = 5)[2].toLong()
            // Acknowledge only after the original UDP deadline: primary earned a fresh one.
            delay(300)
            assertFalse("direct loss must not end the primary session", failed.get())
            bond.primaryReceive(hostPacket("a", sequence))
            delay(80)
            assertFalse(failed.get())
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun delayedReceiptOnPrimaryKeepsSessionAndRetriesSamePacket() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val sends = CopyOnWriteArrayList<String>()
        val failed = AtomicBoolean(false)
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw -> sends.add(raw); true },
            deliver = {}, fail = { failed.set(true) }, report = { _, _ -> },
            waitingTimeoutMs = 150L,
        )
        try {
            bond.start()
            assertTrue(bond.send("{\"preset\":true}"))
            waitUntil { sends.any { it.startsWith("W1.d.") } }
            val first = sends.first { it.startsWith("W1.d.") }
            val sequence = first.split('.', limit = 5)[2].toLong()
            // A large ordered frame can delay the receipt far beyond this test's window.
            waitUntil(timeoutMs = 2_500L) { sends.count { it.startsWith("W1.d.") } >= 2 }
            assertFalse("a delayed receipt must not end the live primary session", failed.get())
            val retries = sends.filter { it.startsWith("W1.d.") }
            assertEquals("retries must not re-seal the RPC", 1, retries.toSet().size)
            bond.primaryReceive(hostPacket("a", sequence))
            delay(100)
            assertFalse(failed.get())
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun lanUdpConfirmationRetiresRedundantWanUdpLane() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val wanRetired = AtomicBoolean(false)
        val wanPing = java.util.concurrent.atomic.AtomicLong()
        val lanPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { true }, deliver = {}, fail = {}, report = { _, _ -> },
        )
        val wanLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = false,
            retire = { wanRetired.set(true) }) { raw ->
            if (raw.startsWith("W1.p.")) wanPing.set(pingIdOf(raw))
            true
        }
        val lanLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = true) { raw ->
            if (raw.startsWith("W1.p.")) lanPing.set(pingIdOf(raw))
            true
        }
        try {
            bond.start()
            bond.up(wanLane)
            waitUntil { wanPing.get() > 0L }
            bond.receive(wanLane, hostPacket("r", wanPing.get()))
            bond.up(lanLane)
            waitUntil { lanPing.get() > 0L }
            bond.receive(lanLane, hostPacket("r", lanPing.get()))
            waitUntil { wanRetired.get() }
            assertTrue(wanRetired.get())
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun burstOver512InboundFramesNeverDropsControlOrDisconnects() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val delivered = AtomicInteger()
        val failed = AtomicBoolean(false)
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { true },
            deliver = { delivered.incrementAndGet() },
            fail = { failed.set(true) },
            report = { _, _ -> },
        )
        try {
            bond.start()
            for (seq in 1L..600L) {
                bond.primaryReceive(hostPacket("d", seq, "{\"seq\":$seq}"))
            }
            waitUntil(timeoutMs = 3_000L) { delivered.get() == 600 }
            assertEquals(false, failed.get())
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun udpCongestionControlGrowsOnAckSplitsToReliableAndNeverBlocksWhenAlone() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val primarySends = mutableListOf<String>()
        val udpSends = mutableListOf<String>()
        val diagnostics = java.util.concurrent.CopyOnWriteArrayList<DirectDiagnostic>()
        val lastPrimaryPing = java.util.concurrent.atomic.AtomicLong()
        val lastUdpPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw ->
                if (raw.startsWith("W1.p.")) lastPrimaryPing.set(pingIdOf(raw))
                if (raw.startsWith("W1.d.")) synchronized(primarySends) { primarySends.add(raw) }
                true
            },
            deliver = {}, fail = {}, report = { _, _ -> },
            onDiagnostic = { diagnostics.add(it) },
        )
        val udpLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = true) { raw ->
            if (raw.startsWith("W1.p.")) lastUdpPing.set(pingIdOf(raw))
            if (raw.startsWith("W1.d.")) synchronized(udpSends) { udpSends.add(raw) }
            true
        }
        try {
            bond.start()
            waitUntil { lastPrimaryPing.get() > 0L }
            bond.primaryReceive(hostPacket("r", lastPrimaryPing.get()))
            bond.up(udpLane)
            waitUntil { lastUdpPing.get() > 0L }
            bond.receive(udpLane, hostPacket("r", lastUdpPing.get()))
            waitUntil { bond.warm }

            // Repeated forged UDP frames report AUTH_REJECTED even after the lane is warm.
            repeat(3) { bond.receive(udpLane, "W1.r.1.${"A".repeat(43)}.") }
            waitUntil { diagnostics.any { it.code == DirectStatusCode.AUTH_REJECTED } }

            // Send enough small frames to exceed the initial 24 KiB cwnd.
            val payload = "{\"m\":\"" + "a".repeat(9_000) + "\"}"
            repeat(4) { assertTrue(bond.send(payload)) }
            bond.flushForTest()
            waitUntil { synchronized(primarySends) { primarySends.isNotEmpty() } }
            assertTrue(diagnostics.any { it.code == DirectStatusCode.UDP_CONGESTED })

            // Acking a UDP frame reduces inflight and grows cwnd and emits UDP_ACTIVE.
            val cwndBefore = udpLane.cwndBytes
            val firstUdpSeq = synchronized(udpSends) { udpSends.first() }.split('.', limit = 5)[2].toLong()
            bond.receive(udpLane, hostPacket("a", firstUdpSeq))
            bond.flushForTest()
            assertTrue(udpLane.cwndBytes > cwndBefore)
            assertTrue(diagnostics.any { it.code == DirectStatusCode.UDP_ACTIVE })

            // When only UDP remains, congestion never blocks sends.
            assertTrue(bond.primaryLost())
            bond.flushForTest()
            val udpCountBefore = synchronized(udpSends) { udpSends.size }
            assertTrue(bond.send(payload))
            bond.flushForTest()
            assertTrue(synchronized(udpSends) { udpSends.size > udpCountBefore })
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun reliableSignalingPathSurvivesPrimaryLossWhenRegionLaneIsHealthy() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val lastPrimaryPing = java.util.concurrent.atomic.AtomicLong()
        val lastRegionPing = java.util.concurrent.atomic.AtomicLong()
        val lastUdpPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw ->
                if (raw.startsWith("W1.p.")) lastPrimaryPing.set(pingIdOf(raw))
                true
            },
            deliver = {}, fail = {}, report = { _, _ -> },
        )
        val udpLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = false) { raw ->
            if (raw.startsWith("W1.p.")) lastUdpPing.set(pingIdOf(raw))
            true
        }
        val regionLane = BondLane(kind = "region") { raw ->
            if (raw.startsWith("W1.p.")) lastRegionPing.set(pingIdOf(raw))
            true
        }
        try {
            bond.start()
            waitUntil { lastPrimaryPing.get() > 0L }
            bond.primaryReceive(hostPacket("r", lastPrimaryPing.get()))
            bond.up(udpLane)
            waitUntil { lastUdpPing.get() > 0L }
            bond.receive(udpLane, hostPacket("r", lastUdpPing.get()))
            waitUntil { bond.warm }

            // Only UDP remains after primary drops -> no reliable signaling path.
            assertTrue(bond.primaryLost())
            bond.flushForTest()
            assertEquals(false, bond.hasReliableSignalingPath())
            assertEquals(false, bond.reliableSignalingReady)

            // Bringing up a healthy region lane restores reliable signaling even while detached.
            bond.up(regionLane)
            waitUntil { lastRegionPing.get() > 0L }
            bond.receive(regionLane, hostPacket("r", lastRegionPing.get()))
            bond.flushForTest()
            assertEquals(true, bond.hasReliableSignalingPath())
            assertEquals(true, bond.reliableSignalingReady)
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun failureReasonReportedWhenNoLiveLaneRemains() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val reasons = CopyOnWriteArrayList<String>()
        val lastPrimaryPing = java.util.concurrent.atomic.AtomicLong()
        val lastUdpPing = java.util.concurrent.atomic.AtomicLong()
        val bond = RouteBond(
            parent = scope, offer = offer, context = null, localTest = true,
            standby = false, directDialer = null,
            primarySend = { raw ->
                if (raw.startsWith("W1.p.")) lastPrimaryPing.set(pingIdOf(raw))
                true
            },
            deliver = {}, fail = {}, report = { _, _ -> },
            onFailureReason = { reasons.add(it) },
        )
        val udpLane = BondLane(kind = "udp", datagramLimit = AUTO_PACKET_LIMIT, lan = false) { raw ->
            if (raw.startsWith("W1.p.")) lastUdpPing.set(pingIdOf(raw))
            true
        }
        try {
            bond.start()
            waitUntil { lastPrimaryPing.get() > 0L }
            bond.primaryReceive(hostPacket("r", lastPrimaryPing.get()))
            bond.up(udpLane)
            waitUntil { lastUdpPing.get() > 0L }
            bond.receive(udpLane, hostPacket("r", lastUdpPing.get()))
            waitUntil { bond.warm }

            assertTrue(bond.primaryLost())
            bond.down(udpLane)
            waitUntil { reasons.contains("no-live-lane") }
        } finally {
            bond.close()
            scope.cancel()
        }
    }

    @Test fun hasAlternatePathsRejectsEmptyOfferAndAcceptsAutoLan() {
        val emptyOffer = buildJsonObject {
            put("key", Base64.getUrlEncoder().withoutPadding().encodeToString(keyBytes))
            put("edges", JsonArray(emptyList()))
            put("auto", "off")
        }
        assertFalse(RouteBond.hasAlternatePaths(emptyOffer, localTest = true, standby = false, directDialer = null, allowAuto = true))

        val autoOffer = buildJsonObject {
            put("key", Base64.getUrlEncoder().withoutPadding().encodeToString(keyBytes))
            put("edges", JsonArray(emptyList()))
            put("auto", "lan")
        }
        assertTrue(RouteBond.hasAlternatePaths(autoOffer, localTest = true, standby = false, directDialer = null, allowAuto = true))
        assertFalse(RouteBond.hasAlternatePaths(autoOffer, localTest = true, standby = true, directDialer = null, allowAuto = true))
        assertFalse(RouteBond.hasAlternatePaths(autoOffer, localTest = true, standby = false, directDialer = null, allowAuto = false))
    }

    private fun signedEmptyBundle(): JsonObject {
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val priv: PrivateKey = pair.private
        val pub: PublicKey = pair.public
        val spki = pub.encoded
        val identity = SecureSession.base64UrlEncode(MessageDigest.getInstance("SHA-256").digest(spki))
        val nowMs = System.currentTimeMillis()
        val unsigned = buildJsonObject {
            put("version", 1)
            put("hostIdentity", identity)
            put("hostPublicKey", SecureSession.base64UrlEncode(spki))
            put("bootId", SecureSession.base64UrlEncode(ByteArray(16) { 1 }))
            put("generation", 1L)
            put("nonce", SecureSession.base64UrlEncode(ByteArray(16) { 2 }))
            put("issuedAt", nowMs)
            put("expiresAt", nowMs + 60_000L)
            put("capabilities", JsonArray(listOf(JsonPrimitive(ProtocolV1.Capability.TRANSPORT_P2P))))
            put("candidates", JsonArray(emptyList()))
        }
        val prefix = RendezvousBundleVerifier.SIGNING_DOMAIN_PREFIX.toByteArray(StandardCharsets.US_ASCII)
        val sig = SecureSession.signRawEs256(priv, prefix + RendezvousBundleVerifier.unsignedJcs(unsigned))
        return JsonObject(unsigned + ("sig" to JsonPrimitive(SecureSession.base64UrlEncode(sig))))
    }

    private fun runAeadBondServerTest(
        autoMode: String,
        bondReplyDelayMs: Long,
        sendEarlyPing: Boolean,
        expectedBondRequests: Int,
        verifyEarlyPong: Boolean,
    ) = runBlocking {
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        val origin = "ws://127.0.0.1:${server.port}"
        val deviceToken = "device-token-bond-test"
        val secret = AeadCrypto.sha256Hex(deviceToken)
        val bondKey = Base64.getUrlEncoder().withoutPadding().encodeToString(keyBytes)
        val bundle = signedEmptyBundle()
        val bondRequests = AtomicInteger(0)
        val sawEarlyPong = AtomicBoolean(false)
        val sawW1SessionList = AtomicBoolean(false)
        val closeCodes = CopyOnWriteArrayList<Int>()
        val serverError = AtomicReference<String?>(null)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun sealWire(sender: AeadSender, inner: String): String = buildJsonObject {
            put("t", "aead")
            put("d", AeadCrypto.base64UrlEncode(sender.sealText(inner)))
        }.toString()

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                private var keys: AeadKeyMaterial? = null
                private var serverSender: AeadSender? = null
                private var serverReceiver: AeadReceiver? = null
                private var bondActive = false

                private fun sendApp(ws: WebSocket, inner: String) {
                    val sealed = sealWire(serverSender!!, inner)
                    if (bondActive) ws.send(hostPacket("d", 1L, sealed)) else ws.send(sealed)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    try {
                        if (text.startsWith("W1.")) {
                            val fields = text.split('.', limit = 5)
                            if (fields.size != 5) throw AssertionError("bad W1 frame: $text")
                            val kind = fields[1]
                            val seq = fields[2].toLong()
                            val body = fields[4]
                            when (kind) {
                                "r" -> if (seq == 1L) sawEarlyPong.set(true)
                                "p" -> webSocket.send(hostPacket("r", seq))
                                "d" -> {
                                    webSocket.send(hostPacket("a", seq))
                                    val innerOuter = WireJson.parseToJsonElement(body) as JsonObject
                                    val opened = serverReceiver!!.open(AeadCrypto.base64UrlDecode(innerOuter.string("d")!!)!!)
                                    if (opened !is AeadReceiver.OpenResult.Opened) throw AssertionError("bad inner AEAD: $opened")
                                    val inner = WireJson.parseToJsonElement(String(opened.plaintext, Charsets.UTF_8)) as JsonObject
                                    if (inner.string("m") == ProtocolV1.Method.SESSION_LIST) {
                                        sawW1SessionList.set(true)
                                        val id = inner.long("id")!!
                                        val res = """{"t":"res","id":$id,"ok":true,"r":{"sessions":[]}}"""
                                        sendApp(webSocket, res)
                                    }
                                }
                            }
                            return
                        }
                        val outer = WireJson.parseToJsonElement(text) as JsonObject
                        when (outer.string("t")) {
                            "aead.hi" -> {
                                val clientEpk = AeadCrypto.base64UrlDecode(outer.string("epk")!!)!!
                                val clientNonce = AeadCrypto.base64UrlDecode(outer.string("n")!!)!!
                                val kp = AeadCrypto.generateKeyPair()
                                val pubR = AeadCrypto.publicKeyBytes(kp.public as ECPublicKey)
                                val nonceR = ByteArray(16) { (it + 3).toByte() }
                                val shared = AeadCrypto.sharedSecret(kp.private, clientEpk)
                                val k = AeadCrypto.deriveAeadKeys(shared, secret, clientEpk, pubR, clientNonce, nonceR)
                                keys = k
                                serverSender = AeadSender(k.s2cKey, AeadCrypto.DIRECTION_S2C, k.transcript)
                                serverReceiver = AeadReceiver(k.c2sKey, AeadCrypto.DIRECTION_C2S, k.transcript)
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
                                check(AeadCrypto.constantTimeEquals(ci, keys!!.confirmInitiator))
                            }
                            "aead" -> {
                                val opened = serverReceiver!!.open(AeadCrypto.base64UrlDecode(outer.string("d")!!)!!)
                                if (opened !is AeadReceiver.OpenResult.Opened) throw AssertionError("bad AEAD: $opened")
                                val inner = WireJson.parseToJsonElement(String(opened.plaintext, Charsets.UTF_8)) as JsonObject
                                val id = inner.long("id") ?: return
                                when (inner.string("m")) {
                                    ProtocolV1.Method.HELLO -> {
                                        val res = buildJsonObject {
                                            put("t", "res")
                                            put("id", id)
                                            put("ok", true)
                                            put(
                                                "r",
                                                buildJsonObject {
                                                    put("proto", 1)
                                                    put("minor", 23)
                                                    put("auth", "paired")
                                                    put(
                                                        "capabilities",
                                                        JsonArray(
                                                            listOf(
                                                                JsonPrimitive(ProtocolV1.Capability.TRANSPORT_P2P),
                                                                JsonPrimitive(ProtocolV1.Capability.TRANSPORT_ROUTES),
                                                                JsonPrimitive(ProtocolV1.Capability.TRANSPORT_BOND),
                                                                JsonPrimitive(ProtocolV1.Capability.AUTO_DIRECT),
                                                            ),
                                                        ),
                                                    )
                                                    put("transport", bundle)
                                                },
                                            )
                                        }.toString()
                                        sendApp(webSocket, res)
                                    }
                                    ProtocolV1.Method.TRANSPORT_BOND -> {
                                        bondRequests.incrementAndGet()
                                        Thread {
                                            if (bondReplyDelayMs > 0L) Thread.sleep(bondReplyDelayMs)
                                            val res = buildJsonObject {
                                                put("t", "res")
                                                put("id", id)
                                                put("ok", true)
                                                put(
                                                    "r",
                                                    buildJsonObject {
                                                        put("key", bondKey)
                                                        put("edges", JsonArray(emptyList()))
                                                        put("auto", autoMode)
                                                    },
                                                )
                                            }.toString()
                                            sendApp(webSocket, res)
                                            if (sendEarlyPing) {
                                                bondActive = true
                                                webSocket.send(hostPacket("p", 1L))
                                            }
                                        }.start()
                                    }
                                    ProtocolV1.Method.SESSION_LIST -> {
                                        val res = """{"t":"res","id":$id,"ok":true,"r":{"sessions":[]}}"""
                                        sendApp(webSocket, res)
                                    }
                                }
                            }
                        }
                    } catch (error: Throwable) {
                        serverError.compareAndSet(null, error.message ?: error.javaClass.simpleName)
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    closeCodes.add(code)
                    webSocket.close(code, reason)
                }
            }),
        )

        val relayCandidate = RouteCandidate(
            origin = origin,
            tier = 3,
            candidateType = CandidateType.RELAY,
            candidateId = "relay-bond-test",
            source = "legacy",
        )
        val client = BridgeClient(
            originProvider = { origin },
            tokenProvider = { deviceToken },
            log = EventLog(),
            scope = scope,
            candidateProvider = { listOf(relayCandidate) },
            allowLoopbackCandidates = true,
            lanContextAvailableProvider = { false },
            upgradeInitialDelayMillis = 50L,
            upgradeRetryDelayMillis = 120L,
            requestTimeoutMillis = 4_000L,
            credentialProvider = { null },
            secureMaterialProvider = { null },
        ).apply {
            isPublicAeadHostOverride = { true }
            loopbackStunPort = 3478
        }
        try {
            client.start()
            withTimeout(5_000L) { client.link.first { it is LinkState.Live } }
            val firstRoute = checkNotNull(client.route.value)
            delay(bondReplyDelayMs + 250L)
            val result = withTimeout(5_000L) { client.request(ProtocolV1.Method.SESSION_LIST) }
            assertEquals(JsonArray(emptyList()), result["sessions"])
            assertEquals(firstRoute.writerGeneration, client.currentWriterLease()?.writerGeneration)
            assertEquals("server error: ${serverError.get()}", null, serverError.get())
            assertTrue("unexpected close codes: $closeCodes", 1008 !in closeCodes)
            assertEquals(expectedBondRequests, bondRequests.get())
            if (verifyEarlyPong) {
                waitUntil { sawEarlyPong.get() }
                assertTrue("session.list should travel over W1", sawW1SessionList.get())
            } else {
                assertFalse("empty offer must not switch to W1", sawW1SessionList.get())
            }
        } finally {
            client.stop()
            scope.cancel()
            runCatching { server.shutdown() }
        }
    }

    @Test fun bridgeClientSingleFlightsTryBondAndBuffersEarlyW1Frames() {
        runAeadBondServerTest(
            autoMode = "lan",
            bondReplyDelayMs = 250L,
            sendEarlyPing = true,
            expectedBondRequests = 1,
            verifyEarlyPong = true,
        )
    }

    @Test fun bridgeClientSkipsRouteBondWhenHostHasNoAlternatePaths() {
        runAeadBondServerTest(
            autoMode = "off",
            bondReplyDelayMs = 0L,
            sendEarlyPing = false,
            expectedBondRequests = 1,
            verifyEarlyPong = false,
        )
    }
}
