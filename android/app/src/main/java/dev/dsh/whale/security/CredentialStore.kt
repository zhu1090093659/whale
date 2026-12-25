package dev.dsh.whale.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class DeviceCredential(val deviceToken: String, val deviceId: String, val signerKind: String, val origin: String? = null)

class CredentialStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("whale.credentials.v1", Context.MODE_PRIVATE)

    fun load(origin: String? = null): DeviceCredential? {
        val encrypted = preferences.getString(KEY_TOKEN, null) ?: return null
        val token = decrypt(encrypted) ?: return null
        val deviceId = preferences.getString(KEY_DEVICE_ID, null) ?: return null
        val boundOrigin = preferences.getString(KEY_ORIGIN, null)
        if (origin != null) {
            val expected = runCatching { dev.dsh.whale.core.BridgeClient.normalizeOrigin(origin) }.getOrNull() ?: return null
            val normalizedBound = boundOrigin?.let { runCatching { dev.dsh.whale.core.BridgeClient.normalizeOrigin(it) }.getOrNull() }
            if (normalizedBound == null || normalizedBound != expected && !sameOfficialRelayHost(normalizedBound, expected)) return null
        }
        return DeviceCredential(token, deviceId, preferences.getString(KEY_SIGNER, "android-keystore")!!, boundOrigin)
    }

    fun save(credential: DeviceCredential) {
        preferences.edit()
            .putString(KEY_TOKEN, encrypt(credential.deviceToken.toByteArray()))
            .putString(KEY_DEVICE_ID, credential.deviceId)
            .putString(KEY_SIGNER, credential.signerKind)
            .putString(KEY_ORIGIN, credential.origin)
            .apply()
    }

    fun clear() {
        preferences.edit().clear().apply()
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
