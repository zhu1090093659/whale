package dev.dsh.whale.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

enum class DeviceSignerKind(val wireName: String, val displayName: String) {
    STRONG_BOX("strong-box", "StrongBox P-256"),
    HARDWARE("hardware-backed", "Hardware-backed P-256"),
    KEYSTORE("android-keystore", "Android Keystore P-256"),
}

class DeviceIdentity(
    private val alias: String = "whale-device-p256-v1",
) {
    private val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    @Volatile var kind: DeviceSignerKind = DeviceSignerKind.KEYSTORE
        private set

    @Synchronized
    fun loadOrCreate() {
        if (keyStore.containsAlias(alias)) {
            kind = inspectKind()
            return
        }
        kind = try {
            generate(strongBox = true)
            DeviceSignerKind.STRONG_BOX
        } catch (_: StrongBoxUnavailableException) {
            generate(strongBox = false)
            inspectKind()
        } catch (_: UnsupportedOperationException) {
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
            generate(strongBox = false)
            inspectKind()
        }
    }

    fun publicKeySPKI(): ByteArray {
        loadOrCreate()
        return keyStore.getCertificate(alias)?.publicKey?.encoded
            ?: throw IllegalStateException("the Android Keystore returned no P-256 public key")
    }

    fun sign(message: ByteArray): ByteArray {
        loadOrCreate()
        val privateKey = keyStore.getKey(alias, null) as? PrivateKey
            ?: throw IllegalStateException("the Android Keystore returned no P-256 private key")
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message)
            sign()
        }
        return derToRawP256(der)
    }

    @Synchronized
    fun delete() {
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    private fun generate(strongBox: Boolean) {
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
        )
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
        if (strongBox) builder.setIsStrongBoxBacked(true)
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
            initialize(builder.build())
            generateKeyPair()
        }
    }

    private fun inspectKind(): DeviceSignerKind {
        val privateKey = keyStore.getKey(alias, null) as? PrivateKey ?: return DeviceSignerKind.KEYSTORE
        return try {
            val info = KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
                .getKeySpec(privateKey, KeyInfo::class.java)
            when {
                info.isInsideSecureHardware && info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX -> DeviceSignerKind.STRONG_BOX
                info.isInsideSecureHardware -> DeviceSignerKind.HARDWARE
                else -> DeviceSignerKind.KEYSTORE
            }
        } catch (_: Exception) {
            DeviceSignerKind.KEYSTORE
        }
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"

        fun derToRawP256(der: ByteArray): ByteArray {
            var cursor = 0
            fun readByte(): Int = der.getOrNull(cursor++)?.toInt()?.and(0xff)
                ?: throw IllegalArgumentException("truncated DER signature")
            fun readLength(): Int {
                val first = readByte()
                if (first and 0x80 == 0) return first
                val bytes = first and 0x7f
                if (bytes == 0 || bytes > 2) throw IllegalArgumentException("invalid DER length")
                var value = 0
                repeat(bytes) { value = (value shl 8) or readByte() }
                return value
            }
            fun integer(): ByteArray {
                if (readByte() != 0x02) throw IllegalArgumentException("DER signature has no integer")
                val length = readLength()
                if (length <= 0 || cursor + length > der.size) throw IllegalArgumentException("invalid DER integer")
                val value = der.copyOfRange(cursor, cursor + length)
                cursor += length
                return value
            }
            if (readByte() != 0x30) throw IllegalArgumentException("DER signature has no sequence")
            val sequenceLength = readLength()
            if (cursor + sequenceLength != der.size) throw IllegalArgumentException("invalid DER sequence length")
            val r = integer()
            val s = integer()
            if (cursor != der.size) throw IllegalArgumentException("trailing DER signature data")
            fun unsigned32(value: ByteArray): ByteArray {
                val stripped = value.dropWhile { it == 0.toByte() }.toByteArray()
                if (stripped.size > 32) throw IllegalArgumentException("P-256 integer is wider than 32 bytes")
                return ByteArray(32 - stripped.size) + stripped
            }
            return unsigned32(r) + unsigned32(s)
        }
    }
}
