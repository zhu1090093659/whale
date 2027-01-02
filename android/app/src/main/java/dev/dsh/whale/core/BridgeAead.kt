package dev.dsh.whale.core

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import javax.crypto.KeyAgreement
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.util.Arrays
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class BridgeAeadException(
    message: String,
    val refusalCode: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

class AeadKeyMaterial(
    val c2sKey: ByteArray,
    val s2cKey: ByteArray,
    val confirmInitiator: ByteArray,
    val confirmResponder: ByteArray,
    val transcript: ByteArray,
    val salt: ByteArray,
)

object AeadCrypto {
    const val PROTOCOL_LABEL = "dsh-remote-bridge/aead/v1"
    const val ROUTING_SALT_LABEL = "dsh-remote-bridge/aead/v1/routing"
    const val VERSION = 1
    const val HEADER_BYTES = 9
    const val TAG_BYTES = 16
    const val MIN_FRAME_BYTES = HEADER_BYTES + TAG_BYTES
    const val NONCE_BYTES = 16
    const val KEY_BYTES = 32
    const val UNCOMPRESSED_POINT_BYTES = 65
    const val REPLAY_WINDOW_SIZE = 1024
    const val DIRECTION_C2S = 1
    const val DIRECTION_S2C = 2

    // A single carrier message must fit the sealed envelope and optional W1 sequence and tag.
    internal fun wireBytes(plainBytes: Long, bonded: Boolean): Long {
        val outer = """{"t":"aead","d":""}""".length
        val bond = if (bonded) "W1.d.${Long.MAX_VALUE}..".length + 43 else 0
        return outer + bond + ((plainBytes + MIN_FRAME_BYTES) * 4 + 2) / 3
    }

    val labelBytes: ByteArray get() = PROTOCOL_LABEL.toByteArray(StandardCharsets.UTF_8)

    private val hexChars = "0123456789abcdef".toCharArray()

    private val p256Params: ECParameterSpec by lazy {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        (generator.generateKeyPair().public as ECPublicKey).params
    }

    fun base64UrlEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun base64UrlDecode(text: String): ByteArray? {
        if (text.isEmpty()) return null
        for (ch in text) {
            val ok = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_'
            if (!ok) return null
        }
        val decoded = try {
            Base64.getUrlDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return if (base64UrlEncode(decoded) == text) decoded else null
    }

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also { SecureRandom().nextBytes(it) }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val value = bytes[i].toInt() and 0xff
            out[i * 2] = hexChars[value ushr 4]
            out[i * 2 + 1] = hexChars[value and 0x0f]
        }
        return String(out)
    }

    fun sha256Hex(text: String): String = toHex(sha256(text.toByteArray(StandardCharsets.UTF_8)))

    fun concat(vararg parts: ByteArray): ByteArray {
        var total = 0
        for (part in parts) total += part.size
        val out = ByteArray(total)
        var offset = 0
        for (part in parts) {
            System.arraycopy(part, 0, out, offset, part.size)
            offset += part.size
        }
        return out
    }

    fun uint64Be(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * 32)) { "invalid HKDF output length $length" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val output = ByteArrayOutputStream(length)
        var previous = ByteArray(0)
        var counter = 1
        while (output.size() < length) {
            if (previous.isNotEmpty()) mac.update(previous)
            mac.update(info)
            mac.update(counter.toByte())
            previous = mac.doFinal()
            output.write(previous, 0, previous.size)
            counter += 1
        }
        return output.toByteArray().copyOf(length)
    }

    fun aeadRoutingId(secret: String): String {
        val ikm = sha256(secret.toByteArray(StandardCharsets.UTF_8))
        val salt = ROUTING_SALT_LABEL.toByteArray(StandardCharsets.UTF_8)
        val info = "routing-id".toByteArray(StandardCharsets.UTF_8)
        return base64UrlEncode(hkdfSha256(ikm, salt, info, 16))
    }

    fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        return generator.generateKeyPair()
    }

    fun privateKeyFromBytes(bytes: ByteArray): ECPrivateKey {
        require(bytes.isNotEmpty() && bytes.size <= 32) { "P-256 private key scalar must be 1..32 bytes" }
        val spec = ECPrivateKeySpec(BigInteger(1, bytes), p256Params)
        return KeyFactory.getInstance("EC").generatePrivate(spec) as ECPrivateKey
    }

    private fun fieldElementBytes(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val stripped = if (raw.size > 1 && raw[0].toInt() == 0) raw.copyOfRange(1, raw.size) else raw
        require(stripped.size <= 32) { "P-256 coordinate exceeds 32 bytes" }
        val out = ByteArray(32)
        System.arraycopy(stripped, 0, out, 32 - stripped.size, stripped.size)
        return out
    }

    fun publicKeyBytes(publicKey: ECPublicKey): ByteArray {
        val out = ByteArray(UNCOMPRESSED_POINT_BYTES)
        out[0] = 4
        System.arraycopy(fieldElementBytes(publicKey.w.affineX), 0, out, 1, 32)
        System.arraycopy(fieldElementBytes(publicKey.w.affineY), 0, out, 33, 32)
        return out
    }

    fun isUncompressedPoint(bytes: ByteArray): Boolean =
        bytes.size == UNCOMPRESSED_POINT_BYTES && (bytes[0].toInt() and 0xff) == 4

    fun decodeUncompressedPoint(bytes: ByteArray): ECPublicKey {
        require(isUncompressedPoint(bytes)) { "P-256 public key must be a 65-byte uncompressed point" }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val spec = ECPublicKeySpec(ECPoint(x, y), p256Params)
        return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
    }

    fun sharedSecret(privateKey: PrivateKey, peerUncompressedPublic: ByteArray): ByteArray {
        val peer = decodeUncompressedPoint(peerUncompressedPublic)
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peer, true)
        val raw = agreement.generateSecret()
        val out = ByteArray(32)
        if (raw.size >= 32) {
            System.arraycopy(raw, raw.size - 32, out, 0, 32)
        } else {
            System.arraycopy(raw, 0, out, 32 - raw.size, raw.size)
        }
        return out
    }

    fun transcriptHash(
        initiatorPub: ByteArray,
        responderPub: ByteArray,
        initiatorNonce: ByteArray,
        responderNonce: ByteArray,
    ): ByteArray = sha256(
        concat(
            labelBytes,
            initiatorPub,
            responderPub,
            initiatorNonce,
            responderNonce,
            ByteArray(4),
        ),
    )

    fun deriveAeadKeys(
        sharedSecret: ByteArray,
        secret: String,
        initiatorPub: ByteArray,
        responderPub: ByteArray,
        initiatorNonce: ByteArray,
        responderNonce: ByteArray,
    ): AeadKeyMaterial {
        val transcript = transcriptHash(initiatorPub, responderPub, initiatorNonce, responderNonce)
        val salt = sha256(secret.toByteArray(StandardCharsets.UTF_8))
        val label = labelBytes
        fun hkdf(tag: String): ByteArray = hkdfSha256(
            sharedSecret,
            salt,
            concat(label, tag.toByteArray(StandardCharsets.UTF_8), transcript),
            KEY_BYTES,
        )
        return AeadKeyMaterial(
            c2sKey = hkdf("c2s"),
            s2cKey = hkdf("s2c"),
            confirmInitiator = hkdf("confirm-i"),
            confirmResponder = hkdf("confirm-r"),
            transcript = transcript,
            salt = salt,
        )
    }

    fun constantTimeEquals(left: ByteArray, right: ByteArray): Boolean = MessageDigest.isEqual(left, right)

    internal fun nonceForCounter(counter: Long): ByteArray = concat(ByteArray(4), uint64Be(counter))

    internal fun aadFor(directionByte: Int, transcript: ByteArray, counter: Long): ByteArray =
        concat(labelBytes, transcript, byteArrayOf(directionByte.toByte()), uint64Be(counter))
}

class AeadReplayWindow {
    enum class Status { FRESH, REPLAY, STALE }

    private var next: Long = 0L
    private val seen = IntArray(AeadCrypto.REPLAY_WINDOW_SIZE ushr 5)

    fun status(counter: Long): AeadReplayWindow.Status {
        if (counter < 0L) return Status.STALE
        if (counter >= next) return Status.FRESH
        if (next - counter > AeadCrypto.REPLAY_WINDOW_SIZE.toLong()) return Status.STALE
        val index = (counter % AeadCrypto.REPLAY_WINDOW_SIZE).toInt()
        val bit = 1 shl (index and 31)
        return if ((seen[index ushr 5] and bit) == 0) Status.FRESH else Status.REPLAY
    }

    fun accept(counter: Long) {
        if (counter < 0L) return
        if (counter >= next) {
            val skipped = counter - next
            if (skipped >= AeadCrypto.REPLAY_WINDOW_SIZE.toLong()) {
                Arrays.fill(seen, 0)
            } else {
                var slot = (next % AeadCrypto.REPLAY_WINDOW_SIZE).toInt()
                var remaining = skipped.toInt()
                while (remaining > 0) {
                    seen[slot ushr 5] = seen[slot ushr 5] and (1 shl (slot and 31)).inv()
                    slot = (slot + 1) % AeadCrypto.REPLAY_WINDOW_SIZE
                    remaining -= 1
                }
            }
            next = counter + 1L
        }
        val index = (counter % AeadCrypto.REPLAY_WINDOW_SIZE).toInt()
        seen[index ushr 5] = seen[index ushr 5] or (1 shl (index and 31))
    }
}

class AeadSender(
    private val key: ByteArray,
    private val directionByte: Int,
    private val transcript: ByteArray,
) {
    init {
        require(key.size == AeadCrypto.KEY_BYTES) { "AEAD key must be 32 bytes" }
    }

    private var counter: Long = 0L

    @Synchronized
    fun seal(plaintext: ByteArray): ByteArray {
        val current = counter
        val header = ByteArray(AeadCrypto.HEADER_BYTES)
        header[0] = AeadCrypto.VERSION.toByte()
        System.arraycopy(AeadCrypto.uint64Be(current), 0, header, 1, 8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, AeadCrypto.nonceForCounter(current)),
        )
        cipher.updateAAD(AeadCrypto.aadFor(directionByte, transcript, current))
        val body = cipher.doFinal(plaintext)
        counter = current + 1L
        return AeadCrypto.concat(header, body)
    }

    fun sealText(text: String): ByteArray = seal(text.toByteArray(StandardCharsets.UTF_8))
}

class AeadReceiver(
    private val key: ByteArray,
    private val directionByte: Int,
    private val transcript: ByteArray,
) {
    sealed interface OpenResult {
        data class Opened(val plaintext: ByteArray) : OpenResult
        data class Ignored(val reason: String) : OpenResult
        data class Failed(val reason: String) : OpenResult
    }

    init {
        require(key.size == AeadCrypto.KEY_BYTES) { "AEAD key must be 32 bytes" }
    }

    private val window = AeadReplayWindow()

    @Synchronized
    fun open(frame: ByteArray): OpenResult {
        if (frame.size < AeadCrypto.MIN_FRAME_BYTES) {
            return OpenResult.Failed("AEAD frame too short: ${frame.size} bytes")
        }
        val version = frame[0].toInt() and 0xff
        if (version != AeadCrypto.VERSION) {
            return OpenResult.Failed("AEAD frame version mismatch: expected ${AeadCrypto.VERSION}, got $version")
        }
        val counter = ByteBuffer.wrap(frame, 1, 8).getLong()
        when (window.status(counter)) {
            AeadReplayWindow.Status.REPLAY -> return OpenResult.Ignored("replay")
            AeadReplayWindow.Status.STALE -> return OpenResult.Ignored("stale")
            AeadReplayWindow.Status.FRESH -> Unit
        }
        val plaintext = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(128, AeadCrypto.nonceForCounter(counter)),
            )
            cipher.updateAAD(AeadCrypto.aadFor(directionByte, transcript, counter))
            cipher.doFinal(frame, AeadCrypto.HEADER_BYTES, frame.size - AeadCrypto.HEADER_BYTES)
        } catch (_: GeneralSecurityException) {
            return OpenResult.Failed("AEAD frame integrity check failed")
        }
        window.accept(counter)
        return OpenResult.Opened(plaintext)
    }
}

class BridgeAeadSession(
    private val secret: String,
    private val sendText: (String) -> Boolean,
    private val onInnerText: (String) -> Unit,
    private val onReady: () -> Unit = {},
    private val onFatal: (BridgeAeadException) -> Unit,
    keyPair: KeyPair = AeadCrypto.generateKeyPair(),
    private val initiatorNonce: ByteArray = AeadCrypto.randomBytes(AeadCrypto.NONCE_BYTES),
) {
    enum class State { INIT, AWAIT_ACCEPT, READY, FAILED }

    private val lock = Any()
    private var state: State = State.INIT
    private val myPublicBytes: ByteArray
    private val myPrivateKey: PrivateKey = keyPair.private
    private var sender: AeadSender? = null
    private var receiver: AeadReceiver? = null
    @Volatile private var rejectedCount: Int = 0

    val rejectedFrames: Int get() = rejectedCount
    val ready: Boolean get() = synchronized(lock) { state == State.READY }
    val failed: Boolean get() = synchronized(lock) { state == State.FAILED }
    val currentState: State get() = synchronized(lock) { state }

    init {
        require(secret.isNotEmpty()) { "AEAD initiator requires a non-empty pairing secret" }
        require(initiatorNonce.size == AeadCrypto.NONCE_BYTES) { "initiator nonce must be 16 bytes" }
        val publicKey = keyPair.public as? ECPublicKey ?: throw IllegalArgumentException("AEAD key pair must be an EC public key")
        myPublicBytes = AeadCrypto.publicKeyBytes(publicKey)
    }

    fun start() {
        val hiText: String
        synchronized(lock) {
            if (state != State.INIT) return
            state = State.AWAIT_ACCEPT
            hiText = buildJsonObject {
                put("t", "aead.hi")
                put("v", 1)
                put("rid", AeadCrypto.aeadRoutingId(secret))
                put("epk", AeadCrypto.base64UrlEncode(myPublicBytes))
                put("n", AeadCrypto.base64UrlEncode(initiatorNonce))
            }.toString()
        }
        if (!sendText(hiText)) {
            fail(BridgeAeadException("AEAD handshake failed: could not send aead.hi"))
        }
    }

    fun sendInner(text: String): Boolean {
        synchronized(lock) {
            if (state != State.READY) return false
            val activeSender = sender ?: return false
            val sealed = activeSender.sealText(text)
            val wire = buildJsonObject {
                put("t", "aead")
                put("d", AeadCrypto.base64UrlEncode(sealed))
            }.toString()
            return sendText(wire)
        }
    }

    fun handleWireText(text: String) {
        if (failed) return
        val obj = try {
            WireJson.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        }
        if (obj == null) {
            fail(BridgeAeadException("AEAD protocol error: malformed JSON frame"))
            return
        }
        val type = obj.string("t")
        when {
            type == null -> fail(BridgeAeadException("AEAD protocol error: frame missing t discriminator"))
            type == "aead.refused" -> {
                val code = obj.string("code")?.takeIf { it.isNotEmpty() } ?: "unknown"
                fail(BridgeAeadException("AEAD handshake refused: $code", refusalCode = code))
            }
            type == "aead.accept" -> handleAccept(obj)
            type == "aead" -> handleSealed(obj)
            type.startsWith("aead") -> fail(BridgeAeadException("AEAD protocol error: unexpected control frame $type"))
            else -> fail(BridgeAeadException("AEAD protocol error: plaintext frame '$type' on a public AEAD connection"))
        }
    }

    fun close() {
        synchronized(lock) {
            state = State.FAILED
            sender = null
            receiver = null
        }
    }

    private fun handleAccept(obj: JsonObject) {
        var failure: BridgeAeadException? = null
        var becameReady = false
        synchronized(lock) {
            if (state == State.FAILED) return
            if (state != State.AWAIT_ACCEPT) {
                failure = BridgeAeadException("AEAD protocol error: unexpected aead.accept in state $state")
            } else {
                val error = establishSessionLocked(obj)
                if (error != null) failure = error else becameReady = true
            }
        }
        val fatal = failure
        if (fatal != null) {
            fail(fatal)
        } else if (becameReady) {
            onReady()
        }
    }

    private fun establishSessionLocked(obj: JsonObject): BridgeAeadException? {
        if (obj.int("v") != 1) return BridgeAeadException("AEAD handshake failed: unsupported aead.accept version")
        val epk = obj.string("epk")?.let { AeadCrypto.base64UrlDecode(it) }?.takeIf { AeadCrypto.isUncompressedPoint(it) }
            ?: return BridgeAeadException("AEAD handshake failed: invalid responder epk")
        val nonceR = obj.string("n")?.let { AeadCrypto.base64UrlDecode(it) }?.takeIf { it.size == AeadCrypto.NONCE_BYTES }
            ?: return BridgeAeadException("AEAD handshake failed: invalid responder nonce")
        val cr = obj.string("cr")?.let { AeadCrypto.base64UrlDecode(it) }?.takeIf { it.size == AeadCrypto.KEY_BYTES }
            ?: return BridgeAeadException("AEAD handshake failed: invalid confirm-r length or encoding")
        val shared = try {
            AeadCrypto.sharedSecret(myPrivateKey, epk)
        } catch (error: Exception) {
            return BridgeAeadException("AEAD handshake failed: ECDH key agreement failed", cause = error)
        }
        val keys = AeadCrypto.deriveAeadKeys(shared, secret, myPublicBytes, epk, initiatorNonce, nonceR)
        if (!AeadCrypto.constantTimeEquals(cr, keys.confirmResponder)) {
            return BridgeAeadException("aead handshake failed: confirm tag mismatch")
        }
        val confirmText = buildJsonObject {
            put("t", "aead.confirm")
            put("ci", AeadCrypto.base64UrlEncode(keys.confirmInitiator))
        }.toString()
        if (!sendText(confirmText)) {
            return BridgeAeadException("AEAD handshake failed: could not send aead.confirm")
        }
        sender = AeadSender(keys.c2sKey, AeadCrypto.DIRECTION_C2S, keys.transcript)
        receiver = AeadReceiver(keys.s2cKey, AeadCrypto.DIRECTION_S2C, keys.transcript)
        state = State.READY
        return null
    }

    private fun handleSealed(obj: JsonObject) {
        var openedText: String? = null
        var failure: BridgeAeadException? = null
        synchronized(lock) {
            if (state == State.FAILED) return
            val activeReceiver = receiver
            if (state != State.READY || activeReceiver == null) {
                failure = BridgeAeadException("AEAD protocol error: sealed frame outside an established AEAD session")
            } else {
                val bytes = obj.string("d")?.let { AeadCrypto.base64UrlDecode(it) }
                if (bytes == null) {
                    failure = BridgeAeadException("AEAD frame encoding error: d is not canonical base64url")
                } else {
                    when (val result = activeReceiver.open(bytes)) {
                        is AeadReceiver.OpenResult.Opened -> openedText = String(result.plaintext, StandardCharsets.UTF_8)
                        is AeadReceiver.OpenResult.Ignored -> rejectedCount += 1
                        is AeadReceiver.OpenResult.Failed -> failure = BridgeAeadException(result.reason)
                    }
                }
            }
        }
        val fatal = failure
        if (fatal != null) {
            fail(fatal)
            return
        }
        val inner = openedText
        if (inner != null) onInnerText(inner)
    }

    private fun fail(error: BridgeAeadException) {
        val shouldNotify = synchronized(lock) {
            if (state == State.FAILED) {
                false
            } else {
                state = State.FAILED
                sender = null
                receiver = null
                true
            }
        }
        if (shouldNotify) onFatal(error)
    }
}
