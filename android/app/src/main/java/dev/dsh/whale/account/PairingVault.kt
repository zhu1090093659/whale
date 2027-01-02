package dev.dsh.whale.account

import kotlinx.coroutines.CancellationException
import java.net.URI
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.arrayOrNull
import dev.dsh.whale.core.long
import dev.dsh.whale.core.string

object VaultStrings {
    const val KEY_KEY_MISSING = "vault_key_missing"
    const val KEY_MISSING = "Pair again on this phone."
    const val KEY_BAD_KEY_LENGTH = "vault_bad_key_length"
    const val BAD_KEY_LENGTH = "Pair again on this phone; its saved key is damaged."
    const val KEY_AUTH_FAILED = "vault_authentication_failed"
    const val AUTH_FAILED = "Pair again on this phone; the saved pairing couldn't be verified."
    const val KEY_KEY_MISMATCH = "vault_key_mismatch"
    const val KEY_MISMATCH = "Pair again on this phone; another phone paired since."
    const val KEY_MALFORMED = "vault_malformed_record"
    const val MALFORMED = "Pair again on this phone; the saved pairing can't be read."
    const val KEY_INVALID_HOST_ID = "vault_invalid_host_id"
    const val INVALID_HOST_ID = "This host can't be saved to the account; pair it again from here."
    const val KEY_HOST_ROUTES_UNAVAILABLE = "vault_host_routes_unavailable"
    const val HOST_ROUTES_UNAVAILABLE = "This build can't reach the hosts saved on the account."

    val all: Map<String, String> = mapOf(
        KEY_KEY_MISSING to KEY_MISSING,
        KEY_BAD_KEY_LENGTH to BAD_KEY_LENGTH,
        KEY_AUTH_FAILED to AUTH_FAILED,
        KEY_KEY_MISMATCH to KEY_MISMATCH,
        KEY_MALFORMED to MALFORMED,
        KEY_INVALID_HOST_ID to INVALID_HOST_ID,
        KEY_HOST_ROUTES_UNAVAILABLE to HOST_ROUTES_UNAVAILABLE,
    )
}

sealed class PairingVaultException(
    override val stringKey: String,
    override val userMessage: String,
) : Exception(userMessage), UserFacingError {
    data object KeyMissing : PairingVaultException(VaultStrings.KEY_KEY_MISSING, VaultStrings.KEY_MISSING)
    data class BadKeyLength(val size: Int) : PairingVaultException(VaultStrings.KEY_BAD_KEY_LENGTH, VaultStrings.BAD_KEY_LENGTH)
    data object AuthenticationFailed : PairingVaultException(VaultStrings.KEY_AUTH_FAILED, VaultStrings.AUTH_FAILED)
    data class KeyMismatch(val keyId: String) : PairingVaultException(VaultStrings.KEY_KEY_MISMATCH, VaultStrings.KEY_MISMATCH)
    data class MalformedRecord(val detail: String) : PairingVaultException(VaultStrings.KEY_MALFORMED, VaultStrings.MALFORMED)
    data class InvalidHostId(val hostId: String) : PairingVaultException(VaultStrings.KEY_INVALID_HOST_ID, VaultStrings.INVALID_HOST_ID)
    data object HostRoutesUnavailable : PairingVaultException(VaultStrings.KEY_HOST_ROUTES_UNAVAILABLE, VaultStrings.HOST_ROUTES_UNAVAILABLE)
}

data class PairingSnapshot(
    val origin: String,
    val deviceToken: String,
    val deviceID: String,
    val savedAtEpochSeconds: Long,
) {
    override fun toString(): String =
        "PairingSnapshot(origin=" + origin + ", deviceToken=<redacted>, deviceID=" + deviceID + ")"
}

data class PairingEntry(
    val hostId: String,
    val origin: String,
    val token: String,
    val deviceId: String,
    val relayOrigin: String? = null,
    val alias: String? = null,
    val savedAtEpochSeconds: Long,
    val relayProvider: String? = null,
    val publicOrigin: String? = null,
    val routeId: String? = null,
    val relayPin: String? = null,
) {
    override fun toString(): String =
        "PairingEntry(hostId=" + hostId + ", origin=" + origin + ", token=<redacted>)"

    fun standaloneInspection(): dev.dsh.whale.core.StandaloneGroupInspection =
        dev.dsh.whale.core.inspectStandaloneGroup(
            relayProvider, publicOrigin, routeId, relayPin, origin = origin, relayOrigin = relayOrigin,
        )
}

data class VaultRestoreFailure(val hostId: String, val reason: PairingVaultException)

data class VaultRestoreReport(
    val entries: List<PairingEntry>,
    val failures: List<VaultRestoreFailure>,
)

interface PairingVaultTransport {
    suspend fun uploadVault(ciphertext: String, nonce: String, keyId: String)
    suspend fun fetchVault(): PairingVaultRecord?
    suspend fun uploadVault(hostId: String, ciphertext: String, nonce: String, keyId: String) {
        throw PairingVaultException.HostRoutesUnavailable
    }
    suspend fun fetchVaults(): List<PairingVaultHostRecord> {
        throw PairingVaultException.HostRoutesUnavailable
    }
    suspend fun deleteVault(hostId: String) {
        throw PairingVaultException.HostRoutesUnavailable
    }
}

/** AES-256-GCM sealing compatible with CryptoKit AES.GCM (ciphertext || 16-byte tag, 12-byte nonce). */
object VaultCipher {
    const val NONCE_BYTES = 12
    const val TAG_BYTES = 16

    data class Sealed(val ciphertext: ByteArray, val nonce: ByteArray, val keyId: String) {
        override fun equals(other: Any?): Boolean = other is Sealed &&
            ciphertext.contentEquals(other.ciphertext) && nonce.contentEquals(other.nonce) && keyId == other.keyId
        override fun hashCode(): Int = ciphertext.contentHashCode() * 31 + keyId.hashCode()
        override fun toString(): String = "Sealed(ciphertext=<encrypted " + ciphertext.size + "B>, keyId=" + keyId + ")"
    }

    fun keyId(key: ByteArray): String =
        key.copyOf(PairingVault.KEY_ID_BYTE_COUNT).joinToString("") { String.format(java.util.Locale.US, "%02x", it.toInt() and 0xFF) }

    fun seal(plaintext: ByteArray, key: ByteArray): Sealed {
        if (key.size != PairingVault.KEY_BYTE_COUNT) throw PairingVaultException.BadKeyLength(key.size)
        val nonce = ByteArray(NONCE_BYTES)
        SecureRandom().nextBytes(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val sealed = cipher.doFinal(plaintext)
        return Sealed(sealed, nonce, keyId(key))
    }

    fun open(ciphertext: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        if (nonce.size != NONCE_BYTES) throw PairingVaultException.MalformedRecord("nonce is " + nonce.size + " bytes")
        if (ciphertext.size <= TAG_BYTES) throw PairingVaultException.MalformedRecord("ciphertext is shorter than one tag")
        if (key.size != PairingVault.KEY_BYTE_COUNT) throw PairingVaultException.BadKeyLength(key.size)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw PairingVaultException.AuthenticationFailed
        } catch (e: java.security.GeneralSecurityException) {
            throw PairingVaultException.AuthenticationFailed
        }
    }
}

internal data class VaultPayload(
    val hostId: String,
    val origin: String,
    val deviceToken: String,
    val deviceId: String,
    val relayOrigin: String?,
    val alias: String?,
    val savedAtEpochSeconds: Long,
    val relayProvider: String? = null,
    val publicOrigin: String? = null,
    val routeId: String? = null,
    val relayPin: String? = null,
) {
    override fun toString(): String = "VaultPayload(hostId=" + hostId + ", deviceToken=<redacted>)"

    fun toJson(): JsonObject = buildJsonObject {
        put("hostId", hostId)
        put("origin", origin)
        relayOrigin?.let { put("relayOrigin", it) }
        alias?.let { put("alias", it) }
        put("deviceToken", deviceToken)
        put("deviceId", deviceId)
        put("savedAt", savedAtEpochSeconds)
        relayProvider?.let { put("relayProvider", it) }
        publicOrigin?.let { put("publicOrigin", it) }
        routeId?.let { put("routeId", it) }
        relayPin?.let { put("relayPin", it) }
    }

    companion object {
        fun fromJson(obj: JsonObject): VaultPayload = VaultPayload(
            hostId = obj.string("hostId") ?: "",
            origin = obj.string("origin") ?: throw PairingVaultException.MalformedRecord("plaintext missing origin"),
            relayOrigin = obj.string("relayOrigin"),
            alias = obj.string("alias"),
            deviceToken = obj.string("deviceToken")
                ?: throw PairingVaultException.MalformedRecord("plaintext missing deviceToken"),
            deviceId = obj.string("deviceId")
                ?: throw PairingVaultException.MalformedRecord("plaintext missing deviceId"),
            savedAtEpochSeconds = obj.long("savedAt")
                ?: throw PairingVaultException.MalformedRecord("plaintext missing savedAt"),
            relayProvider = obj.string("relayProvider"),
            publicOrigin = obj.string("publicOrigin"),
            routeId = obj.string("routeId"),
            relayPin = obj.string("relayPin"),
        ).also { payload ->
            val group = dev.dsh.whale.core.inspectStandaloneGroup(
                payload.relayProvider, payload.publicOrigin, payload.routeId, payload.relayPin,
                origin = payload.origin, relayOrigin = payload.relayOrigin,
            )
            if (group is dev.dsh.whale.core.StandaloneGroupInspection.Invalid) {
                throw PairingVaultException.MalformedRecord("standalone group invalid: " + group.failure.code.wire)
            }
            if (group is dev.dsh.whale.core.StandaloneGroupInspection.Valid && !HostMatch.hasValidDeviceId(payload.deviceId)) {
                throw PairingVaultException.MalformedRecord("standalone deviceId missing")
            }
        }
    }
}

interface PairingOriginStore {
    fun loadOrigin(): String?
    fun storeOrigin(origin: String)
}

class PrefsPairingOriginStore(
    private val prefs: KeyValuePrefs,
    private val key: String = "WhaleOrigin",
) : PairingOriginStore {
    override fun loadOrigin(): String? = prefs.getString(key)
    override fun storeOrigin(origin: String) {
        prefs.putString(key, origin)
    }
}

data class PairingDeletion(
    val hostId: String,
    val rowCiphertext: String?,
    val accountId: String? = null,
    val deletedAtEpochSeconds: Long,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("hostId", hostId)
        rowCiphertext?.let { put("rowCiphertext", it) }
        accountId?.let { put("accountId", it) }
        put("deletedAt", deletedAtEpochSeconds)
    }
}

interface PairingDeletionStore {
    fun pendingDeletions(): List<PairingDeletion>
    fun rememberDeletion(deletion: PairingDeletion)
    fun clearDeletion(hostId: String)
}

class PrefsPairingDeletionStore(
    private val prefs: KeyValuePrefs,
    private val key: String = "WhaleForgottenVaultRows",
) : PairingDeletionStore {
    override fun pendingDeletions(): List<PairingDeletion> {
        val raw = prefs.getString(key) ?: return emptyList()
        val arr = runCatching { WireJson.parseToJsonElement(raw).arrayOrNull }.getOrNull() ?: return emptyList()
        return arr.mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val hostId = obj.string("hostId")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val deletedAt = obj.long("deletedAt") ?: return@mapNotNull null
            PairingDeletion(hostId, obj.string("rowCiphertext"), obj.string("accountId"), deletedAt)
        }
    }

    override fun rememberDeletion(deletion: PairingDeletion) {
        if (deletion.hostId.isEmpty()) return
        val rows = pendingDeletions()
        if (rows.any { it.hostId == deletion.hostId }) return
        prefs.putString(key, JsonArray((rows + deletion).map { it.toJson() }).toString())
    }

    override fun clearDeletion(hostId: String) {
        val kept = pendingDeletions().filter { it.hostId != hostId }
        if (kept.isEmpty()) prefs.remove(key) else prefs.putString(key, JsonArray(kept.map { it.toJson() }).toString())
    }
}

class PairingVault(
    private val transport: PairingVaultTransport,
    private val keys: VaultKeyStoring,
    private val credentials: DeviceCredentialVault,
    private val origins: PairingOriginStore,
    private val deletions: PairingDeletionStore,
    private val accountScope: suspend () -> String? = { null },
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
) {
    enum class KeyState { READY, MISSING }

    private val mutex = Mutex()

    fun keyState(): KeyState {
        val key = keys.loadKey()
        return if (key == null || key.isEmpty()) KeyState.MISSING else KeyState.READY
    }

    suspend fun save(origin: String, token: String, deviceID: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) throw PairingVaultException.MalformedRecord("empty device token")
        mutex.withLock {
            val sealed = sealPayload(
                VaultPayload("", origin, trimmed, deviceID, null, null, nowEpochSeconds()),
            )
            transport.uploadVault(b64Encode(sealed.ciphertext), b64Encode(sealed.nonce), sealed.keyId)
        }
    }

    suspend fun restore(): PairingSnapshot? {
        val record = transport.fetchVault() ?: return null
        return mutex.withLock {
            val key = openingKey()
            val payload = openPayload(record.keyId, record.ciphertext, record.nonce, key)
            if (!isValidOriginString(payload.origin)) throw PairingVaultException.MalformedRecord("origin is not a URL")
            credentials.saveDeviceToken(payload.deviceToken, payload.deviceId)
            origins.storeOrigin(payload.origin)
            PairingSnapshot(payload.origin, payload.deviceToken, payload.deviceId, payload.savedAtEpochSeconds)
        }
    }

    suspend fun save(entry: PairingEntry) {
        val trimmed = entry.token.trim()
        if (trimmed.isEmpty()) throw PairingVaultException.MalformedRecord("empty device token")
        if (!isServableHostId(entry.hostId)) throw PairingVaultException.InvalidHostId(entry.hostId)
        val group = entry.standaloneInspection()
        if (group is dev.dsh.whale.core.StandaloneGroupInspection.Invalid) {
            throw PairingVaultException.MalformedRecord("standalone group invalid: " + group.failure.code.wire)
        }
        if (group is dev.dsh.whale.core.StandaloneGroupInspection.Valid && !HostMatch.hasValidDeviceId(entry.deviceId)) {
            throw PairingVaultException.MalformedRecord("standalone deviceId missing")
        }
        mutex.withLock {
            val sealed = sealPayload(
                VaultPayload(
                    entry.hostId, entry.origin, trimmed, entry.deviceId, entry.relayOrigin, entry.alias,
                    entry.savedAtEpochSeconds, entry.relayProvider, entry.publicOrigin, entry.routeId, entry.relayPin,
                ),
            )
            transport.uploadVault(entry.hostId, b64Encode(sealed.ciphertext), b64Encode(sealed.nonce), sealed.keyId)
        }
    }

    suspend fun restoreAll(): List<PairingEntry> = restoreReport().entries

    suspend fun restoreReport(): VaultRestoreReport = mutex.withLock {
        val records = transport.fetchVaults()
        if (records.isEmpty()) return@withLock VaultRestoreReport(emptyList(), emptyList())
        val remembered = deletions.pendingDeletions()
        val account: String? = if (remembered.isEmpty()) null else accountScope()
        val stale = records.filter { record ->
            remembered.any { deletion -> isStale(record, deletion, account) }
        }
        for (record in stale) {
            try {
                transport.deleteVault(record.hostId)
                deletions.clearDeletion(record.hostId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Keep the tombstone so a later restore retries deleting this row.
            }
        }
        val forgotten = stale.map { it.hostId }.toSet()
        val key = openingKey()
        val entries = mutableListOf<PairingEntry>()
        val failures = mutableListOf<VaultRestoreFailure>()
        for (record in records) {
            if (record.hostId in forgotten) continue
            try {
                entries.add(entryFrom(record, key))
            } catch (e: PairingVaultException) {
                failures.add(VaultRestoreFailure(record.hostId, e))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures.add(VaultRestoreFailure(record.hostId, PairingVaultException.MalformedRecord("row unreadable")))
            }
        }
        VaultRestoreReport(entries, failures)
    }

    suspend fun delete(hostId: String) {
        if (!isServableHostId(hostId)) throw PairingVaultException.InvalidHostId(hostId)
        val identity = try {
            transport.fetchVaults().firstOrNull { it.hostId == hostId }?.ciphertext
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        try {
            transport.deleteVault(hostId)
            deletions.clearDeletion(hostId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            deletions.rememberDeletion(PairingDeletion(hostId, identity, accountScope(), nowEpochSeconds()))
            throw e
        }
    }

    /** User-mediated cross-device key export (e.g. QR code between two phones); never sent to the server. */
    suspend fun exportKeyBase64Url(): String = mutex.withLock {
        Pkce.base64Url(openingKey())
    }

    suspend fun importKeyBase64Url(encoded: String) = mutex.withLock {
        val bytes = runCatching {
            Base64.getUrlDecoder().decode(encoded)
        }.getOrNull() ?: throw PairingVaultException.MalformedRecord("vault key is not base64url")
        if (bytes.size != KEY_BYTE_COUNT) throw PairingVaultException.BadKeyLength(bytes.size)
        keys.saveKey(bytes)
    }

    private fun sealPayload(payload: VaultPayload): VaultCipher.Sealed =
        VaultCipher.seal(payload.toJson().toString().toByteArray(Charsets.UTF_8), keyForSaving())

    private fun openingKey(): ByteArray {
        val key = keys.loadKey() ?: throw PairingVaultException.KeyMissing
        if (key.size != KEY_BYTE_COUNT) throw PairingVaultException.BadKeyLength(key.size)
        return key
    }

    private fun keyForSaving(): ByteArray {
        val existing = keys.loadKey()
        if (existing != null) {
            if (existing.size != KEY_BYTE_COUNT) throw PairingVaultException.BadKeyLength(existing.size)
            return existing
        }
        val fresh = ByteArray(KEY_BYTE_COUNT)
        SecureRandom().nextBytes(fresh)
        keys.saveKey(fresh)
        return fresh
    }

    private fun openPayload(keyId: String, ciphertext: String, nonce: String, key: ByteArray): VaultPayload {
        if (keyId != VaultCipher.keyId(key)) throw PairingVaultException.KeyMismatch(keyId)
        val cBytes = runCatching { Base64.getDecoder().decode(ciphertext) }.getOrNull()
            ?: throw PairingVaultException.MalformedRecord("ciphertext is not base64")
        val nBytes = runCatching { Base64.getDecoder().decode(nonce) }.getOrNull()
            ?: throw PairingVaultException.MalformedRecord("nonce is not base64")
        val plain = VaultCipher.open(cBytes, nBytes, key)
        try {
            val obj = WireJson.parseToJsonElement(String(plain, Charsets.UTF_8)) as? JsonObject
                ?: throw PairingVaultException.MalformedRecord("plaintext is not a JSON object")
            return VaultPayload.fromJson(obj)
        } catch (e: PairingVaultException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw PairingVaultException.MalformedRecord("plaintext is not the contract §6 JSON")
        }
    }

    private fun entryFrom(record: PairingVaultHostRecord, key: ByteArray): PairingEntry {
        val p = openPayload(record.keyId, record.ciphertext, record.nonce, key)
        if (!isValidOriginString(p.origin)) throw PairingVaultException.MalformedRecord("origin is not a URL")
        return PairingEntry(
            hostId = record.hostId,
            origin = p.origin,
            token = p.deviceToken,
            deviceId = p.deviceId,
            relayOrigin = p.relayOrigin,
            alias = p.alias?.takeIf { it.isNotEmpty() },
            savedAtEpochSeconds = p.savedAtEpochSeconds,
            relayProvider = p.relayProvider,
            publicOrigin = p.publicOrigin,
            routeId = p.routeId,
            relayPin = p.relayPin,
        )
    }

    private fun b64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    companion object {
        const val KEY_BYTE_COUNT = 32
        const val KEY_ID_BYTE_COUNT = 4
        const val HOST_ID_MAX_LENGTH = 40
        private const val HOST_ID_PATTERN = "^[A-Za-z0-9_-]{1,40}$"

        fun isServableHostId(hostId: String): Boolean =
            hostId.isNotEmpty() && hostId.length <= HOST_ID_MAX_LENGTH && Regex(HOST_ID_PATTERN).matches(hostId)

        fun isStale(record: PairingVaultHostRecord, deletion: PairingDeletion, account: String?): Boolean {
            if (record.hostId != deletion.hostId) return false
            val asked = deletion.accountId?.takeIf { it.isNotEmpty() }
            val current = account?.takeIf { it.isNotEmpty() }
            val sameAccount: Boolean? = if (asked != null && current != null) asked == current else null
            if (sameAccount == false) return false
            val claimed = deletion.rowCiphertext
            if (!claimed.isNullOrEmpty()) return record.ciphertext == claimed
            return sameAccount == true
        }

        private fun isValidOriginString(text: String): Boolean {
            val uri = runCatching { URI(text) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase() ?: return false
            return scheme in setOf("ws", "wss", "http", "https") && !uri.rawAuthority.isNullOrBlank()
        }
    }
}

class VaultBridge(
    private val vault: PairingVault,
    private val log: EventLog? = null,
) {
    sealed interface State {
        data object Idle : State
        data class Restored(val snapshot: PairingSnapshot) : State
        data class NeedsPairing(val reason: String) : State
        data class Failed(val reason: String) : State
    }

    private val mutex = Mutex()
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    suspend fun adopt(): State = mutex.withLock {
        val current = _state.value
        if (current is State.Restored) return@withLock current
        when (vault.keyState()) {
            PairingVault.KeyState.MISSING -> {
                State.NeedsPairing(VaultStrings.KEY_MISSING)
            }
            PairingVault.KeyState.READY -> try {
                val snapshot = vault.restore()
                if (snapshot != null) State.Restored(snapshot) else State.Idle
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = when (e) {
                    is PairingVaultException -> e.userMessage
                    is AccountApiException -> e.userMessage
                    else -> VaultStrings.MALFORMED
                }
                val needsPairing = e is PairingVaultException.KeyMissing ||
                    e is PairingVaultException.KeyMismatch || e is PairingVaultException.BadKeyLength
                if (needsPairing) State.NeedsPairing(reason) else State.Failed(reason)
            }
        }.also {
            _state.value = it
            log?.write("VAULT", "vault adoption state: " + it.javaClass.simpleName)
        }
    }

    suspend fun remember(origin: String, token: String, deviceID: String): Boolean {
        if (token.trim().isEmpty()) return false
        return try {
            vault.save(origin, token, deviceID)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log?.write("VAULT", "pairing vault save failed: " + (e.javaClass.simpleName))
            false
        }
    }

    fun reset() {
        _state.value = State.Idle
    }
}

data class VaultAdoption(
    val relayOrigin: String,
    val lanOrigin: String?,
    val reason: Reason,
    val vaultOrigin: String?,
) {
    enum class Reason(val wire: String) {
        OVERRIDDEN_BY_LAUNCH("overridden-by-launch"),
        ADOPTED_AS_LAN("adopted-as-lan"),
        IGNORED_KEPT_RELAY("ignored-kept-relay"),
        NO_ADDRESS("no-address"),
    }

    constructor(relay: String, lan: String?, vault: String?, launched: String? = null) : this(
        relayOrigin = relay,
        lanOrigin = when {
            launched != null -> lan
            vault == null -> lan
            vault == relay -> lan
            else -> vault
        },
        reason = when {
            launched != null -> Reason.OVERRIDDEN_BY_LAUNCH
            vault == null -> Reason.NO_ADDRESS
            vault == relay -> Reason.IGNORED_KEPT_RELAY
            else -> Reason.ADOPTED_AS_LAN
        },
        vaultOrigin = vault,
    )

    companion object {
        fun missing(entries: List<PairingEntry>, local: List<PairedHost>): List<PairingEntry> {
            val held = local.map { it.vaultHostId }.filter { it.isNotEmpty() }.toSet()
            return entries.filter { entry ->
                if (entry.hostId in held) return@filter false
                val group = entry.standaloneInspection()
                val alreadyHeldByDestination =
                    group is dev.dsh.whale.core.StandaloneGroupInspection.Valid &&
                        local.any { host ->
                            dev.dsh.whale.account.HostMatch.sameStandaloneBinding(host, group.binding)
                        }
                !alreadyHeldByDestination
            }
        }
    }
}
