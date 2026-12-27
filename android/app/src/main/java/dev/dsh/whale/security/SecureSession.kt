package dev.dsh.whale.security

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.security.interfaces.ECPublicKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

enum class SecureSessionErrorCode(val metricReason: String) {
    INVALID_FRAME("invalid_frame"),
    INVALID_LENGTH("invalid_length"),
    INVALID_POINT("invalid_point"),
    INVALID_KEY("invalid_key"),
    INVALID_DEVICE_ID("invalid_device_id"),
    DEVICE_ID_MISMATCH("device_id_mismatch"),
    INVALID_SIGNATURE("invalid_signature"),
    CONFIRM_MISMATCH("confirm_mismatch"),
    REPLAY("replay"),
    COUNTER_GAP("counter_gap"),
    COUNTER_EXHAUSTED("counter_exhausted"),
    DIRECTION_MISMATCH("direction_mismatch"),
    DECRYPT_FAILED("decrypt_failed"),
    INVALID_INNER_KIND("invalid_inner_kind"),
    INVALID_JSON("invalid_json"),
    INVALID_STATE("invalid_state"),
    SESSION_EXPIRED("session_expired"),
}

class SecureSessionException(
    val code: SecureSessionErrorCode,
    message: String,
) : Exception(message) {
    val closeCode: Int get() = SecureSession.CLOSE_POLICY_VIOLATION
}

enum class SecureSessionRole {
    CLIENT,
    HOST,
}

fun interface SecureStaticSigner {
    /** Signs the exact message bytes and returns 64-byte raw r||s. */
    fun sign(message: ByteArray): ByteArray
}

class SecureDerivedKeys(
    val salt: ByteArray,
    val prk: ByteArray,
    val kConfirmC: ByteArray,
    val kConfirmS: ByteArray,
    val kC2S: ByteArray,
    val kS2C: ByteArray,
    val ivC2S: ByteArray,
    val ivS2C: ByteArray,
) {
    fun wipe() {
        salt.fill(0)
        prk.fill(0)
        kConfirmC.fill(0)
        kConfirmS.fill(0)
        kC2S.fill(0)
        kS2C.fill(0)
        ivC2S.fill(0)
        ivS2C.fill(0)
    }
}

data class SecureTranscript(
    val transcriptBytes: ByteArray,
    val transcriptHash: ByteArray,
    val sessionId: String,
)

data class Flight1Message(
    val deviceId: String,
    val nonceC: ByteArray,
    val clientEphPoint: ByteArray,
)

data class Flight2Message(
    val nonceS: ByteArray,
    val hostEphPoint: ByteArray,
    val serverSig: ByteArray,
    val serverConfirm: ByteArray,
)

data class Flight3Message(
    val clientSig: ByteArray,
    val clientConfirm: ByteArray,
)

enum class SecureClientHandshakeState {
    INITIAL,
    AWAITING_FLIGHT2,
    ACTIVE,
    FAILED,
}

enum class ActiveInboundKind {
    ENCRYPTED_RECORD,
    TEXT_FRAME,
    HANDSHAKE_FRAME,
    PLAINTEXT_BINARY,
    COMPRESSED_OR_NON_WSEC_BINARY,
    INVALID_RECORD_HEADER,
}

data class ActiveInboundInspection(
    val allowed: Boolean,
    val kind: ActiveInboundKind,
    val closeCode: Int = SecureSession.CLOSE_POLICY_VIOLATION,
)

private data class EcAffinePoint(val x: BigInteger, val y: BigInteger)

object SecureSession {
    const val SECURE_SESSION_CAPABILITY = "secure.session.v1"
    const val SECURE_SESSION_VERSION = 1

    const val MSG_CLIENT_HELLO = 0x01
    const val MSG_SERVER_HELLO = 0x02
    const val MSG_CLIENT_FINISH = 0x03
    const val MSG_ENCRYPTED_RECORD = 0x10

    const val DIRECTION_C2S = 0x01
    const val DIRECTION_S2C = 0x02

    const val CLOSE_POLICY_VIOLATION = 1008
    const val HANDSHAKE_MAX_BYTES = 4096
    const val FLIGHT2_BYTES = 199
    const val FLIGHT3_BYTES = 102
    const val RECORD_HEADER_BYTES = 19
    const val MAX_JSON_BYTES = 10 * 1024 * 1024
    const val MAX_RECORD_BODY_BYTES = MAX_JSON_BYTES + 17
    const val MAX_RECORD_FRAME_BYTES = RECORD_HEADER_BYTES + MAX_RECORD_BODY_BYTES
    const val MAX_RECORDS_PER_DIRECTION = 0xFFFF_FFFFL
    const val SESSION_MAX_AGE_MS = 24L * 60L * 60L * 1000L

    private val WSEC_MAGIC = byteArrayOf(0x57, 0x53, 0x45, 0x43)
    private val INNER_KIND_JSON: Byte = 0x01

    private val P256_P = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val P256_B = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
    private val P256_N = BigInteger("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16)
    private val P256_G = EcAffinePoint(
        BigInteger("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296", 16),
        BigInteger("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5", 16),
    )

    private val LABEL_TRANSCRIPT = ascii("WhaleSecureSessionTranscriptV1\n")
    private val LABEL_SESSION_ID = ascii("WhaleSecureSessionIdV1\n")
    private val LABEL_SERVER_AUTH = ascii("WhaleSecureServerAuthV1\n")
    private val LABEL_CLIENT_AUTH = ascii("WhaleSecureClientAuthV1\n")
    private val LABEL_SERVER_CONFIRM = ascii("WhaleSecureServerConfirmV1\n")
    private val LABEL_CLIENT_CONFIRM = ascii("WhaleSecureClientConfirmV1\n")
    private val LABEL_HKDF_SALT = ascii("WhaleSecureHKDFSaltV1\n")
    private val LABEL_AAD = ascii("WhaleSecureAADv1\n")

    private val HKDF_INFO_K_CONFIRM_C = ascii("WhaleSecureConfirmC")
    private val HKDF_INFO_K_CONFIRM_S = ascii("WhaleSecureConfirmS")
    private val HKDF_INFO_K_C2S = ascii("WhaleSecureKeyC2S")
    private val HKDF_INFO_K_S2C = ascii("WhaleSecureKeyS2C")
    private val HKDF_INFO_IV_C2S = ascii("WhaleSecureIVC2S")
    private val HKDF_INFO_IV_S2C = ascii("WhaleSecureIVS2C")

    private val FORBIDDEN_DEVICE_ID_RE = Regex("[\\s\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF\\u0000-\\u001F\\u007F-\\u009F]")
    private val BASE64URL_RE = Regex("^[A-Za-z0-9_-]+$")
    private val jsonParser = Json

    private val p256Params: ECParameterSpec by lazy {
        val params = AlgorithmParameters.getInstance("EC")
        params.init(ECGenParameterSpec("secp256r1"))
        params.getParameterSpec(ECParameterSpec::class.java)
    }

    private fun ascii(text: String): ByteArray = text.toByteArray(StandardCharsets.US_ASCII)

    private fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) digest.update(part)
        return digest.digest()
    }

    private fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        for (part in parts) mac.update(part)
        return mac.doFinal()
    }

    fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decodeCanonicalBase64Url(text: String, code: SecureSessionErrorCode = SecureSessionErrorCode.INVALID_KEY): ByteArray {
        if (!BASE64URL_RE.matches(text)) {
            throw SecureSessionException(code, "base64url value is not canonical")
        }
        val decoded = try {
            Base64.getUrlDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            throw SecureSessionException(code, "base64url value is not decodable")
        }
        if (base64UrlEncode(decoded) != text) {
            throw SecureSessionException(code, "base64url value has non-canonical trailing bits")
        }
        return decoded
    }

    fun bytesEqualConstantTime(left: ByteArray, right: ByteArray): Boolean =
        MessageDigest.isEqual(left, right)

    private fun bigIntFromUnsigned(bytes: ByteArray): BigInteger = BigInteger(1, bytes)

    private fun unsignedFixed(value: BigInteger, size: Int): ByteArray {
        val raw = value.toByteArray()
        var offset = 0
        while (offset < raw.size - 1 && raw[offset] == 0.toByte()) offset++
        val body = raw.copyOfRange(offset, raw.size)
        if (body.size > size) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "integer does not fit in fixed width")
        }
        return ByteArray(size - body.size) + body
    }

    private fun checkedScalar(scalar: ByteArray): BigInteger {
        if (scalar.size != 32) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "P-256 scalar must be 32 bytes")
        }
        val value = bigIntFromUnsigned(scalar)
        if (value.signum() <= 0 || value.compareTo(P256_N) >= 0) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "P-256 scalar is out of range")
        }
        return value
    }

    fun isP256Scalar(scalar: ByteArray): Boolean = try {
        checkedScalar(scalar)
        true
    } catch (_: SecureSessionException) {
        false
    }

    internal fun hasInvalidSurrogates(text: String): Boolean = hasUnpairedSurrogate(text)

    fun isValidP256UncompressedPoint(point: ByteArray): Boolean {
        if (point.size != 65 || point[0] != 0x04.toByte()) return false
        val x = bigIntFromUnsigned(point.copyOfRange(1, 33))
        val y = bigIntFromUnsigned(point.copyOfRange(33, 65))
        if (x.signum() < 0 || x.compareTo(P256_P) >= 0) return false
        if (y.signum() < 0 || y.compareTo(P256_P) >= 0) return false
        val left = y.multiply(y).mod(P256_P)
        val right = x.multiply(x).multiply(x).subtract(x.multiply(BigInteger.valueOf(3))).add(P256_B).mod(P256_P)
        return left == right
    }

    private fun requirePoint(point: ByteArray): ByteArray {
        if (!isValidP256UncompressedPoint(point)) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_POINT, "expected a valid uncompressed P-256 point")
        }
        return point.copyOf()
    }

    private fun ecAdd(first: EcAffinePoint?, second: EcAffinePoint?): EcAffinePoint? {
        if (first == null) return second
        if (second == null) return first
        if (first.x == second.x) {
            if (first.y.add(second.y).mod(P256_P).signum() == 0) return null
        }
        val numerator = if (first.x == second.x) {
            first.x.multiply(first.x).multiply(BigInteger.valueOf(3)).subtract(BigInteger.valueOf(3))
        } else {
            second.y.subtract(first.y)
        }
        val denominator = if (first.x == second.x) {
            first.y.shiftLeft(1)
        } else {
            second.x.subtract(first.x)
        }
        val slope = numerator.mod(P256_P)
            .multiply(denominator.mod(P256_P).modInverse(P256_P))
            .mod(P256_P)
        val x3 = slope.multiply(slope).subtract(first.x).subtract(second.x).mod(P256_P)
        val y3 = slope.multiply(first.x.subtract(x3)).subtract(first.y).mod(P256_P)
        return EcAffinePoint(x3, y3)
    }

    private fun publicPointForScalarValue(scalar: BigInteger): EcAffinePoint {
        var result: EcAffinePoint? = null
        for (bit in 255 downTo 0) {
            result = ecAdd(result, result)
            if (scalar.testBit(bit)) result = ecAdd(result, P256_G)
        }
        return result ?: throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "invalid P-256 scalar multiple")
    }

    private fun pointToSec1(point: EcAffinePoint): ByteArray =
        byteArrayOf(0x04) + unsignedFixed(point.x, 32) + unsignedFixed(point.y, 32)

    fun p256PublicPointFromScalar(privateScalar: ByteArray): ByteArray =
        pointToSec1(publicPointForScalarValue(checkedScalar(privateScalar)))

    private fun privateKeyForScalar(scalar: ByteArray): PrivateKey {
        checkedScalar(scalar)
        return KeyFactory.getInstance("EC").generatePrivate(
            ECPrivateKeySpec(bigIntFromUnsigned(scalar), p256Params),
        )
    }

    fun privateKeyFromScalar(scalar: ByteArray): PrivateKey = privateKeyForScalar(scalar)

    fun publicKeyFromPoint(point: ByteArray): PublicKey {
        val valid = requirePoint(point)
        val x = bigIntFromUnsigned(valid.copyOfRange(1, 33))
        val y = bigIntFromUnsigned(valid.copyOfRange(33, 65))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), p256Params))
    }

    fun publicKeyFromSpkiDer(spkiDer: ByteArray): PublicKey {
        if (spkiDer.isEmpty() || spkiDer.size > 512) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "P-256 SPKI length is invalid")
        }
        val key = try {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spkiDer))
        } catch (_: Exception) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "SPKI public key cannot be parsed")
        }
        if (key !is ECPublicKey) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "SPKI key is not an EC key")
        }
        val params = key.params
        if (params.order != p256Params.order || params.curve != p256Params.curve ||
            params.generator != p256Params.generator || params.cofactor != p256Params.cofactor
        ) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "SPKI key is not secp256r1")
        }
        if (key.encoded == null || !key.encoded.contentEquals(spkiDer)) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "SPKI DER is not canonical")
        }
        val point = byteArrayOf(0x04) +
            unsignedFixed(key.w.affineX, 32) +
            unsignedFixed(key.w.affineY, 32)
        requirePoint(point)
        return key
    }

    fun p256SpkiBase64UrlFromScalar(privateScalar: ByteArray): String {
        val point = p256PublicPointFromScalar(privateScalar)
        val publicKey = publicKeyFromPoint(point)
        return base64UrlEncode(publicKey.encoded)
    }

    fun computeP256EcdhZ(privateScalar: ByteArray, peerPoint: ByteArray): ByteArray {
        checkedScalar(privateScalar)
        val peer = requirePoint(peerPoint)
        try {
            val agreement = KeyAgreement.getInstance("ECDH")
            agreement.init(privateKeyForScalar(privateScalar))
            agreement.doPhase(publicKeyFromPoint(peer), true)
            val secret = agreement.generateSecret()
            if (secret.size > 32 || secret.all { it == 0.toByte() }) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "unexpected ECDH secret")
            }
            return ByteArray(32 - secret.size) + secret
        } catch (error: SecureSessionException) {
            throw error
        } catch (_: Exception) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "ECDH computation failed")
        }
    }

    private fun validateDeviceIdBytes(bytes: ByteArray): String {
        if (bytes.size !in 1..128) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_DEVICE_ID, "deviceId byte length is out of range")
        }
        val text = decodeStrictUtf8(bytes, SecureSessionErrorCode.INVALID_DEVICE_ID)
        if (text.toByteArray(StandardCharsets.UTF_8).contentEquals(bytes).not() ||
            FORBIDDEN_DEVICE_ID_RE.containsMatchIn(text) ||
            hasUnpairedSurrogate(text)
        ) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_DEVICE_ID, "deviceId contains forbidden characters")
        }
        return text
    }

    fun deviceIdUtf8Bytes(deviceId: String): ByteArray {
        if (hasUnpairedSurrogate(deviceId)) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_DEVICE_ID, "deviceId contains unpaired surrogate")
        }
        val bytes = deviceId.toByteArray(StandardCharsets.UTF_8)
        validateDeviceIdBytes(bytes)
        return bytes
    }

    private fun hasUnpairedSurrogate(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val ch = text[index]
            when {
                ch.isHighSurrogate() -> {
                    if (index + 1 >= text.length || !text[index + 1].isLowSurrogate()) return true
                    index += 2
                }
                ch.isLowSurrogate() -> return true
                else -> index++
            }
        }
        return false
    }

    private fun decodeStrictUtf8(bytes: ByteArray, code: SecureSessionErrorCode): String = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        throw SecureSessionException(code, "payload is not valid UTF-8")
    }

    fun validateRawEs256Signature(signature: ByteArray): ByteArray {
        if (signature.size != 64) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "signature must be 64-byte raw r||s")
        }
        val r = bigIntFromUnsigned(signature.copyOfRange(0, 32))
        val s = bigIntFromUnsigned(signature.copyOfRange(32, 64))
        if (r.signum() <= 0 || r.compareTo(P256_N) >= 0 || s.signum() <= 0 || s.compareTo(P256_N) >= 0) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "signature scalar is out of range")
        }
        return signature.copyOf()
    }

    private class StrictDerReader(private val bytes: ByteArray) {
        var cursor: Int = 0

        fun readByte(): Int {
            if (cursor >= bytes.size) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "truncated DER signature")
            }
            return bytes[cursor++].toInt() and 0xFF
        }

        fun readShortLength(): Int {
            val first = readByte()
            if (first and 0x80 != 0) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "non-minimal DER length")
            }
            return first
        }

        fun readPositiveInteger(): ByteArray {
            if (readByte() != 0x02) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "DER integer tag missing")
            }
            val length = readShortLength()
            if (length !in 1..33 || cursor + length > bytes.size) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "invalid DER integer length")
            }
            val value = bytes.copyOfRange(cursor, cursor + length)
            cursor += length
            if (value[0].toInt() and 0x80 != 0) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "negative DER integer")
            }
            val unsigned = if (value[0] == 0.toByte()) {
                if (length == 1 || value[1].toInt() and 0x80 == 0) {
                    throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "non-minimal DER integer")
                }
                value.copyOfRange(1, value.size)
            } else {
                value
            }
            if (unsigned.size > 32) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "DER integer exceeds 32 bytes")
            }
            return unsignedFixed(bigIntFromUnsigned(unsigned), 32)
        }
    }

    fun derToRawP256(der: ByteArray): ByteArray {
        if (der.size !in 8..72) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "DER signature length is invalid")
        }
        val reader = StrictDerReader(der)
        if (reader.readByte() != 0x30) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "DER sequence tag missing")
        }
        val sequenceLength = reader.readShortLength()
        if (reader.cursor + sequenceLength != der.size) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "DER sequence length mismatch")
        }
        val r = reader.readPositiveInteger()
        val s = reader.readPositiveInteger()
        if (reader.cursor != der.size) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "trailing DER signature bytes")
        }
        return validateRawEs256Signature(r + s)
    }

    fun rawToDerP256(raw: ByteArray): ByteArray {
        val valid = validateRawEs256Signature(raw)
        fun encodeInteger(start: Int): ByteArray {
            val fixed = valid.copyOfRange(start, start + 32)
            var first = 0
            while (first < fixed.size - 1 && fixed[first] == 0.toByte()) first++
            val body = fixed.copyOfRange(first, fixed.size)
            val encoded = if (body[0].toInt() and 0x80 != 0) byteArrayOf(0x00) + body else body
            return byteArrayOf(0x02, encoded.size.toByte()) + encoded
        }
        val body = encodeInteger(0) + encodeInteger(32)
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    fun signRawEs256(privateKey: PrivateKey, message: ByteArray): ByteArray {
        val der = signDerEs256(privateKey, message)
        return derToRawP256(der)
    }

    fun signDerEs256(privateKey: PrivateKey, message: ByteArray): ByteArray = try {
        Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message)
            sign()
        }
    } catch (_: Exception) {
        throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "ECDSA signing failed")
    }

    fun verifyRawEs256(publicKey: PublicKey, message: ByteArray, signatureRaw: ByteArray): Boolean = try {
        val der = rawToDerP256(signatureRaw)
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(message)
            verify(der)
        }
    } catch (_: Exception) {
        false
    }

    fun jcaSigner(privateKey: PrivateKey): SecureStaticSigner =
        SecureStaticSigner { message -> signRawEs256(privateKey, message) }

    fun derSignerAdapter(derSigner: (ByteArray) -> ByteArray): SecureStaticSigner =
        SecureStaticSigner { message -> derToRawP256(derSigner(message)) }

    fun deviceIdentitySigner(identity: DeviceIdentity): SecureStaticSigner =
        SecureStaticSigner { message -> validateRawEs256Signature(identity.sign(message)) }

    private fun requireLength32(value: ByteArray, name: String): ByteArray {
        if (value.size != 32) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "$name must be 32 bytes")
        }
        return value.copyOf()
    }

    private fun hkdfExpandSha256(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        if (length !in 1..(255 * 32)) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "HKDF output length is invalid")
        }
        val output = ByteArray(length)
        var previous = ByteArray(0)
        var written = 0
        var counter = 1
        while (written < length) {
            previous = hmacSha256(prk, previous, info, byteArrayOf(counter.toByte()))
            val copy = minOf(previous.size, length - written)
            System.arraycopy(previous, 0, output, written, copy)
            written += copy
            counter++
        }
        previous.fill(0)
        return output
    }

    fun deriveSecureSessionKeys(
        z: ByteArray,
        nonceC: ByteArray,
        nonceS: ByteArray,
        transcriptHash: ByteArray,
    ): SecureDerivedKeys {
        val secret = requireLength32(z, "Z")
        val clientNonce = requireLength32(nonceC, "nonceC")
        val serverNonce = requireLength32(nonceS, "nonceS")
        val hash = requireLength32(transcriptHash, "transcriptHash")
        val salt = sha256(LABEL_HKDF_SALT, clientNonce, serverNonce)
        val prk = hmacSha256(salt, secret)
        fun expand(label: ByteArray, length: Int): ByteArray = hkdfExpandSha256(prk, label + hash, length)
        return SecureDerivedKeys(
            salt = salt,
            prk = prk,
            kConfirmC = expand(HKDF_INFO_K_CONFIRM_C, 32),
            kConfirmS = expand(HKDF_INFO_K_CONFIRM_S, 32),
            kC2S = expand(HKDF_INFO_K_C2S, 32),
            kS2C = expand(HKDF_INFO_K_S2C, 32),
            ivC2S = expand(HKDF_INFO_IV_C2S, 12),
            ivS2C = expand(HKDF_INFO_IV_S2C, 12),
        )
    }

    fun computeSecureTranscript(
        hostIdentityDigest: ByteArray,
        deviceId: String,
        nonceC: ByteArray,
        nonceS: ByteArray,
        clientEphPoint: ByteArray,
        hostEphPoint: ByteArray,
        devicePubKeySpki: ByteArray,
    ): SecureTranscript {
        val hostDigest = requireLength32(hostIdentityDigest, "hostIdentityDigest")
        val deviceBytes = deviceIdUtf8Bytes(deviceId)
        val clientNonce = requireLength32(nonceC, "nonceC")
        val serverNonce = requireLength32(nonceS, "nonceS")
        val clientPoint = requirePoint(clientEphPoint)
        val hostPoint = requirePoint(hostEphPoint)
        val lengthPrefix = byteArrayOf(
            ((deviceBytes.size ushr 8) and 0xFF).toByte(),
            (deviceBytes.size and 0xFF).toByte(),
        )
        val bytes = LABEL_TRANSCRIPT +
            byteArrayOf(SECURE_SESSION_VERSION.toByte()) +
            hostDigest + lengthPrefix + deviceBytes +
            clientNonce + serverNonce +
            clientPoint + hostPoint +
            sha256(devicePubKeySpki)
        val hash = sha256(bytes)
        val sessionId = base64UrlEncode(sha256(LABEL_SESSION_ID, bytes))
        return SecureTranscript(bytes, hash, sessionId)
    }

    fun serverAuthSigningMessage(transcriptHash: ByteArray): ByteArray =
        LABEL_SERVER_AUTH + requireLength32(transcriptHash, "transcriptHash")

    fun clientAuthSigningMessage(transcriptHash: ByteArray): ByteArray =
        LABEL_CLIENT_AUTH + requireLength32(transcriptHash, "transcriptHash")

    fun computeServerConfirm(kConfirmS: ByteArray, transcriptHash: ByteArray): ByteArray =
        hmacSha256(requireLength32(kConfirmS, "kConfirmS"), LABEL_SERVER_CONFIRM, requireLength32(transcriptHash, "transcriptHash"))

    fun computeClientConfirm(kConfirmC: ByteArray, transcriptHash: ByteArray): ByteArray =
        hmacSha256(requireLength32(kConfirmC, "kConfirmC"), LABEL_CLIENT_CONFIRM, requireLength32(transcriptHash, "transcriptHash"))

    private fun wsecHeader(msgType: Int): ByteArray =
        WSEC_MAGIC + byteArrayOf(SECURE_SESSION_VERSION.toByte(), msgType.toByte())

    private fun checkWsecHeader(frame: ByteArray, expectedType: Int, exactBytes: Int) {
        if (frame.size > HANDSHAKE_MAX_BYTES || frame.size != exactBytes) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "handshake frame has an invalid total length")
        }
        if (!frame.copyOfRange(0, 4).contentEquals(WSEC_MAGIC) ||
            frame[4] != SECURE_SESSION_VERSION.toByte() ||
            frame[5] != expectedType.toByte()
        ) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_FRAME, "WSEC handshake header is invalid")
        }
    }

    fun buildFlight1(deviceId: String, nonceC: ByteArray, clientEphPoint: ByteArray): ByteArray {
        val deviceBytes = deviceIdUtf8Bytes(deviceId)
        val clientNonce = requireLength32(nonceC, "nonceC")
        val point = requirePoint(clientEphPoint)
        val lengthPrefix = byteArrayOf(
            ((deviceBytes.size ushr 8) and 0xFF).toByte(),
            (deviceBytes.size and 0xFF).toByte(),
        )
        return wsecHeader(MSG_CLIENT_HELLO) + lengthPrefix + deviceBytes + clientNonce + point
    }

    fun buildFlight1(message: Flight1Message): ByteArray =
        buildFlight1(message.deviceId, message.nonceC, message.clientEphPoint)

    fun parseFlight1(frame: ByteArray): Flight1Message {
        if (frame.size !in 106..HANDSHAKE_MAX_BYTES) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "Flight 1 length is out of bounds")
        }
        if (!frame.copyOfRange(0, 4).contentEquals(WSEC_MAGIC) ||
            frame[4] != SECURE_SESSION_VERSION.toByte() ||
            frame[5] != MSG_CLIENT_HELLO.toByte()
        ) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_FRAME, "Flight 1 header is invalid")
        }
        val deviceLength = ((frame[6].toInt() and 0xFF) shl 8) or (frame[7].toInt() and 0xFF)
        if (deviceLength !in 1..128 || frame.size != 105 + deviceLength) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "Flight 1 deviceId length mismatch")
        }
        val deviceBytes = frame.copyOfRange(8, 8 + deviceLength)
        val deviceText = validateDeviceIdBytes(deviceBytes)
        val nonceC = frame.copyOfRange(8 + deviceLength, 40 + deviceLength)
        val point = requirePoint(frame.copyOfRange(40 + deviceLength, 105 + deviceLength))
        return Flight1Message(deviceText, nonceC, point)
    }

    fun buildFlight2(message: Flight2Message): ByteArray {
        val serverNonce = requireLength32(message.nonceS, "nonceS")
        val hostPoint = requirePoint(message.hostEphPoint)
        val sig = validateRawEs256Signature(message.serverSig)
        val confirm = requireLength32(message.serverConfirm, "serverConfirm")
        return wsecHeader(MSG_SERVER_HELLO) + serverNonce + hostPoint + sig + confirm
    }

    fun parseFlight2(frame: ByteArray): Flight2Message {
        checkWsecHeader(frame, MSG_SERVER_HELLO, FLIGHT2_BYTES)
        return Flight2Message(
            nonceS = frame.copyOfRange(6, 38),
            hostEphPoint = requirePoint(frame.copyOfRange(38, 103)),
            serverSig = validateRawEs256Signature(frame.copyOfRange(103, 167)),
            serverConfirm = frame.copyOfRange(167, 199),
        )
    }

    fun buildFlight3(clientSig: ByteArray, clientConfirm: ByteArray): ByteArray {
        val sig = validateRawEs256Signature(clientSig)
        val confirm = requireLength32(clientConfirm, "clientConfirm")
        return wsecHeader(MSG_CLIENT_FINISH) + sig + confirm
    }

    fun buildFlight3(message: Flight3Message): ByteArray =
        buildFlight3(message.clientSig, message.clientConfirm)

    fun parseFlight3(frame: ByteArray): Flight3Message {
        checkWsecHeader(frame, MSG_CLIENT_FINISH, FLIGHT3_BYTES)
        return Flight3Message(
            clientSig = validateRawEs256Signature(frame.copyOfRange(6, 70)),
            clientConfirm = frame.copyOfRange(70, 102),
        )
    }

    fun verifyServerFlight2(
        frame: ByteArray,
        hostPublicKeySpki: ByteArray,
        expectedHostIdentity: String?,
        transcriptHash: ByteArray,
        kConfirmS: ByteArray,
    ): Flight2Message {
        val parsed = parseFlight2(frame)
        val hostSpki = hostPublicKeySpki.copyOf()
        val hostKey = publicKeyFromSpkiDer(hostSpki)
        val digest = sha256(hostSpki)
        if (expectedHostIdentity != null) {
            val expectedDigest = decodeCanonicalBase64Url(expectedHostIdentity)
            if (expectedDigest.size != 32 || !bytesEqualConstantTime(digest, expectedDigest)) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "host SPKI does not match pinned hostIdentity")
            }
        }
        if (!verifyRawEs256(hostKey, serverAuthSigningMessage(transcriptHash), parsed.serverSig)) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "Flight 2 server signature is invalid")
        }
        val expectedConfirm = computeServerConfirm(kConfirmS, transcriptHash)
        if (!bytesEqualConstantTime(parsed.serverConfirm, expectedConfirm)) {
            throw SecureSessionException(SecureSessionErrorCode.CONFIRM_MISMATCH, "Flight 2 serverConfirm does not match")
        }
        return parsed
    }

    fun secureRecordNonce(iv: ByteArray, counter: Long): ByteArray {
        if (iv.size != 12) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "AES-GCM base IV must be 12 bytes")
        }
        if (counter < 0) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_FRAME, "counter must be non-negative")
        }
        val block = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).putInt(0).putLong(counter).array()
        return ByteArray(12) { index -> (iv[index].toInt() xor block[index].toInt()).toByte() }
    }

    private fun requireSessionId(sessionId: String): ByteArray {
        if (sessionId.length != 43) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_FRAME, "sessionId must have 43 characters")
        }
        val decoded = decodeCanonicalBase64Url(sessionId, SecureSessionErrorCode.INVALID_FRAME)
        if (decoded.size != 32) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_FRAME, "sessionId is not a 32-byte identifier")
        }
        return sessionId.toByteArray(StandardCharsets.US_ASCII)
    }

    fun buildSecureRecordAad(sessionId: String, direction: Int, counter: Long): ByteArray {
        val sessionBytes = requireSessionId(sessionId)
        if (direction != DIRECTION_C2S && direction != DIRECTION_S2C) {
            throw SecureSessionException(SecureSessionErrorCode.DIRECTION_MISMATCH, "unknown record direction")
        }
        if (counter < 0) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_FRAME, "counter must be non-negative")
        }
        val header = ByteBuffer.allocate(3 + sessionBytes.size + 8).order(ByteOrder.BIG_ENDIAN)
        header.putShort(sessionBytes.size.toShort())
        header.put(sessionBytes)
        header.put(direction.toByte())
        header.putLong(counter)
        return LABEL_AAD + header.array()
    }

    fun aesGcmSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        if (key.size != 32) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "AES-256 key must be 32 bytes")
        }
        if (nonce.size != 12) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "AES-GCM nonce must be 12 bytes")
        }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(aad)
                doFinal(plaintext)
            }
        } catch (_: Exception) {
            throw SecureSessionException(SecureSessionErrorCode.DECRYPT_FAILED, "AEAD encryption failed")
        }
    }

    fun aesGcmOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, body: ByteArray): ByteArray {
        if (key.size != 32) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "AES-256 key must be 32 bytes")
        }
        if (nonce.size != 12 || body.size < 16) {
            throw SecureSessionException(SecureSessionErrorCode.DECRYPT_FAILED, "AEAD input is too short")
        }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                updateAAD(aad)
                doFinal(body)
            }
        } catch (_: Exception) {
            throw SecureSessionException(SecureSessionErrorCode.DECRYPT_FAILED, "encrypted record authentication failed")
        }
    }

    fun validateInnerJsonObject(jsonBytes: ByteArray): String {
        if (jsonBytes.size !in 1..MAX_JSON_BYTES) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "inner JSON byte length is out of bounds")
        }
        val text = try {
            decodeStrictUtf8(jsonBytes, SecureSessionErrorCode.INVALID_JSON)
        } catch (_: SecureSessionException) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_JSON, "inner JSON is not valid UTF-8")
        }
        val element = try {
            jsonParser.parseToJsonElement(text)
        } catch (_: Exception) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_JSON, "inner JSON is not a single JSON value")
        }
        if (element !is JsonObject) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_JSON, "inner JSON must be an object")
        }
        return text
    }

    private fun validateRecordOuter(frame: ByteArray, expectedDirection: Int): Pair<Long, ByteArray> {
        if (expectedDirection != DIRECTION_C2S && expectedDirection != DIRECTION_S2C) {
            throw SecureSessionException(SecureSessionErrorCode.DIRECTION_MISMATCH, "unknown expected direction")
        }
        if (frame.size > MAX_RECORD_FRAME_BYTES || frame.size < RECORD_HEADER_BYTES + 18) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "encrypted record size is out of bounds")
        }
        if (!frame.copyOfRange(0, 4).contentEquals(WSEC_MAGIC) ||
            frame[4] != SECURE_SESSION_VERSION.toByte() ||
            frame[5] != MSG_ENCRYPTED_RECORD.toByte()
        ) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_FRAME, "frame is not a WSEC encrypted record")
        }
        val direction = frame[6].toInt() and 0xFF
        if (direction != expectedDirection) {
            throw SecureSessionException(SecureSessionErrorCode.DIRECTION_MISMATCH, "encrypted record direction mismatch")
        }
        val bodyLength = ByteBuffer.wrap(frame, 15, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
        if (bodyLength < 18 || bodyLength > MAX_RECORD_BODY_BYTES || frame.size.toLong() != RECORD_HEADER_BYTES + bodyLength) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "encrypted record bodyLen mismatch")
        }
        val counter = ByteBuffer.wrap(frame, 7, 8).order(ByteOrder.BIG_ENDIAN).long
        return Pair(counter, frame.copyOfRange(RECORD_HEADER_BYTES, frame.size))
    }

    private fun decryptRecordBody(
        key: ByteArray,
        iv: ByteArray,
        sessionId: String,
        direction: Int,
        counter: Long,
        body: ByteArray,
    ): String {
        val nonce = secureRecordNonce(iv, counter)
        val aad = buildSecureRecordAad(sessionId, direction, counter)
        val plaintext = aesGcmOpen(key, nonce, aad, body)
        if (plaintext.isEmpty() || plaintext[0] != INNER_KIND_JSON) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_INNER_KIND, "unsupported encrypted record innerKind")
        }
        return validateInnerJsonObject(plaintext.copyOfRange(1, plaintext.size))
    }

    fun sealRecord(
        key: ByteArray,
        iv: ByteArray,
        sessionId: String,
        direction: Int,
        counter: Long,
        jsonUtf8: ByteArray,
    ): ByteArray {
        if (key.size != 32) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "AES-256 key must be 32 bytes")
        }
        if (iv.size != 12) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "AES-GCM IV must be 12 bytes")
        }
        if (counter < 0) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_FRAME, "counter must be non-negative")
        }
        validateInnerJsonObject(jsonUtf8)
        val plaintext = byteArrayOf(INNER_KIND_JSON) + jsonUtf8
        val body = aesGcmSeal(key, secureRecordNonce(iv, counter), buildSecureRecordAad(sessionId, direction, counter), plaintext)
        plaintext.fill(0)
        if (body.size !in 18..MAX_RECORD_BODY_BYTES) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "encrypted record body length is out of bounds")
        }
        val header = ByteArray(RECORD_HEADER_BYTES)
        System.arraycopy(WSEC_MAGIC, 0, header, 0, 4)
        header[4] = SECURE_SESSION_VERSION.toByte()
        header[5] = MSG_ENCRYPTED_RECORD.toByte()
        header[6] = direction.toByte()
        ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN).putLong(7, counter).putInt(15, body.size)
        return header + body
    }

    fun sealRecord(
        key: ByteArray,
        iv: ByteArray,
        sessionId: String,
        direction: Int,
        counter: Long,
        json: String,
    ): ByteArray {
        if (hasUnpairedSurrogate(json)) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_JSON, "JSON text contains unpaired surrogate")
        }
        return sealRecord(key, iv, sessionId, direction, counter, json.toByteArray(StandardCharsets.UTF_8))
    }

    fun openRecord(
        key: ByteArray,
        iv: ByteArray,
        sessionId: String,
        expectedDirection: Int,
        frame: ByteArray,
    ): String {
        val (counter, body) = validateRecordOuter(frame, expectedDirection)
        return decryptRecordBody(key, iv, sessionId, expectedDirection, counter, body)
    }

    fun inspectActiveInbound(text: String): ActiveInboundInspection =
        ActiveInboundInspection(false, ActiveInboundKind.TEXT_FRAME)

    fun inspectActiveInbound(bytes: ByteArray, isBinary: Boolean = true): ActiveInboundInspection {
        if (!isBinary) return ActiveInboundInspection(false, ActiveInboundKind.TEXT_FRAME)
        if (bytes.size < 4 || !bytes.copyOfRange(0, 4).contentEquals(WSEC_MAGIC)) {
            var index = 0
            while (index < bytes.size && (bytes[index] == 0x20.toByte() || bytes[index] == 0x09.toByte() ||
                    bytes[index] == 0x0A.toByte() || bytes[index] == 0x0D.toByte())
            ) {
                index++
            }
            val kind = if (index < bytes.size && bytes[index] == '{'.code.toByte()) {
                ActiveInboundKind.PLAINTEXT_BINARY
            } else {
                ActiveInboundKind.COMPRESSED_OR_NON_WSEC_BINARY
            }
            return ActiveInboundInspection(false, kind)
        }
        if (bytes.size < 6 || bytes[4] != SECURE_SESSION_VERSION.toByte() ||
            bytes[5] != MSG_ENCRYPTED_RECORD.toByte()
        ) {
            val handshake = bytes.size >= 6 && bytes[4] == SECURE_SESSION_VERSION.toByte() &&
                (bytes[5] == MSG_CLIENT_HELLO.toByte() || bytes[5] == MSG_SERVER_HELLO.toByte() || bytes[5] == MSG_CLIENT_FINISH.toByte())
            val kind = if (handshake) ActiveInboundKind.HANDSHAKE_FRAME else ActiveInboundKind.INVALID_RECORD_HEADER
            return ActiveInboundInspection(false, kind)
        }
        if (bytes.size < RECORD_HEADER_BYTES) {
            return ActiveInboundInspection(false, ActiveInboundKind.INVALID_RECORD_HEADER)
        }
        val dir = bytes[6].toInt() and 0xFF
        if (dir != DIRECTION_C2S && dir != DIRECTION_S2C) {
            return ActiveInboundInspection(false, ActiveInboundKind.INVALID_RECORD_HEADER)
        }
        return try {
            validateRecordOuter(bytes, dir)
            ActiveInboundInspection(true, ActiveInboundKind.ENCRYPTED_RECORD)
        } catch (_: SecureSessionException) {
            ActiveInboundInspection(false, ActiveInboundKind.INVALID_RECORD_HEADER)
        }
    }

    fun isAllowedActiveInbound(bytes: ByteArray, isBinary: Boolean = true): Boolean =
        inspectActiveInbound(bytes, isBinary).allowed

    fun isAllowedActiveInbound(text: String): Boolean = false
}

class ClientSecureHandshake(
    val deviceId: String,
    devicePublicKeySpki: ByteArray,
    hostPublicKeySpki: ByteArray,
    private val staticSigner: SecureStaticSigner,
    expectedHostIdentity: String? = null,
    ephemeralPrivateScalar: ByteArray? = null,
    nonceC: ByteArray? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val deviceSpkiDer: ByteArray = devicePublicKeySpki.copyOf()
    private val devicePublicKey: PublicKey = SecureSession.publicKeyFromSpkiDer(deviceSpkiDer)
    private val hostSpkiDer: ByteArray = hostPublicKeySpki.copyOf()
    private val hostPublicKey: PublicKey = SecureSession.publicKeyFromSpkiDer(hostSpkiDer)
    private val hostIdentityDigest: ByteArray = MessageDigest.getInstance("SHA-256").digest(hostSpkiDer)

    val hostIdentity: String = SecureSession.base64UrlEncode(hostIdentityDigest)
    val hostPublicKeyBase64Url: String = SecureSession.base64UrlEncode(hostSpkiDer)
    val devicePublicKeyBase64Url: String = SecureSession.base64UrlEncode(deviceSpkiDer)

    private var ephemeralScalar: ByteArray?
    private val clientEphPoint: ByteArray
    private val clientNonce: ByteArray
    private var codecInternal: SecureRecordCodec? = null

    @Volatile
    var state: SecureClientHandshakeState = SecureClientHandshakeState.INITIAL
        private set

    @Volatile
    var sessionId: String? = null
        private set

    init {
        SecureSession.deviceIdUtf8Bytes(deviceId)
        if (expectedHostIdentity != null) {
            val expectedDigest = SecureSession.decodeCanonicalBase64Url(expectedHostIdentity)
            if (expectedDigest.size != 32 || !SecureSession.bytesEqualConstantTime(hostIdentityDigest, expectedDigest)) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "host SPKI does not match pinned hostIdentity")
            }
        }
        val scalar = ephemeralPrivateScalar?.copyOf() ?: run {
            val generated = ByteArray(32)
            val random = SecureRandom()
            while (true) {
                random.nextBytes(generated)
                if (SecureSession.isP256Scalar(generated)) break
            }
            generated
        }
        if (!SecureSession.isP256Scalar(scalar)) {
            scalar.fill(0)
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "ephemeral P-256 scalar is invalid")
        }
        val computedPair = try {
            val point = SecureSession.p256PublicPointFromScalar(scalar)
            val nonce = nonceC?.copyOf() ?: ByteArray(32).also { SecureRandom().nextBytes(it) }
            if (nonce.size != 32) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "nonceC must be 32 bytes")
            }
            Pair(point, nonce)
        } catch (error: Exception) {
            scalar.fill(0)
            throw error
        }
        clientEphPoint = computedPair.first
        clientNonce = computedPair.second
        ephemeralScalar = scalar
    }

    constructor(
        deviceId: String,
        devicePublicKeySpki: ByteArray,
        hostPublicKeyBase64Url: String,
        staticSigner: SecureStaticSigner,
        expectedHostIdentity: String? = null,
        ephemeralPrivateScalar: ByteArray? = null,
        nonceC: ByteArray? = null,
    ) : this(
        deviceId = deviceId,
        devicePublicKeySpki = devicePublicKeySpki,
        hostPublicKeySpki = SecureSession.decodeCanonicalBase64Url(hostPublicKeyBase64Url),
        staticSigner = staticSigner,
        expectedHostIdentity = expectedHostIdentity,
        ephemeralPrivateScalar = ephemeralPrivateScalar,
        nonceC = nonceC,
    )

    val codec: SecureRecordCodec?
        get() = codecInternal

    fun requireCodec(): SecureRecordCodec {
        if (state != SecureClientHandshakeState.ACTIVE) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_STATE, "secure session is not active")
        }
        return codecInternal ?: throw SecureSessionException(SecureSessionErrorCode.INVALID_STATE, "secure session codec missing")
    }

    @Synchronized
    fun createFlight1(): ByteArray {
        if (state != SecureClientHandshakeState.INITIAL) {
            failAndClear()
            throw SecureSessionException(SecureSessionErrorCode.INVALID_STATE, "Flight 1 cannot be sent in current state")
        }
        return try {
            val frame = SecureSession.buildFlight1(deviceId, clientNonce, clientEphPoint)
            state = SecureClientHandshakeState.AWAITING_FLIGHT2
            frame
        } catch (error: Exception) {
            failAndClear()
            throw error
        }
    }

    @Synchronized
    fun receiveFlight2(frame: ByteArray): ByteArray {
        if (state != SecureClientHandshakeState.AWAITING_FLIGHT2) {
            failAndClear()
            throw SecureSessionException(SecureSessionErrorCode.INVALID_STATE, "Flight 2 is not accepted in current state")
        }
        val scalar = ephemeralScalar
            ?: throw SecureSessionException(SecureSessionErrorCode.INVALID_STATE, "ephemeral key is unavailable")
        var z: ByteArray? = null
        var keys: SecureDerivedKeys? = null
        try {
            val flight2 = SecureSession.parseFlight2(frame)
            z = SecureSession.computeP256EcdhZ(scalar, flight2.hostEphPoint)
            val transcript = SecureSession.computeSecureTranscript(
                hostIdentityDigest = hostIdentityDigest,
                deviceId = deviceId,
                nonceC = clientNonce,
                nonceS = flight2.nonceS,
                clientEphPoint = clientEphPoint,
                hostEphPoint = flight2.hostEphPoint,
                devicePubKeySpki = deviceSpkiDer,
            )
            val derived = SecureSession.deriveSecureSessionKeys(
                z = z,
                nonceC = clientNonce,
                nonceS = flight2.nonceS,
                transcriptHash = transcript.transcriptHash,
            )
            keys = derived

            if (!SecureSession.verifyRawEs256(
                    hostPublicKey,
                    SecureSession.serverAuthSigningMessage(transcript.transcriptHash),
                    flight2.serverSig,
                )
            ) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "Flight 2 server signature is invalid")
            }
            val expectedServerConfirm = SecureSession.computeServerConfirm(derived.kConfirmS, transcript.transcriptHash)
            if (!SecureSession.bytesEqualConstantTime(flight2.serverConfirm, expectedServerConfirm)) {
                throw SecureSessionException(SecureSessionErrorCode.CONFIRM_MISMATCH, "Flight 2 serverConfirm does not match")
            }

            val clientSig = SecureSession.validateRawEs256Signature(
                staticSigner.sign(SecureSession.clientAuthSigningMessage(transcript.transcriptHash)),
            )
            if (!SecureSession.verifyRawEs256(
                    devicePublicKey,
                    SecureSession.clientAuthSigningMessage(transcript.transcriptHash),
                    clientSig,
                )
            ) {
                throw SecureSessionException(SecureSessionErrorCode.INVALID_SIGNATURE, "client static signer does not match devicePubKey")
            }
            val clientConfirm = SecureSession.computeClientConfirm(derived.kConfirmC, transcript.transcriptHash)
            val flight3 = SecureSession.buildFlight3(clientSig, clientConfirm)

            codecInternal = SecureRecordCodec(
                role = SecureSessionRole.CLIENT,
                sessionId = transcript.sessionId,
                kC2S = derived.kC2S,
                kS2C = derived.kS2C,
                ivC2S = derived.ivC2S,
                ivS2C = derived.ivS2C,
                nowMs = nowMs,
            )
            sessionId = transcript.sessionId
            state = SecureClientHandshakeState.ACTIVE
            return flight3
        } catch (error: SecureSessionException) {
            failAndClear()
            throw error
        } catch (_: Exception) {
            failAndClear()
            throw SecureSessionException(SecureSessionErrorCode.INVALID_FRAME, "secure handshake failed")
        } finally {
            z?.fill(0)
            keys?.wipe()
            scalar.fill(0)
            ephemeralScalar = null
        }
    }

    @Synchronized
    fun close() {
        failAndClear()
    }

    private fun failAndClear() {
        codecInternal?.close()
        codecInternal = null
        ephemeralScalar?.fill(0)
        ephemeralScalar = null
        sessionId = null
        state = SecureClientHandshakeState.FAILED
    }

    companion object {
        fun fromDeviceIdentity(
            deviceId: String,
            devicePublicKeySpki: ByteArray,
            hostPublicKeyBase64Url: String,
            identity: DeviceIdentity,
            expectedHostIdentity: String? = null,
            ephemeralPrivateScalar: ByteArray? = null,
            nonceC: ByteArray? = null,
        ): ClientSecureHandshake = ClientSecureHandshake(
            deviceId = deviceId,
            devicePublicKeySpki = devicePublicKeySpki,
            hostPublicKeySpki = SecureSession.decodeCanonicalBase64Url(hostPublicKeyBase64Url),
            staticSigner = SecureSession.deviceIdentitySigner(identity),
            expectedHostIdentity = expectedHostIdentity,
            ephemeralPrivateScalar = ephemeralPrivateScalar,
            nonceC = nonceC,
        )
    }
}

class SecureRecordCodec(
    val role: SecureSessionRole,
    val sessionId: String,
    kC2S: ByteArray,
    kS2C: ByteArray,
    ivC2S: ByteArray,
    ivS2C: ByteArray,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    startedAtMs: Long = nowMs(),
    private val maxAgeMs: Long = SecureSession.SESSION_MAX_AGE_MS,
    initialSendCounter: Long = 1L,
    initialRecvCounter: Long = 1L,
) {
    private val sendKey: ByteArray = (if (role == SecureSessionRole.HOST) kS2C else kC2S).copyOf()
    private val recvKey: ByteArray = (if (role == SecureSessionRole.HOST) kC2S else kS2C).copyOf()
    private val sendIv: ByteArray = (if (role == SecureSessionRole.HOST) ivS2C else ivC2S).copyOf()
    private val recvIv: ByteArray = (if (role == SecureSessionRole.HOST) ivC2S else ivS2C).copyOf()
    private val sendDirection: Int = if (role == SecureSessionRole.HOST) SecureSession.DIRECTION_S2C else SecureSession.DIRECTION_C2S
    private val recvDirection: Int = if (role == SecureSessionRole.HOST) SecureSession.DIRECTION_C2S else SecureSession.DIRECTION_S2C
    private val startedAtMs: Long = startedAtMs

    @Volatile
    var nextSendCounter: Long = initialSendCounter
        private set

    @Volatile
    var expectedRecvCounter: Long = initialRecvCounter
        private set

    @Volatile
    var closed: Boolean = false
        private set

    init {
        if (kC2S.size != 32 || kS2C.size != 32) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "AES-256 keys must be 32 bytes")
        }
        if (ivC2S.size != 12 || ivS2C.size != 12) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_KEY, "AES-GCM IVs must be 12 bytes")
        }
        SecureSession.buildSecureRecordAad(sessionId, sendDirection, 1L)
        if (maxAgeMs <= 0) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_STATE, "maxAgeMs must be positive")
        }
        assertCounterUsable(nextSendCounter)
        assertCounterUsable(expectedRecvCounter)
    }

    private fun assertCounterUsable(counter: Long) {
        if (counter < 1L || counter > SecureSession.MAX_RECORDS_PER_DIRECTION) {
            throw SecureSessionException(SecureSessionErrorCode.COUNTER_EXHAUSTED, "secure session counter limit reached")
        }
    }

    private fun assertUsable() {
        if (closed) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_STATE, "secure session codec is closed")
        }
        if (nowMs() - startedAtMs >= maxAgeMs) {
            throw SecureSessionException(SecureSessionErrorCode.SESSION_EXPIRED, "secure session lifetime limit reached")
        }
    }

    @Synchronized
    fun sealJSONText(json: String): ByteArray {
        assertUsable()
        assertCounterUsable(nextSendCounter)
        if (SecureSession.hasInvalidSurrogates(json)) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_JSON, "JSON text has invalid surrogate pair")
        }
        val jsonBytes = json.toByteArray(StandardCharsets.UTF_8)
        val frame = SecureSession.sealRecord(sendKey, sendIv, sessionId, sendDirection, nextSendCounter, jsonBytes)
        nextSendCounter++
        return frame
    }

    fun sealJSON(value: JsonObject): ByteArray = sealJSONText(value.toString())

    @Synchronized
    fun open(frame: ByteArray): JsonObject {
        return Json.parseToJsonElement(openText(frame)) as JsonObject
    }

    @Synchronized
    fun openText(frame: ByteArray): String {
        assertUsable()
        if (frame.size < SecureSession.RECORD_HEADER_BYTES + 18 || frame.size > SecureSession.MAX_RECORD_FRAME_BYTES) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "encrypted record size is out of bounds")
        }
        val buffer = ByteBuffer.wrap(frame).order(ByteOrder.BIG_ENDIAN)
        if (frame[4] != SecureSession.SECURE_SESSION_VERSION.toByte() ||
            frame[5] != SecureSession.MSG_ENCRYPTED_RECORD.toByte() ||
            !frame.copyOfRange(0, 4).contentEquals(byteArrayOf(0x57, 0x53, 0x45, 0x43))
        ) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_FRAME, "frame is not a WSEC encrypted record")
        }
        val direction = frame[6].toInt() and 0xFF
        if (direction != recvDirection) {
            throw SecureSessionException(SecureSessionErrorCode.DIRECTION_MISMATCH, "record direction is not accepted")
        }
        val bodyLength = buffer.getInt(15).toLong() and 0xFFFFFFFFL
        if (bodyLength < 18 || bodyLength > SecureSession.MAX_RECORD_BODY_BYTES ||
            frame.size.toLong() != SecureSession.RECORD_HEADER_BYTES + bodyLength
        ) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_LENGTH, "record bodyLen does not match frame size")
        }
        assertCounterUsable(expectedRecvCounter)
        val counter = buffer.getLong(7)
        if (java.lang.Long.compareUnsigned(counter, expectedRecvCounter) < 0) {
            throw SecureSessionException(SecureSessionErrorCode.REPLAY, "record counter was already consumed")
        }
        if (java.lang.Long.compareUnsigned(counter, expectedRecvCounter) > 0) {
            throw SecureSessionException(SecureSessionErrorCode.COUNTER_GAP, "record counter skipped a value")
        }
        assertCounterUsable(counter)

        val nonce = SecureSession.secureRecordNonce(recvIv, counter)
        val aad = SecureSession.buildSecureRecordAad(sessionId, direction, counter)
        val plaintext = SecureSession.aesGcmOpen(recvKey, nonce, aad, frame.copyOfRange(SecureSession.RECORD_HEADER_BYTES, frame.size))
        if (plaintext.isEmpty() || plaintext[0] != 0x01.toByte()) {
            throw SecureSessionException(SecureSessionErrorCode.INVALID_INNER_KIND, "unsupported record innerKind")
        }
        val jsonBytes = plaintext.copyOfRange(1, plaintext.size)
        val text = SecureSession.validateInnerJsonObject(jsonBytes)
        expectedRecvCounter++
        return text
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        sendKey.fill(0)
        recvKey.fill(0)
        sendIv.fill(0)
        recvIv.fill(0)
    }

}
