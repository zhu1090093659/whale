package dev.dsh.whale.account

import kotlinx.coroutines.CancellationException
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import dev.dsh.whale.core.arrayOrNull
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.long
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Minimal string key-value store so domain logic and unit tests never touch Android framework types. */
interface KeyValuePrefs {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun remove(key: String)
    fun keys(): Set<String>
}

class SharedPreferencesKeyValuePrefs(private val prefs: SharedPreferences) : KeyValuePrefs {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        val editor = prefs.edit()
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun keys(): Set<String> = prefs.all.keys.toSet()
}

/** In-memory non-secret metadata store for tests; credentials never go here without encryption. */
class InMemoryKeyValuePrefs : KeyValuePrefs {
    private val values = LinkedHashMap<String, String>()

    @Synchronized
    override fun getString(key: String): String? = values[key]

    @Synchronized
    override fun putString(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }

    @Synchronized
    override fun remove(key: String) {
        values.remove(key)
    }

    @Synchronized
    override fun keys(): Set<String> = values.keys.toSet()
}

/** Authenticated encryption primitive; implementations must never log plaintext or keys. */
interface SecretCipher {
    fun encrypt(plain: ByteArray): ByteArray
    fun decrypt(blob: ByteArray): ByteArray
}

/** AES-256-GCM wrap key held inside Android Keystore; layout is 12-byte IV followed by ciphertext+tag. */
class AndroidKeystoreCipher(
    private val alias: String = DEFAULT_ALIAS,
) : SecretCipher {
    private val keyLock = Any()

    @Volatile
    private var cachedKey: SecretKey? = null
    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        require(iv.size == IV_BYTES) { "unexpected GCM IV length" }
        val encrypted = cipher.doFinal(plain)
        return iv + encrypted
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > IV_BYTES) { "encrypted blob is too short" }
        val iv = blob.copyOfRange(0, IV_BYTES)
        val body = blob.copyOfRange(IV_BYTES, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        return cipher.doFinal(body)
    }

    private fun key(): SecretKey {
        cachedKey?.let { return it }
        synchronized(keyLock) {
            cachedKey?.let { return it }
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val existing = store.getKey(alias, null) as? SecretKey
            if (existing != null) {
                cachedKey = existing
                return existing
            }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            val created = generator.generateKey()
            cachedKey = created
            return created
        }
    }

    companion object {
        const val DEFAULT_ALIAS = "whale-domain-wrap-v1"
        private const val IV_BYTES = 12
    }
}

interface HostSecretVault {
    fun loadString(account: String): String?
    fun storeString(value: String, account: String)
    fun removeString(account: String)
}

/** Keystore-encrypted strings over SharedPreferences-compatible storage; values at rest are never plaintext. */
class EncryptedHostSecretVault(
    private val prefs: KeyValuePrefs,
    private val cipher: SecretCipher,
    private val keyPrefix: String = "enc.secret.",
) : HostSecretVault {
    override fun loadString(account: String): String? {
        val encoded = prefs.getString(keyPrefix + account) ?: return null
        return try {
            String(cipher.decrypt(Base64.getDecoder().decode(encoded)), Charsets.UTF_8)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override fun storeString(value: String, account: String) {
        val encrypted = cipher.encrypt(value.toByteArray(Charsets.UTF_8))
        prefs.putString(keyPrefix + account, Base64.getEncoder().encodeToString(encrypted))
    }

    override fun removeString(account: String) {
        prefs.remove(keyPrefix + account)
    }
}

interface AccountVault {
    fun load(): AccountSession?
    fun save(session: AccountSession)
    fun clear()
}

/** Stores the session bearer only inside a Keystore-encrypted blob. */
class EncryptedAccountVault(
    private val prefs: KeyValuePrefs,
    private val cipher: SecretCipher,
    private val storageKey: String = "account.session.enc",
) : AccountVault {
    override fun load(): AccountSession? {
        val encoded = prefs.getString(storageKey) ?: return null
        return try {
            val plain = cipher.decrypt(Base64.getDecoder().decode(encoded))
            val obj = WireJson.parseToJsonElement(String(plain, Charsets.UTF_8)) as? JsonObject ?: return null
            AccountSession.fromJson(obj)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override fun save(session: AccountSession) {
        val json = session.toJson().toString().toByteArray(Charsets.UTF_8)
        val encoded = Base64.getEncoder().encodeToString(cipher.encrypt(json))
        prefs.putString(storageKey, encoded)
    }

    override fun clear() {
        prefs.remove(storageKey)
    }
}

interface VaultKeyStoring {
    fun loadKey(): ByteArray?
    fun saveKey(key: ByteArray)
    fun deleteKey()
}

/**
 * Stores the 32-byte AES-256 pairing vault key wrapped by an Android Keystore key.
 * Android Keystore keys are non-exportable, so cross-device transfer of this vault key needs a separate
 * user-mediated transfer flow (unlike iCloud Keychain on iOS).
 */
class EncryptedVaultKeyStore(
    private val prefs: KeyValuePrefs,
    private val cipher: SecretCipher,
    private val storageKey: String = "pairing-vault-key.enc",
) : VaultKeyStoring {
    override fun loadKey(): ByteArray? {
        val encoded = prefs.getString(storageKey) ?: return null
        return try {
            cipher.decrypt(Base64.getDecoder().decode(encoded))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    override fun saveKey(key: ByteArray) {
        require(key.size == PairingVault.KEY_BYTE_COUNT) { "pairing vault key must be 32 bytes" }
        prefs.putString(storageKey, Base64.getEncoder().encodeToString(cipher.encrypt(key)))
    }

    override fun deleteKey() {
        prefs.remove(storageKey)
    }
}

interface DeviceCredentialVault {
    fun loadDeviceToken(): String?
    fun loadDeviceID(): String?
    fun saveDeviceToken(token: String, deviceID: String)
    fun forgetDeviceCredentials()
}

class HostCredentialVault(
    hostID: String?,
    private val secrets: HostSecretVault,
) : DeviceCredentialVault {
    private val normalizedId: String? = hostID?.trim()?.takeIf { it.isNotEmpty() }
    private val tokenAccount: String get() = normalizedId?.let { "device-token." + it } ?: LEGACY_TOKEN_ACCOUNT
    private val deviceIDAccount: String get() = normalizedId?.let { "device-id." + it } ?: LEGACY_DEVICE_ID_ACCOUNT

    override fun loadDeviceToken(): String? = secrets.loadString(tokenAccount)

    override fun loadDeviceID(): String? = secrets.loadString(deviceIDAccount)

    override fun saveDeviceToken(token: String, deviceID: String) {
        secrets.storeString(token, tokenAccount)
        if (deviceID.isNotEmpty()) secrets.storeString(deviceID, deviceIDAccount) else secrets.removeString(deviceIDAccount)
    }

    override fun forgetDeviceCredentials() {
        secrets.removeString(tokenAccount)
        secrets.removeString(deviceIDAccount)
    }

    companion object {
        const val LEGACY_TOKEN_ACCOUNT = "device-token"
        const val LEGACY_DEVICE_ID_ACCOUNT = "device-id"
    }
}

class PairingHandshakeVault : DeviceCredentialVault {
    private var token: String? = null
    private var deviceID: String? = null

    @Synchronized
    override fun loadDeviceToken(): String? = token

    @Synchronized
    override fun loadDeviceID(): String? = deviceID

    @Synchronized
    override fun saveDeviceToken(token: String, deviceID: String) {
        this.token = token
        this.deviceID = deviceID
    }

    @Synchronized
    override fun forgetDeviceCredentials() {
        token = null
        deviceID = null
    }
}
