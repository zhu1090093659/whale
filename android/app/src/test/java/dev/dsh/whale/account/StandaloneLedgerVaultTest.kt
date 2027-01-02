package dev.dsh.whale.account

import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.StandaloneErrorCode
import dev.dsh.whale.core.StandaloneRelay
import dev.dsh.whale.core.StandaloneRelayBinding
import dev.dsh.whale.core.StandaloneSessionState
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StandaloneLedgerVaultTest {

    private val routeA: String = StandaloneRelay.encodeBase64Url(ByteArray(16) { it.toByte() })
    private val routeB: String = StandaloneRelay.encodeBase64Url(ByteArray(16) { (it + 40).toByte() })
    private val pin1: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 3).toByte() })
    private val pin2: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 9).toByte() })

    private fun ledger(): HostLedger {
        val prefs = InMemoryKeyValuePrefs()
        return HostLedger(prefs, EncryptedHostSecretVault(prefs, JvmTestCipher()), PrefsPairingOriginStore(prefs))
    }

    private fun standaloneHost(
        id: String,
        routeId: String,
        publicOrigin: String = "wss://203.0.113.50:8443",
        pin: String? = null,
        lan: String? = null,
        deviceId: String = "dev-$id",
        vaultId: String = "vh-$id",
    ) = PairedHost(
        id = id,
        alias = id,
        origin = lan ?: publicOrigin,
        relayOrigin = publicOrigin,
        deviceId = deviceId,
        pairedAtEpochSeconds = 100,
        lastUsedAtEpochSeconds = 100,
        vaultHostId = vaultId,
        relayProvider = "standalone-v1",
        publicOrigin = publicOrigin,
        routeId = routeId,
        relayPin = pin,
    )

    @Test fun pairedHostJsonRoundTripsStandaloneFieldsAndLegacyJsonStaysLegacy() {
        val h = standaloneHost("hA", routeA, pin = null, lan = "ws://192.168.1.30:8099")
        val restored = PairedHost.fromJson(h.toJson())
        assertEquals(h, restored)
        assertEquals(h.publicOrigin, restored.configuredOrigin())
        assertEquals("ws://192.168.1.30:8099", restored.standaloneLanOrigin())
        assertTrue(restored.standaloneSessionState() is StandaloneSessionState.Active)

        val ipPinHost = standaloneHost("hIP", routeB, publicOrigin = "wss://203.0.113.20:9443", pin = pin1)
        val ipRestored = PairedHost.fromJson(ipPinHost.toJson())
        assertEquals(pin1, ipRestored.relayPin)
        assertEquals("wss://203.0.113.20:9443", ipRestored.configuredOrigin())

        val legacy = PairedHost("l1", "Mac", "wss://abc.dsh-market.com", null, "d1", 1, 2)
        val legacyRestored = PairedHost.fromJson(legacy.toJson())
        assertNull(legacyRestored.relayProvider)
        assertTrue(legacyRestored.standaloneInspection() is dev.dsh.whale.core.StandaloneGroupInspection.Absent)
        assertTrue(legacyRestored.standaloneSessionState() is StandaloneSessionState.Disabled)
    }

    @Test fun partialOrUnknownStandaloneGroupNeverDowngradesAndLedgerAddRejectsIt() {
        val prefs = InMemoryKeyValuePrefs()
        // Simulate stored JSON from newer build with unknown provider or partial group.
        val partialJson = """[{"id":"p1","alias":"p","origin":"wss://relay.example.org","relayOrigin":"wss://relay.example.org","deviceId":"d","pairedAt":1,"lastUsedAt":1,"vaultHostId":"vh-p","publicOrigin":"wss://relay.example.org"}]"""
        prefs.putString(HostLedger.HOSTS_KEY, partialJson)
        val l = HostLedger(prefs, EncryptedHostSecretVault(prefs, JvmTestCipher()), PrefsPairingOriginStore(prefs))
        val storedRow = l.host("p1")!!
        assertTrue(storedRow.standaloneSessionState() is StandaloneSessionState.Blocked)
        assertFalse(HostMatch.sameHost(storedRow, "wss://relay.example.org", "wss://relay.example.org", null))
        assertFalse(l.officialRouteAllowed("p1"))

        // Adding corrupt group via API throws and never touches stored rows or credentials.
        val before = l.hosts
        try {
            l.add(standaloneHost("bad", routeA).copy(routeId = "bad-route"), "tok")
            throw AssertionError("expected StandaloneBindingException")
        } catch (_: dev.dsh.whale.core.StandaloneBindingException) {
        }
        assertEquals(before.map { it.id }.toSet(), l.hosts.map { it.id }.toSet())

        // Unknown provider group never converts to official quota bypass nor legacy.
        val unknown = standaloneHost("u1", routeA).copy(relayProvider = "standalone-v9")
        assertTrue(unknown.standaloneSessionState() is StandaloneSessionState.Blocked)
    }

    @Test fun hostMatchAndAdditionalIssueDistinguishSharedOriginRoutes() {
        val a = standaloneHost("A", routeA, pin = pin1, lan = "ws://192.168.1.11:8080")
        val b = standaloneHost("B", routeB, pin = null, lan = null)
        assertFalse(HostMatch.sameHost(a, b.publicOrigin, b.relayOrigin, null))
        assertTrue(HostMatch.sameStandaloneBinding(a, a.standaloneBindingOrNull()!!.copy(relayPin = pin2))) // pin rotation same route
        assertFalse(HostMatch.sameStandaloneBinding(a, b.standaloneBindingOrNull()!!))

        // Pre-pair check: scanning route B does not report ALREADY_PAIRED merely because A shares origin.
        val parsedB = BootstrapToken(
            token = "tok-b",
            origin = b.origin,
            relayOrigin = b.relayOrigin,
            standalone = b.standaloneBindingOrNull()!!,
        )
        assertNull(dev.dsh.whale.additionalHostIssue(parsedB, listOf(a)))
        // Re-scanning same triple A (pin update or token refresh) is also allowed to update in place.
        val parsedA2 = BootstrapToken(token = "tok-a2", origin = a.origin, relayOrigin = a.relayOrigin, standalone = a.standaloneBindingOrNull()!!.copy(relayPin = pin2))
        assertNull(dev.dsh.whale.additionalHostIssue(parsedA2, listOf(a)))
    }


    @Test fun vaultRoundTripsTwoRoutesOnSameOriginWithoutMergingOrOverwritingTokens() = runBlocking {
        val transport = FakeVaultTransport()
        val keyStore = InMemoryVaultKeys()
        val prefs = InMemoryKeyValuePrefs()
        val vault = PairingVault(
            transport, keyStore, DummyDeviceCredentialVault(), PrefsPairingOriginStore(prefs), PrefsPairingDeletionStore(prefs),
            nowEpochSeconds = { 1000L },
        )
        val originShared = "wss://203.0.113.50:8443"
        val eA = PairingEntry("vh-A", originShared, "token-A", "dev-A", originShared, "Host A", 100L,
            relayProvider = "standalone-v1", publicOrigin = originShared, routeId = routeA, relayPin = pin1)
        val eB = PairingEntry("vh-B", "ws://192.168.1.12:8080", "token-B", "dev-B", originShared, "Host B", 101L,
            relayProvider = "standalone-v1", publicOrigin = originShared, routeId = routeB, relayPin = null)
        vault.save(eA)
        vault.save(eB)

        val restored = vault.restoreAll().sortedBy { it.hostId }
        assertEquals(2, restored.size)
        assertEquals(listOf("vh-A", "vh-B"), restored.map { it.hostId })
        assertEquals("token-A", restored[0].token)
        assertEquals("token-B", restored[1].token)
        assertEquals(routeA, restored[0].routeId)
        assertEquals(pin1, restored[0].relayPin)
        assertEquals(routeB, restored[1].routeId)
        assertEquals("ws://192.168.1.12:8080", restored[1].origin)
        assertEquals(originShared, restored[1].relayOrigin)

        // Save with incomplete group rejected before upload.
        try {
            vault.save(eB.copy(hostId = "vh-bad", routeId = null))
            throw AssertionError("expected MalformedRecord")
        } catch (_: PairingVaultException.MalformedRecord) {
        }
        assertFalse(transport.rows.containsKey("vh-bad"))
    }

    @Test fun vaultMalformedStandaloneRowsFailPerRowWithoutDroppingValidRows() = runBlocking {
        val transport = FakeVaultTransport()
        val keys = InMemoryVaultKeys()
        val prefs = InMemoryKeyValuePrefs()
        val vault = PairingVault(
            transport, keys, DummyDeviceCredentialVault(), PrefsPairingOriginStore(prefs), PrefsPairingDeletionStore(prefs),
            nowEpochSeconds = { 2000L },
        )
        val originShared = "wss://relay.example.com:8443"
        val goodOrigin = "wss://203.0.113.99:8443"
        vault.save(PairingEntry("vh-good", goodOrigin, "good-token", "dev-g", goodOrigin, "Good", 50L,
            relayProvider = "standalone-v1", publicOrigin = goodOrigin, routeId = routeA, relayPin = pin1))

        val key = keys.loadKey()!!
        fun forge(hostId: String, json: String) {
            val sealed = VaultCipher.seal(json.toByteArray(Charsets.UTF_8), key)
            transport.rows[hostId] = PairingVaultHostRecord(
                hostId,
                Base64.getEncoder().encodeToString(sealed.ciphertext),
                Base64.getEncoder().encodeToString(sealed.nonce),
                sealed.keyId,
                100L,
            )
        }
        forge("row-partial", """{"hostId":"row-partial","origin":"$originShared","deviceToken":"tok-x","deviceId":"d1","savedAt":10,"relayProvider":"standalone-v1","publicOrigin":"$originShared"}""")
        forge("row-version", """{"hostId":"row-version","origin":"$originShared","deviceToken":"tok-y","deviceId":"d2","savedAt":11,"relayProvider":"standalone-v2","publicOrigin":"$originShared","routeId":"$routeB"}""")
        forge("row-domain-pin", """{"hostId":"row-domain-pin","origin":"$originShared","deviceToken":"tok-z","deviceId":"d3","savedAt":12,"relayProvider":"standalone-v1","publicOrigin":"$originShared","routeId":"$routeB","relayPin":"$pin1"}""")

        val report = vault.restoreReport()
        assertEquals(listOf("vh-good"), report.entries.map { it.hostId })
        assertEquals(setOf("row-partial", "row-version", "row-domain-pin"), report.failures.map { it.hostId }.toSet())
        for (f in report.failures) assertTrue(f.reason is PairingVaultException.MalformedRecord)

        // Adopting good row into local ledger while another route on same origin already exists never merges.
        val l = ledger()
        val existingB = standaloneHost("localB", routeB)
        l.add(existingB, "existing-B-token")
        val added = l.adoptMissing(report.entries)
        assertEquals(1, added)
        assertEquals(2, l.hosts.size)
        assertEquals("existing-B-token", l.token(existingB.id))
        val goodLocal = l.hosts.first { it.id != existingB.id }
        assertEquals("good-token", l.token(goodLocal.id))
        assertEquals(pin1, goodLocal.relayPin)
        assertEquals(routeA, goodLocal.routeId)
    }

    @Test fun officialTwoHostQuotaStillEnforcedWhilePureStandaloneAndVaultSkipLimitContinue() = runBlocking {
        val l = ledger()
        val off1 = PairedHost("o1", "Off1", "wss://aaaaaaaaaaaaaaaa.dsh-market.com", "wss://aaaaaaaaaaaaaaaa.relay.chatwithai.icu", "d1", 1, 1, vaultHostId = "vh-o1")
        val off2WithLan = PairedHost("o2", "Off2", "ws://192.168.1.5:8099", "wss://bbbbbbbbbbbbbbbb.dsh-market.com", "d2", 1, 1, vaultHostId = "vh-o2")
        l.add(off1, "tok-o1")
        l.add(off2WithLan, "tok-o2")
        assertEquals(2, l.hosts.count(HostQuota::usesOfficial))

        // Official third rejected by direct add, pure standalone unlimited.
        try {
            l.add(PairedHost("o3", "Off3", "wss://cccccccccccccccc.dsh-market.com", null, "d3", 1, 1), "tok-o3")
            throw AssertionError("expected quota exception")
        } catch (_: HostQuotaException) {
        }
        l.add(standaloneHost("s1", routeA), "tok-s1")
        assertEquals(3, l.hosts.size)
        assertEquals(2, l.hosts.count(HostQuota::usesOfficial))

        // Cloud restore: [official overflow row, standalone A, standalone B] -> skips overflow, adopts both standalones, keeps prior active.
        val prevActive = l.activeId
        val entries = listOf(
            PairingEntry("vh-off3", "wss://cccccccccccccccc.dsh-market.com", "tok-off3", "d-off3", null, "Cloud Official", 10L),
            PairingEntry("vh-s2", "wss://relay.example.org:8443", "tok-s2", "dev-s2", "wss://relay.example.org:8443", "S2", 11L,
                relayProvider = "standalone-v1", publicOrigin = "wss://relay.example.org:8443", routeId = routeB),
            PairingEntry("vh-s3", "wss://relay2.example.org", "tok-s3", "dev-s3", "wss://relay2.example.org", "S3", 12L,
                relayProvider = "standalone-v1", publicOrigin = "wss://relay2.example.org", routeId = routeA),
        )
        var limitHits = 0
        val added = l.adoptMissing(entries) { limitHits++ }
        assertEquals(1, limitHits)
        assertEquals(2, added)
        assertNull(l.hosts.firstOrNull { it.vaultHostId == "vh-off3" })
        assertNotNull(l.hosts.firstOrNull { it.vaultHostId == "vh-s2" })
        assertNotNull(l.hosts.firstOrNull { it.vaultHostId == "vh-s3" })
        assertEquals(prevActive, l.activeId) // pre-existing active host unchanged on non-empty adoption
        assertEquals(2, l.hosts.count(HostQuota::usesOfficial)) // old records never deleted

        // Adopting a vault row for an already-held local standalone triple must NOT overwrite local token.
        val s2Local = l.hosts.first { it.vaultHostId == "vh-s2" }
        val sameTripleOtherPhoneRow = PairingEntry("vh-s2-otherphone", s2Local.origin, "other-phone-token", "dev-other", s2Local.relayOrigin, "S2", 12L,
            relayProvider = "standalone-v1", publicOrigin = s2Local.publicOrigin, routeId = routeB)
        val addedDup = l.adoptMissing(listOf(sameTripleOtherPhoneRow))
        assertEquals(0, addedDup)
        assertEquals("tok-s2", l.token(s2Local.id))
    }

    @Test fun restoreSnapshotRollsBackInPlaceUpdatesAndRemovesNewHostsAndTokens() {
        val l = ledger()
        val base = PairedHost("base", "Base", "wss://aaaaaaaaaaaaaaaa.dsh-market.com", null, "dev-base", 1, 1)
        l.add(base, "base-token")
        val hostA = standaloneHost("A", routeA, pin = pin1, lan = "ws://192.168.1.20:8080")
        l.add(hostA, "token-A")

        val snapRows = l.hosts
        val snapTokens = snapRows.associate { it.id to l.token(it.id).orEmpty() }
        val snapActive = l.activeId

        // Mutate in place token + pin of A and add B and switch active.
        l.add(hostA.copy(relayPin = pin2), "token-A-NEW")
        val hostB = standaloneHost("B", routeB)
        l.add(hostB, "token-B")
        assertEquals("token-A-NEW", l.token("A"))

        l.restoreSnapshot(snapRows, snapActive, snapTokens)
        assertEquals(snapRows.map { it.id }.toSet(), l.hosts.map { it.id }.toSet())
        assertEquals("token-A", l.token("A"))
        assertEquals(pin1, l.host("A")!!.relayPin)
        assertNull(l.token("B"))
        assertEquals(snapActive, l.activeId)
    }


    @Test fun pairingIdentityGuardRejectsChangedMissingUnknownDeviceIdAndPinConflict() {
        val existing = standaloneHost("A", routeA, deviceId = "dev-A")
        assertNull(HostMatch.standaloneIdentityConflictForPairing(existing, "dev-A"))
        assertNotNull(HostMatch.standaloneIdentityConflictForPairing(existing, "dev-B"))
        assertNotNull(HostMatch.standaloneIdentityConflictForPairing(existing, null))
        assertNotNull(HostMatch.standaloneIdentityConflictForPairing(existing, "unknown"))
        assertNotNull(HostMatch.standaloneIdentityConflictForPairing(existing, "   "))
        assertEquals(StandaloneErrorCode.IDENTITY_CONFLICT,
            HostMatch.standaloneIdentityConflictForPairing(existing, "dev-B")!!.code)
        val blankIdHost = existing.copy(deviceId = "")
        assertNull(HostMatch.standaloneIdentityConflictForPairing(blankIdHost, "dev-new"))
        assertNull(HostMatch.standaloneIdentityConflictForPairing(existing, "dev-A", "host-pin-1", listOf("host-pin-1"), "host-pin-1"))
        assertNotNull(HostMatch.standaloneIdentityConflictForPairing(existing, "dev-A", "host-pin-2", listOf("host-pin-1"), "host-pin-1"))
        assertNull("single known live identity alone does not conflict", HostMatch.standaloneIdentityConflictForPairing(existing, "dev-A", null, emptyList(), "different-live-identity"))
        assertNotNull(HostMatch.standaloneIdentityConflictForPairing(existing, "dev-A", null, listOf("stored-pin-identity"), "different-live-identity"))
    }

    @Test fun vaultConflictingDeviceIdentityNeverMergesOverwritesOrSwitchesOldLocalRow() = runBlocking {
        val l = ledger()
        val localA = standaloneHost("A", routeA, deviceId = "dev-A")
        l.add(localA, "local-token-A")
        val origin = localA.publicOrigin!!

        val conflictingSameRoute = PairingEntry(
            "vh-cloud-other", localA.origin, "cloud-other-token", "dev-B", localA.relayOrigin, "A", 500L,
            relayProvider = "standalone-v1", publicOrigin = origin, routeId = routeA,
        )
        assertTrue(HostMatch.standaloneVaultIdentityConflict(localA, conflictingSameRoute))
        assertFalse("conflicting deviceId must not match local row for Use", HostMatch.matchesVaultEntry(localA, conflictingSameRoute))
        assertEquals(0, l.adoptMissing(listOf(conflictingSameRoute)))
        assertEquals(1, l.hosts.size)
        assertEquals("local-token-A", l.token(localA.id))
        assertEquals("dev-A", l.host(localA.id)!!.deviceId)
        assertEquals(listOf(conflictingSameRoute), HostMatch.vaultIdentityConflicts(listOf(conflictingSameRoute), l.hosts))

        val unknownSaveError = runCatching {
            PairingVault(
                FakeVaultTransport(), InMemoryVaultKeys(), DummyDeviceCredentialVault(),
                PrefsPairingOriginStore(InMemoryKeyValuePrefs()), PrefsPairingDeletionStore(InMemoryKeyValuePrefs()),
            ).save(PairingEntry("vh-u", localA.origin, "tok-u", "unknown", localA.relayOrigin, "U", 1L,
                relayProvider = "standalone-v1", publicOrigin = origin, routeId = routeA))
        }.exceptionOrNull()
        assertTrue(unknownSaveError is PairingVaultException.MalformedRecord)

        val separateRouteB = PairingEntry(
            "vh-route-B", origin, "token-route-B", "dev-route-B", origin, "Route B", 600L,
            relayProvider = "standalone-v1", publicOrigin = origin, routeId = routeB,
        )
        assertFalse(HostMatch.standaloneVaultIdentityConflict(localA, separateRouteB))
        assertEquals(1, l.adoptMissing(listOf(separateRouteB)))
        assertEquals(2, l.hosts.size)
        assertEquals("local-token-A", l.token(localA.id))
        val newRow = l.hosts.first { it.vaultHostId == "vh-route-B" }
        assertNotEquals(localA.id, newRow.id)
        assertEquals("token-route-B", l.token(newRow.id))
        assertEquals(routeB, newRow.routeId)
    }
    private class InMemoryVaultKeys : VaultKeyStoring {
        private var key: ByteArray? = null
        override fun loadKey(): ByteArray? = key
        override fun saveKey(key: ByteArray) { this.key = key.copyOf() }
        override fun deleteKey() { key = null }
    }

    private class DummyDeviceCredentialVault : DeviceCredentialVault {
        private var t: String? = null
        private var d: String? = null
        override fun loadDeviceToken(): String? = t
        override fun loadDeviceID(): String? = d
        override fun saveDeviceToken(token: String, deviceID: String) { t = token; d = deviceID }
        override fun forgetDeviceCredentials() { t = null; d = null }
    }

    private class FakeVaultTransport : PairingVaultTransport {
        val rows = LinkedHashMap<String, PairingVaultHostRecord>()
        private var legacy: PairingVaultRecord? = null
        private var clock = 1L

        override suspend fun uploadVault(ciphertext: String, nonce: String, keyId: String) {
            legacy = PairingVaultRecord(ciphertext, nonce, keyId, clock++)
        }
        override suspend fun fetchVault(): PairingVaultRecord? = legacy
        override suspend fun uploadVault(hostId: String, ciphertext: String, nonce: String, keyId: String) {
            rows[hostId] = PairingVaultHostRecord(hostId, ciphertext, nonce, keyId, clock++)
        }
        override suspend fun fetchVaults(): List<PairingVaultHostRecord> = rows.values.toList()
        override suspend fun deleteVault(hostId: String) { rows.remove(hostId) }
    }
}