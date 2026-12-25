package dev.dsh.whale.account

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.string

private suspend fun expectHttpError(cls: Class<out Throwable>, block: suspend () -> Unit): Throwable {
    try {
        block()
    } catch (e: Throwable) {
        assertTrue("Expected " + cls.simpleName + " but got " + e, cls.isInstance(e))
        return e
    }
    throw AssertionError("Expected " + cls.simpleName + " but nothing was thrown")
}

private class TestSessionVault : AccountVault {
    var session: AccountSession? = null
    override fun load(): AccountSession? = session
    override fun save(session: AccountSession) { this.session = session }
    override fun clear() { session = null }
}

class AccountApiHttpTest {
    @Test
    fun authRoutesStatusMappingAndBearerHandling(): Unit = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val api = AccountAPI(server.url("/"), transport = OkHttpAccountTransport())
            val authed = api.session("session-bearer")

            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"apple\":true,\"github\":false}"))
            val providers = api.providers()
            assertTrue(providers.apple)
            assertFalse(providers.github)
            val r0 = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("GET", r0.method)
            assertEquals("/v1/auth/providers", r0.path)
            assertNull(r0.getHeader("Authorization"))
            assertEquals("application/json", r0.getHeader("Accept"))

            server.enqueue(MockResponse().setResponseCode(200).setBody(appleBootstrapBody()))
            val bootstrap = api.signInWithApple("id-token", "raw-nonce")
            assertEquals("boot-token", bootstrap.sessionToken)
            assertEquals(1_767_225_600L, bootstrap.expiresAtEpochSeconds)
            val rApple = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("/v1/auth/apple", rApple.path)
            assertNull(rApple.getHeader("Authorization"))
            assertTrue(rApple.body.readUtf8().contains("\"nonce\":\"raw-nonce\""))

            server.enqueue(MockResponse().setResponseCode(401).setBody("{\"error\":\"unauthorized\"}"))
            expectHttpError(AccountApiException.GithubRejected::class.java) {
                api.signInWithGitHub("c", GitHubOAuth.REDIRECT_URI)
            }
            server.enqueue(MockResponse().setResponseCode(409).setBody("{\"error\":\"link_required\"}"))
            expectHttpError(AccountApiException.LinkRequired::class.java) {
                api.signInWithGitHub("c", GitHubOAuth.REDIRECT_URI)
            }
            server.enqueue(MockResponse().setResponseCode(429).setBody("{\"error\":\"rate_limited\"}"))
            expectHttpError(AccountApiException.RateLimited::class.java) {
                api.signInWithGitHub("c", GitHubOAuth.REDIRECT_URI)
            }
            server.enqueue(MockResponse().setResponseCode(503).setBody("{\"error\":\"not_configured\"}"))
            expectHttpError(AccountApiException.NotConfigured::class.java) {
                api.signInWithGitHub("c", GitHubOAuth.REDIRECT_URI)
            }
            // Optional PKCE code_verifier is included only when explicitly passed.
            server.enqueue(MockResponse().setResponseCode(200).setBody(appleBootstrapBody()))
            api.signInWithGitHub("c", GitHubOAuth.REDIRECT_URI, codeVerifier = "verifier-s256")
            repeat(4) { server.takeRequest(3, TimeUnit.SECONDS) } // drain the four rejected attempts
            val ghReq = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("verifier-s256", (WireJson.parseToJsonElement(ghReq.body.readUtf8()) as JsonObject).string("code_verifier"))

            // link rejects non-GitHub code overload locally without making an HTTP call.
            val beforeCount = server.requestCount
            expectHttpError(AccountApiException.Malformed::class.java) {
                authed.link(AccountProvider.APPLE, "code", GitHubOAuth.REDIRECT_URI)
            }
            assertEquals(beforeCount, server.requestCount)

            // link 200 profile, 409 codes, 404 unlink.
            server.enqueue(MockResponse().setResponseCode(200).setBody(profileBody("plus")))
            val linked = authed.link(AccountProvider.GITHUB, "code", GitHubOAuth.REDIRECT_URI)
            assertNotNull(linked)
            assertEquals(AccountTier.PLUS, linked!!.entitlement.tier)
            val linkReq = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("POST", linkReq.method)
            assertEquals("/v1/auth/link", linkReq.path)
            assertEquals("Bearer session-bearer", linkReq.getHeader("Authorization"))

            server.enqueue(MockResponse().setResponseCode(200).setBody(profileBody("plus")))
            authed.link(AccountProvider.GITHUB, "code-pkce", GitHubOAuth.REDIRECT_URI, codeVerifier = "link-code-verifier")
            val linkPkceReq = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("link-code-verifier", (WireJson.parseToJsonElement(linkPkceReq.body.readUtf8()) as JsonObject).string("code_verifier"))

            server.enqueue(MockResponse().setResponseCode(409).setBody("{\"error\":\"identity_taken\"}"))
            expectHttpError(AccountApiException.IdentityTaken::class.java) {
                authed.link(AccountProvider.GITHUB, "c2", GitHubOAuth.REDIRECT_URI)
            }
            server.takeRequest(3, TimeUnit.SECONDS)!!

            server.enqueue(MockResponse().setResponseCode(409).setBody("{\"error\":\"provider_already_linked\"}"))
            expectHttpError(AccountApiException.ProviderAlreadyLinked::class.java) {
                authed.linkApple("tok", "nonce")
            }
            server.takeRequest(3, TimeUnit.SECONDS)!!

            server.enqueue(MockResponse().setResponseCode(409).setBody("{\"error\":\"last_identity\"}"))
            expectHttpError(AccountApiException.LastIdentity::class.java) {
                authed.unlink(AccountProvider.GITHUB)
            }
            server.takeRequest(3, TimeUnit.SECONDS)!!

            server.enqueue(MockResponse().setResponseCode(404).setBody("{\"error\":\"not_found\"}"))
            expectHttpError(AccountApiException.NotFound::class.java) {
                authed.unlink(AccountProvider.GITHUB)
            }
            server.takeRequest(3, TimeUnit.SECONDS)!!

            // me without session throws MissingSession before hitting network.
            val countBefore = server.requestCount
            expectHttpError(AccountApiException.MissingSession::class.java) { api.me() }
            assertEquals(countBefore, server.requestCount)

            // signOut expects 204 strictly; 200 is not accepted as logout.
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true}"))
            expectHttpError(AccountApiException.Http::class.java) { authed.signOut() }
            server.takeRequest(3, TimeUnit.SECONDS)!!
            server.enqueue(MockResponse().setResponseCode(204))
            authed.signOut()
            val signoutReq = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("POST", signoutReq.method)
            assertEquals("{}", signoutReq.body.readUtf8())

            // deleteAccount expects 204.
            server.enqueue(MockResponse().setResponseCode(204))
            authed.deleteAccount()
            assertEquals("DELETE", server.takeRequest(3, TimeUnit.SECONDS)!!.method)

            // assertion route and 503 not_configured error code.
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"assertion\":\"es256-jwt\",\"expiresAt\":1767225900}"))
            val assertion = authed.assertion()
            assertEquals(1_767_225_900L, assertion.expiresAtEpochSeconds)
            assertFalse(assertion.toString().contains("es256-jwt"))
            server.takeRequest(3, TimeUnit.SECONDS)!!
            server.enqueue(MockResponse().setResponseCode(503).setBody("{\"error\":\"not_configured\"}"))
            val assertErr = expectHttpError(AccountApiException.Http::class.java) { authed.assertion() } as AccountApiException.Http
            assertEquals(503, assertErr.status)
            server.takeRequest(3, TimeUnit.SECONDS)!!
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun vaultPushAndRelayGrantWireShapes() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val authed = AccountAPI(server.url("/"), token = "tok", transport = OkHttpAccountTransport())

            server.enqueue(MockResponse().setResponseCode(404).setBody("{\"error\":\"not_found\"}"))
            assertNull(authed.fetchVault())
            server.takeRequest(3, TimeUnit.SECONDS)!!

            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ciphertext\":\"Y2lwaGVy\",\"nonce\":\"bm9uY2U=\",\"keyId\":\"aabbccdd\",\"updatedAt\":1766000123}"))
            val rec = authed.fetchVault()!!
            assertEquals("aabbccdd", rec.keyId)
            assertEquals(1_766_000_123L, rec.updatedAtEpochSeconds)
            server.takeRequest(3, TimeUnit.SECONDS)!!

            // pairingVault stamp with updatedAt:null is malformed (§3 contract).
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"user\":{\"id\":\"u1\",\"createdAt\":1},\"entitlement\":{\"tier\":\"free\"},\"pairingVault\":{\"updatedAt\":null}}"))
            expectHttpError(AccountApiException.Malformed::class.java) { authed.me() }
            server.takeRequest(3, TimeUnit.SECONDS)!!

            server.enqueue(MockResponse().setResponseCode(204))
            authed.uploadVault("Y2lwaGVy", "bm9uY2U=", "aabbccdd")
            server.takeRequest(3, TimeUnit.SECONDS)!!

            server.enqueue(MockResponse().setResponseCode(409).setBody("{\"error\":\"vault_limit\"}"))
            expectHttpError(AccountApiException.VaultLimit::class.java) {
                authed.uploadVault("host_1", "Y2lwaGVy", "bm9uY2U=", "aabbccdd")
            }
            val uploadReq = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("/v1/pairing/vaults", uploadReq.path)

            server.enqueue(MockResponse().setResponseCode(413).setBody("{\"error\":\"payload_too_large\"}"))
            expectHttpError(AccountApiException.PayloadTooLarge::class.java) {
                authed.uploadVault("Y2lwaGVy", "bm9uY2U=", "aabbccdd")
            }
            server.takeRequest(3, TimeUnit.SECONDS)!!

            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"vaults\":[{\"hostId\":\"host_1\",\"ciphertext\":\"Y2lwaGVy\",\"nonce\":\"bm9uY2U=\",\"keyId\":\"aabbccdd\",\"updatedAt\":1766000123}]}") )
            val list = authed.fetchVaults()
            assertEquals(1, list.size)
            assertEquals("host_1", list[0].hostId)
            server.takeRequest(3, TimeUnit.SECONDS)!!

            server.enqueue(MockResponse().setResponseCode(204))
            authed.deleteVault("host/with slash")
            val delReq = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("DELETE", delReq.method)
            assertTrue(delReq.path!!.contains("host%2Fwith%20slash") || delReq.path!!.contains("host%2Fwith+slash"))

            // Android FCM push model: opaque non-hex token preserved case-sensitively, production, applicationId, SPKI sha256, no liveActivities key.
            val spki = ByteArray(65) { (it * 13).toByte() }
            val fcmReg = PushRelayRegistration.forAndroidFcm(
                fcmToken = "FcmTokenCaseSensitive:AbC-123_xyz=",
                applicationId = "dev.dsh.whale",
                devicePublicKeySpki = spki,
            )
            assertEquals("production", fcmReg.toJson().string("environment"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true,\"relayToken\":\"relay-jwt-xyz\",\"expiresAt\":1801100776000}"))
            val ticket = authed.registerPushDevice(fcmReg)
            assertEquals("relay-jwt-xyz", ticket.relayToken)
            assertEquals(1_801_100_776_000L, ticket.expiresAtEpochMs)
            assertFalse(ticket.toString().contains("relay-jwt-xyz"))
            val pushReq = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("/v1/push/devices", pushReq.path)
            val body = WireJson.parseToJsonElement(pushReq.body.readUtf8()) as JsonObject
            assertEquals("FcmTokenCaseSensitive:AbC-123_xyz=", body.string("deviceToken"))
            assertEquals("android", body.string("platform"))
            assertEquals("production", body.string("environment"))
            assertEquals("dev.dsh.whale", body.string("bundle"))
            assertEquals(PushRelayRegistration.fingerprint(spki), body.string("fingerprint"))
            assertNull(body["liveActivities"])

            // iOS hex shape preserved (lowercase hex, sandbox/production allowed).
            val iosReg = PushRelayRegistration("AABBCC", PushEnvironment.SANDBOX, "dev.dsh.Whale", "abcd", platform = "ios")
            assertEquals("aabbcc", iosReg.toJson().string("deviceToken"))
            val badIos = runCatching { PushRelayRegistration("not-hex!!", PushEnvironment.SANDBOX, "dev.dsh.Whale", "abcd", platform = "ios") }
            assertTrue(badIos.isFailure)
            // Server FCM field rules: sandbox rejected, whitespace/control rejected, non-empty liveActivities rejected, platform restricted.
            assertTrue(runCatching { PushRelayRegistration.forAndroidFcm("tok", "dev.dsh.whale", spki, environment = PushEnvironment.SANDBOX) }.isFailure)
            assertTrue(runCatching { PushRelayRegistration.forAndroidFcm("tok with space", "dev.dsh.whale", spki) }.isFailure)
            assertTrue(runCatching { PushRelayRegistration.forAndroidFcm("tok\n", "dev.dsh.whale", spki) }.isFailure)
            assertTrue(runCatching {
                PushRelayRegistration.forAndroidFcm("tok", "dev.dsh.whale", spki, liveActivities = listOf(PushLiveActivityToken("a", "b")))
            }.isFailure)
            assertTrue(runCatching { PushRelayRegistration("aabb", PushEnvironment.PRODUCTION, "dev.dsh.whale", "abcd", platform = "other") }.isFailure)
            assertTrue(PushRelayRegistration.isValidFcmToken("a".repeat(4096)))
            assertFalse(PushRelayRegistration.isValidFcmToken("a".repeat(4097)))
            assertFalse(PushRelayRegistration.isValidFcmToken(""))

            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true}"))
            authed.unregisterPushDevice(fcmReg.deviceToken)
            val unreg = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("DELETE", unreg.method)
            assertTrue(unreg.path!!.startsWith("/v1/push/devices/"))

            // Relay grant: 200 epoch seconds, 403 tier-required vs suspended, 401.
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"grant\":\"hs256-jwt\",\"expiresAt\":1768598400,\"tier\":\"plus\"}"))
            val grant = authed.relayGrant()
            assertEquals(1_768_598_400L, grant.expiresAtEpochSeconds)
            assertEquals(AccountTier.PLUS, grant.tier)
            assertFalse(grant.toString().contains("hs256-jwt"))
            server.takeRequest(3, TimeUnit.SECONDS)!!

            server.enqueue(MockResponse().setResponseCode(403).setBody("{\"error\":\"tier-required\"}"))
            expectHttpError(AccountApiException.TierRequired::class.java) { authed.relayGrant() }
            server.takeRequest(3, TimeUnit.SECONDS)!!

            server.enqueue(MockResponse().setResponseCode(403).setBody("{\"error\":\"suspended\"}"))
            expectHttpError(AccountApiException.Suspended::class.java) { authed.relayGrant() }
            server.takeRequest(3, TimeUnit.SECONDS)!!

            // syncPlayPurchase refuses an empty/unconfigured path rather than inventing a route.
            expectHttpError(AccountApiException.ServiceNotConfigured::class.java) {
                authed.syncPlayPurchase("", "plus.prod", "pt")
            }
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"entitlement\":{\"tier\":\"pro\"}}"))
            val playEnt = authed.syncPlayPurchase("/v1/billing/googleplay/sync", "pro.prod", "pt")
            assertEquals(AccountTier.PRO, playEnt.tier)
            server.takeRequest(3, TimeUnit.SECONDS)!!

            // Default AccountBillingEntitlements without playSyncPath only reads /v1/me (never hits appstore sync with Play tokens).
            server.enqueue(MockResponse().setResponseCode(200).setBody(profileBody("free")))
            val source = dev.dsh.whale.account.billing.AccountBillingEntitlements(sessionApiProvider = { authed }, playSyncPath = null)
            val verifiedEnt = source.verifyPurchase("plus.prod", "play-token")
            assertEquals(AccountTier.FREE, verifiedEnt.tier)
            val meReq = server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals("GET", meReq.method)
            assertEquals("/v1/me", meReq.path)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun accountStoreRelayGatingAndPushRelayOutcomes() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val api = AccountAPI(server.url("/"), token = null, transport = OkHttpAccountTransport())
            val store = AccountStore(api, TestSessionVault(), transport = OkHttpAccountTransport())

            // Signed-out relayGrant returns null without any network request.
            assertNull(store.relayGrant())
            assertEquals(0, server.requestCount)
            val reg = PushRelayRegistration.forAndroidFcm("fcmTok", "dev.dsh.whale", ByteArray(65) { it.toByte() })
            assertEquals(PushRelayOutcome.NoSession, store.registerPushRelay(reg))

            // Sign in as free -> followsRelayAnnouncement false -> relayGrant not called.
            server.enqueue(MockResponse().setResponseCode(200).setBody(freeBootstrapBody()))
            store.signInWithGitHub("gh-code", GitHubOAuth.REDIRECT_URI)
            server.takeRequest(3, TimeUnit.SECONDS)!!
            assertEquals(AccountTier.FREE, store.entitlement.value?.tier)
            assertNull(store.relayGrant())
            assertEquals(1, server.requestCount)

            // registerPushRelay registers and then reuses unexpired ticket without a second POST.
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true,\"relayToken\":\"ticket-jwt\",\"expiresAt\":9999999999999}"))
            val out1 = store.registerPushRelay(reg, nowEpochMs = 1_000L)
            assertTrue(out1 is PushRelayOutcome.Registered)
            val out2 = store.registerPushRelay(reg, nowEpochMs = 2_000L)
            assertTrue(out2 is PushRelayOutcome.Reused)
            assertEquals(2, server.requestCount)
            assertFalse(store.failure.value.orEmpty().contains("ticket-jwt"))

            // fcmRelayToken seam returns cached relayToken without extra network call when registration unchanged.
            val reusedToken = store.fcmRelayToken(reg.deviceToken, reg.bundle, ByteArray(65) { it.toByte() })
            assertEquals("ticket-jwt", reusedToken)
            assertEquals(2, server.requestCount)

            val reg2 = PushRelayRegistration.forAndroidFcm("fcmTokRotated", "dev.dsh.whale", ByteArray(65) { it.toByte() })
            server.enqueue(MockResponse().setResponseCode(500).setBody("{\"error\":\"internal\"}"))
            expectHttpError(AccountApiException.Transport::class.java) {
                store.fcmRelayToken(reg2.deviceToken, reg2.bundle, ByteArray(65) { it.toByte() })
            }
            assertEquals("ticket-jwt", store.pushRelay.value?.relayToken)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun serviceProbeAgainstHttpServer() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"apple\":true,\"github\":false}"))
            val okVerdict = ServiceProbe(server.url("/")).run()
            assertTrue(okVerdict.isAccountService)
            assertNull(okVerdict.reason)
            assertEquals(ServiceProbeVerdict.Answer.Service(true, false), okVerdict.answer)

            // Not an account service (missing provider keys) + /healthz 200 -> reason mentions healthz and gate refuses.
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"service\":\"other\"}"))
            server.enqueue(MockResponse().setResponseCode(200).setBody("{\"ok\":true}"))
            val bad = ServiceProbe(server.url("/")).run()
            assertFalse(bad.isAccountService)
            assertEquals(200, bad.healthStatus)
            assertNotNull(bad.reason)
            assertTrue(bad.reason!!.contains("/healthz"))
            val before = ServiceAddresses.DEPLOYMENT
            val after = before.replacing(accountService = "https://custom.example.com")
            assertTrue(ServiceSaveGate(before, after).outcome(bad, force = false) is ServiceSaveOutcome.Refuse)

            // /v1/auth/providers 404 -> Status(404) (enqueue a /healthz response too).
            server.enqueue(MockResponse().setResponseCode(404).setBody("nope"))
            server.enqueue(MockResponse().setResponseCode(404).setBody("nope"))
            val statusVerdict = ServiceProbe(server.url("/")).run()
            assertTrue(statusVerdict.answer is ServiceProbeVerdict.Answer.Status)
        } finally {
            server.shutdown()
        }
    }

    private fun appleBootstrapBody() = "{\"sessionToken\":\"boot-token\",\"expiresAt\":1767225600," +
        "\"user\":{\"id\":\"00000000-0000-4000-8000-000000000001\",\"createdAt\":1766000000}," +
        "\"entitlement\":{\"tier\":\"free\",\"source\":\"none\"},\"pairingVault\":null," +
        "\"identities\":[{\"provider\":\"apple\",\"createdAt\":1761897600}]}"

    private fun freeBootstrapBody() = appleBootstrapBody()

    private fun profileBody(tier: String) = "{\"user\":{\"id\":\"00000000-0000-4000-8000-000000000001\",\"createdAt\":1766000000}," +
        "\"entitlement\":{\"tier\":\"" + tier + "\"},\"pairingVault\":null,\"identities\":[{\"provider\":\"apple\",\"createdAt\":1761897600}]}"
}
