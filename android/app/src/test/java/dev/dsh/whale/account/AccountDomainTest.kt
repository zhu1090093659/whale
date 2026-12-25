package dev.dsh.whale.account

import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.dsh.whale.account.billing.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import dev.dsh.whale.core.string
import dev.dsh.whale.core.WireJson

internal class JvmTestCipher : SecretCipher {
    private val key = ByteArray(32) { ((it * 37 + 11) % 251).toByte() }

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
        return cipher.doFinal(blob.copyOfRange(12, blob.size))
    }
}

private fun expectError(cls: Class<out Throwable>, block: () -> Unit): Throwable {
    try {
        block()
    } catch (e: Throwable) {
        assertTrue("Expected " + cls.simpleName + " but got " + e, cls.isInstance(e))
        return e
    }
    throw AssertionError("Expected " + cls.simpleName + " but nothing was thrown")
}

private suspend fun expectSuspendError(cls: Class<out Throwable>, block: suspend () -> Unit): Throwable {
    try {
        block()
    } catch (e: Throwable) {
        assertTrue("Expected " + cls.simpleName + " but got " + e, cls.isInstance(e))
        return e
    }
    throw AssertionError("Expected " + cls.simpleName + " but nothing was thrown")
}

private fun sampleUser(id: String = "00000000-0000-4000-8000-000000000001"): AccountUser = AccountUser(
    id = id,
    email = "mei@example.com",
    emailIsPrivate = false,
    displayName = "Mei",
    createdAtEpochSeconds = 1_766_000_000L,
)

private fun sampleBootstrap(token: String = "session-secret-token"): String {
    val json = """
        {
          "sessionToken": "__TOKEN__",
          "expiresAt": 1767225600,
          "user": {
            "id": "00000000-0000-4000-8000-000000000001",
            "email": "mei@example.com",
            "emailIsPrivate": false,
            "displayName": "Mei",
            "createdAt": 1766000000,
            "appAccountToken": "00000000-0000-4000-8000-000000000001"
          },
          "entitlement": {"tier": "plus", "source": "appstore", "trialEndsAt": null, "expiresAt": 1767225600},
          "pairingVault": {"updatedAt": 1766000123},
          "identities": [
            {"provider": "apple", "createdAt": 1761897600},
            {"bad": true},
            {"provider": "github", "createdAt": 1761897700}
          ]
        }
    """.trimIndent()
    return json.replace("__TOKEN__", token)
}

class PkceAndOAuthTest {
    @Test
    fun pkceRfc7636VectorAndVerifierRules() {
        val vec = Pkce.fromVerifier("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk")
        assertNotNull(vec)
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", vec!!.challenge)
        assertEquals("S256", Pkce.METHOD)
        assertNull(Pkce.fromVerifier("too-short"))
        assertNull(Pkce.fromVerifier("a".repeat(20) + "!" + "a".repeat(22)))
        assertNull(Pkce.fromVerifier("a".repeat(43) + "+"))
        assertNull(Pkce.fromVerifier("a".repeat(129)))
        val fresh = Pkce.make()
        assertTrue(fresh.verifier.length in 43..128)
        assertFalse(fresh.challenge.contains("="))
        assertFalse(fresh.challenge.contains("+"))
        assertFalse(fresh.toString().contains(fresh.verifier))
        assertTrue(Pkce.constantTimeEquals("abc", "abc"))
        assertFalse(Pkce.constantTimeEquals("abc", "abd"))
    }

    @Test
    fun appleNonceAndWebOAuthCallbackModes() {
val req = AppleWebOAuth.begin()
        assertEquals("whale://auth/apple", req.redirectUri)
        val parsed = req.authorizeUrl.toHttpUrl()
        assertEquals("id_token", parsed.queryParameter("response_type"))
        assertEquals("fragment", parsed.queryParameter("response_mode"))
        assertNull(parsed.queryParameter("code_challenge"))
        assertNull(parsed.queryParameter("code_challenge_method"))
        assertEquals(Pkce.sha256Hex(req.rawNonce), parsed.queryParameter("nonce"))
        assertEquals(req.state, parsed.queryParameter("state"))

        val fragCallback = req.redirectUri + "?unused=1#state=" + req.state + "&id_token=apple-id-jwt&code=apple-code"
        val cb = AppleWebOAuth.parseCallback(fragCallback, req)
        assertEquals("apple-id-jwt", cb.identityToken)
        assertEquals("apple-code", cb.code)
        assertEquals(req.rawNonce, cb.rawNonce)

        val wrongState = req.redirectUri + "#state=other&id_token=x"
        expectError(AppleSignInFailure.StateMismatch::class.java) {
            AppleWebOAuth.parseCallback(wrongState, req)
        }
        val cancelled = req.redirectUri + "#state=" + req.state + "&error=user_cancelled_authorize"
        expectError(AppleSignInFailure.Cancelled::class.java) {
            AppleWebOAuth.parseCallback(cancelled, req)
        }
        val noIdToken = req.redirectUri + "?code=only-code&state=" + req.state
        expectError(AppleSignInFailure.MissingIdentityToken::class.java) {
            AppleWebOAuth.parseCallback(noIdToken, req)
        }
        // Explicit HTTPS form_post config is parsed by parseFormPost; it requires an external HTTPS receiver to deliver the POST body.
        val formConfig = AppleWebOAuthConfig(
            redirectUri = "https://receiver.example.com/auth/apple",
            responseType = "code id_token",
            responseMode = "form_post",
            scope = "name email",
        )
        val formReq = AppleWebOAuth.begin(formConfig)
        val formUrl = formReq.authorizeUrl.toHttpUrl()
        assertEquals("form_post", formUrl.queryParameter("response_mode"))
        assertEquals("code id_token", formUrl.queryParameter("response_type"))
        assertEquals("https://receiver.example.com/auth/apple", formUrl.queryParameter("redirect_uri"))
        assertNull(formUrl.queryParameter("code_challenge"))
        val formCb = AppleWebOAuth.parseFormPost("state=" + formReq.state + "&id_token=form-id-token&code=form-code", formReq)
        assertEquals("form-id-token", formCb.identityToken)
        assertEquals("form-code", formCb.code)
    }

    @Test
    fun githubOAuthAuthorizeAndCallback() {
        val req = GitHubOAuth.begin(clientId = "app-id", usePkce = true)
        val url = req.authorizeUrl.toHttpUrl()
        assertEquals("app-id", url.queryParameter("client_id"))
        assertEquals("whale://auth/github", url.queryParameter("redirect_uri"))
        assertEquals(Pkce.METHOD, url.queryParameter("code_challenge_method"))
        assertEquals(req.pkce!!.challenge, url.queryParameter("code_challenge"))
        val code = GitHubOAuth.codeFromCallback("whale://auth/github?code=gh-code&state=" + req.state, req.state)
        assertEquals("gh-code", code)
        assertTrue(GitHubOAuth.begin().authorizeUrl.contains("code_challenge"))
        assertTrue(GitHubOAuth.begin().authorizeUrl.contains("code_challenge_method=S256"))
        assertFalse(GitHubOAuth.begin(usePkce = false).authorizeUrl.contains("code_challenge"))

        expectError(GitHubSignInFailure.StateMismatch::class.java) {
            GitHubOAuth.codeFromCallback("whale://auth/github?code=x&state=wrong", req.state)
        }
        expectError(GitHubSignInFailure.Denied::class.java) {
            GitHubOAuth.codeFromCallback("whale://auth/github?error=access_denied&state=" + req.state, req.state)
        }
        expectError(GitHubSignInFailure.NoCode::class.java) {
            GitHubOAuth.codeFromCallback("whale://auth/github?state=" + req.state, req.state)
        }
        expectError(GitHubSignInFailure.Unavailable::class.java) {
            GitHubOAuth.codeFromCallback("whale://other/github?code=x&state=" + req.state, req.state)
        }
        val mapFailure = GitHubOAuth.failure(AccountApiException.Http(409, "link_required"))
        assertTrue(mapFailure is GitHubSignInFailure.LinkRequired)
        assertTrue(GitHubOAuth.failure(AccountApiException.RateLimited) is GitHubSignInFailure.Server)
        assertTrue(GitHubOAuth.failure(AccountApiException.NotConfigured) is GitHubSignInFailure.NotConfigured)
    }
}

class ServiceAddressAndRelayTest {
    @Test
    fun httpsOnlyOriginValidation() {
        assertEquals("https://account.example.com", ServiceOrigin("  https://Account.Example.COM/  ").originString)
        assertEquals("https://account.example.com:8443", ServiceOrigin("https://account.example.com:8443/").originString)
        assertEquals("https://account.example.com", ServiceOrigin("https://account.example.com:443").originString)
        expectError(ServiceAddressException.Empty::class.java) { ServiceOrigin("   ") }
        expectError(ServiceAddressException.MissingScheme::class.java) { ServiceOrigin("account.example.com") }
        expectError(ServiceAddressException.SchemeNotHttps::class.java) { ServiceOrigin("http://account.example.com") }
        expectError(ServiceAddressException.CredentialsNotAllowed::class.java) { ServiceOrigin("https://user:pw@account.example.com") }
        expectError(ServiceAddressException.PathNotAllowed::class.java) { ServiceOrigin("https://account.example.com/api") }
        expectError(ServiceAddressException.QueryNotAllowed::class.java) { ServiceOrigin("https://account.example.com?a=1") }
        expectError(ServiceAddressException.FragmentNotAllowed::class.java) { ServiceOrigin("https://account.example.com#frag") }
    }

    @Test
    fun serviceSaveGateAndDraftRules() {
        val before = ServiceAddresses.DEPLOYMENT
        val candidate = before.replacing(accountService = "https://other.example.com")
        val gate = ServiceSaveGate(before, candidate)
        assertTrue(gate.probes)
        val badVerdict = ServiceProbeVerdict.judge("https://other.example.com", AccountHttpResponse(200, "{\"ok\":true}"))
        assertFalse(badVerdict.isAccountService)
        assertTrue(gate.outcome(badVerdict, force = false) is ServiceSaveOutcome.Refuse)
        assertTrue(gate.outcome(badVerdict, force = true) is ServiceSaveOutcome.Forced)
        val goodVerdict = ServiceProbeVerdict.judge("https://other.example.com", AccountHttpResponse(200, "{\"apple\":true,\"github\":false}"))
        assertEquals(ServiceSaveOutcome.Write, gate.outcome(goodVerdict, force = false))

        val prefs = InMemoryKeyValuePrefs()
        val storeVault = PrefsServiceAddressVault(prefs)
        val store = ServiceAddressStore(storeVault)
        val saved = runBlocking { store.save("https://custom.example.com", "https://hub.example.com") }
        assertEquals("https://custom.example.com", saved.accountService)
        val reloaded = ServiceAddressStore(PrefsServiceAddressVault(prefs))
        assertEquals(saved, reloaded.addresses.value)
        val draft = ServiceAddressDraft(store.addresses.value)
        assertFalse(draft.isDirty)
        draft.edit(teamHub = "https://hub2.example.com")
        assertTrue(draft.isDirty)
        draft.refused(ServiceAddressException.QueryNotAllowed)
        assertNotNull(draft.failure)
    }

    @Test
    fun relayAnnouncementFailoverAndRelaunchRules() {
        val hostId = "8957f5eb13560cdc"
        val origin = "wss://" + hostId + ".relay.chatwithai.icu"
        val alt = RelayAnnouncement.alternate(origin)
        assertEquals("wss://" + hostId + ".dsh-market.com", alt)
        assertEquals(hostId, RelayAnnouncement.hostIdIn(origin))
        assertNull(RelayAnnouncement.hostIdIn("wss://short.relay.chatwithai.icu"))
        assertNull(RelayAnnouncement.hostIdIn("wss://UPPERCASE-INVALID-16.relay.chatwithai.icu"))

        assertTrue(RelayAnnouncement.permits(true, AccountTier.PLUS))
        assertFalse(RelayAnnouncement.permits(true, AccountTier.FREE))
        assertFalse(RelayAnnouncement.permits(false, AccountTier.PRO))

        val failover = OriginFailover.standard(stored = "ws://192.168.1.10:8099", relay = origin)
        assertEquals(origin, failover.relay)
        assertEquals("ws://192.168.1.10:8099", failover.lan)
        assertEquals(1, failover.relayCandidates.size) // no secondary relay was announced
        val updated = failover.following(RelayAnnouncement("wss://" + hostId + ".dsh-market.com"))
        assertEquals("wss://" + hostId + ".dsh-market.com", updated.relay)
        val otherHost = failover.following(RelayAnnouncement("wss://aaaaaaaaaaaaaaaa.dsh-market.com"))
        assertEquals(failover, otherHost)

        val walk = FailoverWalk(failover)
        assertEquals(FailoverWalk.Step.SWITCHED, walk.step(LinkFailureKind.DNS).step)
        assertEquals("ws://192.168.1.10:8099", walk.origin)
        assertEquals(FailoverWalk.Step.NEW_EPOCH, walk.step(LinkFailureKind.UNREACHABLE).step)
        assertEquals(BridgeAddressRole.RELAY, walk.role)
        assertEquals(FailoverWalk.Step.HELD, walk.step(LinkFailureKind.UNAUTHORIZED).step)

        val sw = RelayRelaunchSwitch.evaluate(
            signedIn = true,
            tier = AccountTier.PRO,
            announcementOrigin = origin,
            dialledOrigin = "wss://default.dsh-market.com",
            launchedOrigin = null,
            liveAtEpochMs = 1_000L,
            wrotePrompt = false,
            alreadySwitched = false,
            nowEpochMs = 5_000L,
        )
        assertEquals(RelayRelaunchSwitch.Verdict.SWITCH_NOW, sw.verdict)
        assertEquals(RelayRelaunchSwitch.Reason.COLD_WINDOW, sw.reason)

        val originPrefs = InMemoryKeyValuePrefs()
        OriginLedger.setRelay("wss://pair.relay.chatwithai.icu", originPrefs)
        OriginLedger.setAnnouncement(RelayAnnouncement(origin), originPrefs)
        assertEquals("wss://pair.relay.chatwithai.icu", OriginLedger.relay(originPrefs))
        assertEquals(origin, OriginLedger.announcement(originPrefs)?.origin)
        assertNotEquals(OriginLedger.relay(originPrefs), OriginLedger.announcement(originPrefs)?.origin)
    }
}

private class FakeVaultTransport : PairingVaultTransport {
    val uploads = mutableListOf<Pair<String, PairingVaultRecord>>()
    val legacyUploads = mutableListOf<PairingVaultRecord>()
    var vaults = mutableListOf<PairingVaultHostRecord>()
    var legacyVault: PairingVaultRecord? = null
    var failDeletes = false
    var deletedIds = mutableListOf<String>()
    private var counter = 0L

    override suspend fun uploadVault(ciphertext: String, nonce: String, keyId: String) {
        counter += 1
        legacyVault = PairingVaultRecord(ciphertext, nonce, keyId, 1_766_000_000L + counter)
    }

    override suspend fun fetchVault(): PairingVaultRecord? = legacyVault

    override suspend fun uploadVault(hostId: String, ciphertext: String, nonce: String, keyId: String) {
        counter += 1
        vaults.removeAll { it.hostId == hostId }
        vaults.add(PairingVaultHostRecord(hostId, ciphertext, nonce, keyId, 1_766_000_000L + counter))
    }

    override suspend fun fetchVaults(): List<PairingVaultHostRecord> = vaults.toList()

    override suspend fun deleteVault(hostId: String) {
        if (failDeletes) throw AccountApiException.Unreachable("offline")
        deletedIds.add(hostId)
        vaults.removeAll { it.hostId == hostId }
    }
}

private class InMemoryVaultKeys : VaultKeyStoring {
    var key: ByteArray? = null
    override fun loadKey(): ByteArray? = key?.copyOf()
    override fun saveKey(key: ByteArray) { this.key = key.copyOf() }
    override fun deleteKey() { this.key = null }
}

class PairingVaultAndHostLedgerTest {
    @Test
    fun aesGcmLayoutAndTamperRejection() {
        val key = ByteArray(32) { it.toByte() }
        assertEquals(8, VaultCipher.keyId(key).length)
        val sealed = VaultCipher.seal("hello whale".toByteArray(), key)
        assertEquals(12, sealed.nonce.size)
        assertEquals("hello whale".length + 16, sealed.ciphertext.size)
        assertEquals("hello whale", String(VaultCipher.open(sealed.ciphertext, sealed.nonce, key)))
        val tampered = sealed.ciphertext.copyOf()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        expectError(PairingVaultException.AuthenticationFailed::class.java) {
            VaultCipher.open(tampered, sealed.nonce, key)
        }
        expectError(PairingVaultException.MalformedRecord::class.java) {
            VaultCipher.open(sealed.ciphertext, ByteArray(11), key)
        }
        expectError(PairingVaultException.AuthenticationFailed::class.java) {
            VaultCipher.open(sealed.ciphertext, sealed.nonce, ByteArray(32) { (it + 1).toByte() })
        }
    }

    @Test
    fun pairingVaultPerRowToleranceTombstonesAndLegacySlot() = runBlocking {
        val transport = FakeVaultTransport()
        val keys = InMemoryVaultKeys()
        val creds = PairingHandshakeVault()
        val origins = PrefsPairingOriginStore(InMemoryKeyValuePrefs(), "origin")
        val deletionPrefs = InMemoryKeyValuePrefs()
        val deletions = PrefsPairingDeletionStore(deletionPrefs, "del")
        val vault = PairingVault(
            transport = transport,
            keys = keys,
            credentials = creds,
            origins = origins,
            deletions = deletions,
            accountScope = { "account-a" },
        )
        assertEquals(PairingVault.KeyState.MISSING, vault.keyState())

        vault.save("wss://legacy.example.com", "legacy-token", "dev-legacy")
        val restored = vault.restore()
        assertNotNull(restored)
        assertEquals("legacy-token", restored!!.deviceToken)
        assertEquals("wss://legacy.example.com", restored!!.origin)
        assertTrue(creds.loadDeviceToken() == "legacy-token")

        vault.save(PairingEntry("h-one", "wss://one.example.com", "tok-one", "d1", alias = "Mac One", savedAtEpochSeconds = 1_766_000_100L))
        vault.save(PairingEntry("h-two", "wss://two.example.com", "tok-two", "d2", savedAtEpochSeconds = 1_766_000_200L))
        expectError(PairingVaultException.InvalidHostId::class.java) {
            runBlocking { vault.save(PairingEntry("", "wss://x.example.com", "t", "d", savedAtEpochSeconds = 1)) }
        }
        expectError(PairingVaultException.InvalidHostId::class.java) {
            runBlocking { vault.save(PairingEntry("bad id!", "wss://x.example.com", "t", "d", savedAtEpochSeconds = 1)) }
        }

        // Another device record with wrong keyId must be isolated in failures, not break valid rows.
        val foreignKey = ByteArray(32) { (it + 9).toByte() }
        val foreignSeal = VaultCipher.seal(
            "{\"hostId\":\"h-foreign\",\"origin\":\"wss://f.example.com\",\"deviceToken\":\"ftok\",\"deviceId\":\"df\",\"savedAt\":1}".toByteArray(),
            foreignKey,
        )
        transport.vaults.add(
            PairingVaultHostRecord("h-foreign", Base64.getEncoder().encodeToString(foreignSeal.ciphertext), Base64.getEncoder().encodeToString(foreignSeal.nonce), foreignSeal.keyId, 1),
        )
        val report = vault.restoreReport()
        assertEquals(2, report.entries.size)
        assertEquals(1, report.failures.size)
        assertEquals("h-foreign", report.failures.single().hostId)
        assertTrue(report.failures.single().reason is PairingVaultException.KeyMismatch)
        // Plaintext device token must never appear in tombstone store.
        assertFalse(deletionPrefs.getString("del").orEmpty().contains("tok-one"))

        // Offline delete remembers tombstone; next restore deletes stale row on server and skips it.
        transport.failDeletes = true
        expectSuspendError(AccountApiException.Unreachable::class.java) {
            vault.delete("h-two")
        }
        assertEquals(1, deletions.pendingDeletions().size)
        assertFalse(vault.restoreReport().entries.any { it.hostId == "h-two" })
        transport.failDeletes = false
        val afterCleanup = vault.restoreReport()
        assertFalse(afterCleanup.entries.any { it.hostId == "h-two" })
        assertTrue(deletions.pendingDeletions().isEmpty())
        assertTrue(transport.deletedIds.contains("h-two"))

        // Wrong local key after key rotation -> opening single record reports KeyMismatch.
        keys.key = ByteArray(32) { (it + 50).toByte() }
        expectSuspendError(PairingVaultException.KeyMismatch::class.java) { vault.restore() }

        // Key export/import roundtrip for user-mediated QR transfer.
        val realKey = ByteArray(32) { (it * 3).toByte() }
        keys.key = realKey
        val exported = vault.exportKeyBase64Url()
        val vault2 = PairingVault(transport, InMemoryVaultKeys(), PairingHandshakeVault(), PrefsPairingOriginStore(InMemoryKeyValuePrefs()), PrefsPairingDeletionStore(InMemoryKeyValuePrefs()))
        vault2.importKeyBase64Url(exported)
        assertEquals(PairingVault.KeyState.READY, vault2.keyState())
    }

    @Test
    fun hostLedgerTokensSecretsActiveAndQuotaAndAdoption() {
        val prefs = InMemoryKeyValuePrefs()
        val secretPrefs = InMemoryKeyValuePrefs()
        val secrets = EncryptedHostSecretVault(secretPrefs, JvmTestCipher())
        val origins = PrefsPairingOriginStore(InMemoryKeyValuePrefs(), "active-origin")
        var tick = 1_000L
        val ledger = HostLedger(prefs, secrets, origins, nowEpochSeconds = { tick++ })

        ledger.checkCanAddNewHost(AccountTier.FREE)
        val h1 = PairedHost("h1", "Mac", "ws://192.168.1.5:8099", deviceId = "d1", pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1, vaultHostId = "vh1")
        ledger.add(h1, "secret-bearer-1")
        assertEquals("secret-bearer-1", ledger.token("h1"))
        assertFalse(prefs.getString(HostLedger.HOSTS_KEY).orEmpty().contains("secret-bearer-1"))
        assertFalse(secretPrefs.getString("enc.secret.device-token.h1").orEmpty().contains("secret-bearer-1"))
        assertEquals("ws://192.168.1.5:8099", origins.loadOrigin())
        expectError(HostQuotaException::class.java) { ledger.checkCanAddNewHost(AccountTier.FREE) }
        ledger.checkCanAddNewHost(AccountTier.PLUS) // Plus allows more than 1 host

        val h2 = PairedHost("h2", "Mac", "wss://two.example.com", deviceId = "d2", pairedAtEpochSeconds = 2, lastUsedAtEpochSeconds = 2)
        ledger.add(h2, "secret-bearer-2")
        assertEquals("Mac 2", ledger.host("h2")!!.alias)
        assertEquals("h2", ledger.activeId)
        ledger.setActive("h1")
        assertEquals("h1", ledger.activeId)

        // Cloud adoption must NOT overwrite h1 or switch active away from h1.
        val added = ledger.adoptMissing(
            listOf(
                PairingEntry("vh1", "ws://overwritten.example.com", "tok-overwrite", "d1", savedAtEpochSeconds = 10),
                PairingEntry("vh3", "wss://three.example.com", "tok-three", "d3", alias = "Third", savedAtEpochSeconds = 20),
            ),
            // h1 has vaultHostId = vh1 in local metadata, so missing skips it
        )
        assertEquals(1, added)
        assertEquals("ws://192.168.1.5:8099", ledger.host("h1")!!.origin)
        assertEquals("h1", ledger.activeId)
        assertTrue(ledger.hosts.any { it.vaultHostId == "vh3" })

        ledger.forget("h1")
        assertNull(ledger.token("h1"))
        assertNotNull(ledger.activeId)
        ledger.rename("h2", "Mac")
        assertTrue(ledger.host("h2")!!.alias.startsWith("Mac"))

        assertTrue(HostMatch.sameHost(ledger.host("h2")!!, null, null, "d2"))
        assertFalse(HostMatch.sameHost(ledger.host("h2")!!, "wss://elsewhere.example.com", null, "unknown"))
    }

    @Test
    fun hostMatchAndBridgePushPureRules() {
        val host = PairedHost("h1", "A", "wss://8957f5eb13560cdc.relay.chatwithai.icu", deviceId = "dev1", pairedAtEpochSeconds = 1, lastUsedAtEpochSeconds = 1)
        assertTrue(HostMatch.sameHost(host, null, "wss://8957f5eb13560cdc.dsh-market.com", null))
        assertEquals("ws://192.168.1.2:8099", HostMatch.dialable("http://192.168.1.2:8099"))

        val reg = BridgePushRegistration.create(
            deviceToken = "AABBCC",
            environment = PushEnvironment.PRODUCTION,
            bundle = "dev.dsh.whale",
            relayToken = "relay-jwt-secret",
        )
        assertNotNull(reg)
        assertEquals("aabbcc", reg!!.deviceToken)
        assertEquals("aabbcc", reg.toJson().string("deviceToken"))
        assertEquals("relay-jwt-secret", reg.toJson().string("relayToken"))
        assertFalse(reg.toString().contains("relay-jwt-secret"))
        assertNull(BridgePushRegistration.create("fcm-not-hex:token", PushEnvironment.PRODUCTION, "dev.dsh.whale"))
        assertFalse(BridgePushRegistration.supported(emptySet()))
        assertTrue(BridgePushRegistration.isRetryable("internal"))
        assertFalse(BridgePushRegistration.isRetryable("invalid-args"))
        assertEquals(2.0, BridgePushRegistration.retryDelaySeconds(1), 0.001)
        assertEquals(4.0, BridgePushRegistration.retryDelaySeconds(2), 0.001)
        assertEquals(60.0, BridgePushRegistration.retryDelaySeconds(6), 0.001)

        val ledger = PushRegistrationLedger()
        val e1 = ledger.nextEpoch()
        assertEquals(PushRegistrationLedger.Decision.SEND, ledger.begin(e1, reg))
        assertEquals(PushRegistrationLedger.Decision.JOIN, ledger.begin(e1, reg))
        assertTrue(ledger.settle(e1, reg, true))
        assertEquals(PushRegistrationLedger.Decision.SKIP, ledger.begin(e1, reg))
        ledger.nextEpoch()
        assertEquals(PushRegistrationLedger.Decision.SEND, ledger.begin(ledger.epoch, reg))

        val bridgeNav = PushNotificationRouter.routeBridgeData(mapOf("s" to "sess-1", "st" to "question", "url" to "whale://session/sess-1", "w" to "ws"))
        assertNotNull(bridgeNav)
        assertEquals("sess-1", bridgeNav!!.sessionId)
        assertNull(PushNotificationRouter.routeBridgeData(mapOf("st" to "question")))
        val teamNav = PushNotificationRouter.routeTeamData(mapOf("event_type" to "mentioned", "issue_id" to "iss-1", "question_id" to "q1"))
        assertNotNull(teamNav)
        assertEquals("iss-1", teamNav!!.issueId)
        assertNull(PushNotificationRouter.routeTeamData(mapOf("event_type" to "mentioned")))
    }
}

private class FakeAccountTransport(
    var handler: suspend (method: String, url: okhttp3.HttpUrl, headers: Map<String, String>, body: String?) -> AccountHttpResponse,
) : AccountHttpTransport {
    val calls = mutableListOf<String>()
    override suspend fun send(method: String, url: okhttp3.HttpUrl, headers: Map<String, String>, body: String?, timeoutMillis: Long): AccountHttpResponse {
        calls.add(method + " " + url.encodedPath)
        return handler(method, url, headers, body)
    }
}

private class MemoryAccountVault : AccountVault {
    var stored: AccountSession? = null
    override fun load(): AccountSession? = stored
    override fun save(session: AccountSession) { stored = session }
    override fun clear() { stored = null }
}

class AccountStoreStateTest {
    @Test
    fun explicitNotConfiguredAndNetworkFailureNeverFakeLoginOrDeletion() = runBlocking {
        val vault = MemoryAccountVault()
        val unconfigured = AccountStore(null, vault)
        assertEquals(AccountState.NotConfigured, unconfigured.state.value)
        val missing = expectSuspendError(AccountApiException::class.java) {
            unconfigured.signInWithGitHub("code", GitHubOAuth.REDIRECT_URI)
        }
        assertTrue(missing is AccountApiException.ServiceNotConfigured)
        assertFalse(unconfigured.isSignedIn)

        var networkDown = false
        var lastLinkBody: String? = null
        val transport = FakeAccountTransport { method, url, headers, body ->
            when {
                networkDown -> throw AccountApiException.Unreachable("offline")
                url.encodedPath == "/v1/auth/github" && method == "POST" -> {
                                        assertNull(headers["Authorization"])
                    AccountHttpResponse(200, sampleBootstrap())
                }
                url.encodedPath == "/v1/me" && method == "GET" -> AccountHttpResponse(200, "{\"user\":{\"id\":\"00000000-0000-4000-8000-000000000001\",\"createdAt\":1766000000},\"entitlement\":{\"tier\":\"pro\"},\"identities\":[{\"provider\":\"apple\",\"createdAt\":10}]}")
                url.encodedPath == "/v1/auth/link" && method == "POST" -> {
                    lastLinkBody = body
                    val profileJson = """{"user":{"id":"00000000-0000-4000-8000-000000000001","createdAt":1766000000},"entitlement":{"tier":"plus"},"identities":[{"provider":"github","createdAt":1},{"provider":"apple","createdAt":2}]}"""
                    AccountHttpResponse(200, profileJson)
                }
                url.encodedPath == "/v1/auth/signout" -> AccountHttpResponse(204, "")
                url.encodedPath == "/v1/account" && method == "DELETE" -> AccountHttpResponse(204, "")
                else -> AccountHttpResponse(404, "{\"error\":\"not_found\"}")
            }
        }
        val api = AccountAPI("https://account.example.com", transport = transport)
        val store = AccountStore(api, vault, transport = transport)
        assertEquals(AccountState.SignedOut, store.state.value)

        // Offline sign-in -> throws, stays SignedOut.
        networkDown = true
        expectSuspendError(AccountApiException.Unreachable::class.java) {
            store.signInWithGitHub("code", GitHubOAuth.REDIRECT_URI)
        }
        assertFalse(store.isSignedIn)
        assertTrue(store.failure.value != null)
        assertNull(vault.stored)

        // Online sign-in -> SignedIn, token saved via vault interface, identities decoded leniently + sorted.
        networkDown = false
        store.signInWithGitHub("code", GitHubOAuth.REDIRECT_URI)
        assertTrue(store.isSignedIn)
        assertEquals("session-secret-token", store.sessionToken)
        assertEquals(AccountTier.PLUS, store.entitlement.value?.tier)
        assertEquals(listOf(AccountProvider.APPLE, AccountProvider.GITHUB), store.identities.value.map { it.provider })
        assertEquals("00000000-0000-4000-8000-000000000001", store.appAccountToken)

        // linkGitHub passes optional codeVerifier as code_verifier on the wire.
        store.linkGitHub("link-code", GitHubOAuth.REDIRECT_URI, codeVerifier = "link-verifier-s256")
        val sentLink = WireJson.parseToJsonElement(lastLinkBody!!) as kotlinx.serialization.json.JsonObject
        assertEquals("link-verifier-s256", sentLink.string("code_verifier"))

        // /v1/me refresh updates entitlement to pro, network failure on refresh keeps session and never fakes pro.
        store.refresh()
        assertEquals(AccountTier.PRO, store.entitlement.value?.tier)
        networkDown = true
        expectSuspendError(AccountApiException.Unreachable::class.java) { store.refresh() }
        assertTrue(store.isSignedIn)
        assertEquals(AccountTier.PRO, store.entitlement.value?.tier)
        networkDown = false

        // deleteAccount network failure must NOT clear session or pretend deletion succeeded.
        networkDown = true
        expectSuspendError(AccountApiException.Unreachable::class.java) { store.deleteAccount() }
        assertTrue(store.isSignedIn)
        networkDown = false

        // Adopting a different origin drops the old origin's bearer so it is never sent elsewhere.
        val dropped = store.adoptServiceOrigin("https://other-account.example.com")
        assertTrue(dropped)
        assertFalse(store.isSignedIn)
        assertNull(store.sessionToken)
        assertNull(vault.stored)

        // Setting origin to null -> explicit NotConfigured.
        store.adoptServiceOrigin(null)
        assertEquals(AccountState.NotConfigured, store.state.value)

        // Null entitlement update key check / toString redaction check.
        assertFalse(AccountSession("top-secret-bearer", 1L, sampleUser()).toString().contains("top-secret-bearer"))
    }

    @Test
    fun accountApiErrorAndEntitlementAndVaultRedaction() {
        val e = Entitlement.fromJson(WireJson.parseToJsonElement("{\"tier\":\"pro\",\"trialEndsAt\":1000}") as kotlinx.serialization.json.JsonObject)
        assertTrue(e.isPaid)
        assertEquals(0, e.trialDaysRemaining(2000))
        assertEquals(2, Entitlement(AccountTier.PLUS, trialEndsAtEpochSeconds = 87_000).trialDaysRemaining(10))
        val wrongVault = runCatching {
            PairingVaultStamp.fromJson(WireJson.parseToJsonElement("{\"updatedAt\":null}") as kotlinx.serialization.json.JsonObject)
        }
        assertTrue(wrongVault.isFailure)
        assertTrue(AccountApiException.TierRequired.userMessage.contains("Plus"))
        assertTrue(AccountStrings.all.values.all { it.isNotBlank() })
    }
}

private class FakePlayGateway(
    var productsToReturn: List<BillingProduct> = emptyList(),
    var purchaseOutcome: PurchaseOutcome = PurchaseOutcome.UserCancelled,
    var loadThrows: Exception? = null,
    var purchaseThrows: Exception? = null,
    val acknowledged: MutableList<String> = mutableListOf(),
    var syncThrows: Exception? = null
) : BillingGateway {
    private val updates = kotlinx.coroutines.flow.MutableSharedFlow<dev.dsh.whale.account.billing.PurchaseOutcome>()
    override suspend fun loadProducts(): List<dev.dsh.whale.account.billing.BillingProduct> {
        loadThrows?.let { throw it }
        return productsToReturn
    }
    override suspend fun purchase(productId: String, appAccountToken: UUID?): dev.dsh.whale.account.billing.PurchaseOutcome {
        purchaseThrows?.let { throw it }
        return purchaseOutcome
    }
    override suspend fun sync() { syncThrows?.let { throw it } }
    override suspend fun currentEntitlementPurchases(): List<dev.dsh.whale.account.billing.StorePurchase> = emptyList()
    override fun transactionUpdates(): kotlinx.coroutines.flow.Flow<dev.dsh.whale.account.billing.PurchaseOutcome> = updates
    override suspend fun acknowledgePurchase(purchaseToken: String): Boolean {
        acknowledged.add(purchaseToken)
        return true
    }
}

class BillingStoreNonFakeTest {
    @Test
    fun networkFailureOnVerificationNeverFakesSubscriptionSuccess() = runBlocking {
        val paid = Entitlement(AccountTier.PLUS, source = "play", expiresAtEpochSeconds = 2_000_000_000L)
        var serverOnline = true
        var serverEntitlement = Entitlement(AccountTier.FREE, source = "none")
        val entSource = BillingEntitlementSource {
            if (!serverOnline) throw AccountApiException.Unreachable("offline")
            serverEntitlement
        }
        val gateway = FakePlayGateway(
            productsToReturn = listOf(BillingProduct("dev.dsh.Whale.plus.monthly", AccountTier.PLUS, "Whale Plus", "$2.99", "More hosts", 7)),
            purchaseOutcome = PurchaseOutcome.Success("dev.dsh.Whale.plus.monthly", "order-1", "play-token-1"),
        )
        val verifiedTokens = mutableListOf<String>()
        val verifier = PlayPurchaseVerifier { productId, token ->
            verifiedTokens.add(token)
            if (!serverOnline) throw AccountApiException.Unreachable("offline")
            serverEntitlement
        }
        val store = BillingStore(
            gateway = gateway,
            entitlements = entSource,
            purchaseVerifier = verifier,
            initialAppAccountToken = UUID.fromString("00000000-0000-4000-8000-000000000099"),
        )
        store.loadProducts()
        assertEquals(1, store.products.value.size)
        assertNull(store.productsError.value)

        // Server unreachable during verification -> phase Failed, entitlement stays null, never Purchased, never acked.
        serverOnline = false
        expectSuspendError(BillingException::class.java) { store.purchase(AccountTier.PLUS) }
        assertTrue(store.phase.value is BillingStore.Phase.Failed)
        assertEquals(AccountTier.FREE, store.entitlement.value?.tier ?: AccountTier.FREE)
        assertTrue(gateway.acknowledged.isEmpty())

        // Server returns free (hasn't credited Play purchase yet) -> Pending, NOT Purchased.
        serverOnline = true
        serverEntitlement = Entitlement(AccountTier.FREE)
        store.purchase(AccountTier.PLUS)
        assertTrue(store.phase.value is BillingStore.Phase.Pending)
        assertEquals(AccountTier.FREE, store.tier)

        // Server confirms plus -> Purchased(PLUS) and token acknowledged once.
        serverEntitlement = paid
        store.purchase(AccountTier.PLUS)
        assertEquals(BillingStore.Phase.Purchased(AccountTier.PLUS), store.phase.value)
        assertEquals(AccountTier.PLUS, store.tier)
        assertEquals(listOf("play-token-1"), gateway.acknowledged)

        // Unverified outcome fails explicitly.
        val unverifiedGw = FakePlayGateway(purchaseOutcome = PurchaseOutcome.Unverified("p", "bad signature"))
        val store2 = BillingStore(unverifiedGw, entitlements = entSource, initialAppAccountToken = UUID.randomUUID())
        expectSuspendError(BillingException.Unverified::class.java) { store2.purchase(AccountTier.PLUS) }
        assertTrue(store2.phase.value is BillingStore.Phase.Failed)
    }

    @Test
    fun unsignedInAndProductLoadFailureAndPlayUnavailable() = runBlocking {
        val gw = FakePlayGateway(loadThrows = BillingException.PlayUnavailable("no play"))
        val store = BillingStore(gw)
        store.loadProducts()
        assertTrue(store.products.value.isEmpty())
        assertNotNull(store.productsError.value)
        expectSuspendError(BillingException.NotSignedIn::class.java) { store.purchase(AccountTier.PLUS) }
        assertFalse(store.phase.value is BillingStore.Phase.Purchased)

        val gw2 = FakePlayGateway(purchaseThrows = BillingException.PlayUnavailable("no play services"))
        val store2 = BillingStore(gw2, initialAppAccountToken = UUID.randomUUID())
        expectSuspendError(BillingException.PlayUnavailable::class.java) { store2.purchase(AccountTier.PRO) }
        assertTrue(store2.phase.value is BillingStore.Phase.Failed)
        assertEquals(AccountTier.FREE, store2.tier)
    }
}
