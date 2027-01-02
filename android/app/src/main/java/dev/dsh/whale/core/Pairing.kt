package dev.dsh.whale.core

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import dev.dsh.whale.security.Base64Url
import dev.dsh.whale.security.DeviceIdentity
import dev.dsh.whale.security.DeviceSignerKind
import dev.dsh.whale.security.HostKeyPinValidator

data class PairingOutcome(
    val deviceToken: String,
    val deviceId: String,
    val signerKind: DeviceSignerKind,
    val hostPublicKey: String? = null,
    val hostIdentity: String? = null,
)
data class BootstrapToken(
    val token: String,
    val origin: String? = null,
    val relayOrigin: String? = null,
    val candidates: List<RouteCandidate> = emptyList(),
    val hostPublicKey: String? = null,
    val hostIdentity: String? = null,
    val standalone: StandaloneRelayBinding? = null,
) {
    val directOrigins: List<String>
        get() = candidates.filter { it.tier < 3 && !RelaySuffixes.isOfficialOrigin(it.origin) }.map { it.origin }

    val relayProvider: String? get() = standalone?.relayProvider
    val publicOrigin: String? get() = standalone?.publicOrigin
    val routeId: String? get() = standalone?.routeId
    val relayPin: String? get() = standalone?.relayPin

    companion object {}
}

sealed interface BootstrapTokenParseResult {
    data class Parsed(val token: BootstrapToken) : BootstrapTokenParseResult
    data class Rejected(val info: StandaloneFailureInfo) : BootstrapTokenParseResult
    data object Unrecognized : BootstrapTokenParseResult
}

object PairingService {
    suspend fun pair(client: BridgeClient, input: String, signer: DeviceIdentity, log: EventLog): PairingOutcome {
        val parsed = BootstrapToken.parse(input) ?: throw IllegalArgumentException("no bootstrap token was given")
        val begun = client.request(ProtocolV1.Method.PAIR_BEGIN, buildJsonObject { put("token", parsed.token) })
        val nonce = begun.string("nonce")?.takeIf { it.isNotEmpty() }
            ?: throw EnvelopeException.Malformed("pair.begin answered without a nonce")
        val nonceBytes = Base64Url.decode(nonce)
            ?: throw EnvelopeException.Malformed("pair.begin nonce is not unpadded base64url")
        val signature = signer.sign(nonceBytes)
        val finished = client.request(ProtocolV1.Method.PAIR_FINISH, buildJsonObject {
            put("devicePubKey", Base64Url.encode(signer.publicKeySPKI()))
            put("signature", Base64Url.encode(signature))
        })
        val deviceToken = finished.string("deviceToken")?.takeIf { it.isNotEmpty() }
            ?: throw EnvelopeException.Malformed("pair.finish answered without a device token")
        val outcome = PairingOutcome(
            deviceToken,
            finished.string("deviceId") ?: "unknown",
            signer.kind,
            parsed.hostPublicKey,
            parsed.hostIdentity,
        )
        client.rememberPairingTrustAnchor(
            deviceId = outcome.deviceId,
            hostPublicKey = parsed.hostPublicKey,
            hostIdentity = parsed.hostIdentity,
            origin = parsed.publicOrigin ?: parsed.origin,
        )
        log.write("PAIR", "pair.finish ok deviceId=${outcome.deviceId} signer=${outcome.signerKind.wireName}")
        return outcome
    }
}

fun BootstrapToken.Companion.parse(raw: String): BootstrapToken? =
    (parseResult(raw) as? BootstrapTokenParseResult.Parsed)?.token

/** Throws StandaloneFormatException with a redacted code on malformed standalone codes; never falls back to legacy. */
fun BootstrapToken.Companion.parseOrThrow(raw: String): BootstrapToken = when (val result = parseResult(raw)) {
    is BootstrapTokenParseResult.Parsed -> result.token
    is BootstrapTokenParseResult.Rejected -> throw StandaloneFormatException(result.info)
    BootstrapTokenParseResult.Unrecognized -> throw IllegalArgumentException("no bootstrap token was given")
}

fun BootstrapToken.Companion.parseResult(raw: String): BootstrapTokenParseResult {
    val text = raw.trim()
    if (text.isEmpty()) return BootstrapTokenParseResult.Unrecognized
    try {
        val obj = WireJson.parseToJsonElement(text) as? JsonObject
        if (obj != null) {
            if (STANDALONE_JSON_FORBIDDEN_KEYS.any { obj[it] != null }) {
                // §46.2 defines standalone QR as the URL fragment form; never reinterpret tagged JSON as legacy.
                return rejected(StandaloneErrorCode.QR_INVALID)
            }
            val token = obj.string("token")?.takeIf { it.isNotEmpty() }
            if (token != null) {
                val dial = obj.string("url")?.let(::originOf)
                val relay = obj.string("origin")?.let(::originOf)
                val usableDial = dial?.takeUnless { isLoopbackOrigin(it) }
                val structured = obj.array("candidates")?.mapNotNull { element ->
                    (element as? JsonObject)?.let(RouteCandidate::fromJson)
                }.orEmpty()
                val legacyMapped = listOfNotNull(
                    usableDial?.takeUnless { it == relay || structured.any { c -> c.origin == it && c.tier == 3 } }?.let(RouteCandidate::legacyAuto),
                    relay?.let(RouteCandidate::legacyRelay),
                )
                val ordered = RouteSelection.select(
                    nowMs = System.currentTimeMillis(),
                    localCapabilities = setOf(ProtocolV1.Capability.TRANSPORT_P2P),
                    candidates = structured + legacyMapped,
                ).orderedEligible
                val preferred = ordered.firstOrNull { it.tier == 0 }?.origin
                    ?: relay
                    ?: ordered.firstOrNull()?.origin
                val rawHostPublicKey = obj.string("hostPublicKey")
                val rawHostIdentity = obj.string("hostIdentity")
                val keyPair = try {
                    HostKeyPinValidator.validated(rawHostPublicKey, rawHostIdentity)
                } catch (_: Exception) {
                    return BootstrapTokenParseResult.Unrecognized
                }
                val fallback = relay ?: ordered.firstOrNull { it.tier == 3 || RelaySuffixes.isOfficialOrigin(it.origin) }?.origin
                return BootstrapTokenParseResult.Parsed(
                    BootstrapToken(token, preferred, fallback, ordered, keyPair.first, keyPair.second),
                )
            }
        }
    } catch (_: Exception) {
        // A hand-entered token or URL is not JSON.
    }
    // Standalone markers anywhere (query or fragment, even with malformed % escapes or broken URI) must
    // NEVER fall through to legacy query-token parsing or the bare-token branch (§46.2).
    val hasStandaloneMarkers = hasStandaloneUrlMarkers(text)
    val uri = runCatching { URI.create(text) }.getOrNull()
    if (hasStandaloneMarkers) {
        val parsedUri = uri ?: return rejected(StandaloneErrorCode.QR_INVALID)
        return parseStandaloneUrl(parsedUri, parsedUri.rawFragment.orEmpty())
    }
    if (uri == null && looksLikeUrlScheme(text)) return BootstrapTokenParseResult.Unrecognized
    val scheme = uri?.scheme?.lowercase(Locale.US)
    if (scheme != null && scheme in setOf("ws", "wss", "http", "https")) {
        val rawFragment = uri.rawFragment
        fun parseParams(raw: String?): Map<String, String> = raw.orEmpty().split("&").mapNotNull {
            val pieces = it.split("=", limit = 2)
            if (pieces.size != 2) return@mapNotNull null
            val key = runCatching { URLDecoder.decode(pieces[0], "UTF-8") }.getOrNull()
            val value = runCatching { URLDecoder.decode(pieces[1], "UTF-8") }.getOrNull()
            if (key != null && value != null) key to value else null
        }.toMap()
        val query = parseParams(uri.rawQuery)
        val fragment = parseParams(rawFragment)
        val token = query["token"]?.takeIf { it.isNotEmpty() }
            ?: fragment["token"]?.takeIf { it.isNotEmpty() }
            ?: return BootstrapTokenParseResult.Unrecognized
        val origin = originOf(text)?.takeUnless { isLoopbackOrigin(it) }
        if (query["token"].isNullOrEmpty() && scheme == "wss" && origin != null && uri.userInfo == null) {
            val relay = RouteCandidate.legacyRelay(origin)
            val raw = fragment["lan"]
            val direct = raw?.let(RouteCandidate::legacyDirect)?.takeIf { endpoint ->
                val address = URI.create(endpoint.origin)
                endpoint.origin == raw && endpoint.tier == 0 && address.scheme == "ws" &&
                    address.port in 1..65535 && isIpv4Literal(address.host) && !isLoopbackHost(address.host)
            }
            if (direct != null && relay != null) {
                return BootstrapTokenParseResult.Parsed(BootstrapToken(token, direct.origin, relay.origin, listOf(direct, relay)))
            }
            // Without a LAN hint a custom relay has no recognizable DNS suffix. Keep the public
            // QR entry as the fallback, not as an already established peer-to-peer connection.
            if (relay != null && uri.rawPath == ProtocolV1.WS_PATH && uri.rawQuery == null &&
                !RelaySuffixes.isOfficialOrigin(origin)
            ) {
                return BootstrapTokenParseResult.Parsed(BootstrapToken(token, relay.origin, relay.origin, listOf(relay)))
            }
        }
        return BootstrapTokenParseResult.Parsed(
            BootstrapToken(token, origin, candidates = listOfNotNull(origin?.let(RouteCandidate::legacyAuto))),
        )
    }
    if (text.any(Char::isWhitespace) || text.startsWith("{") || text.startsWith("[") || "://" in text) {
        return BootstrapTokenParseResult.Unrecognized
    }
    return BootstrapTokenParseResult.Parsed(BootstrapToken(text))
}

private val STANDALONE_JSON_FORBIDDEN_KEYS = setOf(
    "relay", "relayProvider", "route", "routeId", "pin", "relayPin", "publicOrigin",
)

private val STANDALONE_FRAGMENT_KEYS = setOf("token", "relay", "route", "pin", "lan")

private fun parseStandaloneUrl(uri: URI, rawFragment: String): BootstrapTokenParseResult {
    if (!uri.scheme.equals("wss", ignoreCase = true) || uri.rawUserInfo != null ||
        uri.rawPath != ProtocolV1.WS_PATH || uri.rawAuthority.isNullOrEmpty()
    ) {
        return rejected(StandaloneErrorCode.QR_INVALID)
    }
    if (uri.rawQuery != null) return rejected(StandaloneErrorCode.QR_QUERY_FORBIDDEN)
    val values = LinkedHashMap<String, String>()
    for (segment in rawFragment.split('&')) {
        val eq = segment.indexOf('=')
        if (eq <= 0 || segment.indexOf('=', eq + 1) >= 0) return rejected(StandaloneErrorCode.QR_INVALID)
        val key = percentDecodeStrict(segment.substring(0, eq)) ?: return rejected(StandaloneErrorCode.QR_INVALID)
        val value = percentDecodeStrict(segment.substring(eq + 1)) ?: return rejected(StandaloneErrorCode.QR_INVALID)
        if (key.isEmpty() || value.isEmpty()) return rejected(StandaloneErrorCode.QR_INVALID)
        if (key !in STANDALONE_FRAGMENT_KEYS) return rejected(StandaloneErrorCode.QR_INVALID)
        if (values.put(key, value) != null) return rejected(StandaloneErrorCode.QR_DUPLICATE_FIELD)
    }
    val relayTag = values["relay"]
    if (relayTag == null) return rejected(StandaloneErrorCode.QR_ROUTE_ORPHAN)
    if (relayTag != StandaloneRelay.PROVIDER) return rejected(StandaloneErrorCode.QR_VERSION_UNSUPPORTED)
    val routeId = values["route"] ?: return rejected(StandaloneErrorCode.QR_ROUTE_MISSING)
    val token = values["token"] ?: return rejected(StandaloneErrorCode.QR_INVALID)
    val tokenBytes = token.toByteArray(StandardCharsets.UTF_8)
    if (tokenBytes.isEmpty() || tokenBytes.size > StandaloneRelay.MAX_TOKEN_BYTES ||
        token.any { it.isISOControl() || it.isWhitespace() }
    ) {
        return rejected(StandaloneErrorCode.QR_FIELD_INVALID)
    }
    if (!StandaloneRelay.isValidRouteId(routeId)) return rejected(StandaloneErrorCode.QR_FIELD_INVALID)
    val pin = values["pin"]
    if (pin != null && !StandaloneRelay.isValidPin(pin)) return rejected(StandaloneErrorCode.INVALID_PIN)

    val publicOrigin = try {
        StandaloneOrigin.normalizePublicOrigin("wss://${uri.rawAuthority}")
    } catch (e: StandaloneBindingException) {
        return BootstrapTokenParseResult.Rejected(e.info)
    } catch (_: Exception) {
        return rejected(StandaloneErrorCode.INVALID_ORIGIN)
    }
    val host = StandaloneOrigin.hostOf(publicOrigin)
    if (pin != null && !StandaloneOrigin.isIpHost(host)) return rejected(StandaloneErrorCode.PIN_NOT_ALLOWED)

    val binding = try {
        StandaloneRelayBinding(StandaloneRelay.PROVIDER, publicOrigin, routeId, pin).validated()
    } catch (e: StandaloneBindingException) {
        return BootstrapTokenParseResult.Rejected(e.info)
    }
    val lan = StandaloneOrigin.normalizeLanHint(values["lan"])
    val candidates = standaloneCandidates(binding, lan)
    return BootstrapTokenParseResult.Parsed(
        BootstrapToken(
            token = token,
            origin = lan ?: binding.publicOrigin,
            relayOrigin = binding.publicOrigin,
            candidates = candidates,
            standalone = binding,
        ),
    )
}

private fun rejected(code: StandaloneErrorCode): BootstrapTokenParseResult =
    BootstrapTokenParseResult.Rejected(StandaloneFailureInfo(code))

/** RFC 3986 percent decoding without '+'->space conversion and with strict UTF-8 validation. */
internal fun percentDecodeStrict(raw: String): String? {
    val out = ByteArrayOutputStream(raw.length)
    var i = 0
    while (i < raw.length) {
        val ch = raw[i]
        if (ch == '%') {
            if (i + 2 >= raw.length) return null
            val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
            val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
            out.write((hi shl 4) or lo)
            i += 3
        } else {
            if (ch.code < 0x20 || ch.code == 0x7f) return null
            val bytes = ch.toString().toByteArray(StandardCharsets.UTF_8)
            out.write(bytes, 0, bytes.size)
            i += 1
        }
    }
    return runCatching {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val decoded = decoder.decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString()
        if (decoded.any { it.isISOControl() }) null else decoded
    }.getOrNull()
}

private val STANDALONE_MARKER_PARAM_KEYS = setOf("relay", "route", "pin")

/**
 * Detects standalone/route/pin parameter keys in raw query or fragment strings, working even when
 * java.net.URI rejects the URL (bad % escapes, bad ports) and decoding %XX key names leniently.
 */
internal fun hasStandaloneUrlMarkers(text: String): Boolean {
    val beforeFragment = text.substringBefore('#')
    val fragmentPart = if ('#' in text) text.substringAfter('#') else ""
    val queryPart = if ('?' in beforeFragment) beforeFragment.substringAfter('?') else ""
    for (part in listOf(queryPart, fragmentPart)) {
        if (part.isEmpty()) continue
        for (segment in part.split('&')) {
            val eq = segment.indexOf('=')
            val rawKey = if (eq >= 0) segment.substring(0, eq) else segment
            val key = (percentDecodeLenientKey(rawKey) ?: rawKey).lowercase()
            if (key in STANDALONE_MARKER_PARAM_KEYS) return true
        }
        // Also catch standalone-v1 value even if key itself was mangled around % escapes.
        if ("standalone-" in part && ("relay" in part || "%72elay" in part.lowercase())) return true
    }
    return false
}

private fun percentDecodeLenientKey(raw: String): String? {
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        if (raw[i] == '%' && i + 2 < raw.length) {
            val hi = raw[i + 1].digitToIntOrNull(16)
            val lo = raw[i + 2].digitToIntOrNull(16)
            if (hi != null && lo != null) {
                out.append(((hi shl 4) or lo).toChar())
                i += 3
                continue
            }
        }
        out.append(raw[i])
        i++
    }
    return out.toString()
}

private fun looksLikeUrlScheme(text: String): Boolean {
    val idx = text.indexOf("://")
    if (idx <= 0) return false
    val scheme = text.substring(0, idx)
    return scheme.first().isLetter() && scheme.drop(1).all { it.isLetterOrDigit() || it in "+.-" }
}

private fun originOf(text: String): String? = runCatching { BridgeClient.normalizeOrigin(text) }.getOrNull()
private fun isLoopbackOrigin(origin: String): Boolean = runCatching {
    URI.create(origin).host?.removePrefix("[")?.removeSuffix("]")?.lowercase() in setOf("localhost", "127.0.0.1", "::1")
}.getOrDefault(false)