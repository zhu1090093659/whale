package dev.dsh.whale.core

import dev.dsh.whale.security.DeviceIdentity
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class EncryptedRouteInteropTest {
    @Test fun samePairingMovesFromRelayToLanAndBackWithoutExposingCredentials() = runBlocking {
        exercise(false)
    }

    @Test fun punchedBusinessSurvivesLostNatAndRelayWithoutAnotherWriter() = runBlocking {
        assumeTrue(!System.getenv("WHALE_EDGE_TEST").isNullOrEmpty())
        repeat(4) { exercise(true) }
    }

    @Test fun hotRegionalStandbyKeepsTheLanWriterWhenWifiDisappears() = runBlocking {
        assumeTrue(!System.getenv("WHALE_EDGE_TEST").isNullOrEmpty())
        exercise(true, standby = true)
    }

    @Test fun simultaneousDialersCarryEncryptedBusinessUsingTheirOriginalPorts() = runBlocking {
        assumeTrue(!System.getenv("WHALE_EDGE_TEST").isNullOrEmpty())
        exercise(true, tcp = true)
    }

    @Test fun directQuicOnlyCarriesBusinessAfterRelayIsSevered() = runBlocking {
        assumeTrue(!System.getenv("WHALE_QUIC_TEST").isNullOrEmpty())
        for (protocol in listOf("whale-v1", "h3")) exercise(true, quic = protocol)
    }

    @Test fun automaticPairingPunchesWithoutConfiguredRelaysAndSurvivesRelayLoss() = runBlocking {
        exercise(bond = true, auto = AutoCase.CUT)
    }

    @Test fun automaticDirectLosesAckAndFallsBackWithoutRepeatingWrite() = runBlocking {
        exercise(bond = true, auto = AutoCase.DROP_ACK)
    }

    @Test fun automaticDisabledOnHostSkipsAllDiscovery() = runBlocking {
        exercise(bond = true, auto = AutoCase.OFF)
    }

    @Test fun automaticLanOnlySkipsExternalDiscovery() = runBlocking {
        exercise(bond = true, auto = AutoCase.LAN_ONLY)
    }

    @Test fun automaticWaitsForRoutePolicyBeforeProbing() = runBlocking {
        exercise(bond = true, auto = AutoCase.RESTRICTED)
    }

    @Test fun automaticRejectsWrongObserverAndTransactionThenRecoversOnNetworkChange() = runBlocking {
        exercise(bond = true, auto = AutoCase.ROAM)
    }

    @Test fun udpRepairsOneLossEachWayAndOutlivesTheRelayWithoutProbeReplies() = runBlocking {
        exercise(bond = true, auto = AutoCase.LOSS)
    }

    @Test fun expiredMappingIsReplacedOnTheSameNetworkAndWriter() = runBlocking {
        exercise(bond = true, auto = AutoCase.RENEW)
    }

    private enum class AutoCase { CUT, DROP_ACK, OFF, LAN_ONLY, RESTRICTED, ROAM, LOSS, RENEW }

    private suspend fun exercise(
        bond: Boolean, standby: Boolean = false, tcp: Boolean = false, quic: String? = null,
        auto: AutoCase? = null,
    ) {
        assumeTrue("Set WHALE_BRIDGE_DIR to run against dsh-remote-bridge", !System.getenv("WHALE_BRIDGE_DIR").isNullOrEmpty())
        val host = ProcessBuilder("node", "--experimental-transform-types", File("../tools/route-interop.mjs").absolutePath,
            if (auto != null) "--auto" else if (quic != null) "--quic" else if (bond) "--bond" else "--routes",
            if (tcp) "--tcp" else "--udp", auto?.name ?: "none")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val reader = host.inputStream.bufferedReader()
        val writer = host.outputStream.bufferedWriter()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        var active: BridgeClient? = null
        try {
            val (port, qr, observer) = checkNotNull(reader.readLine()) { "bridge fixture failed" }.split(" ")
            val ticket = checkNotNull(BootstrapToken.parse(qr))
            val bootstrap = ticket.token
            val onWifi = AtomicBoolean(true)
            val publicOnly = auto == AutoCase.CUT || auto == AutoCase.ROAM
            val routes = RouteSelection.legacyCandidates(ticket.directOrigins, ticket.relayOrigin, ticket.origin)
            val expected = if (publicOnly) listOf(3) else listOf(0, 3)
            assertEquals(expected, ticket.candidates.map { it.tier })
            assertEquals(expected, routes.map { it.tier })
            val http = BridgeClient.defaultHttpClient().newBuilder().addInterceptor { chain ->
                val request = chain.request()
                check(request.url.query == null && request.header("Authorization") == null)
                val kind = when (request.url.host) {
                    "relay.test", "8957f5eb13560cdc.dsh-market.com" -> "relay"
                    "192.168.20.5" -> "lan"
                    "2001:db8::7" -> "wan"
                    else -> error("unexpected endpoint")
                }
                chain.proceed(request.newBuilder().url("http://127.0.0.1:$port${request.url.encodedPath}")
                    .header("X-Test-Route", kind).build())
            }.build()
            fun client(token: String?) = BridgeClient(
                originProvider = { checkNotNull(ticket.origin) }, tokenProvider = { token }, log = EventLog(), scope = scope,
                httpClient = http, candidateProvider = { routes }, upgradeInitialDelayMillis = 200,
                allowLoopbackCandidates = bond,
                lanContextAvailableProvider = { onWifi.get() },
                upgradeRetryDelayMillis = 250, upgradeCooldownMillis = 200, requestTimeoutMillis = if (bond) 6500 else 2500,
            ).apply {
                if (quic != null) directDialer = LoopbackQuicRuntime(quic)
                if (auto != null) loopbackStunPort = observer.toInt()
            }
            val pairing = client(null)
            active = pairing
            pairing.setPairingBootstrapToken(bootstrap)
            pairing.start()
            withTimeout(8000) { pairing.link.first { it is LinkState.Live && !it.paired } }
            assertEquals(if (publicOnly) 3 else 0, pairing.route.value?.tier)
            assertTrue(pairing.route.value?.encrypted == true)
            val begin = pairing.request("pair.begin", buildJsonObject { put("token", bootstrap) })
            val key = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val signature = Signature.getInstance("SHA256withECDSA").apply {
                initSign(key.private)
                update(Base64.getUrlDecoder().decode(begin.string("nonce")))
            }.sign()
            val encoder = Base64.getUrlEncoder().withoutPadding()
            val paired = pairing.request("pair.finish", buildJsonObject {
                put("devicePubKey", encoder.encodeToString(key.public.encoded))
                put("signature", encoder.encodeToString(DeviceIdentity.derToRawP256(signature)))
            })
            pairing.stop()
            onWifi.set(standby)
            val bridge = client(checkNotNull(paired.string("deviceToken")))
            active = bridge
            suspend fun awaitTier(tier: Int) = withTimeout(10_000) {
                bridge.route.first { it?.tier == tier && it.encrypted }!!
            }
            fun network(name: String, generation: Long) {
                onWifi.set(name == "home")
                writer.write(name + "\n")
                writer.flush()
                assertEquals("ok", reader.readLine())
                bridge.notifyNetworkGeneration(generation)
            }
            if (auto == AutoCase.RESTRICTED) bridge.appBackgrounded()
            bridge.start()
            val first = awaitTier(if (standby) 0 else 3)
            assertEquals(if (publicOnly) 0 else 1, first.directCandidates)
            if (bond) {
                var stage = "connecting"
                fun command(name: String): String {
                    if (name != "stats" && name != "writes") stage = name
                    writer.write(name + "\n"); writer.flush()
                    return checkNotNull(reader.readLine())
                }
                suspend fun call() {
                    try {
                        assertTrue(bridge.request("transport.routes.v1").obj("transport") != null)
                    } catch (e: Exception) {
                        throw AssertionError("path failure at $stage via ${bridge.route.value?.carrier} warm=${bridge.hasWarmStandby()} edges=${command("paths")}", e)
                    }
                    assertEquals(first.writerGeneration, bridge.currentWriterLease()?.writerGeneration)
                }
                if (standby) {
                    withTimeout(10000) { while (!bridge.hasWarmStandby()) kotlinx.coroutines.delay(40) }
                    assertEquals(0, command("stats").substringBefore(" ").toInt())
                    call()
                    assertEquals("websocket", bridge.route.value?.carrier)
                    onWifi.set(false)
                    assertEquals("ok", command("cut"))
                    bridge.notifyNetworkGeneration(1)
                    withTimeout(7000) {
                        do { kotlinx.coroutines.delay(100); call() } while (bridge.route.value?.carrier != "region")
                    }
                    return
                }
                suspend fun write() {
                    val result = bridge.request("session.interrupt", buildJsonObject { put("sessionId", "bond-fixture") })
                    assertEquals("true", result["ok"].toString())
                    assertEquals(first.writerGeneration, bridge.currentWriterLease()?.writerGeneration)
                }
                if (auto != null) {
                    fun stats() = command("stats").split(" ").map(String::toInt)
                    if (auto == AutoCase.OFF || auto == AutoCase.LAN_ONLY || auto == AutoCase.RESTRICTED) {
                        if (auto == AutoCase.RESTRICTED) {
                            assertTrue(bridge.selectRouteMode(RouteMode.RELAY_ONLY))
                            bridge.appForegrounded()
                        }
                        repeat(5) { kotlinx.coroutines.delay(130); call() }
                        assertEquals(0, stats()[5])
                        assertEquals("websocket", bridge.route.value?.carrier)
                        if (auto != AutoCase.RESTRICTED) {
                            write()
                            assertEquals("1", command("writes"))
                            return
                        }
                        assertTrue(bridge.selectRouteMode(RouteMode.AUTO))
                    }
                    if (auto == AutoCase.ROAM) {
                        withTimeout(4500) { while (stats()[5] < 2) kotlinx.coroutines.delay(80) }
                        kotlinx.coroutines.delay(400)
                        call()
                        assertEquals("websocket", bridge.route.value?.carrier)
                        assertEquals(0, stats()[1])
                        assertEquals(1, stats()[0]) // Neither forged Binding reply reached the host.
                        assertEquals("ok", command("recover"))
                        val before = bridge.currentNetworkGeneration()
                        bridge.notifyNetworkGeneration(before + 1)
                        assertEquals(before + 1, bridge.currentNetworkGeneration())
                    }
                    val drop = auto == AutoCase.DROP_ACK
                    withTimeout(9000) {
                        do { kotlinx.coroutines.delay(100); call() } while (bridge.route.value?.carrier != "udp")
                    }
                    if (auto == AutoCase.LOSS) {
                        val observations = stats()[5]
                        bridge.appBackgrounded()
                        kotlinx.coroutines.delay(900) // Several socket receive deadlines, without new discovery.
                        call()
                        assertEquals("udp", bridge.route.value?.carrier)
                        bridge.appForegrounded()
                        assertEquals(observations, stats()[5])
                        assertEquals("ok", command("drop-pair"))
                        write()
                        assertEquals("2 2", command("repairs")) // Both directions repeated the exact sealed frame over UDP.
                        assertEquals("udp", bridge.route.value?.carrier)
                        assertEquals("ok", command("silence-pongs"))
                        assertEquals("ok", command("cut"))
                        // Cross both the phone (24s) and host (30s) idle limits with only business receipts.
                        repeat(32) { kotlinx.coroutines.delay(1000); call() }
                        assertEquals("udp", bridge.route.value?.carrier)
                        assertEquals(observations, stats()[5])
                        assertEquals("1", command("writes"))
                        return
                    }
                    if (auto == AutoCase.RENEW) {
                        val observations = stats()[5]
                        assertEquals("ok", command("expire-mappings"))
                        withTimeout(20_000) {
                            do { kotlinx.coroutines.delay(200); call() } while (bridge.route.value?.carrier != "websocket")
                            do { kotlinx.coroutines.delay(200); call() } while (bridge.route.value?.carrier != "udp")
                        }
                        assertTrue(stats()[5] >= observations + 2)
                        assertEquals("ok", command("cut"))
                        write()
                        assertEquals("udp", bridge.route.value?.carrier)
                        assertEquals("1", command("writes"))
                        return
                    }
                    if (auto == AutoCase.CUT) {
                        // A packet above the direct budget stays on the same reliable encrypted connection.
                        val fragments = stats()[3]
                        val result = bridge.request("transport.routes.v1", buildJsonObject { put("padding", "p".repeat(70000)) })
                        assertTrue(result.obj("transport") != null)
                        assertEquals("websocket", bridge.route.value?.carrier)
                        assertEquals(fragments, stats()[3])
                        withTimeout(4000) {
                            do { kotlinx.coroutines.delay(100); call() } while (bridge.route.value?.carrier != "udp")
                        }
                    }
                    assertEquals("ok", command(if (drop) "drop-ack" else "cut"))
                    write()
                    assertEquals("1", command("writes"))
                    if (drop) {
                        call()
                        assertEquals("websocket", bridge.route.value?.carrier)
                    } else {
                        assertTrue(bridge.request("transport.routes.v1", buildJsonObject { put("padding", "p".repeat(12000)) }).obj("transport") != null)
                        assertEquals("udp", bridge.route.value?.carrier)
                    }
                    val counts = stats()
                    if (auto == AutoCase.ROAM) assertTrue(counts[0] >= 2) else assertEquals(2, counts[0])
                    assertEquals(2, counts[1])
                    assertTrue(counts[2] > 0)
                    if (!drop) assertTrue(counts[3] > 1)
                    assertEquals(first.writerGeneration, bridge.currentWriterLease()?.writerGeneration)
                    if (auto == AutoCase.CUT) {
                        // The sole remaining UDP path cannot carry this frame. A fresh encrypted
                        // writer must restore reliable reads before negotiating the same bond again.
                        val large = buildJsonObject { put("padding", "p".repeat(70000)) }
                        val failed = runCatching { bridge.request("transport.routes.v1", large) }.exceptionOrNull()
                        assertTrue("expected an interrupted read, got $failed", failed is BridgeRequestFailure.Transport)
                        withTimeout(10_000) {
                            bridge.route.first { it != null && it.writerGeneration > first.writerGeneration && it.encrypted }
                        }
                        repeat(5) {
                            kotlinx.coroutines.delay(150)
                            assertTrue(bridge.request("transport.routes.v1", large).obj("transport") != null)
                        }
                        assertEquals(counts[5], stats()[5])
                        assertEquals("1", command("writes"))
                    }
                    return
                }
                if (quic != null) {
                    withTimeout(8000) {
                        do { kotlinx.coroutines.delay(100); call() } while (bridge.route.value?.carrier != "quic")
                    }
                    assertEquals("ok", command("cut"))
                    write()
                    assertEquals("1", command("writes"))
                    call()
                    assertEquals("quic", bridge.route.value?.carrier)
                    return
                }
                if (tcp) {
                    withTimeout(10000) {
                        do { kotlinx.coroutines.delay(150); call() } while (bridge.route.value?.carrier != "tcp")
                    }
                    write()
                    val counts = command("tcp").split(" ").map(String::toInt)
                    assertEquals(2, counts[0])
                    assertTrue(counts[1] >= 2)
                    assertEquals("1", command("writes"))
                    return
                }
                withTimeout(12000) {
                    do { kotlinx.coroutines.delay(120); call() } while (bridge.route.value?.carrier != "udp")
                }
                repeat(4) { call() }
                val stats = command("stats").split(" ").map(String::toInt)
                assertEquals(2, stats[0])
                assertTrue(stats[1] >= 5 && stats[2] == stats[1])
                assertEquals("ok", command("drop-ack"))
                write() // The first copy reaches the host twice; its ACK and response are lost.
                assertTrue(command("stats").split(" ")[1].toInt() > stats[1])
                assertEquals("1", command("writes"))
                assertEquals("ok", command("cut"))
                withTimeout(9000) {
                    do { kotlinx.coroutines.delay(100); call() } while (bridge.route.value?.carrier != "region")
                }
                assertEquals("ok", command("lose-one"))
                repeat(4) { call() }
                write()
                assertEquals("2", command("writes"))
                return
            }
            network("home", 1)
            val home = awaitTier(0)
            assertTrue(home.writerGeneration > first.writerGeneration)
            assertTrue(bridge.request("transport.routes.v1").obj("transport") != null)
            network("away", 2)
            val away = awaitTier(3)
            assertTrue(away.writerGeneration > home.writerGeneration)
            assertEquals(0, away.directCandidates)
            network("wan", 3)
            val wan = awaitTier(1)
            assertTrue(wan.writerGeneration > away.writerGeneration)
            assertEquals("wss://[2001:db8::7]:443", wan.origin)
            network("home", 4)
            val back = awaitTier(0)
            assertTrue(back.writerGeneration > wan.writerGeneration)
            assertTrue(bridge.request("transport.routes.v1").obj("transport") != null)
            assertTrue(bridge.selectRouteMode(RouteMode.RELAY_ONLY))
            val forced = awaitTier(3)
            assertTrue(forced.writerGeneration > back.writerGeneration)
            assertEquals(RouteMode.RELAY_ONLY, bridge.routeMode.value)
            assertTrue(bridge.selectRouteMode(RouteMode.AUTO))
            val restored = awaitTier(0)
            assertTrue(restored.writerGeneration > forced.writerGeneration)
            assertTrue(bridge.selectRouteMode(RouteMode.CURRENT_ONLY))
            assertEquals(restored.writerGeneration, bridge.currentWriterLease()?.writerGeneration)
        } finally {
            active?.stop()
            scope.cancel()
            writer.close()
            if (!host.waitFor(5, TimeUnit.SECONDS)) host.destroyForcibly().waitFor()
            assertEquals(0, host.exitValue())
        }
    }
}
