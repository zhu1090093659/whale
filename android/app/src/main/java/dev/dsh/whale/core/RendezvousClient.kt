package dev.dsh.whale.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody

const val RENDEZVOUS_MAX_BODY_BYTES: Int = 32 * 1024
const val RENDEZVOUS_MAX_WINDOW_MS: Long = 120_000L
const val RENDEZVOUS_CLOCK_SKEW_MS: Long = 30_000L
const val RENDEZVOUS_MAX_SAFE_INTEGER: Long = 9_007_199_254_740_991L
const val RENDEZVOUS_READ_TOKEN_TTL_MS: Long = 86_400_000L
private const val RENDEZVOUS_SIGNING_PREFIX = "WhaleTransportBundleV1\n"
private val HOST_IDENTITY_REGEX = Regex("^[A-Za-z0-9_-]{43}$")
private val CANDIDATE_ID_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")
private val READ_TOKEN_REGEX = Regex("^[A-Za-z0-9_-]{32,86}$")
private val DNS_LABEL_REGEX = Regex("^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?\$")

internal fun isStrictBase64UrlAlphabet(value: String): Boolean =
    value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }

internal fun decodeStrictBase64Url(value: String): ByteArray? {
    if (value.isEmpty() || !isStrictBase64UrlAlphabet(value)) return null
    val decoded = runCatching { Base64.getUrlDecoder().decode(value) }.getOrNull() ?: return null
    val reencoded = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded)
    return if (reencoded == value) decoded else null
}

internal fun encodeBase64Url(bytes: ByteArray): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

internal class StrictJsonException(val reason: String) : Exception(reason)

internal object StrictJson {
    private const val MAX_DEPTH = 64

    fun parseObject(bytes: ByteArray): JsonObject {
        val text = decodeUtf8(bytes)
        val parser = Parser(text)
        val element = parser.parseValue(0)
        parser.skipWhitespace()
        if (parser.pos != text.length) throw StrictJsonException("trailing-data")
        return element as? JsonObject ?: throw StrictJsonException("root-not-object")
    }

    fun decodeUtf8(bytes: ByteArray): String = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: Exception) {
        throw StrictJsonException("invalid-utf8")
    }

    private class Parser(private val text: String) {
        var pos: Int = 0

        fun skipWhitespace() {
            while (pos < text.length) {
                when (text[pos]) {
                    ' ', '\n', '\r', '\t' -> pos++
                    else -> return
                }
            }
        }

        private fun fail(reason: String): Nothing = throw StrictJsonException(reason)

        fun parseValue(depth: Int): JsonElement {
            if (depth > MAX_DEPTH) fail("depth-exceeded")
            skipWhitespace()
            if (pos >= text.length) fail("unexpected-eof")
            return when (text[pos]) {
                '{' -> parseObjectValue(depth)
                '[' -> parseArray(depth)
                '"' -> JsonPrimitive(parseString())
                't' -> { expectLiteral("true"); JsonPrimitive(true) }
                'f' -> { expectLiteral("false"); JsonPrimitive(false) }
                'n' -> { expectLiteral("null"); JsonNull }
                else -> parseNumber()
            }
        }

        private fun expectLiteral(literal: String) {
            if (!text.startsWith(literal, pos)) fail("invalid-literal")
            pos += literal.length
        }

        private fun parseObjectValue(depth: Int): JsonObject {
            pos++
            skipWhitespace()
            val map = LinkedHashMap<String, JsonElement>()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return JsonObject(map)
            }
            while (true) {
                skipWhitespace()
                if (pos >= text.length || text[pos] != '"') fail("object-key-not-string")
                val key = parseString()
                if (map.containsKey(key)) fail("duplicate-key")
                skipWhitespace()
                if (pos >= text.length || text[pos] != ':') fail("missing-colon")
                pos++
                map[key] = parseValue(depth + 1)
                skipWhitespace()
                if (pos >= text.length) fail("unterminated-object")
                when (text[pos]) {
                    '}' -> { pos++; return JsonObject(map) }
                    ',' -> pos++
                    else -> fail("expected-comma-or-end-object")
                }
            }
        }

        private fun parseArray(depth: Int): JsonArray {
            pos++
            skipWhitespace()
            val list = ArrayList<JsonElement>()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return JsonArray(list)
            }
            while (true) {
                list.add(parseValue(depth + 1))
                skipWhitespace()
                if (pos >= text.length) fail("unterminated-array")
                when (text[pos]) {
                    ']' -> { pos++; return JsonArray(list) }
                    ',' -> pos++
                    else -> fail("expected-comma-or-end-array")
                }
            }
        }

        private fun parseString(): String {
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when {
                    c == '"' -> {
                        validateSurrogates(sb)
                        return sb.toString()
                    }
                    c == '\\' -> {
                        if (pos >= text.length) fail("bad-escape")
                        when (text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> sb.append(parseHex4())
                            else -> fail("bad-escape-char")
                        }
                    }
                    c < '\u0020' -> fail("unescaped-control")
                    else -> sb.append(c)
                }
            }
            fail("unterminated-string")
        }

        private fun parseHex4(): Char {
            if (pos + 4 > text.length) fail("short-unicode-escape")
            var value = 0
            repeat(4) {
                val digit = Character.digit(text[pos++], 16)
                if (digit < 0) fail("bad-unicode-escape")
                value = (value shl 4) or digit
            }
            return value.toChar()
        }

        private fun validateSurrogates(sb: StringBuilder) {
            var i = 0
            while (i < sb.length) {
                val c = sb[i]
                if (c.isHighSurrogate()) {
                    if (i + 1 >= sb.length || !sb[i + 1].isLowSurrogate()) fail("lone-surrogate")
                    i += 2
                } else if (c.isLowSurrogate()) {
                    fail("lone-surrogate")
                } else {
                    i++
                }
            }
        }

        private fun parseNumber(): JsonPrimitive {
            val start = pos
            if (text[pos] == '-') pos++
            if (pos >= text.length) fail("bad-number")
            when {
                text[pos] == '0' -> pos++
                text[pos] in '1'..'9' -> {
                    while (pos < text.length && text[pos] in '0'..'9') pos++
                }
                else -> fail("bad-number")
            }
            if (pos < text.length && text[pos] == '.') {
                pos++
                if (pos >= text.length || text[pos] !in '0'..'9') fail("bad-number")
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length || text[pos] !in '0'..'9') fail("bad-number")
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            val raw = text.substring(start, pos)
            val value = raw.toLongOrNull() ?: fail("non-integer-number")
            if (value < -RENDEZVOUS_MAX_SAFE_INTEGER || value > RENDEZVOUS_MAX_SAFE_INTEGER) fail("unsafe-integer")
            return JsonPrimitive(value)
        }
    }
}

internal object JcsCanonical {
    fun bytes(value: JsonElement): ByteArray = string(value).toByteArray(StandardCharsets.UTF_8)

    fun string(value: JsonElement): String {
        val sb = StringBuilder()
        write(sb, value)
        return sb.toString()
    }

    private fun write(sb: StringBuilder, value: JsonElement) {
        when (value) {
            JsonNull -> sb.append("null")
            is JsonObject -> {
                sb.append('{')
                val keys = value.keys.sorted()
                keys.forEachIndexed { index, key ->
                    if (index > 0) sb.append(',')
                    writeString(sb, key)
                    sb.append(':')
                    write(sb, value.getValue(key))
                }
                sb.append('}')
            }
            is JsonArray -> {
                sb.append('[')
                value.forEachIndexed { index, element ->
                    if (index > 0) sb.append(',')
                    write(sb, element)
                }
                sb.append(']')
            }
            is JsonPrimitive -> {
                when {
                    value.isString -> writeString(sb, value.content)
                    value.booleanOrNull != null -> sb.append(if (value.booleanOrNull == true) "true" else "false")
                    else -> {
                        val longVal = value.content.toLongOrNull() ?: throw StrictJsonException("jcs-non-integer")
                        if (longVal < -RENDEZVOUS_MAX_SAFE_INTEGER || longVal > RENDEZVOUS_MAX_SAFE_INTEGER) {
                            throw StrictJsonException("jcs-unsafe-integer")
                        }
                        sb.append(longVal.toString())
                    }
                }
            }
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        val hex = "0123456789abcdef"
        sb.append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isHighSurrogate()) {
                if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) throw StrictJsonException("lone-surrogate")
                sb.append(c).append(s[i + 1])
                i += 2
                continue
            } else if (c.isLowSurrogate()) {
                throw StrictJsonException("lone-surrogate")
            }
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append('\\').append('f')
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') {
                    sb.append("\\u00")
                    sb.append(hex[(c.code shr 4) and 0xF]).append(hex[c.code and 0xF])
                } else {
                    sb.append(c)
                }
            }
            i++
        }
        sb.append('"')
    }
}

internal fun canonicalIpv6FromBytes(bytes: ByteArray): String? {
    if (bytes.size != 16) return null
    val groups = (0 until 8).map { ((bytes[it * 2].toInt() and 0xff) shl 8) or (bytes[it * 2 + 1].toInt() and 0xff) }
    var bestStart = -1
    var bestLen = 0
    var curStart = -1
    var curLen = 0
    for (i in 0 until 8) {
        if (groups[i] == 0) {
            if (curStart < 0) curStart = i
            curLen++
        } else {
            if (curLen > bestLen) { bestLen = curLen; bestStart = curStart }
            curStart = -1
            curLen = 0
        }
    }
    if (curLen > bestLen) { bestLen = curLen; bestStart = curStart }
    if (bestLen < 2) { bestStart = -1; bestLen = 0 }
    val sb = StringBuilder()
    var i = 0
    while (i < 8) {
        if (i == bestStart) {
            sb.append("::")
            i += bestLen
            if (i == 8) return sb.toString()
        } else {
            if (sb.isNotEmpty() && sb.last() != ':') sb.append(':')
            sb.append(groups[i].toString(16))
            i++
        }
    }
    return sb.toString()
}

private val p256ParameterSpec: ECParameterSpec by lazy {
    val params = AlgorithmParameters.getInstance("EC")
    params.init(ECGenParameterSpec("secp256r1"))
    params.getParameterSpec(ECParameterSpec::class.java)
}

internal fun parseP256PublicKey(spkiDer: ByteArray): ECPublicKey? {
    val publicKey = runCatching {
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spkiDer))
    }.getOrNull() ?: return null
    val ecKey = publicKey as? ECPublicKey ?: return null
    val expected = p256ParameterSpec
    val actual = ecKey.params ?: return null
    if (actual.curve.field !is ECFieldFp || actual.curve.field.fieldSize != 256) return null
    if (actual.order != expected.order || actual.cofactor != expected.cofactor ||
        actual.curve.a != expected.curve.a || actual.curve.b != expected.curve.b ||
        actual.generator.affineX != expected.generator.affineX ||
        actual.generator.affineY != expected.generator.affineY
    ) {
        return null
    }
    return ecKey
}

private fun derLength(size: Int): ByteArray = when {
    size < 128 -> byteArrayOf(size.toByte())
    size < 256 -> byteArrayOf(0x81.toByte(), size.toByte())
    else -> byteArrayOf(0x82.toByte(), ((size shr 8) and 0xff).toByte(), (size and 0xff).toByte())
}

private fun derInteger(unsignedBytes: ByteArray): ByteArray {
    var start = 0
    while (start < unsignedBytes.size - 1 && unsignedBytes[start].toInt() == 0) start++
    val trimmed = unsignedBytes.copyOfRange(start, unsignedBytes.size)
    val body = if (trimmed[0].toInt() and 0x80 != 0) byteArrayOf(0) + trimmed else trimmed
    return byteArrayOf(0x02) + derLength(body.size) + body
}

internal fun rawP256SignatureToDer(raw: ByteArray): ByteArray? {
    if (raw.size != 64) return null
    val r = BigInteger(1, raw.copyOfRange(0, 32))
    val s = BigInteger(1, raw.copyOfRange(32, 64))
    val n = p256ParameterSpec.order
    if (r.signum() <= 0 || s.signum() <= 0 || r >= n || s >= n) return null
    val sequenceBody = derInteger(raw.copyOfRange(0, 32)) + derInteger(raw.copyOfRange(32, 64))
    return byteArrayOf(0x30) + derLength(sequenceBody.size) + sequenceBody
}

private fun strictInt(obj: JsonObject, key: String): Long? {
    val primitive = obj[key] as? JsonPrimitive ?: return null
    if (primitive.isString || primitive.booleanOrNull != null || primitive is JsonNull) return null
    return primitive.content.toLongOrNull()?.takeIf {
        it in -RENDEZVOUS_MAX_SAFE_INTEGER..RENDEZVOUS_MAX_SAFE_INTEGER
    }
}

private fun strictString(obj: JsonObject, key: String): String? {
    val primitive = obj[key] as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.content else null
}

private fun isValidDnsName(host: String): Boolean {
    if (host.isEmpty() || host.length > 253 || host.endsWith('.')) return false
    return host.split('.').all { label -> DNS_LABEL_REGEX.matches(label) }
}

private fun isLanRendezvousHost(host: String): Boolean {
    if (isIpv4Literal(host)) {
        val octets = host.split('.').map { it.toInt() }
        return octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 169 && octets[1] == 254)
    }
    val first = host.substringBefore(':').toIntOrNull(16) ?: return false
    return (first and 0xfe00 == 0xfc00) || (first and 0xffc0 == 0xfe80)
}

private fun validateSignedCandidate(obj: JsonObject, bundleExpiresAt: Long): Pair<String, RouteCandidate>? {
    val id = strictString(obj, "candidateId")?.takeIf { CANDIDATE_ID_PATTERN.matches(it) } ?: return null
    val typeWire = strictString(obj, "candidateType") ?: return null
    val type = CandidateType.fromWire(typeWire) ?: return null
    val familyWire = strictString(obj, "addressFamily") ?: return null
    val family = AddressFamily.fromWire(familyWire) ?: return null
    val transportWire = strictString(obj, "transport") ?: return null
    val transport = TransportKind.fromWire(transportWire) ?: return null
    val carrierWire = strictString(obj, "carrier") ?: return null
    val carrier = CarrierKind.fromWire(carrierWire) ?: return null
    val tcpMode: TcpMode? = when (transport) {
        TransportKind.TCP -> TcpMode.fromWire(strictString(obj, "tcpMode")) ?: return null
        TransportKind.UDP -> {
            val raw = obj["tcpMode"]
            if (raw != null && raw !is JsonNull) return null
            null
        }
    }
    if (type == CandidateType.RELAY && (transport != TransportKind.TCP || carrier != CarrierKind.WEBSOCKET || tcpMode != TcpMode.PASSIVE)) {
        return null
    }
    if (transport == TransportKind.TCP && carrier != CarrierKind.WEBSOCKET) return null
    if (transport == TransportKind.UDP && carrier != CarrierKind.QUIC) return null
    val tierLong = strictInt(obj, "tier") ?: return null
    if (tierLong !in 0L..3L) return null
    val tier = tierLong.toInt()
    val candidateExpiryRaw = obj["expiresAt"]
    val candidateExpiry: Long? = when {
        candidateExpiryRaw == null || candidateExpiryRaw is JsonNull -> null
        else -> strictInt(obj, "expiresAt")?.takeIf { it > 0L && it <= bundleExpiresAt } ?: return null
    }

    val origin = strictString(obj, "origin") ?: return null
    if (origin.isEmpty() || origin.length > 512 || origin.any { it == ' ' || it == '\t' || it == '\r' || it == '\n' || it == '@' || it == '?' || it == '#' }) {
        return null
    }
    val uri = runCatching { URI.create(origin) }.getOrNull() ?: return null
    val scheme = uri.scheme ?: return null
    if (scheme != "ws" && scheme != "wss") return null
    if (uri.userInfo != null || !uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) return null
    val authority = uri.rawAuthority ?: return null
    val port = uri.port
    if (port !in 1..65535) return null
    if (!authority.endsWith(":$port")) return null
    val portString = authority.substringAfterLast(':')
    if (portString.isEmpty() || !portString.all { it in '0'..'9' } || (portString.length > 1 && portString[0] == '0')) return null
    val rawHost = uri.host ?: return null
    val host = rawHost.removePrefix("[").removeSuffix("]").lowercase()
    if (host.isEmpty() || host.contains('%')) return null

    var isIp = false
    when (family) {
        AddressFamily.IPV4 -> {
            if (!isIpv4Literal(host)) return null
            isIp = true
        }
        AddressFamily.IPV6 -> {
            if (!host.contains(':') || !rawHost.startsWith("[") || !rawHost.endsWith("]")) return null
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull() as? Inet6Address ?: return null
            if (canonicalIpv6FromBytes(addr.address) != host) return null
            isIp = true
        }
        AddressFamily.ANY -> {
            if (host.contains(':') || isIpv4Literal(host) || !isValidDnsName(host)) return null
        }
    }
    if (isIp) {
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isMulticastAddress) return null
    }
    val lan = isIp && isLanRendezvousHost(host)
    val expectedTier: Int = when {
        type == CandidateType.RELAY -> {
            if (scheme != "wss" || lan) return null
            3
        }
        transport == TransportKind.TCP && carrier == CarrierKind.WEBSOCKET && tcpMode == TcpMode.PASSIVE -> {
            if (type != CandidateType.HOST) return null
            when {
                lan -> 0
                scheme == "wss" -> 1
                else -> return null
            }
        }
        transport == TransportKind.UDP && carrier == CarrierKind.QUIC -> {
            if (lan) return null
            2
        }
        else -> return null
    }
    if (expectedTier != tier) return null

    val effectiveExpiry = if (candidateExpiry != null) minOf(candidateExpiry, bundleExpiresAt) else bundleExpiresAt
    val candidate = RouteCandidate(
        origin = origin,
        tier = tier,
        candidateType = type,
        addressFamily = family,
        transport = transport,
        carrier = carrier,
        tcpMode = tcpMode,
        candidateId = id,
        expiresAt = effectiveExpiry,
    )
    return origin to candidate
}

class RendezvousValidationException(val code: String) : Exception(code)

data class ObservedSource(val ip: String, val port: Int)

data class VerifiedBundle(
    val json: JsonObject,
    val candidates: List<RouteCandidate>,
    val capabilities: List<String>,
    val hostIdentity: String,
    val hostPublicKey: ByteArray,
    val bootId: String,
    val nonce: String,
    val generation: Long,
    val issuedAt: Long,
    val expiresAt: Long,
    val unsignedJcs: ByteArray,
    val immutableHash: ByteArray,
)

object RendezvousBundleVerifier {
    const val SIGNING_DOMAIN_PREFIX = "WhaleTransportBundleV1\n"

    fun unsignedJcs(bundle: JsonObject): ByteArray {
        val unsigned = JsonObject(bundle.filterKeys { it != "sig" })
        return JcsCanonical.bytes(unsigned)
    }

    fun immutableJcs(bundle: JsonObject): ByteArray {
        val projection = JsonObject(bundle.filterKeys {
            it != "issuedAt" && it != "expiresAt" && it != "nonce" && it != "sig"
        })
        return JcsCanonical.bytes(projection)
    }

    fun verifySignedBundle(
        bundle: JsonObject,
        pathHostIdentity: String,
        expectedHostIdentity: String,
        nowMs: Long,
    ): VerifiedBundle {
        val hostIdentity = strictString(bundle, "hostIdentity")
            ?.takeIf { HOST_IDENTITY_REGEX.matches(it) && decodeStrictBase64Url(it)?.size == 32 }
            ?: throw RendezvousValidationException("invalid-bundle")
        if (hostIdentity != pathHostIdentity || hostIdentity != expectedHostIdentity) {
            throw RendezvousValidationException("host-identity-mismatch")
        }
        if (strictInt(bundle, "version") != 1L) throw RendezvousValidationException("invalid-bundle")
        val spkiB64 = strictString(bundle, "hostPublicKey") ?: throw RendezvousValidationException("invalid-bundle")
        val spkiDer = decodeStrictBase64Url(spkiB64) ?: throw RendezvousValidationException("invalid-bundle")
        val publicKey = parseP256PublicKey(spkiDer) ?: throw RendezvousValidationException("invalid-bundle")
        val spkiHash = MessageDigest.getInstance("SHA-256").digest(spkiDer)
        if (!encodeBase64Url(spkiHash).equals(hostIdentity)) {
            throw RendezvousValidationException("host-identity-mismatch")
        }

        val unsignedJcs = runCatching { unsignedJcs(bundle) }
            .getOrElse { throw RendezvousValidationException("invalid-bundle") }
        val immutableJcs = runCatching { immutableJcs(bundle) }
            .getOrElse { throw RendezvousValidationException("invalid-bundle") }
        val sigB64 = strictString(bundle, "sig") ?: throw RendezvousValidationException("bad-signature")
        val sigRaw = decodeStrictBase64Url(sigB64) ?: throw RendezvousValidationException("bad-signature")
        val derSig = rawP256SignatureToDer(sigRaw) ?: throw RendezvousValidationException("bad-signature")
        val prefix = SIGNING_DOMAIN_PREFIX.toByteArray(StandardCharsets.US_ASCII)
        val signingInput = prefix + unsignedJcs
        val signatureValid = runCatching {
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(publicKey)
            verifier.update(signingInput)
            verifier.verify(derSig)
        }.getOrDefault(false)
        if (!signatureValid) throw RendezvousValidationException("bad-signature")

        val bootId = strictString(bundle, "bootId")
            ?.takeIf { decodeStrictBase64Url(it)?.size == 16 }
            ?: throw RendezvousValidationException("invalid-bundle")
        val nonce = strictString(bundle, "nonce")
            ?.takeIf { decodeStrictBase64Url(it)?.size == 16 }
            ?: throw RendezvousValidationException("invalid-bundle")
        val generation = strictInt(bundle, "generation")?.takeIf { it in 1L..RENDEZVOUS_MAX_SAFE_INTEGER }
            ?: throw RendezvousValidationException("invalid-bundle")
        val issuedAt = strictInt(bundle, "issuedAt") ?: throw RendezvousValidationException("invalid-bundle")
        val expiresAt = strictInt(bundle, "expiresAt") ?: throw RendezvousValidationException("invalid-bundle")
        if (issuedAt <= 0L || issuedAt > expiresAt || expiresAt - issuedAt > RENDEZVOUS_MAX_WINDOW_MS) {
            throw RendezvousValidationException("invalid-bundle")
        }
        if (expiresAt <= nowMs) throw RendezvousValidationException("bundle-expired")
        if (issuedAt > nowMs + RENDEZVOUS_CLOCK_SKEW_MS) throw RendezvousValidationException("invalid-bundle")

        val capsElement = bundle["capabilities"] as? JsonArray ?: throw RendezvousValidationException("invalid-capability")
        if (capsElement.size !in 1..16) throw RendezvousValidationException("invalid-capability")
        val caps = capsElement.map { element ->
            val primitive = element as? JsonPrimitive
            val text = if (primitive != null && primitive.isString) primitive.content else null
            if (text.isNullOrEmpty() || text.length > 64) throw RendezvousValidationException("invalid-capability")
            text
        }
        if (caps.toSet().size != caps.size) throw RendezvousValidationException("invalid-capability")
        val capSet = caps.toSet()
        if (ProtocolV1.Capability.TRANSPORT_P2P !in capSet ||
            "transport.quic.v1" in capSet ||
            "transport.nat-hole-punch.v1" in capSet
        ) {
            throw RendezvousValidationException("invalid-capability")
        }

        val candidatesArray = bundle["candidates"] as? JsonArray ?: throw RendezvousValidationException("invalid-bundle")
        if (candidatesArray.size > 32) throw RendezvousValidationException("too-many-candidates")
        val seenIds = mutableSetOf<String>()
        val tupleToNonExpiryJcs = HashMap<String, String>()
        val tupleToCandidate = LinkedHashMap<String, RouteCandidate>()
        for (item in candidatesArray) {
            val obj = item as? JsonObject ?: throw RendezvousValidationException("invalid-candidate")
            val (origin, candidate) = validateSignedCandidate(obj, expiresAt)
                ?: throw RendezvousValidationException("invalid-candidate")
            if (!seenIds.add(candidate.candidateId)) throw RendezvousValidationException("invalid-candidate")
            val tupleKey = listOf(origin, candidate.transport.wire, candidate.carrier.wire, candidate.candidateType.wire)
                .joinToString("\u001f")
            val nonExpiryJson = JcsCanonical.string(
                JsonObject(
                    mapOf(
                        "candidateId" to JsonPrimitive(candidate.candidateId),
                        "candidateType" to JsonPrimitive(candidate.candidateType.wire),
                        "addressFamily" to JsonPrimitive(candidate.addressFamily.wire),
                        "transport" to JsonPrimitive(candidate.transport.wire),
                        "carrier" to JsonPrimitive(candidate.carrier.wire),
                        "tcpMode" to (candidate.tcpMode?.let { JsonPrimitive(it.wire) } ?: JsonNull),
                        "tier" to JsonPrimitive(candidate.tier),
                        "origin" to JsonPrimitive(origin),
                    ),
                ),
            )
            val previousSignature = tupleToNonExpiryJcs.put(tupleKey, nonExpiryJson)
            if (previousSignature != null && previousSignature != nonExpiryJson) {
                throw RendezvousValidationException("invalid-candidate")
            }
            val existing = tupleToCandidate[tupleKey]
            if (existing == null || candidate.expiresAt!! < existing.expiresAt!!) {
                tupleToCandidate[tupleKey] = candidate
            }
        }

        val stamped = tupleToCandidate.values.map { candidate ->
            candidate.copy(
                hostIdentity = hostIdentity,
                bootId = bootId,
                bundleGeneration = generation,
                source = "structured",
            )
        }
        return VerifiedBundle(
            json = bundle,
            candidates = stamped,
            capabilities = caps,
            hostIdentity = hostIdentity,
            hostPublicKey = spkiDer,
            bootId = bootId,
            nonce = nonce,
            generation = generation,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
            unsignedJcs = unsignedJcs,
            immutableHash = MessageDigest.getInstance("SHA-256").digest(immutableJcs),
        )
    }

    fun parseFetchResponse(
        bodyBytes: ByteArray,
        expectedHostIdentity: String,
        nowMs: Long,
    ): Pair<VerifiedBundle, ObservedSource?> {
        if (bodyBytes.size > RENDEZVOUS_MAX_BODY_BYTES) throw RendezvousValidationException("body-too-large")
        val root = try {
            StrictJson.parseObject(bodyBytes)
        } catch (e: StrictJsonException) {
            throw RendezvousValidationException("invalid-bundle")
        }
        val bundleObj = root["bundle"] as? JsonObject ?: throw RendezvousValidationException("invalid-bundle")
        val verified = verifySignedBundle(bundleObj, expectedHostIdentity, expectedHostIdentity, nowMs)
        val observedObj = root["observed"] as? JsonObject
        val observed = observedObj?.let { obj ->
            val ip = strictString(obj, "ip")
            val port = strictInt(obj, "port")
            if (ip != null && port != null && port in 1..65535) ObservedSource(ip, port.toInt()) else null
        }
        return verified to observed
    }
}

sealed class BundleApplyResult(open val catalogEpoch: Long, open val epochAdvanced: Boolean) {
    data class NewGeneration(
        val bundle: VerifiedBundle,
        override val catalogEpoch: Long,
        override val epochAdvanced: Boolean = true,
    ) : BundleApplyResult(catalogEpoch, epochAdvanced)

    data class Renewed(
        val bundle: VerifiedBundle,
        override val catalogEpoch: Long,
        override val epochAdvanced: Boolean = false,
    ) : BundleApplyResult(catalogEpoch, epochAdvanced)

    data class Idempotent(
        val bundle: VerifiedBundle,
        override val catalogEpoch: Long,
        override val epochAdvanced: Boolean = false,
    ) : BundleApplyResult(catalogEpoch, epochAdvanced)

    data class Equivocation(
        override val catalogEpoch: Long,
        val retained: VerifiedBundle?,
        override val epochAdvanced: Boolean = false,
    ) : BundleApplyResult(catalogEpoch, epochAdvanced)

    data class NonceReplayed(
        override val catalogEpoch: Long,
        val retained: VerifiedBundle?,
        override val epochAdvanced: Boolean = false,
    ) : BundleApplyResult(catalogEpoch, epochAdvanced)

    data class StaleGeneration(
        val incomingGeneration: Long,
        val currentGeneration: Long,
        override val catalogEpoch: Long,
        override val epochAdvanced: Boolean = false,
    ) : BundleApplyResult(catalogEpoch, epochAdvanced)
}

class RendezvousBundleTracker(val hostIdentity: String) {
    private data class Entry(val bundle: VerifiedBundle, val nonceRetainUntil: MutableMap<String, Long>)

    private val lock = Any()
    private var current: Entry? = null
    private var sharedNonces: MutableMap<String, Long> = mutableMapOf()
    private var epoch: Long = 0L

    val catalogEpoch: Long get() = synchronized(lock) { epoch }

    fun currentBundle(): VerifiedBundle? = synchronized(lock) { current?.bundle }

    fun accept(incoming: VerifiedBundle, nowMs: Long): BundleApplyResult = synchronized(lock) {
        if (incoming.hostIdentity != hostIdentity) {
            return@synchronized BundleApplyResult.Equivocation(epoch, current?.bundle)
        }
        val pruneNonces = { map: MutableMap<String, Long> ->
            val iterator = map.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value <= nowMs) iterator.remove()
            }
        }
        val existing = current
        if (existing == null || existing.bundle.bootId != incoming.bootId) {
            pruneNonces(sharedNonces)
            if (incoming.nonce in sharedNonces) {
                return@synchronized BundleApplyResult.NonceReplayed(epoch, existing?.bundle)
            }
            sharedNonces[incoming.nonce] = incoming.expiresAt + RENDEZVOUS_CLOCK_SKEW_MS
            epoch += 1L
            current = Entry(incoming, sharedNonces)
            return@synchronized BundleApplyResult.NewGeneration(incoming, epoch)
        }

        pruneNonces(existing.nonceRetainUntil)
        val old = existing.bundle
        return@synchronized when {
            incoming.generation < old.generation -> BundleApplyResult.StaleGeneration(
                incoming.generation, old.generation, epoch,
            )
            incoming.generation > old.generation -> {
                if (incoming.nonce in existing.nonceRetainUntil) {
                    BundleApplyResult.NonceReplayed(epoch, old)
                } else {
                    existing.nonceRetainUntil[incoming.nonce] = incoming.expiresAt + RENDEZVOUS_CLOCK_SKEW_MS
                    epoch += 1L
                    current = Entry(incoming, existing.nonceRetainUntil)
                    BundleApplyResult.NewGeneration(incoming, epoch)
                }
            }
            incoming.unsignedJcs.contentEquals(old.unsignedJcs) -> BundleApplyResult.Idempotent(old, epoch)
            !incoming.immutableHash.contentEquals(old.immutableHash) || incoming.expiresAt <= old.expiresAt -> {
                BundleApplyResult.Equivocation(epoch, old)
            }
            incoming.nonce in existing.nonceRetainUntil -> BundleApplyResult.NonceReplayed(epoch, old)
            else -> {
                existing.nonceRetainUntil[incoming.nonce] = incoming.expiresAt + RENDEZVOUS_CLOCK_SKEW_MS
                current = existing.copy(bundle = incoming)
                BundleApplyResult.Renewed(incoming, epoch)
            }
        }
    }

    fun dialableCandidates(nowMs: Long): List<RouteCandidate> = synchronized(lock) {
        val bundle = current?.bundle ?: return@synchronized emptyList()
        if (bundle.expiresAt <= nowMs) return@synchronized emptyList()
        bundle.candidates.filter { it.expiresAt == null || it.expiresAt > nowMs }
    }
}

data class ReadTokenCredential(
    val hostIdentity: String,
    val readToken: String,
    val readTokenExpiresAt: Long,
) {
    fun isUsableAt(nowMs: Long, minRemainingMs: Long = 60_000L): Boolean =
        readTokenExpiresAt - nowMs > minRemainingMs

    companion object {
        fun isValidTokenFormat(readToken: String): Boolean {
            if (!READ_TOKEN_REGEX.matches(readToken)) return false
            val decoded = decodeStrictBase64Url(readToken) ?: return false
            return decoded.size >= 16
        }

        fun fromEncryptedRpcPayload(
            payload: JsonObject,
            expectedHostIdentity: String,
            nowMs: Long,
        ): ReadTokenCredential? {
            if (strictInt(payload, "version") != 1L) return null
            val identity = strictString(payload, "hostIdentity") ?: return null
            if (identity != expectedHostIdentity) return null
            val token = strictString(payload, "readToken") ?: return null
            if (!isValidTokenFormat(token)) return null
            val expiresAt = strictInt(payload, "readTokenExpiresAt") ?: return null
            if (expiresAt <= nowMs || expiresAt > nowMs + RENDEZVOUS_READ_TOKEN_TTL_MS + RENDEZVOUS_CLOCK_SKEW_MS) return null
            return ReadTokenCredential(identity, token, expiresAt)
        }
    }
}

sealed class RendezvousFetchResult {
    data class Applied(
        val bundle: VerifiedBundle,
        val applyResult: BundleApplyResult,
        val observed: ObservedSource?,
    ) : RendezvousFetchResult()

    data class AuthFailed(val statusCode: Int, val serverCode: String?) : RendezvousFetchResult()
    data class BundleUnavailable(val statusCode: Int, val serverCode: String?) : RendezvousFetchResult()
    data class RateLimited(val retryAfterMs: Long?, val serverCode: String?) : RendezvousFetchResult()
    data class RedirectRejected(val statusCode: Int) : RendezvousFetchResult()
    data class HttpError(val statusCode: Int, val serverCode: String?) : RendezvousFetchResult()
    data class InvalidPayload(val code: String) : RendezvousFetchResult()
    data class NetworkFailure(val reason: String) : RendezvousFetchResult()
    data class Throttled(val retryAfterMs: Long, val current: VerifiedBundle?) : RendezvousFetchResult()
}

private fun parseRendezvousBaseUrl(raw: String): HttpUrl? {
    if (raw.isBlank() || raw != raw.trim()) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    if (url.query != null || url.fragment != null) return null
    if (url.encodedPath != "/" && url.encodedPath.isNotEmpty()) return null
    val loopback = url.host == "localhost" || url.host == "127.0.0.1" || url.host == "::1"
    if (url.scheme != "https" && !(url.scheme == "http" && loopback)) return null
    return url
}

private suspend fun Call.awaitCancellable(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (continuation.isActive) {
                continuation.resume(response)
            } else {
                response.close()
            }
        }
    })
}

private fun readBoundedBody(body: ResponseBody?): ByteArray? {
    if (body == null) return ByteArray(0)
    if (body.contentLength() > RENDEZVOUS_MAX_BODY_BYTES) return null
    body.byteStream().use { stream ->
        val buffer = ByteArray(8 * 1024)
        val output = ByteArrayOutputStream(8 * 1024)
        var total = 0
        while (true) {
            val remaining = RENDEZVOUS_MAX_BODY_BYTES + 1 - total
            if (remaining <= 0) return null
            val count = stream.read(buffer, 0, minOf(buffer.size, remaining))
            if (count < 0) break
            total += count
            if (total > RENDEZVOUS_MAX_BODY_BYTES) return null
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}

class RendezvousClient(
    baseUrl: String,
    val hostIdentity: String,
    okHttpClient: OkHttpClient = OkHttpClient(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val minGetIntervalMs: Long = 5_000L,
    private val callTimeoutMs: Long = 8_000L,
    val tracker: RendezvousBundleTracker = RendezvousBundleTracker(hostIdentity),
) {
    private val base: HttpUrl = parseRendezvousBaseUrl(baseUrl)
        ?: throw IllegalArgumentException("invalid rendezvous base URL")

    private val httpClient: OkHttpClient = okHttpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val fetchMutex = Mutex()
    private var inFlight: CompletableDeferred<RendezvousFetchResult>? = null
    private var lastGetStartedAtMs: Long? = null

    init {
        require(HOST_IDENTITY_REGEX.matches(hostIdentity)) { "hostIdentity must be 43-char base64url" }
    }

    suspend fun fetchBundle(
        readToken: String,
        forceRefresh: Boolean = false,
    ): RendezvousFetchResult {
        if (!ReadTokenCredential.isValidTokenFormat(readToken)) {
            return RendezvousFetchResult.InvalidPayload("invalid-read-token")
        }
        while (true) {
            val decision = fetchMutex.withLock {
                val existing = inFlight
                if (existing != null) {
                    existing to false
                } else {
                    val now = clock()
                    val last = lastGetStartedAtMs
                    if (!forceRefresh && last != null && now - last < minGetIntervalMs) {
                        null
                    } else {
                        lastGetStartedAtMs = now
                        CompletableDeferred<RendezvousFetchResult>().also { inFlight = it } to true
                    }
                }
            }
            if (decision == null) {
                val last = fetchMutex.withLock { lastGetStartedAtMs } ?: clock()
                val remaining = (minGetIntervalMs - (clock() - last)).coerceAtLeast(0L)
                return RendezvousFetchResult.Throttled(remaining, tracker.currentBundle())
            }
            val deferred = decision.first
            if (!decision.second) return deferred.await()
            try {
                val result = performGet(readToken)
                deferred.complete(result)
                return result
            } catch (t: Throwable) {
                deferred.completeExceptionally(t)
                throw t
            } finally {
                fetchMutex.withLock {
                    if (inFlight === deferred) inFlight = null
                }
            }
        }
    }

    private suspend fun performGet(readToken: String): RendezvousFetchResult {
        val url = base.newBuilder()
            .encodedPath("/rendezvous/v1/bundles/$hostIdentity")
            .query(null)
            .fragment(null)
            .build()
        if (url.scheme != base.scheme || url.host != base.host || url.port != base.port) {
            return RendezvousFetchResult.InvalidPayload("invalid-base-url")
        }
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $readToken")
            .header("Accept", "application/json")
            .build()
        val call = httpClient.newCall(request)
        val response: Response = try {
            withTimeout(callTimeoutMs) { call.awaitCancellable() }
        } catch (e: TimeoutCancellationException) {
            call.cancel()
            return RendezvousFetchResult.NetworkFailure("timeout")
        } catch (e: CancellationException) {
            call.cancel()
            throw e
        } catch (e: IOException) {
            return RendezvousFetchResult.NetworkFailure("io-error:${e.javaClass.simpleName}")
        }

        return response.use { resp ->
            val status = resp.code
            if (status in 300..399) return@use RendezvousFetchResult.RedirectRejected(status)
            val bytes = readBoundedBody(resp.body)
                ?: return@use RendezvousFetchResult.InvalidPayload("body-too-large")
            if (status == 200) {
                val now = clock()
                val (verified, observed) = try {
                    RendezvousBundleVerifier.parseFetchResponse(bytes, hostIdentity, now)
                } catch (e: RendezvousValidationException) {
                    return@use RendezvousFetchResult.InvalidPayload(e.code)
                }
                val applyResult = tracker.accept(verified, now)
                return@use RendezvousFetchResult.Applied(verified, applyResult, observed)
            }
            val errorInfo = parseErrorBody(bytes)
            val serverCode = errorInfo.first
            when (status) {
                401, 403 -> RendezvousFetchResult.AuthFailed(status, serverCode)
                404 -> RendezvousFetchResult.BundleUnavailable(status, serverCode)
                429 -> {
                    val headerRetryMs = resp.header("Retry-After")?.toLongOrNull()?.let { seconds ->
                        if (seconds >= 0L) seconds * 1000L else null
                    }
                    RendezvousFetchResult.RateLimited(errorInfo.second ?: headerRetryMs, serverCode)
                }
                else -> RendezvousFetchResult.HttpError(status, serverCode)
            }
        }
    }

    private fun parseErrorBody(bytes: ByteArray): Pair<String?, Long?> {
        val obj = runCatching { StrictJson.parseObject(bytes) }.getOrNull()
        val code = obj?.let { strictString(it, "error") }
        val retryMs = obj?.let { (it["retryAfterMs"] as? JsonPrimitive)?.longOrNull }
            ?.takeIf { it >= 0L }
        return code to retryMs
    }
}
