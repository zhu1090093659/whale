package dev.dsh.whale.security

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.zip.Deflater
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SecureSessionTest {
    private val vectors: JsonObject by lazy {
        val candidates = listOf(
            File("../../docs/transport-secure-v1-vectors.json"),
            File("docs/transport-secure-v1-vectors.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Missing docs/transport-secure-v1-vectors.json from " + File("").absolutePath)
        Json.parseToJsonElement(file.readText(StandardCharsets.UTF_8)).jsonObject
    }

    private fun JsonObject.str(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull ?: throw AssertionError("Missing JSON string field " + key)

    private fun JsonObject.obj(key: String): JsonObject =
        this[key]?.jsonObject ?: throw AssertionError("Missing JSON object field " + key)

    private fun String.hexBytes(): ByteArray {
        require(length % 2 == 0) { "Odd hex length" }
        val out = ByteArray(length / 2)
        for (i in out.indices) {
            val hi = Character.digit(this[i * 2], 16)
            val lo = Character.digit(this[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex digit" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun ByteArray.hexText(): String {
        val alphabet = "0123456789abcdef"
        val sb = StringBuilder(size * 2)
        for (b in this) {
            val v = b.toInt() and 0xFF
            sb.append(alphabet[v ushr 4]).append(alphabet[v and 0x0F])
        }
        return sb.toString()
    }

    private fun scalar(name: String): ByteArray = vectors.obj("scalarsHex").str(name).hexBytes()
    private fun pubHex(name: String): ByteArray = vectors.obj("publicKeys").str(name).hexBytes()
    private fun hkdf(name: String): ByteArray = vectors.obj("hkdf").str(name).hexBytes()
    private fun nonceC(): ByteArray = vectors.obj("handshakeInputs").str("nonceCHex").hexBytes()
    private fun nonceS(): ByteArray = vectors.obj("handshakeInputs").str("nonceSHex").hexBytes()
    private fun deviceId(): String = vectors.obj("handshakeInputs").str("deviceId")
    private fun hostIdentity(): String = vectors.obj("publicKeys").str("hostIdentity")
    private fun sessionId(): String = vectors.obj("transcript").str("sessionId")

    private fun expectSecureError(code: SecureSessionErrorCode? = null, block: () -> Unit): SecureSessionException {
        try {
            block()
        } catch (error: SecureSessionException) {
            assertEquals(SecureSession.CLOSE_POLICY_VIOLATION, error.closeCode)
            if (code != null) assertEquals(code, error.code)
            assertFalse(error.message.isNullOrBlank())
            return error
        } catch (other: Exception) {
            fail("Expected SecureSessionException, got " + other.javaClass.name + ": " + other.message)
        }
        throw AssertionError("Expected SecureSessionException, but nothing was thrown")
    }

    private fun newVectorClient(
        clientDeviceId: String = deviceId(),
        deviceSpki: ByteArray = pubHex("deviceSPKIDERHex"),
        hostSpki: ByteArray = pubHex("hostSPKIDERHex"),
        staticSigner: SecureStaticSigner = SecureSession.jcaSigner(SecureSession.privateKeyFromScalar(scalar("skClientStatic"))),
        pinnedHostIdentity: String? = hostIdentity(),
        ephemeralScalar: ByteArray? = scalar("eC"),
        clientNonce: ByteArray? = nonceC(),
    ): ClientSecureHandshake = ClientSecureHandshake(
        deviceId = clientDeviceId,
        devicePublicKeySpki = deviceSpki,
        hostPublicKeySpki = hostSpki,
        staticSigner = staticSigner,
        expectedHostIdentity = pinnedHostIdentity,
        ephemeralPrivateScalar = ephemeralScalar,
        nonceC = clientNonce,
    )

    private fun newClientCodec(
        initialSend: Long = 1L,
        initialRecv: Long = 1L,
        nowMs: () -> Long = { 1_000L },
        maxAgeMs: Long = SecureSession.SESSION_MAX_AGE_MS,
    ): SecureRecordCodec = SecureRecordCodec(
        role = SecureSessionRole.CLIENT,
        sessionId = sessionId(),
        kC2S = hkdf("kC2SHex"),
        kS2C = hkdf("kS2CHex"),
        ivC2S = hkdf("ivC2SHex"),
        ivS2C = hkdf("ivS2CHex"),
        nowMs = nowMs,
        maxAgeMs = maxAgeMs,
        initialSendCounter = initialSend,
        initialRecvCounter = initialRecv,
    )

    private fun newHostCodec(): SecureRecordCodec = SecureRecordCodec(
        role = SecureSessionRole.HOST,
        sessionId = sessionId(),
        kC2S = hkdf("kC2SHex"),
        kS2C = hkdf("kS2CHex"),
        ivC2S = hkdf("ivC2SHex"),
        ivS2C = hkdf("ivS2CHex"),
    )

    private fun rawSealedFrame(
        key: ByteArray,
        iv: ByteArray,
        direction: Int,
        counter: Long,
        plaintext: ByteArray,
    ): ByteArray {
        val body = SecureSession.aesGcmSeal(
            key,
            SecureSession.secureRecordNonce(iv, counter),
            SecureSession.buildSecureRecordAad(sessionId(), direction, counter),
            plaintext,
        )
        val header = byteArrayOf(0x57, 0x53, 0x45, 0x43, 0x01, 0x10, direction.toByte()) +
            ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).putLong(counter).putInt(body.size).array()
        return header + body
    }

    private fun replaceSlice(source: ByteArray, offset: Int, replacement: ByteArray): ByteArray {
        val copy = source.copyOf()
        System.arraycopy(replacement, 0, copy, offset, replacement.size)
        return copy
    }

    @Test
    fun publicKeysAndCurveVectorsMatch() {
        val hostEph = SecureSession.p256PublicPointFromScalar(scalar("eS"))
        val clientEph = SecureSession.p256PublicPointFromScalar(scalar("eC"))
        assertArrayEquals(pubHex("clientEphPointHex"), clientEph)
        assertArrayEquals(pubHex("hostEphPointHex"), hostEph)
        assertTrue(SecureSession.isValidP256UncompressedPoint(clientEph))
        assertTrue(SecureSession.isValidP256UncompressedPoint(hostEph))

        val hostSpkiB64 = SecureSession.p256SpkiBase64UrlFromScalar(scalar("skHostStatic"))
        assertEquals(vectors.obj("publicKeys").str("hostPublicKeyBase64Url"), hostSpkiB64)
        assertArrayEquals(pubHex("hostSPKIDERHex"), SecureSession.decodeCanonicalBase64Url(hostSpkiB64))
        assertEquals(
            vectors.obj("publicKeys").str("devicePublicKeyBase64Url"),
            SecureSession.p256SpkiBase64UrlFromScalar(scalar("skClientStatic")),
        )

        val hostDigest = MessageDigest.getInstance("SHA-256").digest(pubHex("hostSPKIDERHex"))
        assertEquals(vectors.obj("publicKeys").str("hostIdentityDigestHex"), hostDigest.hexText())
        assertEquals(hostIdentity(), SecureSession.base64UrlEncode(hostDigest))

        assertTrue(SecureSession.isP256Scalar(scalar("eC")))
        assertFalse(SecureSession.isP256Scalar(ByteArray(32)))
        val orderHex = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551"
        assertFalse(SecureSession.isP256Scalar(orderHex.hexBytes()))
        expectSecureError(SecureSessionErrorCode.INVALID_KEY) {
            SecureSession.p256PublicPointFromScalar(ByteArray(32))
        }
        expectSecureError(SecureSessionErrorCode.INVALID_KEY) {
            SecureSession.publicKeyFromSpkiDer(byteArrayOf(0x30, 0x03, 0x01, 0x00, 0x00))
        }
    }

    @Test
    fun pointValidationAndEcdhMatchAndLeftPadSharedSecret() {
        val neg = vectors.obj("negative")
        val badPoints = listOf(
            "compressedPrefixPointHex",
            "infinityPrefixPointHex",
            "offCurvePointHex",
            "xCoordinateEqualsPPointHex",
        ).map { neg.str(it).hexBytes() }
        for (point in badPoints) {
            assertFalse(SecureSession.isValidP256UncompressedPoint(point))
            expectSecureError(SecureSessionErrorCode.INVALID_POINT) {
                SecureSession.computeP256EcdhZ(scalar("eC"), point)
            }
        }
        assertFalse(SecureSession.isValidP256UncompressedPoint(pubHex("hostEphPointHex").copyOf(64)))

        val zClient = SecureSession.computeP256EcdhZ(scalar("eC"), pubHex("hostEphPointHex"))
        val zHost = SecureSession.computeP256EcdhZ(scalar("eS"), pubHex("clientEphPointHex"))
        assertEquals(vectors.obj("ecdh").str("zHex"), zClient.hexText())
        assertArrayEquals(zClient, zHost)

        var foundLeadingZero = false
        for (value in 1..1024) {
            val scalarBytes = ByteArray(32)
            ByteBuffer.wrap(scalarBytes, 28, 4).putInt(value)
            val peerPoint = SecureSession.p256PublicPointFromScalar(scalarBytes)
            val z = SecureSession.computeP256EcdhZ(scalar("eC"), peerPoint)
            if (z[0] == 0.toByte()) {
                assertEquals(32, z.size)
                foundLeadingZero = true
                break
            }
        }
        assertTrue("Expected to exercise a Z with a leading zero byte", foundLeadingZero)
    }

    @Test
    fun derAndRawSignatureCanonicalConversionAndBounds() {
        val rBytes = ByteArray(32) { 1 }
        val sBytes = byteArrayOf(0x80.toByte()) + ByteArray(31) { 2 }
        val raw = rBytes + sBytes
        val der = SecureSession.rawToDerP256(raw)
        assertEquals(71, der.size)
        assertArrayEquals(raw, SecureSession.derToRawP256(der))

        val badDers = listOf(
            byteArrayOf(0x30, 0x07, 0x02, 0x02, 0x00, 0x01, 0x02, 0x01, 0x01),
            byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x80.toByte(), 0x02, 0x01, 0x01),
            byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x00, 0x02, 0x01, 0x01),
            byteArrayOf(0x30, 0x81.toByte(), 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x01, 0x00),
            byteArrayOf(0x31, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x01),
            byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01),
            byteArrayOf(0x30, 0x06, 0x02, 0x01, 0x01, 0x02, 0x01, 0x01, 0x00),
        )
        for (bad in badDers) {
            expectSecureError(SecureSessionErrorCode.INVALID_SIGNATURE) {
                SecureSession.derToRawP256(bad)
            }
        }
        expectSecureError(SecureSessionErrorCode.INVALID_SIGNATURE) {
            SecureSession.rawToDerP256(ByteArray(63))
        }
        expectSecureError(SecureSessionErrorCode.INVALID_SIGNATURE) {
            SecureSession.validateRawEs256Signature(ByteArray(64))
        }
        val order = "ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551".hexBytes()
        expectSecureError(SecureSessionErrorCode.INVALID_SIGNATURE) {
            SecureSession.validateRawEs256Signature(order + rBytes)
        }

        val kp = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val message = "WhaleSecureAuthTest".toByteArray(StandardCharsets.US_ASCII)
        val derSig = SecureSession.signDerEs256(kp.private, message)
        val rawSig = SecureSession.derToRawP256(derSig)
        assertEquals(64, rawSig.size)
        assertTrue(SecureSession.verifyRawEs256(kp.public, message, rawSig))
        assertFalse(SecureSession.verifyRawEs256(kp.public, "other".toByteArray(), rawSig))
        assertFalse(SecureSession.verifyRawEs256(kp.public, message, derSig))

        val jcaRaw = SecureSession.jcaSigner(kp.private).sign(message)
        assertEquals(64, jcaRaw.size)
        assertTrue(SecureSession.verifyRawEs256(kp.public, message, jcaRaw))
        val derAdapter = SecureSession.derSignerAdapter { m -> SecureSession.signDerEs256(kp.private, m) }.sign(message)
        assertEquals(64, derAdapter.size)
        assertTrue(SecureSession.verifyRawEs256(kp.public, message, derAdapter))
        assertFalse(SecureSession.verifyRawEs256(kp.public, message, ByteArray(64)))
    }

    @Test
    fun transcriptHkdfAndConfirmVectorsMatch() {
        val transcript = SecureSession.computeSecureTranscript(
            hostIdentityDigest = vectors.obj("publicKeys").str("hostIdentityDigestHex").hexBytes(),
            deviceId = deviceId(),
            nonceC = nonceC(),
            nonceS = nonceS(),
            clientEphPoint = pubHex("clientEphPointHex"),
            hostEphPoint = pubHex("hostEphPointHex"),
            devicePubKeySpki = pubHex("deviceSPKIDERHex"),
        )
        val t = vectors.obj("transcript")
        assertEquals(t.str("bytesHex"), transcript.transcriptBytes.hexText())
        assertEquals(312, transcript.transcriptBytes.size)
        assertEquals(t.str("hashHex"), transcript.transcriptHash.hexText())
        assertEquals(t.str("hashBase64Url"), SecureSession.base64UrlEncode(transcript.transcriptHash))
        assertEquals(t.str("sessionId"), transcript.sessionId)
        assertEquals(43, transcript.sessionId.length)

        val keys = SecureSession.deriveSecureSessionKeys(
            vectors.obj("ecdh").str("zHex").hexBytes(),
            nonceC(),
            nonceS(),
            transcript.transcriptHash,
        )
        assertEquals(hkdf("saltHex").hexText(), keys.salt.hexText())
        assertEquals(hkdf("prkHex").hexText(), keys.prk.hexText())
        assertEquals(hkdf("kConfirmCHex").hexText(), keys.kConfirmC.hexText())
        assertEquals(hkdf("kConfirmSHex").hexText(), keys.kConfirmS.hexText())
        assertEquals(hkdf("kC2SHex").hexText(), keys.kC2S.hexText())
        assertEquals(hkdf("kS2CHex").hexText(), keys.kS2C.hexText())
        assertEquals(hkdf("ivC2SHex").hexText(), keys.ivC2S.hexText())
        assertEquals(hkdf("ivS2CHex").hexText(), keys.ivS2C.hexText())

        val auth = vectors.obj("auth")
        assertEquals(auth.str("serverMessageHex"), SecureSession.serverAuthSigningMessage(transcript.transcriptHash).hexText())
        assertEquals(auth.str("clientMessageHex"), SecureSession.clientAuthSigningMessage(transcript.transcriptHash).hexText())
        assertEquals(auth.str("serverConfirmHex"), SecureSession.computeServerConfirm(keys.kConfirmS, transcript.transcriptHash).hexText())
        assertEquals(auth.str("clientConfirmHex"), SecureSession.computeClientConfirm(keys.kConfirmC, transcript.transcriptHash).hexText())
    }

    @Test
    fun flightEncodingParsingAndStrictBounds() {
        val frames = vectors.obj("handshakeFrames")
        val f1 = frames.str("flight1Hex").hexBytes()
        val f2 = frames.str("flight2SampleHex").hexBytes()
        val f3 = frames.str("flight3SampleHex").hexBytes()

        val parsed1 = SecureSession.parseFlight1(f1)
        assertEquals(deviceId(), parsed1.deviceId)
        assertArrayEquals(nonceC(), parsed1.nonceC)
        assertArrayEquals(pubHex("clientEphPointHex"), parsed1.clientEphPoint)
        assertEquals(f1.hexText(), SecureSession.buildFlight1(deviceId(), nonceC(), pubHex("clientEphPointHex")).hexText())

        val parsed2 = SecureSession.parseFlight2(f2)
        assertArrayEquals(nonceS(), parsed2.nonceS)
        assertArrayEquals(pubHex("hostEphPointHex"), parsed2.hostEphPoint)
        assertEquals(vectors.obj("auth").str("serverConfirmHex"), parsed2.serverConfirm.hexText())

        val parsed3 = SecureSession.parseFlight3(f3)
        assertEquals(vectors.obj("auth").str("clientConfirmHex"), parsed3.clientConfirm.hexText())
        val devicePub = SecureSession.publicKeyFromSpkiDer(pubHex("deviceSPKIDERHex"))
        val hash = vectors.obj("transcript").str("hashHex").hexBytes()
        assertTrue(SecureSession.verifyRawEs256(devicePub, SecureSession.clientAuthSigningMessage(hash), parsed3.clientSig))

        val badConfirm3 = vectors.obj("negative").str("badClientConfirmFlight3Hex").hexBytes()
        val parsedBadConfirm = SecureSession.parseFlight3(badConfirm3)
        assertFalse(parsedBadConfirm.clientConfirm.contentEquals(parsed3.clientConfirm))
        assertTrue(SecureSession.verifyRawEs256(devicePub, SecureSession.clientAuthSigningMessage(hash), parsedBadConfirm.clientSig))

        for (type in listOf(1, 2, 3)) {
            val frame = if (type == 1) f1 else if (type == 2) f2 else f3
            expectSecureError(SecureSessionErrorCode.INVALID_LENGTH) {
                val truncated = frame.copyOf(frame.size - 1)
                if (type == 1) SecureSession.parseFlight1(truncated)
                else if (type == 2) SecureSession.parseFlight2(truncated)
                else SecureSession.parseFlight3(truncated)
            }
            expectSecureError {
                val extended = frame + byteArrayOf(0)
                if (type == 1) SecureSession.parseFlight1(extended)
                else if (type == 2) SecureSession.parseFlight2(extended)
                else SecureSession.parseFlight3(extended)
            }
            val badMagic = frame.copyOf().also { it[0] = 0x58 }
            val badVersion = frame.copyOf().also { it[4] = 0x02 }
            val badType = frame.copyOf().also { it[5] = 0x10.toByte() }
            expectSecureError(SecureSessionErrorCode.INVALID_FRAME) {
                if (type == 1) SecureSession.parseFlight1(badMagic) else if (type == 2) SecureSession.parseFlight2(badMagic) else SecureSession.parseFlight3(badMagic)
            }
            expectSecureError(SecureSessionErrorCode.INVALID_FRAME) {
                if (type == 1) SecureSession.parseFlight1(badVersion) else if (type == 2) SecureSession.parseFlight2(badVersion) else SecureSession.parseFlight3(badVersion)
            }
            expectSecureError(SecureSessionErrorCode.INVALID_FRAME) {
                if (type == 1) SecureSession.parseFlight1(badType) else if (type == 2) SecureSession.parseFlight2(badType) else SecureSession.parseFlight3(badType)
            }
        }

        val neg = vectors.obj("negative")
        for (key in listOf("compressedPrefixPointHex", "infinityPrefixPointHex", "offCurvePointHex", "xCoordinateEqualsPPointHex")) {
            val mutatedF2 = replaceSlice(f2, 38, neg.str(key).hexBytes())
            expectSecureError(SecureSessionErrorCode.INVALID_POINT) { SecureSession.parseFlight2(mutatedF2) }
        }

        val invalidUtf8F1 = f1.copyOf().also { it[8] = 0xFF.toByte() }
        expectSecureError(SecureSessionErrorCode.INVALID_DEVICE_ID) { SecureSession.parseFlight1(invalidUtf8F1) }
        val spaceIdF1 = f1.copyOf().also { it[8] = ' '.code.toByte() }
        expectSecureError(SecureSessionErrorCode.INVALID_DEVICE_ID) { SecureSession.parseFlight1(spaceIdF1) }
        expectSecureError(SecureSessionErrorCode.INVALID_DEVICE_ID) {
            SecureSession.buildFlight1("", nonceC(), pubHex("clientEphPointHex"))
        }
        expectSecureError(SecureSessionErrorCode.INVALID_DEVICE_ID) {
            SecureSession.buildFlight1("a".repeat(129), nonceC(), pubHex("clientEphPointHex"))
        }
        expectSecureError(SecureSessionErrorCode.INVALID_DEVICE_ID) {
            SecureSession.buildFlight1("dev\u0000id", nonceC(), pubHex("clientEphPointHex"))
        }
        val zeroSigF3 = f3.copyOf().also { for (i in 6 until 38) it[i] = 0 }
        expectSecureError(SecureSessionErrorCode.INVALID_SIGNATURE) { SecureSession.parseFlight3(zeroSigF3) }
    }

    @Test
    fun fullClientHandshakeMatchesFlight1AndProducesVerifiableFlight3() {
        val client = newVectorClient()
        val flight1 = client.createFlight1()
        assertEquals(vectors.obj("handshakeFrames").str("flight1Hex"), flight1.hexText())
        assertEquals(SecureClientHandshakeState.AWAITING_FLIGHT2, client.state)

        val flight3 = client.receiveFlight2(vectors.obj("handshakeFrames").str("flight2SampleHex").hexBytes())
        assertEquals(SecureClientHandshakeState.ACTIVE, client.state)
        assertEquals(sessionId(), client.sessionId)
        assertEquals(102, flight3.size)

        val parsed3 = SecureSession.parseFlight3(flight3)
        val devicePub = SecureSession.publicKeyFromSpkiDer(pubHex("deviceSPKIDERHex"))
        assertTrue(SecureSession.verifyRawEs256(
            devicePub,
            SecureSession.clientAuthSigningMessage(vectors.obj("transcript").str("hashHex").hexBytes()),
            parsed3.clientSig,
        ))
        assertEquals(vectors.obj("auth").str("clientConfirmHex"), parsed3.clientConfirm.hexText())
        assertNotNull(client.codec)
        assertEquals(sessionId(), client.requireCodec().sessionId)
        assertFalse(client.requireCodec().closed)

        val standalone = SecureSession.verifyServerFlight2(
            vectors.obj("handshakeFrames").str("flight2SampleHex").hexBytes(),
            pubHex("hostSPKIDERHex"),
            hostIdentity(),
            vectors.obj("transcript").str("hashHex").hexBytes(),
            hkdf("kConfirmSHex"),
        )
        assertArrayEquals(nonceS(), standalone.nonceS)
    }

    @Test
    fun handshakeRejectsPinnedIdentityMismatchTamperingAndWrongKeysWithoutFallback() {
        val f2 = vectors.obj("handshakeFrames").str("flight2SampleHex").hexBytes()
        val wrongIdentity = hostIdentity().let {
            val last = it.last()
            it.dropLast(1) + if (last == 'A') 'B' else 'A'
        }
        expectSecureError(SecureSessionErrorCode.INVALID_KEY) {
            newVectorClient(pinnedHostIdentity = wrongIdentity)
        }

        val wrongHostAnchor = newVectorClient(hostSpki = pubHex("deviceSPKIDERHex"), pinnedHostIdentity = null)
        wrongHostAnchor.createFlight1()
        expectSecureError(SecureSessionErrorCode.INVALID_SIGNATURE) { wrongHostAnchor.receiveFlight2(f2) }
        assertEquals(SecureClientHandshakeState.FAILED, wrongHostAnchor.state)
        assertNull(wrongHostAnchor.codec)
        assertNull(wrongHostAnchor.sessionId)
        expectSecureError(SecureSessionErrorCode.INVALID_STATE) { wrongHostAnchor.createFlight1() }
        expectSecureError(SecureSessionErrorCode.INVALID_STATE) { wrongHostAnchor.receiveFlight2(f2) }

        val tamperedSig = f2.copyOf().also { it[120] = (it[120].toInt() xor 0x01).toByte() }
        val hsSig = newVectorClient()
        hsSig.createFlight1()
        expectSecureError(SecureSessionErrorCode.INVALID_SIGNATURE) { hsSig.receiveFlight2(tamperedSig) }
        assertEquals(SecureClientHandshakeState.FAILED, hsSig.state)

        val tamperedConfirm = f2.copyOf().also { it[190] = (it[190].toInt() xor 0x01).toByte() }
        val hsConfirm = newVectorClient()
        hsConfirm.createFlight1()
        expectSecureError(SecureSessionErrorCode.CONFIRM_MISMATCH) { hsConfirm.receiveFlight2(tamperedConfirm) }

        val tamperedNonce = f2.copyOf().also { it[6] = (it[6].toInt() xor 0x01).toByte() }
        val hsNonce = newVectorClient()
        hsNonce.createFlight1()
        expectSecureError { hsNonce.receiveFlight2(tamperedNonce) }
        assertEquals(SecureClientHandshakeState.FAILED, hsNonce.state)

        val badPointF2 = replaceSlice(f2, 38, vectors.obj("negative").str("offCurvePointHex").hexBytes())
        val hsPoint = newVectorClient()
        hsPoint.createFlight1()
        expectSecureError(SecureSessionErrorCode.INVALID_POINT) { hsPoint.receiveFlight2(badPointF2) }

        val doubleF1 = newVectorClient()
        doubleF1.createFlight1()
        expectSecureError(SecureSessionErrorCode.INVALID_STATE) { doubleF1.createFlight1() }
        assertEquals(SecureClientHandshakeState.FAILED, doubleF1.state)

        val activeThenF1 = newVectorClient()
        activeThenF1.createFlight1()
        activeThenF1.receiveFlight2(f2)
        val activeCodec = activeThenF1.requireCodec()
        expectSecureError(SecureSessionErrorCode.INVALID_STATE) { activeThenF1.createFlight1() }
        assertEquals(SecureClientHandshakeState.FAILED, activeThenF1.state)
        assertTrue(activeCodec.closed)

        val derKey = SecureSession.privateKeyFromScalar(scalar("skClientStatic"))
        val derWireSigner = SecureStaticSigner { message -> SecureSession.signDerEs256(derKey, message) }
        val hsDer = newVectorClient(staticSigner = derWireSigner)
        hsDer.createFlight1()
        expectSecureError { hsDer.receiveFlight2(f2) }
        assertEquals(SecureClientHandshakeState.FAILED, hsDer.state)

        val wrongDeviceSigner = SecureSession.jcaSigner(SecureSession.privateKeyFromScalar(scalar("skHostStatic")))
        val hsWrongDevice = newVectorClient(staticSigner = wrongDeviceSigner)
        hsWrongDevice.createFlight1()
        expectSecureError(SecureSessionErrorCode.INVALID_SIGNATURE) { hsWrongDevice.receiveFlight2(f2) }

        expectSecureError(SecureSessionErrorCode.INVALID_KEY) {
            SecureSession.verifyServerFlight2(
                f2,
                pubHex("hostSPKIDERHex"),
                wrongIdentity,
                vectors.obj("transcript").str("hashHex").hexBytes(),
                hkdf("kConfirmSHex"),
            )
        }

        val bearerDeviceBytes = deviceId().toByteArray(StandardCharsets.UTF_8)
        val wrongDevice = vectors.obj("negative").str("wrongDeviceId")
        val wrongF1 = SecureSession.parseFlight1(SecureSession.buildFlight1(wrongDevice, nonceC(), pubHex("clientEphPointHex")))
        assertFalse(SecureSession.bytesEqualConstantTime(wrongF1.deviceId.toByteArray(StandardCharsets.UTF_8), bearerDeviceBytes))

        for (badId in listOf("dev wrong", "", "dev\u0001id", "x".repeat(129))) {
            expectSecureError(SecureSessionErrorCode.INVALID_DEVICE_ID) {
                newVectorClient(clientDeviceId = badId)
            }
        }
    }

    @Test
    fun aeadVectorsAndDirectionalCodecsMatchByteForByte() {
        val aead = vectors.getValue("aead").jsonArray
        assertEquals(4, aead.size)
        for (element in aead) {
            val v = element.jsonObject
            val key = v.str("keyHex").hexBytes()
            val iv = v.str("ivBaseHex").hexBytes()
            val counter = v.str("counter").toLong()
            val direction = v["directionByte"]!!.jsonPrimitive.content.toInt()
            val jsonText = v.str("jsonUtf8")
            val jsonBytes = v.str("jsonUtf8Hex").hexBytes()
            assertArrayEquals(jsonBytes, jsonText.toByteArray(StandardCharsets.UTF_8))

            val nonce = SecureSession.secureRecordNonce(iv, counter)
            assertEquals(v.str("nonceHex"), nonce.hexText())
            val aad = SecureSession.buildSecureRecordAad(sessionId(), direction, counter)
            assertEquals(v.str("aadHex"), aad.hexText())
            val plaintext = byteArrayOf(0x01) + jsonBytes
            assertEquals(v.str("plaintextHex"), plaintext.hexText())
            assertEquals(v.str("bodyHex"), SecureSession.aesGcmSeal(key, nonce, aad, plaintext).hexText())
            val frame = SecureSession.sealRecord(key, iv, sessionId(), direction, counter, jsonBytes)
            assertEquals(v.str("frameHex"), frame.hexText())
            assertEquals(jsonText, SecureSession.openRecord(key, iv, sessionId(), direction, frame))
        }

        val c2s0 = aead[0].jsonObject
        val c2s1 = aead[1].jsonObject
        val sender = newClientCodec()
        assertEquals(c2s0.str("frameHex"), sender.sealJSONText(c2s0.str("jsonUtf8")).hexText())
        assertEquals(c2s1.str("frameHex"), sender.sealJSONText(c2s1.str("jsonUtf8")).hexText())

        val s2c = aead[2].jsonObject
        val receiver = newClientCodec()
        assertEquals(s2c.str("jsonUtf8"), receiver.openText(s2c.str("frameHex").hexBytes()))
        assertEquals(2L, receiver.expectedRecvCounter)

        val c42 = aead[3].jsonObject
        val counter42Codec = newClientCodec(initialSend = 42L)
        assertEquals(c42.str("frameHex"), counter42Codec.sealJSONText(c42.str("jsonUtf8")).hexText())
        assertEquals(43L, counter42Codec.nextSendCounter)
    }

    @Test
    fun bidirectionalCodecExchangeAndDirectionIsolation() {
        val client = newClientCodec()
        val host = newHostCodec()
        val json = """{"t":"req","id":1,"m":"transport.rendezvous.v1","p":{"version":1}}"""
        val sealed = client.sealJSONText(json)
        assertEquals(json, host.openText(sealed))
        expectSecureError(SecureSessionErrorCode.DIRECTION_MISMATCH) { client.openText(sealed) }
        val resJson = """{"t":"res","id":1,"ok":true,"r":{"version":1}}"""
        val res = host.sealJSONText(resJson)
        assertEquals("res", client.open(res).str("t"))
        assertEquals(2L, client.nextSendCounter)
        assertEquals(2L, host.expectedRecvCounter)
    }

    @Test
    fun replayGapTamperAndDirectionFailuresDoNotAdvanceCounter() {
        val codec = newClientCodec()
        val kS2C = hkdf("kS2CHex")
        val ivS2C = hkdf("ivS2CHex")
        val json = """{"t":"ev","id":"e1"}"""
        val f1 = SecureSession.sealRecord(kS2C, ivS2C, sessionId(), SecureSession.DIRECTION_S2C, 1L, json)
        val f2 = SecureSession.sealRecord(kS2C, ivS2C, sessionId(), SecureSession.DIRECTION_S2C, 2L, json)
        val f3 = SecureSession.sealRecord(kS2C, ivS2C, sessionId(), SecureSession.DIRECTION_S2C, 3L, json)

        expectSecureError(SecureSessionErrorCode.COUNTER_GAP) { codec.openText(f2) }
        assertEquals(1L, codec.expectedRecvCounter)

        val badCipher = f1.copyOf().also { it[25] = (it[25].toInt() xor 0x01).toByte() }
        expectSecureError(SecureSessionErrorCode.DECRYPT_FAILED) { codec.openText(badCipher) }
        assertEquals(1L, codec.expectedRecvCounter)

        val badTag = f1.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
        expectSecureError(SecureSessionErrorCode.DECRYPT_FAILED) { codec.openText(badTag) }
        assertEquals(1L, codec.expectedRecvCounter)

        val badDirection = f1.copyOf().also { it[6] = SecureSession.DIRECTION_C2S.toByte() }
        expectSecureError(SecureSessionErrorCode.DIRECTION_MISMATCH) { codec.openText(badDirection) }
        assertEquals(1L, codec.expectedRecvCounter)

        val skippedHeaderCounter = f1.copyOf().also { it[14] = 2 }
        expectSecureError(SecureSessionErrorCode.COUNTER_GAP) { codec.openText(skippedHeaderCounter) }
        assertEquals(1L, codec.expectedRecvCounter)

        val zeroHeaderCounter = f1.copyOf().also { for (i in 7..14) it[i] = 0 }
        expectSecureError(SecureSessionErrorCode.REPLAY) { codec.openText(zeroHeaderCounter) }

        val maxHeaderCounter = f1.copyOf().also { for (i in 7..14) it[i] = 0xFF.toByte() }
        expectSecureError(SecureSessionErrorCode.COUNTER_GAP) { codec.openText(maxHeaderCounter) }
        assertEquals(1L, codec.expectedRecvCounter)

        assertEquals(json, codec.openText(f1))
        assertEquals(2L, codec.expectedRecvCounter)
        expectSecureError(SecureSessionErrorCode.REPLAY) { codec.openText(f1) }
        expectSecureError(SecureSessionErrorCode.COUNTER_GAP) { codec.openText(f3) }
        assertEquals(2L, codec.expectedRecvCounter)
        assertEquals(json, codec.openText(f2))
        assertEquals(3L, codec.expectedRecvCounter)

        val badKindPlain = byteArrayOf(0x02) + json.toByteArray(StandardCharsets.UTF_8)
        val badKindFrame = rawSealedFrame(kS2C, ivS2C, SecureSession.DIRECTION_S2C, 3L, badKindPlain)
        expectSecureError(SecureSessionErrorCode.INVALID_INNER_KIND) { codec.openText(badKindFrame) }
        assertEquals(3L, codec.expectedRecvCounter)

        val badUtf8Plain = byteArrayOf(0x01, '{'.code.toByte(), 0xFF.toByte(), '}'.code.toByte())
        val badUtf8Frame = rawSealedFrame(kS2C, ivS2C, SecureSession.DIRECTION_S2C, 3L, badUtf8Plain)
        expectSecureError(SecureSessionErrorCode.INVALID_JSON) { codec.openText(badUtf8Frame) }
        assertEquals(3L, codec.expectedRecvCounter)

        for (badJson in listOf("[]", "null", "123", "{}", "{}{}", "{\"a\":1}xyz")) {
            val payload = if (badJson == "{}") "{}\u0000" else badJson
            val frame = rawSealedFrame(
                kS2C,
                ivS2C,
                SecureSession.DIRECTION_S2C,
                3L,
                byteArrayOf(0x01) + payload.toByteArray(StandardCharsets.UTF_8),
            )
            expectSecureError { codec.openText(frame) }
            assertEquals(3L, codec.expectedRecvCounter)
        }
    }

    @Test
    fun headerLengthsJsonAndSealValidationAreStrict() {
        val codec = newClientCodec()
        val kS2C = hkdf("kS2CHex")
        val ivS2C = hkdf("ivS2CHex")
        expectSecureError(SecureSessionErrorCode.INVALID_LENGTH) {
            SecureSession.openRecord(kS2C, ivS2C, sessionId(), SecureSession.DIRECTION_S2C, ByteArray(36))
        }
        val valid = SecureSession.sealRecord(kS2C, ivS2C, sessionId(), SecureSession.DIRECTION_S2C, 1L, """{"a":1}""")
        val wrongBodyLen = valid.copyOf().also { ByteBuffer.wrap(it, 15, 4).putInt(17) }
        expectSecureError(SecureSessionErrorCode.INVALID_LENGTH) { codec.openText(wrongBodyLen) }
        val hugeBodyLen = valid.copyOf().also { ByteBuffer.wrap(it, 15, 4).putInt(0x7FFFFFFF) }
        expectSecureError(SecureSessionErrorCode.INVALID_LENGTH) { codec.openText(hugeBodyLen) }
        val wrongMsgType = valid.copyOf().also { it[5] = 0x03 }
        expectSecureError(SecureSessionErrorCode.INVALID_FRAME) { codec.openText(wrongMsgType) }
        assertEquals(1L, codec.expectedRecvCounter)

        val whitespaceJson = " \n\t {\"t\":\"ping\"} \r\n "
        val wsFrame = SecureSession.sealRecord(kS2C, ivS2C, sessionId(), SecureSession.DIRECTION_S2C, 1L, whitespaceJson)
        assertEquals("""{"t":"ping"}""", codec.openText(wsFrame).trim())

        for (bad in listOf("", "[]", "1", "null", "{\"a\":1}{}", "not json")) {
            expectSecureError { codec.sealJSONText(bad) }
        }
        expectSecureError(SecureSessionErrorCode.INVALID_JSON) {
            codec.sealJSONText("{\"t\":\"\uD800\"}")
        }
        assertEquals(1L, codec.nextSendCounter)
        assertEquals(2L, codec.expectedRecvCounter)
    }

    @Test
    fun counterLimitsLifetimeAndCloseAreEnforced() {
        expectSecureError(SecureSessionErrorCode.COUNTER_EXHAUSTED) { newClientCodec(initialSend = 0L) }
        expectSecureError(SecureSessionErrorCode.COUNTER_EXHAUSTED) { newClientCodec(initialSend = 0x1_0000_0000L) }
        expectSecureError(SecureSessionErrorCode.COUNTER_EXHAUSTED) { newClientCodec(initialRecv = 0x1_0000_0000L) }

        val maxCounter = 0xFFFF_FFFFL
        val lastSender = newClientCodec(initialSend = maxCounter)
        val lastFrame = lastSender.sealJSONText("""{"t":"ping"}""")
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()),
            lastFrame.copyOfRange(7, 15),
        )
        assertEquals(0x1_0000_0000L, lastSender.nextSendCounter)
        expectSecureError(SecureSessionErrorCode.COUNTER_EXHAUSTED) { lastSender.sealJSONText("""{"t":"ping"}""") }
        assertEquals(0x1_0000_0000L, lastSender.nextSendCounter)

        var clock = 5_000L
        val timed = newClientCodec(nowMs = { clock }, maxAgeMs = 1_000L)
        clock = 5_999L
        timed.sealJSONText("""{"t":"ping"}""")
        clock = 6_000L
        expectSecureError(SecureSessionErrorCode.SESSION_EXPIRED) { timed.sealJSONText("""{"t":"ping"}""") }
        expectSecureError(SecureSessionErrorCode.SESSION_EXPIRED) { timed.openText(ByteArray(37)) }

        val closing = newClientCodec()
        closing.close()
        closing.close()
        assertTrue(closing.closed)
        expectSecureError(SecureSessionErrorCode.INVALID_STATE) { closing.sealJSONText("""{"t":"ping"}""") }
        expectSecureError(SecureSessionErrorCode.INVALID_STATE) { closing.openText(ByteArray(37)) }
    }

    @Test
    fun activeInboundInspectionRejectsDowngradeCompressionAndBadHeaders() {
        val textInspection = SecureSession.inspectActiveInbound("""{"t":"req","m":"session.list"}""")
        assertFalse(textInspection.allowed)
        assertEquals(ActiveInboundKind.TEXT_FRAME, textInspection.kind)
        assertEquals(1008, textInspection.closeCode)
        assertFalse(SecureSession.isAllowedActiveInbound("""{"t":"ping"}"""))
        assertFalse(SecureSession.isAllowedActiveInbound("""{"t":"ping"}""".toByteArray(), isBinary = false))

        val kS2C = hkdf("kS2CHex")
        val ivS2C = hkdf("ivS2CHex")
        val validS2c = SecureSession.sealRecord(kS2C, ivS2C, sessionId(), SecureSession.DIRECTION_S2C, 1L, """{"t":"ping"}""")
        assertTrue(SecureSession.isAllowedActiveInbound(validS2c, isBinary = true))
        assertEquals(ActiveInboundKind.ENCRYPTED_RECORD, SecureSession.inspectActiveInbound(validS2c).kind)

        for (key in listOf("flight1Hex", "flight2SampleHex", "flight3SampleHex")) {
            val inspection = SecureSession.inspectActiveInbound(vectors.obj("handshakeFrames").str(key).hexBytes())
            assertFalse(inspection.allowed)
            assertEquals(ActiveInboundKind.HANDSHAKE_FRAME, inspection.kind)
            assertEquals(1008, inspection.closeCode)
        }

        val plainJson = """  {"t":"ping","ts":1}""".toByteArray(StandardCharsets.UTF_8)
        assertEquals(ActiveInboundKind.PLAINTEXT_BINARY, SecureSession.inspectActiveInbound(plainJson).kind)

        val deflater = Deflater(6, true)
        val input = """{"t":"req","id":1}""".toByteArray(StandardCharsets.UTF_8)
        deflater.setInput(input)
        deflater.finish()
        val compressed = ByteArray(256)
        val compressedLen = deflater.deflate(compressed)
        deflater.end()
        val compressedInspection = SecureSession.inspectActiveInbound(compressed.copyOf(compressedLen))
        assertFalse(compressedInspection.allowed)
        assertEquals(ActiveInboundKind.COMPRESSED_OR_NON_WSEC_BINARY, compressedInspection.kind)
        assertEquals(1008, compressedInspection.closeCode)

        val unknownType = validS2c.copyOf().also { it[5] = 0x44 }
        assertEquals(ActiveInboundKind.INVALID_RECORD_HEADER, SecureSession.inspectActiveInbound(unknownType).kind)
        val badDir = validS2c.copyOf().also { it[6] = 0x03 }
        assertFalse(SecureSession.isAllowedActiveInbound(badDir))
        val shortWsec = byteArrayOf(0x57, 0x53, 0x45, 0x43, 0x01)
        assertEquals(ActiveInboundKind.INVALID_RECORD_HEADER, SecureSession.inspectActiveInbound(shortWsec).kind)
    }

    @Test
    fun failureMessagesNeverContainSecretsOrPlaintext() {
        val secrets = listOf(
            scalar("skHostStatic").hexText(),
            scalar("skClientStatic").hexText(),
            scalar("eC").hexText(),
            scalar("eS").hexText(),
            vectors.obj("ecdh").str("zHex"),
            hkdf("prkHex").hexText(),
            hkdf("kC2SHex").hexText(),
            hkdf("kS2CHex").hexText(),
            "鲸鱼安全会话",
        )
        val f2 = vectors.obj("handshakeFrames").str("flight2SampleHex").hexBytes().copyOf()
        f2[195] = (f2[195].toInt() xor 0x02).toByte()
        val hs = newVectorClient()
        hs.createFlight1()
        val errors = mutableListOf<SecureSessionException>()
        errors.add(expectSecureError { hs.receiveFlight2(f2) })

        val codec = newClientCodec()
        val s2c = vectors.getValue("aead").jsonArray[2].jsonObject.str("frameHex").hexBytes()
        s2c[s2c.size - 1] = (s2c[s2c.size - 1].toInt() xor 0x01).toByte()
        errors.add(expectSecureError { codec.openText(s2c) })
        errors.add(expectSecureError { SecureSession.computeP256EcdhZ(ByteArray(32), pubHex("hostEphPointHex")) })

        for (error in errors) {
            val message = error.message.orEmpty()
            assertEquals(1008, error.closeCode)
            for (secret in secrets) {
                assertFalse("Error message leaked sensitive material", message.contains(secret))
            }
        }
    }

    @Test
    fun canonicalBase64UrlAndSessionIdAreStrict() {
        assertEquals(32, SecureSession.decodeCanonicalBase64Url(sessionId()).size)
        expectSecureError { SecureSession.decodeCanonicalBase64Url(sessionId() + "=") }
        expectSecureError { SecureSession.decodeCanonicalBase64Url("ab") }
        expectSecureError { SecureSession.buildSecureRecordAad("short", SecureSession.DIRECTION_C2S, 1L) }
        expectSecureError(SecureSessionErrorCode.DIRECTION_MISMATCH) {
            SecureSession.buildSecureRecordAad(sessionId(), 3, 1L)
        }
        assertEquals(91, SecureSession.publicKeyFromPoint(pubHex("hostEphPointHex")).encoded.size)
        assertEquals(91, SecureSession.decodeCanonicalBase64Url(vectors.obj("publicKeys").str("hostPublicKeyBase64Url")).size)
    }
}
