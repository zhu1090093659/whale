@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.dsh.whale.core

import android.app.Application
import android.net.nsd.NsdServiceInfo
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private fun testCandidate(
    id: String,
    port: Int,
    tier: Int = 0,
    priority: Int = 0,
    origin: String = "ws://192.168.1.10:$port",
): RouteCandidate = RouteCandidate(
    origin = origin,
    tier = tier,
    priority = priority,
    candidateId = id,
)

class RouteBookTest {
    private val verified = RouteSuccessEvidence(helloOk = true, authPaired = true)

    @Test
    fun recentSuccessTtlEvidenceAndScope() {
        val book = RouteBook(jitter = { it })
        val now = 1_000L
        val c = testCandidate("lan-a", 21001)

        assertFalse(book.recordSuccess(c, "", "net", 20, verified, 1, now))
        assertFalse(book.recordSuccess(c, "host", "", 20, verified, 1, now))
        assertFalse(book.recordSuccess(c.copy(candidateType = CandidateType.RELAY, tier = 3, origin = "wss://relay.example.com:443"), "host", "net", 20, verified, 1, now))
        assertFalse(book.recordSuccess(c, "host", "net", 20, verified.copy(authPaired = false), 1, now))
        assertFalse(book.recordSuccess(c, "host", "net", 20, verified.copy(secureSessionRequired = true, secureSessionActive = false), 1, now))
        assertFalse(book.recordSuccess(c, "host", "net", -1, verified, 1, now))
        assertTrue(book.recordSuccess(c, "host", "net", 20, verified, 1, now))
        assertTrue(book.recordSuccess(testCandidate("other-net", 21002), "host", "other", 10, verified, 1, now + 1))

        assertEquals(listOf("lan-a"), book.recentSuccessEntries("host", "net", 1, now + RECENT_SUCCESS_TTL_MS - 1).map { it.candidateId })
        assertEquals(listOf("other-net"), book.recentSuccessEntries("host", "other", 1, now + RECENT_SUCCESS_TTL_MS - 1).map { it.candidateId })
        assertTrue(book.recentSuccessEntries("host", "net", 1, now + RECENT_SUCCESS_TTL_MS).isEmpty())
    }

    @Test
    fun recentSuccessCapacityEvictsOldestPerHostAndActiveCapIsEight() {
        val book = RouteBook(jitter = { it })
        for (i in 0 until RECENT_SUCCESS_MAX_PER_HOST + 6) {
            assertTrue(book.recordSuccess(testCandidate("cand$i", 22000 + i), "host", "net", 30, verified, 1, 100L + i))
        }

        val top = book.recentSuccessEntries("host", "net", 1, 1_000L)
        assertEquals(RECENT_SUCCESS_MAX_ACTIVE, top.size)
        assertEquals((69 downTo 62).map { "cand$it" }, top.map { it.candidateId })

        for (i in 6 until RECENT_SUCCESS_MAX_PER_HOST + 6) {
            repeat(RECENT_SUCCESS_FAILURE_THRESHOLD) {
                book.recordAddressFailure("cand$i", networkGeneration = 1, nowMs = 2_000L + i)
            }
        }
        assertTrue(book.recentSuccessEntries("host", "net", 1, 3_000L).isEmpty())
        book.recordProbeSuccess("cand0", rttMs = 20L, networkGeneration = 1L, nowMonotonicMs = 3_000L)
        assertTrue(book.recentSuccessEntries("host", "net", 1, 3_000L).isEmpty())
        book.recordProbeSuccess("cand6", rttMs = 20L, networkGeneration = 1L, nowMonotonicMs = 3_100L)
        assertEquals(listOf("cand6"), book.recentSuccessEntries("host", "net", 1, 3_000L).map { it.candidateId })

        val merged = book.mergeCandidates(
            structured = listOf(testCandidate("structured", 23999)),
            discovered = emptyList(),
            hostKey = "host",
            networkContextKey = "net",
            nowMs = 3_000L,
        )
        assertTrue(merged.none { it.candidateType == CandidateType.RELAY })
        assertTrue(merged.any { it.candidateId == "structured" })
    }

    @Test
    fun backoffResetsAcrossGenerationAndNetworkChangePreservesActive() {
        val book = RouteBook(backoffBaseMs = 1_000L, backoffMaxMs = 5_000L, jitter = { it })
        assertEquals(1_100L, book.recordAddressFailure("a", 1, 100L))
        assertEquals(2_200L, book.recordAddressFailure("a", 1, 200L))
        assertEquals(4_300L, book.recordAddressFailure("a", 1, 300L))
        assertEquals(3, book.healthOf("a")!!.consecutiveAddressFailures)

        assertEquals(1_400L, book.recordAddressFailure("a", 2, 400L))
        assertEquals(1, book.healthOf("a")!!.consecutiveAddressFailures)
        assertEquals(mapOf("a" to 1_400L), book.backoffUntilMap(1_000L))
        assertTrue(book.backoffUntilMap(1_400L).isEmpty())

        book.recordAddressFailure("keep", 2, 500L)
        book.onNetworkGenerationChanged(newNetworkGeneration = 3L, activeCandidateId = "keep")
        assertEquals(0L, book.healthOf("a")!!.backoffUntilMs)
        assertEquals(0, book.healthOf("a")!!.consecutiveAddressFailures)
        assertEquals(1, book.healthOf("keep")!!.consecutiveAddressFailures)

        book.recordProbeSuccess("keep", rttMs = 40L, networkGeneration = 3L, nowMonotonicMs = 600L)
        assertEquals(0, book.healthOf("keep")!!.consecutiveAddressFailures)
        assertEquals(0L, book.healthOf("keep")!!.backoffUntilMs)
        assertTrue(book.wasProbedOnNetwork("keep", 3L))
        assertFalse(book.wasProbedOnNetwork("keep", 2L))

        book.recordCredentialFailure("cred")
        assertEquals(setOf("cred"), book.credentialFailedIds())
        book.clearCredentialFailure("cred")
        assertTrue(book.credentialFailedIds().isEmpty())
    }

    @Test
    fun healthScoreAndEwmaReflectRttFreshnessAndFailures() {
        assertEquals(100.0, RouteBook.updateEwma(null, 100.0), 0.0001)
        assertEquals(120.0, RouteBook.updateEwma(100.0, 200.0), 0.0001)
        val perfect = RouteBook.computeHealthScore(40.0, 0, 10_000L, isActiveAndHealthy = true)
        assertEquals(1_000, perfect)
        assertEquals(0, RouteBook.computeHealthScore(null, 3, null, isActiveAndHealthy = false))
        assertTrue(RouteBook.computeHealthScore(80.0, 0, 10_000L, false) > RouteBook.computeHealthScore(350.0, 2, 60_000L, false))
    }
}

class RouteRacerTest {
    @Test
    fun budgetIsCappedAtFourInFlight() = runTest {
        val started = mutableListOf<String>()
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        val candidates = (0 until 8).map { testCandidate("c$it", 23000 + it) }
        val racer = RouteRacer(maxInFlight = 10, staggerMs = 0)
        val job = async {
            racer.race(candidates, networkGeneration = 1L) { candidate ->
                started.add(candidate.candidateId)
                val current = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, current) }
                try {
                    awaitCancellation()
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        runCurrent()
        assertEquals(RACE_MAX_IN_FLIGHT, started.size)
        assertEquals(RACE_MAX_IN_FLIGHT, maxActive.get())
        job.cancelAndJoin()
        runCurrent()
    }

    @Test
    fun staggerAndTierGraceDelayLowerTierAndNextWave() = runTest {
        val started = mutableListOf<String>()
        val t0a = testCandidate("t0a", 24001, tier = 0)
        val t0b = testCandidate("t0b", 24002, tier = 0)
        val t1 = testCandidate("t1", 24003, tier = 1)
        val racer = RouteRacer(maxInFlight = 4, staggerMs = 250, tierGraceMs = 1_000)
        val job = async {
            racer.race(listOf(t1, t0b, t0a), networkGeneration = 1L) { candidate ->
                started.add(candidate.candidateId)
                awaitCancellation()
            }
        }
        runCurrent()
        assertEquals(listOf("t0a"), started)
        advanceTimeBy(249)
        runCurrent()
        assertEquals(listOf("t0a"), started)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("t0a", "t0b"), started)
        advanceTimeBy(749)
        runCurrent()
        assertEquals(listOf("t0a", "t0b"), started)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("t0a", "t0b", "t1"), started)
        job.cancelAndJoin()
    }

    @Test
    fun singleWinnerReturnedAndOtherReadyDiscardedOnce() = runTest {
        val discarded = mutableListOf<String>()
        val winnerCandidate = testCandidate("winner", 25001, tier = 0, priority = 0)
        val runnerUpCandidate = testCandidate("runner-up", 25002, tier = 0, priority = 1)
        val racer = RouteRacer(maxInFlight = 2, staggerMs = 0)

        val result = racer.race(
            candidates = listOf(runnerUpCandidate, winnerCandidate),
            networkGeneration = 7L,
            onDiscard = { winner -> discarded.add(winner.candidate.candidateId) },
        ) { candidate ->
            if (candidate.candidateId == "winner") {
                RouteProbeResult.Ready(rttMs = 25L, payload = "w")
            } else {
                RouteProbeResult.Ready(rttMs = 5L, payload = "runner-up")
            }
        }

        assertTrue(result is RouteRaceResult.Won)
        result as RouteRaceResult.Won
        assertEquals("winner", result.winner.candidate.candidateId)
        assertEquals(7L, result.networkGeneration)
        assertEquals(7L, result.winner.networkGeneration)
        assertEquals(listOf("runner-up"), discarded)
    }

    @Test
    fun selectBestWinnerUsesTierPriorityPreferredThenHealth() {
        val lowTier = RaceWinner(testCandidate("low-tier", 26001, tier = 0, priority = 10), 50, null, 1, 10)
        val lowPriority = RaceWinner(testCandidate("prio", 26002, tier = 1, priority = 0), 50, null, 1, 500)
        assertEquals("low-tier", RouteRacer.selectBestWinner(listOf(lowPriority, lowTier))!!.candidate.candidateId)

        val a = RaceWinner(testCandidate("a", 26003, tier = 0, priority = 1), 50, null, 1, 100)
        val b = RaceWinner(testCandidate("b", 26004, tier = 0, priority = 1), 50, null, 1, 300)
        assertEquals("b", RouteRacer.selectBestWinner(listOf(a, b))!!.candidate.candidateId)
        assertEquals("a", RouteRacer.selectBestWinner(listOf(a, b), activeCandidateId = "a")!!.candidate.candidateId)
        assertEquals("a", RouteRacer.selectBestWinner(listOf(a, b), preferredCandidateId = "a")!!.candidate.candidateId)
    }

    @Test
    fun networkGenerationChangeCancelsInFlightAndBlocksStaleProbes() = runTest {
        val flow = MutableStateFlow(3L)
        val cancelled = AtomicInteger(0)
        val racer = RouteRacer(staggerMs = 0)
        val job = async {
            racer.race(
                candidates = listOf(testCandidate("g1", 27001), testCandidate("g2", 27002)),
                networkGeneration = 3L,
                networkGenerationFlow = flow,
            ) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.incrementAndGet()
                }
            }
        }
        runCurrent()
        flow.value = 4L
        advanceUntilIdle()
        val result = job.await()
        assertTrue(result is RouteRaceResult.Ended)
        result as RouteRaceResult.Ended
        assertEquals(RouteRaceEndReason.NETWORK_GENERATION_CHANGED, result.reason)
        assertEquals(3L, result.networkGeneration)
        assertEquals(2, cancelled.get())

        var staleCalls = 0
        val stale = RouteRacer(staggerMs = 0).race(
            candidates = listOf(testCandidate("stale", 27003)),
            networkGeneration = 5L,
            currentNetworkGeneration = { 6L },
        ) {
            staleCalls++
            RouteProbeResult.Ready(10L)
        }
        assertEquals(RouteRaceEndReason.NETWORK_GENERATION_CHANGED, (stale as RouteRaceResult.Ended).reason)
        assertEquals(0, staleCalls)
    }
}

class NetworkGenerationReducerTest {
    private val wifiA = NetworkSnapshotClassifier.classify(
        hasWifi = true,
        hasCellular = false,
        hasEthernet = false,
        defaultInterface = "wlan0",
        addressesWithPrefix = listOf("192.168.31.42" to 24, "127.0.0.1" to 8),
    )
    private val wifiB = NetworkSnapshotClassifier.classify(
        hasWifi = true,
        hasCellular = false,
        hasEthernet = false,
        defaultInterface = "wlan0",
        addressesWithPrefix = listOf("192.168.99.42" to 24),
    )

    @Test
    fun classifierFiltersLoopbackAndComputesLanContext() {
        assertEquals(NetworkEnvironmentKind.WIFI, wifiA.kind)
        assertEquals(setOf("192.168.31.0/24"), wifiA.subnetPrefixes)
        assertEquals(setOf("192.168.31.42"), wifiA.localAddresses)
        assertTrue(wifiA.lanContextAvailable)

        val cell = NetworkSnapshotClassifier.classify(
            hasWifi = false,
            hasCellular = true,
            hasEthernet = false,
            defaultInterface = "rmnet0",
            addressesWithPrefix = listOf("100.64.1.2" to 32),
        )
        assertEquals(NetworkEnvironmentKind.CELLULAR, cell.kind)
        assertFalse(cell.lanContextAvailable)

        val vpn = NetworkSnapshotClassifier.classify(
            hasWifi = false,
            hasCellular = false,
            hasEthernet = false,
            hasVpn = true,
            defaultInterface = "tun0",
            addressesWithPrefix = listOf("100.64.1.2" to 32),
        )
        assertEquals(NetworkEnvironmentKind.OTHER, vpn.kind)
        assertTrue(vpn.lanContextAvailable)
    }

    @Test
    fun baselineDebounceCoalescesAndAdvancesOnce() {
        val reducer = NetworkGenerationReducer(debounceMs = 300L)
        assertEquals(NetworkGenerationReducer.Effect.Schedule(300L), reducer.onSnapshot(wifiA, 0L))
        assertEquals(NetworkGenerationReducer.Effect.Schedule(300L), reducer.onSnapshot(wifiA, 100L))
        assertEquals(NetworkGenerationReducer.Effect.None, reducer.onTimer(299L))
        assertEquals(NetworkGenerationReducer.Effect.BaselineApplied(1L, wifiA), reducer.onTimer(300L))
        assertEquals(1L, reducer.generation)

        assertEquals(NetworkGenerationReducer.Effect.None, reducer.onSnapshot(wifiA.copy(networkHandle = 99L), 350L))
        assertEquals(NetworkGenerationReducer.Effect.Schedule(700L), reducer.onSnapshot(wifiB, 400L))
        assertEquals(NetworkGenerationReducer.Effect.Schedule(700L), reducer.onSnapshot(wifiB, 600L))
        assertEquals(NetworkGenerationReducer.Effect.None, reducer.onTimer(699L))
        val advanced = reducer.onTimer(700L)
        assertTrue(advanced is NetworkGenerationReducer.Effect.GenerationAdvanced)
        assertEquals(2L, reducer.generation)
        assertEquals(wifiB, reducer.current)
    }

    @Test
    fun revertToBaselineBeforeDeadlineCancelsTimer() {
        val reducer = NetworkGenerationReducer(debounceMs = 300L)
        reducer.onSnapshot(wifiA, 0L)
        reducer.onTimer(300L)
        assertEquals(NetworkGenerationReducer.Effect.Schedule(1_100L), reducer.onSnapshot(wifiB, 800L))
        assertEquals(NetworkGenerationReducer.Effect.CancelTimer, reducer.onSnapshot(wifiA, 900L))
        assertEquals(NetworkGenerationReducer.Effect.None, reducer.onTimer(1_100L))
        assertEquals(1L, reducer.generation)
        assertNull(reducer.pending)
        assertNull(reducer.deadlineMs)
    }
}

class NsdPureParsingTest {
    private val identity = encodeBase64Url(ByteArray(32) { (it + 1).toByte() })

    @Test
    fun txtHintParsesOnlyTrustedBoundedFields() {
        val good = NsdDiscovery.parseTxtHint(
            mapOf(
                "hostIdentity" to identity.toByteArray(StandardCharsets.UTF_8),
                "v" to "1.2.3".toByteArray(StandardCharsets.UTF_8),
                "token" to "secret".toByteArray(),
                "origin" to "ws://evil:1".toByteArray(),
            ),
        )
        assertEquals(identity, good.hostIdentityHint)
        assertEquals("1.2.3", good.versionHint)

        val badIdentity = NsdDiscovery.parseTxtHint(
            mapOf(
                "hostIdentity" to (identity + "=").toByteArray(),
                "v" to ByteArray(33) { 'a'.code.toByte() },
            ),
        )
        assertNull(badIdentity.hostIdentityHint)
        assertNull(badIdentity.versionHint)
        assertNull(NsdDiscovery.parseTxtHint(mapOf("hostIdentity" to byteArrayOf(0xff.toByte()))).hostIdentityHint)
    }

    @Test
    fun makeCandidateFiltersAddressesAndLoopbackPolicy() {
        assertTrue(NsdDiscovery.isExpectedServiceType("_whale-remote._tcp."))
        assertTrue(NsdDiscovery.isExpectedServiceType("_WHALE-REMOTE._TCP"))
        assertFalse(NsdDiscovery.isExpectedServiceType("_http._tcp."))
        assertFalse(NsdDiscovery.isExpectedServiceType(null))

        val pinned = identity
        val v4 = NsdDiscovery.makeCandidate("192.168.1.20", 8080, pinnedHostIdentity = pinned, txtHint = NsdTxtHint(pinned, "1"), networkGeneration = 4L, networkContextKey = "wifi")
        assertNotNull(v4)
        assertEquals("ws://192.168.1.20:8080", v4!!.originString)
        assertEquals(0, v4.candidate.tier)
        assertEquals(CandidateType.HOST, v4.candidate.candidateType)
        assertEquals(NSD_ORIGIN_SOURCE, v4.originSource)
        assertFalse(v4.isVerified)
        assertTrue(v4.matchesPinnedIdentityHint == true)
        assertEquals(4L, v4.networkGeneration)

        val v6 = NsdDiscovery.makeCandidate("fd00::1234", 8443, networkGeneration = 1L, networkContextKey = "ctx")
        assertNotNull(v6)
        assertTrue(v6!!.originString.startsWith("ws://") && v6.originString.contains("fd00::1234"))
        val mdns = NsdDiscovery.makeCandidate("Whale.local", 8080, networkGeneration = 1L, networkContextKey = "ctx")
        assertEquals("ws://whale.local:8080", mdns?.originString)

        assertNull(NsdDiscovery.makeCandidate("127.0.0.1", 8080, networkGeneration = 1L, networkContextKey = "ctx"))
        assertNotNull(NsdDiscovery.makeCandidate("127.0.0.1", 8080, allowLoopback = true, networkGeneration = 1L, networkContextKey = "ctx"))
        assertNull(NsdDiscovery.makeCandidate("0.0.0.0", 8080, networkGeneration = 1L, networkContextKey = "ctx"))
        assertNull(NsdDiscovery.makeCandidate("224.0.0.1", 8080, networkGeneration = 1L, networkContextKey = "ctx"))
        assertNull(NsdDiscovery.makeCandidate("8.8.8.8", 8080, networkGeneration = 1L, networkContextKey = "ctx"))
        assertNull(NsdDiscovery.makeCandidate("example.com", 8080, networkGeneration = 1L, networkContextKey = "ctx"))
        assertNull(NsdDiscovery.makeCandidate("fe80::1%wlan0", 8080, networkGeneration = 1L, networkContextKey = "ctx"))
        assertNull(NsdDiscovery.makeCandidate("192.168.1.20", 0, networkGeneration = 1L, networkContextKey = "ctx"))
        assertNull(NsdDiscovery.makeCandidate("192.168.1.20", 65_536, networkGeneration = 1L, networkContextKey = "ctx"))
    }
}

class RendezvousClientTest {
    private fun jsonStr(value: String): JsonElement = JsonPrimitive(value)
    private fun jsonNum(value: Long): JsonElement = JsonPrimitive(value)

    private fun b64(bytes: ByteArray): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun derToRawSignature(der: ByteArray): ByteArray {
        var pos = 0
        check(der[pos++].toInt() == 0x30)
        var seqLen = der[pos++].toInt() and 0xff
        if (seqLen and 0x80 != 0) {
            val count = seqLen and 0x7f
            seqLen = 0
            repeat(count) { seqLen = (seqLen shl 8) or (der[pos++].toInt() and 0xff) }
        }
        check(der[pos++].toInt() == 0x02)
        val rLen = der[pos++].toInt() and 0xff
        val r = der.copyOfRange(pos, pos + rLen)
        pos += rLen
        check(der[pos++].toInt() == 0x02)
        val sLen = der[pos++].toInt() and 0xff
        val s = der.copyOfRange(pos, pos + sLen)
        fun fixed32(value: ByteArray): ByteArray {
            val stripped = value.dropWhile { it == 0.toByte() }.toByteArray()
            return ByteArray(32 - stripped.size) + stripped
        }
        return fixed32(r) + fixed32(s)
    }

    private fun makeSignedBundle(nowMs: Long): Triple<JsonObject, String, ByteArray> {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair = generator.generateKeyPair()
        val spki = keyPair.public.encoded
        val identity = b64(MessageDigest.getInstance("SHA-256").digest(spki))
        val unsigned = JsonObject(
            mapOf(
                "version" to jsonNum(1),
                "hostIdentity" to jsonStr(identity),
                "hostPublicKey" to jsonStr(b64(spki)),
                "bootId" to jsonStr(b64(ByteArray(16) { 7 })),
                "nonce" to jsonStr(b64(ByteArray(16) { 9 })),
                "generation" to jsonNum(1),
                "issuedAt" to jsonNum(nowMs),
                "expiresAt" to jsonNum(nowMs + 60_000L),
                "capabilities" to JsonArray(listOf(jsonStr("transport.p2p.v1"))),
                "candidates" to JsonArray(
                    listOf(
                        JsonObject(
                            mapOf(
                                "candidateId" to jsonStr("signed-lan"),
                                "candidateType" to jsonStr("host"),
                                "addressFamily" to jsonStr("ipv4"),
                                "transport" to jsonStr("tcp"),
                                "carrier" to jsonStr("websocket"),
                                "tcpMode" to jsonStr("passive"),
                                "tier" to jsonNum(0),
                                "origin" to jsonStr("ws://192.168.1.50:8080"),
                                "expiresAt" to jsonNum(nowMs + 60_000L),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(RendezvousBundleVerifier.SIGNING_DOMAIN_PREFIX.toByteArray(StandardCharsets.US_ASCII))
        signer.update(RendezvousBundleVerifier.unsignedJcs(unsigned))
        val sigRaw = derToRawSignature(signer.sign())
        return Triple(JsonObject(unsigned + ("sig" to jsonStr(b64(sigRaw)))), identity, spki)
    }

    @Test
    fun baseUrlAndTokenValidationEnforced() {
        val keyPairGen = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val identity = b64(MessageDigest.getInstance("SHA-256").digest(keyPairGen.generateKeyPair().public.encoded))
        assertNotNull(RendezvousClient("https://relay.example.com", identity))
        assertNotNull(RendezvousClient("http://127.0.0.1:18080/", identity))
        assertThrows(IllegalArgumentException::class.java) { RendezvousClient("http://relay.example.com", identity) }
        assertThrows(IllegalArgumentException::class.java) { RendezvousClient("https://relay.example.com/sub", identity) }
        assertThrows(IllegalArgumentException::class.java) { RendezvousClient("https://relay.example.com?x=1", identity) }
        assertThrows(IllegalArgumentException::class.java) { RendezvousClient("https://user:pass@relay.example.com", identity) }
        assertThrows(IllegalArgumentException::class.java) { RendezvousClient("https://relay.example.com", "short") }

        val token = b64(ByteArray(32) { (it + 3).toByte() })
        assertTrue(ReadTokenCredential.isValidTokenFormat(token))
        assertFalse(ReadTokenCredential.isValidTokenFormat("short"))
        assertFalse(ReadTokenCredential.isValidTokenFormat(token + "="))
        val now = 1_000_000L
        val credential = ReadTokenCredential.fromEncryptedRpcPayload(
            JsonObject(
                mapOf(
                    "version" to jsonNum(1),
                    "hostIdentity" to jsonStr(identity),
                    "readToken" to jsonStr(token),
                    "readTokenExpiresAt" to jsonNum(now + 120_000L),
                ),
            ),
            identity,
            now,
        )
        assertNotNull(credential)
        assertTrue(credential!!.isUsableAt(now))
        assertFalse(credential.isUsableAt(now + 70_000L))
        assertNull(ReadTokenCredential.fromEncryptedRpcPayload(JsonObject(mapOf("version" to jsonNum(1), "hostIdentity" to jsonStr("other"), "readToken" to jsonStr(token), "readTokenExpiresAt" to jsonNum(now + 120_000L))), identity, now))
    }

    @Test
    fun mockWebServerSignedFetchBearerTokenThrottleAndTamperCheck() = runBlocking {
        val now = 1_700_000_000_000L
        val (bundle, identity, _) = makeSignedBundle(now)
        val token = b64(ByteArray(32) { (it + 11).toByte() })
        val server = MockWebServer()
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                val responseBody = JsonObject(
                    mapOf(
                        "bundle" to bundle,
                        "observed" to JsonObject(mapOf("ip" to jsonStr("203.0.113.9"), "port" to jsonNum(51_234))),
                    ),
                ).toString()
                server.enqueue(MockResponse().setResponseCode(200).setBody(responseBody))
                val client = RendezvousClient(
                    baseUrl = "http://127.0.0.1:${server.port}/",
                hostIdentity = identity,
                okHttpClient = OkHttpClient(),
                clock = { now },
                minGetIntervalMs = 5_000L,
            )
            val result = client.fetchBundle(token)
            assertTrue("expected Applied, got $result", result is RendezvousFetchResult.Applied)
            result as RendezvousFetchResult.Applied
            assertEquals(identity, result.bundle.hostIdentity)
            assertEquals(listOf("signed-lan"), result.bundle.candidates.map { it.candidateId })
            assertEquals(identity, result.bundle.candidates.single().hostIdentity)
            assertEquals("structured", result.bundle.candidates.single().source)
            assertEquals(ObservedSource("203.0.113.9", 51_234), result.observed)
            assertTrue(result.applyResult is BundleApplyResult.NewGeneration)

            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/rendezvous/v1/bundles/$identity", recorded.path)
            assertEquals("Bearer $token", recorded.getHeader("Authorization"))
            assertNull(recorded.requestUrl?.query)

            val throttled = client.fetchBundle(token)
            assertTrue(throttled is RendezvousFetchResult.Throttled)
            assertEquals(1, server.requestCount)

            val tamperedBundle = JsonObject(bundle.toMutableMap().apply {
                put("generation", jsonNum(2))
            })
            val tamperedBody = JsonObject(mapOf("bundle" to tamperedBundle)).toString().toByteArray(StandardCharsets.UTF_8)
            val error = assertThrows(RendezvousValidationException::class.java) {
                RendezvousBundleVerifier.parseFetchResponse(tamperedBody, identity, now)
            }
            assertEquals("bad-signature", error.code)

            val expiredBody = JsonObject(mapOf("bundle" to bundle)).toString().toByteArray(StandardCharsets.UTF_8)
            val expired = assertThrows(RendezvousValidationException::class.java) {
                RendezvousBundleVerifier.parseFetchResponse(expiredBody, identity, now + 60_000L)
            }
            assertEquals("bundle-expired", expired.code)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun mockWebServerAuthRateLimitAndRedirectStatuses() = runBlocking {
        val (_, identity, _) = makeSignedBundle(1_700_000_000_000L)
        val token = b64(ByteArray(32) { (it + 21).toByte() })
        val server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        try {
            server.enqueue(MockResponse().setResponseCode(401).setBody("{\"error\":\"invalid_token\"}"))
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "3").setBody("{\"error\":\"rate-limited\"}"))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://other.example/").setBody("{}"))
            val client = RendezvousClient("http://127.0.0.1:${server.port}/", identity, clock = { 1_700_000_000_000L })

            assertEquals(RendezvousFetchResult.AuthFailed(401, "invalid_token"), client.fetchBundle(token))
            assertEquals(RendezvousFetchResult.RateLimited(3_000L, "rate-limited"), client.fetchBundle(token, forceRefresh = true))
            assertEquals(RendezvousFetchResult.RedirectRejected(302), client.fetchBundle(token, forceRefresh = true))
            assertEquals(3, server.requestCount)

            val invalid = client.fetchBundle("bad-token")
            assertEquals(RendezvousFetchResult.InvalidPayload("invalid-read-token"), invalid)
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}

private class FakeNsdBackend : NsdServiceBackend {
    var discoveryCallback: NsdServiceBackend.DiscoveryCallback? = null
    var stoppedCount = 0
    val resolveOrder = mutableListOf<String?>()
    private val pending = ArrayDeque<Pair<NsdServiceInfo, NsdServiceBackend.ResolveCallback>>()
    var active = 0
        private set
    var maxActive = 0
        private set

    override fun startDiscovery(serviceType: String, callback: NsdServiceBackend.DiscoveryCallback): Boolean {
        discoveryCallback = callback
        return true
    }

    override fun stopDiscovery(callback: NsdServiceBackend.DiscoveryCallback) {
        stoppedCount++
        if (discoveryCallback === callback) discoveryCallback = null
    }

    override fun resolve(info: NsdServiceInfo, callback: NsdServiceBackend.ResolveCallback) {
        resolveOrder.add(info.serviceName)
        pending.addLast(info to callback)
        active++
        if (active > maxActive) maxActive = active
    }

    fun completeNextResolved(host: String, port: Int) {
        val (requested, callback) = pending.removeFirst()
        active--
        val resolved = NsdServiceInfo().apply {
            serviceName = requested.serviceName
            serviceType = requested.serviceType
            setHost(InetAddress.getByName(host))
            setPort(port)
        }
        callback.onResolved(resolved)
    }

    fun completeNextFailed(errorCode: Int = 1) {
        val (requested, callback) = pending.removeFirst()
        active--
        callback.onFailed(requested, errorCode)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NsdSerialResolveFakeTest {
    @Test
    fun resolvesSeriallyRetriesOnceAndPublishesUntrustedHints() = runTest {
        val backend = FakeNsdBackend()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val updates = mutableListOf<List<NsdDiscoveredCandidate>>()
        val discovery = NsdDiscovery(
            backend = backend,
            scope = scope,
            pinnedHostIdentity = null,
            networkGeneration = 2L,
            networkContextKey = "wifi-net",
            resolveTimeoutMs = 2_000L,
            retryBackoffMs = 50L,
            onUpdate = { updates.add(it) },
        )
        try {
            assertTrue(discovery.start())
            assertTrue(discovery.isRunning)
            val callback = backend.discoveryCallback!!
            for (name in listOf("s1", "s2", "s3")) {
                val info = NsdServiceInfo().apply {
                    serviceName = name
                    serviceType = NsdDiscovery.SERVICE_TYPE
                    setPort(8080)
                }
                callback.onServiceFound(info)
            }
            assertEquals(3, discovery.pendingResolveCount)
            runCurrent()
            assertEquals(listOf("s1"), backend.resolveOrder)
            assertEquals(1, discovery.inFlightResolveCount)
            assertEquals(2, discovery.pendingResolveCount)

            backend.completeNextResolved("192.168.1.11", 8080)
            runCurrent()
            assertEquals(listOf("s1", "s2"), backend.resolveOrder)
            assertEquals(listOf("ws://192.168.1.11:8080"), discovery.currentCandidates.map { it.originString })

            backend.completeNextFailed()
            runCurrent()
            assertEquals(listOf("s1", "s2"), backend.resolveOrder)
            advanceTimeBy(50L)
            runCurrent()
            assertEquals(listOf("s1", "s2", "s2"), backend.resolveOrder)

            backend.completeNextResolved("192.168.1.12", 8080)
            runCurrent()
            assertEquals(listOf("s1", "s2", "s2", "s3"), backend.resolveOrder)

            backend.completeNextResolved("192.168.1.13", 8080)
            runCurrent()
            assertEquals(1, backend.maxActive)
            assertEquals(0, discovery.inFlightResolveCount)
            assertEquals(0, discovery.pendingResolveCount)
            assertEquals(
                setOf("ws://192.168.1.11:8080", "ws://192.168.1.12:8080", "ws://192.168.1.13:8080"),
                discovery.currentCandidates.map { it.originString }.toSet(),
            )
            assertTrue(discovery.currentCandidates.all { !it.isVerified && it.networkGeneration == 2L && it.networkContextKey == "wifi-net" })
            assertTrue(updates.isNotEmpty())
        } finally {
            discovery.stop()
            scope.cancel()
        }
        assertFalse(discovery.isRunning)
        assertTrue(backend.stoppedCount >= 1)
    }
}
