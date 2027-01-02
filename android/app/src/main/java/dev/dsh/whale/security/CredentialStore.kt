package dev.dsh.whale.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.ReadTokenCredential
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.string
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class DeviceCredential(
    val deviceToken: String,
    val deviceId: String,
    val signerKind: String,
    val origin: String? = null,
    val hostPublicKey: String? = null,
    val hostIdentity: String? = null,
    val securePinned: Boolean = false,
    val relayProvider: String? = null,
    val publicOrigin: String? = null,
    val routeId: String? = null,
    val relayPin: String? = null,
)

data class PinnedHostSecurity(
    val hostPublicKey: String? = null,
    val hostIdentity: String? = null,
    val securePinned: Boolean = false,
    val origin: String? = null,
    val deviceId: String? = null,
)

object HostKeyPinValidator {
    fun validated(hostPublicKey: String?, hostIdentity: String?): Pair<String?, String?> {
        if (hostPublicKey != null) {
            val spki = SecureSession.decodeCanonicalBase64Url(hostPublicKey)
            SecureSession.publicKeyFromSpkiDer(spki)
            val computed = SecureSession.base64UrlEncode(MessageDigest.getInstance("SHA-256").digest(spki))
            if (hostIdentity != null && hostIdentity != computed) {
                throw IllegalArgumentException("hostIdentity does not match hostPublicKey")
            }
            return hostPublicKey to computed
        }
        if (hostIdentity != null) {
            val digest = SecureSession.decodeCanonicalBase64Url(hostIdentity)
            if (digest.size != 32) throw IllegalArgumentException("hostIdentity must decode to 32 bytes")
        }
        return null to hostIdentity
    }
}

interface SecureSessionStore {
    fun loadPin(origin: String? = null, deviceId: String? = null, hostIdentity: String? = null): PinnedHostSecurity?
    fun savePin(pin: PinnedHostSecurity, resetSecurePinned: Boolean = false): PinnedHostSecurity
    fun loadReadToken(hostIdentity: String, nowMs: Long = System.currentTimeMillis()): ReadTokenCredential?
    fun saveReadToken(credential: ReadTokenCredential)
    fun clearReadToken(hostIdentity: String)
}

class CredentialStore(context: Context) : SecureSessionStore {
    private val preferences = context.applicationContext.getSharedPreferences("whale.credentials.v1", Context.MODE_PRIVATE)

    init {
        sharedInstance = this
    }

    fun load(
        origin: String? = null,
        relayProvider: String? = null,
        publicOrigin: String? = null,
        routeId: String? = null,
    ): DeviceCredential? {
        sharedInstance = this
        val encrypted = preferences.getString(KEY_TOKEN, null) ?: return null
        val token = decrypt(encrypted) ?: return null
        val deviceId = preferences.getString(KEY_DEVICE_ID, null) ?: return null
        val boundOrigin = preferences.getString(KEY_ORIGIN, null)
        val storedProvider = preferences.getString(KEY_RELAY_PROVIDER, null)
        val storedPublicOrigin = preferences.getString(KEY_PUBLIC_ORIGIN, null)
        val storedRouteId = preferences.getString(KEY_ROUTE_ID, null)
        val storedPin = preferences.getString(KEY_RELAY_PIN, null)
        if (relayProvider != null) {
            val expectedOriginKey = dev.dsh.whale.core.StandaloneOrigin.endpointComparisonKey(publicOrigin) ?: return null
            val boundOriginKey = dev.dsh.whale.core.StandaloneOrigin.endpointComparisonKey(boundOrigin) ?: return null
            if (storedProvider != relayProvider || storedPublicOrigin == null || storedRouteId == null || routeId == null ||
                storedRouteId != routeId ||
                dev.dsh.whale.core.StandaloneOrigin.endpointComparisonKey(storedPublicOrigin) != expectedOriginKey ||
                boundOriginKey != expectedOriginKey
            ) return null
        } else if (origin != null) {
            val expected = runCatching { dev.dsh.whale.core.BridgeClient.normalizeOrigin(origin) }.getOrNull() ?: return null
            val normalizedBound = boundOrigin?.let { runCatching { dev.dsh.whale.core.BridgeClient.normalizeOrigin(it) }.getOrNull() }
            if (normalizedBound == null || normalizedBound != expected && !sameOfficialRelayHost(normalizedBound, expected)) return null
        }
        val pin = loadPin(boundOrigin, deviceId)
        val credential = DeviceCredential(
            deviceToken = token,
            deviceId = deviceId,
            signerKind = preferences.getString(KEY_SIGNER, "android-keystore") ?: "android-keystore",
            origin = boundOrigin,
            hostPublicKey = pin?.hostPublicKey,
            hostIdentity = pin?.hostIdentity,
            securePinned = pin?.securePinned == true,
            relayProvider = storedProvider,
            publicOrigin = storedPublicOrigin,
            routeId = storedRouteId,
            relayPin = storedPin,
        )
        rememberLoaded(credential)
        return credential
    }

    fun save(credential: DeviceCredential) {
        sharedInstance = this
        if (credential.hostPublicKey != null || credential.hostIdentity != null || credential.securePinned) {
            savePin(
                PinnedHostSecurity(
                    hostPublicKey = credential.hostPublicKey,
                    hostIdentity = credential.hostIdentity,
                    securePinned = credential.securePinned,
                    origin = credential.origin,
                    deviceId = credential.deviceId,
                ),
            )
        }
        preferences.edit()
            .putString(KEY_TOKEN, encrypt(credential.deviceToken.toByteArray()))
            .putString(KEY_DEVICE_ID, credential.deviceId)
            .putString(KEY_SIGNER, credential.signerKind)
            .putString(KEY_ORIGIN, credential.origin)
            .apply {
                if (credential.relayProvider != null) putString(KEY_RELAY_PROVIDER, credential.relayProvider) else remove(KEY_RELAY_PROVIDER)
                if (credential.publicOrigin != null) putString(KEY_PUBLIC_ORIGIN, credential.publicOrigin) else remove(KEY_PUBLIC_ORIGIN)
                if (credential.routeId != null) putString(KEY_ROUTE_ID, credential.routeId) else remove(KEY_ROUTE_ID)
                if (credential.relayPin != null) putString(KEY_RELAY_PIN, credential.relayPin) else remove(KEY_RELAY_PIN)
            }
            .apply()
        val pin = loadPin(credential.origin, credential.deviceId, credential.hostIdentity)
        rememberLoaded(
            credential.copy(
                hostPublicKey = pin?.hostPublicKey,
                hostIdentity = pin?.hostIdentity,
                securePinned = pin?.securePinned == true || credential.securePinned,
            ),
        )
    }

    /** Clears the active credential slot only; per-host trust pins and read tokens must survive host switches. */
    fun clear() {
        val activeToken = preferences.getString(KEY_TOKEN, null)?.let { decrypt(it) }
        preferences.edit()
            .remove(KEY_TOKEN)
            .remove(KEY_DEVICE_ID)
            .remove(KEY_SIGNER)
            .remove(KEY_ORIGIN)
            .remove(KEY_RELAY_PROVIDER)
            .remove(KEY_PUBLIC_ORIGIN)
            .remove(KEY_ROUTE_ID)
            .remove(KEY_RELAY_PIN)
            .apply()
        if (activeToken != null) loadedByToken.remove(activeToken)
        lastLoaded = null
    }

    @Synchronized
    override fun loadPin(origin: String?, deviceId: String?, hostIdentity: String?): PinnedHostSecurity? =
        HostPinLookup.find(readPins(), origin, deviceId, hostIdentity)?.value

    @Synchronized
    override fun savePin(pin: PinnedHostSecurity, resetSecurePinned: Boolean): PinnedHostSecurity {
        val normalizedKeyPair = HostKeyPinValidator.validated(pin.hostPublicKey, pin.hostIdentity)
        val normalizedOrigin = normalizeOriginOrNull(pin.origin)
        val requested = pin.copy(origin = normalizedOrigin, hostPublicKey = normalizedKeyPair.first, hostIdentity = normalizedKeyPair.second)
        val records = readPins()
        val existingEntry = HostPinLookup.find(records, requested.origin, requested.deviceId, requested.hostIdentity)
        val existing = existingEntry?.value
        val existingKeyPair = HostKeyPinValidator.validated(existing?.hostPublicKey, existing?.hostIdentity)
        val mergedKeyPair = when {
            requested.hostPublicKey == null -> {
                val pk = existingKeyPair.first
                val id = requested.hostIdentity ?: existingKeyPair.second
                HostKeyPinValidator.validated(pk, id)
            }
            existing?.hostPublicKey != null && existing.hostPublicKey != requested.hostPublicKey && !resetSecurePinned ->
                throw IllegalArgumentException("hostPublicKey conflicts with pinned key")
            else -> normalizedKeyPair
        }
        val merged = PinnedHostSecurity(
            hostPublicKey = mergedKeyPair.first,
            hostIdentity = mergedKeyPair.second,
            securePinned = if (resetSecurePinned) requested.securePinned else (existing?.securePinned == true || requested.securePinned),
            origin = requested.origin ?: existing?.origin,
            deviceId = requested.deviceId ?: existing?.deviceId,
        )
        val next = records.toMutableMap()
        if (existingEntry != null) next.remove(existingEntry.key)
        next[pinRecordKey(merged)] = merged
        writePins(next)
        lastLoaded?.let { current ->
            if (HostPinLookup.pinMatches(merged, current.origin, current.deviceId, current.hostIdentity)) {
                rememberLoaded(
                    current.copy(
                        hostPublicKey = merged.hostPublicKey,
                        hostIdentity = merged.hostIdentity,
                        securePinned = merged.securePinned,
                    ),
                )
            }
        }
        return merged
    }

    override fun loadReadToken(hostIdentity: String, nowMs: Long): ReadTokenCredential? {
        val record = preferences.getString("$KEY_READ_TOKEN_PREFIX$hostIdentity", null) ?: return null
        val json = decrypt(record) ?: return null
        val obj = runCatching { WireJson.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return null
        val credential = ReadTokenCredential.fromEncryptedRpcPayload(obj, hostIdentity, nowMs) ?: return null
        return credential.takeIf { it.isUsableAt(nowMs) }
    }

    override fun saveReadToken(credential: ReadTokenCredential) {
        HostKeyPinValidator.validated(null, credential.hostIdentity)
        if (!ReadTokenCredential.isValidTokenFormat(credential.readToken)) {
            throw IllegalArgumentException("readToken format is invalid")
        }
        val json = buildJsonObject {
            put("version", 1)
            put("hostIdentity", credential.hostIdentity)
            put("readToken", credential.readToken)
            put("readTokenExpiresAt", credential.readTokenExpiresAt)
        }.toString()
        preferences.edit()
            .putString("$KEY_READ_TOKEN_PREFIX${credential.hostIdentity}", encrypt(json.toByteArray(Charsets.UTF_8)))
            .apply()
    }

    override fun clearReadToken(hostIdentity: String) {
        preferences.edit().remove("$KEY_READ_TOKEN_PREFIX$hostIdentity").apply()
    }

    private fun readPins(): Map<String, PinnedHostSecurity> {
        val raw = preferences.getString(KEY_PINS_JSON, null) ?: return emptyMap()
        val root = runCatching { WireJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, PinnedHostSecurity>()
        for ((key, value) in root) {
            val obj = value as? JsonObject ?: continue
            val pk = obj.string("hostPublicKey")
            val id = obj.string("hostIdentity")
            val pair = runCatching { HostKeyPinValidator.validated(pk, id) }.getOrNull() ?: continue
            out[key] = PinnedHostSecurity(
                hostPublicKey = pair.first,
                hostIdentity = pair.second,
                securePinned = obj.bool("securePinned") == true,
                origin = obj.string("origin"),
                deviceId = obj.string("deviceId"),
            )
        }
        return out
    }

    private fun writePins(records: Map<String, PinnedHostSecurity>) {
        val root = buildJsonObject {
            for ((key, pin) in records) {
                put(key, buildJsonObject {
                    pin.hostPublicKey?.let { put("hostPublicKey", it) }
                    pin.hostIdentity?.let { put("hostIdentity", it) }
                    put("securePinned", pin.securePinned)
                    pin.origin?.let { put("origin", it) }
                    pin.deviceId?.let { put("deviceId", it) }
                })
            }
        }
        preferences.edit().putString(KEY_PINS_JSON, root.toString()).apply()
    }

    private fun pinRecordKey(pin: PinnedHostSecurity): String {
        val idPart = pin.hostIdentity ?: "no-id"
        val devicePart = pin.deviceId ?: "no-device"
        return "$idPart|$devicePart"
    }

    private fun rememberLoaded(credential: DeviceCredential) {
        lastLoaded = credential
        loadedByToken[credential.deviceToken] = credential
        if (loadedByToken.size > MAX_LOADED_TOKENS) {
            val iterator = loadedByToken.entries.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
    }

    private fun encrypt(plain: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return "v1:" + Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(cipher.doFinal(plain), Base64.NO_WRAP)
    }

    private fun decrypt(record: String): String? = try {
        val parts = record.split(":")
        require(parts.size == 3 && parts[0] == "v1")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(parts[1], Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(parts[2], Base64.NO_WRAP)), Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    private fun key(): SecretKey {
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(WRAP_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val WRAP_ALIAS = "whale-credential-wrap-v1"
        private const val KEY_TOKEN = "device-token"
        private const val KEY_DEVICE_ID = "device-id"
        private const val KEY_SIGNER = "signer-kind"
        private const val KEY_ORIGIN = "origin"
        private const val KEY_RELAY_PROVIDER = "relayProvider"
        private const val KEY_PUBLIC_ORIGIN = "publicOrigin"
        private const val KEY_ROUTE_ID = "routeId"
        private const val KEY_RELAY_PIN = "relayPin"
        private const val KEY_PINS_JSON = "secure-pins-v1"
        private const val KEY_READ_TOKEN_PREFIX = "read-token-v1:"
        private const val MAX_LOADED_TOKENS = 64

        @Volatile
        private var sharedInstance: CredentialStore? = null

        @Volatile
        private var lastLoaded: DeviceCredential? = null

        private val loadedByToken = ConcurrentHashMap<String, DeviceCredential>()

        fun sharedStore(): CredentialStore? = sharedInstance

        fun sharedCredentialForToken(token: String?): DeviceCredential? {
            if (token == null) return null
            return loadedByToken[token] ?: lastLoaded?.takeIf { it.deviceToken == token }
        }

        private fun normalizeOriginOrNull(origin: String?): String? =
            origin?.let { runCatching { BridgeClient.normalizeOrigin(it) }.getOrNull() ?: it }

        private fun sameOfficialRelayHost(one: String, other: String): Boolean {
            val left = relayHostId(one) ?: return false
            val right = relayHostId(other) ?: return false
            return left == right
        }
        private fun relayHostId(origin: String): String? {
            val host = runCatching { java.net.URI.create(origin).host?.lowercase() }.getOrNull() ?: return null
            val suffix = listOf(".relay.chatwithai.icu", ".dsh-market.com").firstOrNull { host.endsWith(it) } ?: return null
            val id = host.dropLast(suffix.length)
            return id.takeIf { it.length == 16 && it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' } }
        }
    }
}
