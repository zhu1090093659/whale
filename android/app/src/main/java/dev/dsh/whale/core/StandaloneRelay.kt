package dev.dsh.whale.core

import java.net.IDN
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Protocol §46 standalone-v1 constants and pure (JVM-safe) validation helpers. */
object StandaloneRelay {
    const val PROVIDER = "standalone-v1"
    const val ROUTE_HEADER = "X-Whale-Route"
    const val MAX_PUBLIC_ORIGIN_BYTES = 300
    const val MAX_TOKEN_BYTES = 1024
    val ROUTE_ID_REGEX = Regex("^[A-Za-z0-9_-]{22}$")
    val PIN_REGEX = Regex("^[A-Za-z0-9_-]{43}$")
    val OFFICIAL_DOMAINS = listOf("dsh-market.com", "relay.chatwithai.icu")

    fun encodeBase64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decodeCanonicalBase64Url(text: String): ByteArray? {
        if (text.isEmpty() || text.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it != '-' && it != '_' }) return null
        return runCatching {
            val decoded = Base64.getUrlDecoder().decode(text)
            if (encodeBase64Url(decoded) == text) decoded else null
        }.getOrNull()
    }

    fun isValidRouteId(text: String?): Boolean =
        text != null && ROUTE_ID_REGEX.matches(text) && decodeCanonicalBase64Url(text)?.size == 16

    fun isValidPin(text: String?): Boolean =
        text != null && PIN_REGEX.matches(text) && decodeCanonicalBase64Url(text)?.size == 32
}

enum class StandaloneErrorCode(
    val wire: String,
    val defaultHttpStatus: Int? = null,
    val halting: Boolean = false,
    val retryable: Boolean = false,
) {
    INVALID_ORIGIN("invalid-origin", halting = true),
    INVALID_ORIGIN_OFFICIAL("origin-official-forbidden", halting = true),
    QR_INVALID("qr-invalid", halting = true),
    QR_VERSION_UNSUPPORTED("qr-version-unsupported", halting = true),
    QR_ROUTE_MISSING("qr-route-missing", halting = true),
    QR_ROUTE_ORPHAN("qr-route-orphan", halting = true),
    QR_DUPLICATE_FIELD("qr-duplicate-field", halting = true),
    QR_QUERY_FORBIDDEN("qr-query-forbidden", halting = true),
    QR_FIELD_INVALID("qr-field-invalid", halting = true),
    PIN_NOT_ALLOWED("pin-not-allowed", halting = true),
    INVALID_PIN("invalid-pin", halting = true),
    BINDING_INCOMPLETE("binding-incomplete", halting = true),
    BINDING_UNSUPPORTED("binding-unsupported", halting = true),
    IDENTITY_CONFLICT("identity-conflict", halting = true),
    ROUTE_REQUIRED("route-required", 400, halting = true),
    INVALID_PARAMS("invalid-params", 400, halting = true),
    AUTH_FAILED("auth-failed", 403, halting = true),
    INVITE_INVALID("invite-invalid", 403, halting = true),
    LEASE_STALE("lease-stale", 403, halting = true),
    UNKNOWN_ROUTE("unknown-route", 404, halting = true),
    UNKNOWN_ID("unknown-id", 404, halting = true),
    CAPACITY("capacity", 409, halting = true),
    INSTANCE_MISMATCH("instance-mismatch", 409, halting = true),
    ORIGIN_MISMATCH("origin-mismatch", 421, halting = true),
    RATE_LIMITED("rate-limited", 429, halting = false, retryable = true),
    CONNECTOR_OFFLINE("connector-offline", 502, halting = false, retryable = true),
    REDIRECT_FORBIDDEN("redirect-forbidden", halting = true),
    TLS_PIN_MISMATCH("tls-pin-mismatch", halting = true),
    TLS_UNTRUSTED("tls-untrusted", halting = true),
    PIN_UNSUPPORTED("pin-unsupported", halting = true),
    RELAY_UNREACHABLE("relay-unreachable", halting = false, retryable = true);

    companion object {
        private val serverBodyCodes = setOf(
            "route-required", "invalid-params", "auth-failed", "invite-invalid", "lease-stale",
            "unknown-id", "unknown-route", "capacity", "instance-mismatch", "origin-mismatch",
            "rate-limited", "connector-offline",
        )

        fun fromWire(wire: String?): StandaloneErrorCode? =
            entries.firstOrNull { it.wire == wire && (it.wire in serverBodyCodes || wire in setOf("origin-official-forbidden")) }

        fun fromHttp(status: Int, bodyError: String? = null, retryAfterMs: Long? = null): StandaloneFailureInfo {
            val bodyCode = bodyError?.takeIf { it in serverBodyCodes }
            val code = when (status) {
                in 300..399 -> StandaloneErrorCode.REDIRECT_FORBIDDEN
                400 -> when (bodyCode) {
                    "route-required" -> StandaloneErrorCode.ROUTE_REQUIRED
                    else -> StandaloneErrorCode.INVALID_PARAMS
                }
                401, 403 -> when (bodyCode) {
                    "invite-invalid" -> StandaloneErrorCode.INVITE_INVALID
                    "lease-stale" -> StandaloneErrorCode.LEASE_STALE
                    else -> StandaloneErrorCode.AUTH_FAILED
                }
                404 -> if (bodyCode == "unknown-id") StandaloneErrorCode.UNKNOWN_ID else StandaloneErrorCode.UNKNOWN_ROUTE
                409 -> if (bodyCode == "capacity") StandaloneErrorCode.CAPACITY else StandaloneErrorCode.INSTANCE_MISMATCH
                421 -> StandaloneErrorCode.ORIGIN_MISMATCH
                429 -> StandaloneErrorCode.RATE_LIMITED
                502, 503, 504 -> StandaloneErrorCode.CONNECTOR_OFFLINE
                else -> StandaloneErrorCode.RELAY_UNREACHABLE
            }
            val cleanRetry = retryAfterMs?.takeIf { it in 1..300_000L }
            return StandaloneFailureInfo(code, status, cleanRetry)
        }

        fun fromHttpBody(status: Int, rawBody: String?): StandaloneFailureInfo {
            val bounded = rawBody?.take(2048)
            val obj = bounded?.let { runCatching { WireJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            val error = obj?.string("error")?.takeIf { it.length <= 48 && it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '-' } }
            val retryAfter = obj?.long("retryAfterMs")?.takeIf { it in 1..300_000L }
            return fromHttp(status, error, retryAfter)
        }
    }
}

/** Safe to log and display via localized resources; never carries URLs, tokens, invites or pins. */
data class StandaloneFailureInfo(
    val code: StandaloneErrorCode,
    val httpStatus: Int? = code.defaultHttpStatus,
    val retryAfterMs: Long? = null,
) {
    override fun toString(): String =
        "StandaloneFailure(code=${code.wire}, http=$httpStatus, retryAfterMs=$retryAfterMs)"
}

class StandaloneFormatException(val info: StandaloneFailureInfo) : IllegalArgumentException(info.code.wire)

class StandaloneBindingException(val info: StandaloneFailureInfo, cause: Throwable? = null) :
    IllegalArgumentException(info.code.wire, cause)

/** Canonical publicOrigin and QR helper rules from protocol §46.1 and §46.2. */
object StandaloneOrigin {

    fun isOfficialHost(host: String): Boolean {
        val clean = host.removePrefix("[").removeSuffix("]").lowercase(Locale.US).trimEnd('.')
        return StandaloneRelay.OFFICIAL_DOMAINS.any { clean == it || clean.endsWith(".$it") } ||
            RelaySuffixes.isOfficialRelayHost(clean)
    }

    fun normalizePublicOrigin(raw: String): String {
        if (raw.isBlank() || raw != raw.trim() || raw.length > 1024) throw invalidOrigin()
        if (!raw.startsWith("wss://", ignoreCase = true)) throw invalidOrigin()
        val uri = try { URI(raw) } catch (e: Exception) { throw invalidOrigin() }
        if (uri.scheme?.lowercase(Locale.US) != "wss") throw invalidOrigin()
        if (uri.rawUserInfo != null || !uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) {
            throw invalidOrigin()
        }
        val authority = uri.rawAuthority ?: throw invalidOrigin()
        if ('@' in authority || '%' in authority) throw invalidOrigin()
        val match = AUTHORITY_REGEX.matchEntire(authority) ?: throw invalidOrigin()
        val rawHost = match.groupValues[1].removePrefix("[").removeSuffix("]")
        val rawPort = match.groupValues[2]
        if (rawPort.isNotEmpty() && rawPort.length > 1 && rawPort[0] == '0') throw invalidOrigin()
        val port = if (rawPort.isEmpty()) -1 else rawPort.toIntOrNull()?.takeIf { it in 1..65535 } ?: throw invalidOrigin()

        val canonicalHost: String
        val authorityHost: String
        if (rawHost.contains(':')) {
            val bytes = parseIpv6(rawHost) ?: throw invalidOrigin()
            if (isZeroAddress(bytes) || isLoopbackIpv6(bytes)) throw invalidOrigin()
            canonicalHost = formatIpv6(bytes)
            authorityHost = "[$canonicalHost]"
        } else {
            if (rawHost.any { it.isWhitespace() || it.isISOControl() } || rawHost.startsWith('.') || rawHost.endsWith('.') || ".." in rawHost) {
                throw invalidOrigin()
            }
            val ascii = try {
                IDN.toASCII(rawHost.lowercase(Locale.US), IDN.USE_STD3_ASCII_RULES).lowercase(Locale.US)
            } catch (_: Exception) { throw invalidOrigin() }
            if (ascii.isEmpty() || ascii.length > 253 || !ascii.all { it.code in 33..126 } ||
                ascii.startsWith('.') || ascii.endsWith('.') || ".." in ascii
            ) throw invalidOrigin()
            if (isIpv4Literal(ascii)) {
                if (isLoopbackHost(ascii) || ascii == "0.0.0.0") throw invalidOrigin()
                canonicalHost = ascii
                authorityHost = ascii
            } else {
                val labels = ascii.split('.')
                if (labels.size < 2 || labels.last().all { it.isDigit() }) throw invalidOrigin()
                if (labels.any { !DNS_LABEL.matches(it) }) throw invalidOrigin()
                canonicalHost = ascii
                authorityHost = ascii
            }
        }
        if (isOfficialHost(canonicalHost)) {
            throw StandaloneBindingException(StandaloneFailureInfo(StandaloneErrorCode.INVALID_ORIGIN_OFFICIAL))
        }
        val portPart = if (port != -1 && port != 443) ":$port" else ""
        val normalized = "wss://$authorityHost$portPart"
        val bytes = normalized.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > StandaloneRelay.MAX_PUBLIC_ORIGIN_BYTES || bytes.any { it.toInt() !in 0..127 }) throw invalidOrigin()
        return normalized
    }

    fun normalizePublicOriginOrNull(raw: String?): String? =
        raw?.let { runCatching { normalizePublicOrigin(it) }.getOrNull() }

    fun hostOf(publicOrigin: String): String {
        val uri = URI(publicOrigin)
        return (uri.host ?: throw invalidOrigin()).removePrefix("[").removeSuffix("]").lowercase(Locale.US)
    }

    fun portOf(publicOrigin: String): Int = URI(publicOrigin).port.takeIf { it in 1..65535 } ?: 443

    fun isIpHost(host: String): Boolean = isIpv4Literal(host) || host.contains(':')

    /** Returns true only when routeId header may be attached to this exact socket origin. */
    fun canAttachRouteHeader(socketOrigin: String?, binding: StandaloneRelayBinding): Boolean {
        val normalized = socketOrigin?.let { runCatching { BridgeClient.normalizeOrigin(it) }.getOrNull() } ?: return false
        return normalized == binding.publicOrigin &&
            runCatching { URI(normalized).scheme.lowercase(Locale.US) == "wss" }.getOrDefault(false)
    }

    /** Non-loopback private LAN IPv4 ws://ip:port hint (§41.5 / §46.2). */
    fun normalizeLanHint(raw: String?): String? {
        if (raw.isNullOrEmpty() || raw != raw.trim() || '%' in raw) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!uri.scheme.equals("ws", ignoreCase = true) || uri.rawUserInfo != null) return null
        if (!uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) return null
        val port = uri.port
        if (port !in 1..65535) return null
        val host = uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.US) ?: return null
        if (!isIpv4Literal(host) || !isLanHost(host) || isLoopbackHost(host) || isWildcardHost(host)) return null
        return "ws://$host:$port"
    }

    /** Key used only to compare stored endpoint identities (default ports unified). */
    internal fun endpointComparisonKey(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
        if (scheme != "ws" && scheme != "wss") return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in setOf("", "/")) return null
        val rawHost = uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.US) ?: return null
        if (rawHost.isEmpty()) return null
        val port = if (uri.port == -1) (if (scheme == "wss") 443 else 80) else uri.port
        val formattedHost = if (rawHost.contains(':')) "[$rawHost]" else rawHost
        return "$scheme://$formattedHost:$port"
    }

    internal fun parseIpv6(input: String): ByteArray? {
        if (input.isEmpty() || '%' in input || input.contains(' ')) return null
        val doubleColons = input.split("::").size - 1
        if (doubleColons > 1) return null
        fun parsePart(part: String): List<IntArray>? {
            if (part.isEmpty()) return emptyList()
            val groups = part.split(':')
            if (groups.any { it.isEmpty() }) return null
            val out = ArrayList<IntArray>(groups.size + 1)
            groups.forEachIndexed { index, group ->
                if (group.contains('.')) {
                    if (index != groups.lastIndex || !isIpv4Literal(group)) return null
                    val octets = group.split('.').map { it.toInt() }
                    out.add(intArrayOf((octets[0] shl 8) or octets[1], (octets[2] shl 8) or octets[3]))
                } else {
                    if (group.length !in 1..4 || !group.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
                    out.add(intArrayOf(group.toInt(16)))
                }
            }
            return out
        }
        val groups: List<IntArray> = if (doubleColons == 1) {
            val parts = input.split("::")
            val left = parsePart(parts[0]) ?: return null
            val right = parsePart(parts[1]) ?: return null
            val leftWords = left.sumOf { it.size }
            val rightWords = right.sumOf { it.size }
            if (leftWords + rightWords > 7) return null
            val middle = List(8 - leftWords - rightWords) { intArrayOf(0) }
            (left + middle + right).flatMap { it.asList() }.map { intArrayOf(it) }
        } else {
            val parsed = parsePart(input) ?: return null
            if (parsed.sumOf { it.size } != 8) return null
            parsed.flatMap { it.asList() }.map { intArrayOf(it) }
        }
        val words = groups.map { it[0] }
        if (words.size != 8 || words.any { it !in 0..0xffff }) return null
        val out = ByteArray(16)
        words.forEachIndexed { i, w -> out[i * 2] = (w ushr 8).toByte(); out[i * 2 + 1] = w.toByte() }
        return out
    }

    internal fun formatIpv6(bytes: ByteArray): String {
        require(bytes.size == 16)
        val words = IntArray(8) { ((bytes[it * 2].toInt() and 0xff) shl 8) or (bytes[it * 2 + 1].toInt() and 0xff) }
        var bestStart = -1
        var bestLen = 0
        var i = 0
        while (i < 8) {
            if (words[i] == 0) {
                var j = i
                while (j < 8 && words[j] == 0) j++
                if (j - i > bestLen && j - i >= 2) { bestStart = i; bestLen = j - i }
                i = j
            } else i++
        }
        fun hexRange(from: Int, until: Int): String = (from until until).joinToString(":") { words[it].toString(16) }
        return when {
            bestStart < 0 -> hexRange(0, 8)
            bestStart == 0 && bestStart + bestLen == 8 -> "::"
            bestStart == 0 -> "::" + hexRange(bestStart + bestLen, 8)
            bestStart + bestLen == 8 -> hexRange(0, bestStart) + "::"
            else -> hexRange(0, bestStart) + "::" + hexRange(bestStart + bestLen, 8)
        }
    }

    private fun isZeroAddress(bytes: ByteArray): Boolean = bytes.all { it.toInt() == 0 }
    private fun isLoopbackIpv6(bytes: ByteArray): Boolean =
        bytes.dropLast(1).all { it.toInt() == 0 } && (bytes.last().toInt() and 0xff) == 1
    private fun invalidOrigin() = StandaloneBindingException(StandaloneFailureInfo(StandaloneErrorCode.INVALID_ORIGIN))

    private val AUTHORITY_REGEX = Regex("^(\\[[^\\]]+\\]|[^:\\[\\]]+)(?::([0-9]{1,5}))?$")
    private val DNS_LABEL = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")
}

/** Validated standalone destination. Exists only when the entire required group is present and valid. */
data class StandaloneRelayBinding(
    val relayProvider: String,
    val publicOrigin: String,
    val routeId: String,
    val relayPin: String? = null,
) {
    fun validated(): StandaloneRelayBinding {
        if (relayProvider != StandaloneRelay.PROVIDER) {
            throw StandaloneBindingException(StandaloneFailureInfo(StandaloneErrorCode.BINDING_UNSUPPORTED))
        }
        val origin = StandaloneOrigin.normalizePublicOrigin(publicOrigin)
        if (!StandaloneRelay.isValidRouteId(routeId)) {
            throw StandaloneBindingException(StandaloneFailureInfo(StandaloneErrorCode.BINDING_INCOMPLETE))
        }
        val host = StandaloneOrigin.hostOf(origin)
        if (relayPin != null) {
            if (!StandaloneOrigin.isIpHost(host)) {
                throw StandaloneBindingException(StandaloneFailureInfo(StandaloneErrorCode.PIN_NOT_ALLOWED))
            }
            if (!StandaloneRelay.isValidPin(relayPin)) {
                throw StandaloneBindingException(StandaloneFailureInfo(StandaloneErrorCode.INVALID_PIN))
            }
        }
        return StandaloneRelayBinding(StandaloneRelay.PROVIDER, origin, routeId, relayPin)
    }

    val candidateScope: String get() = "$relayProvider|$publicOrigin|$routeId"

    fun matchesDestination(other: StandaloneRelayBinding?): Boolean =
        other != null && relayProvider == other.relayProvider && publicOrigin == other.publicOrigin && routeId == other.routeId

    fun toJsonFields(): JsonObject = buildJsonObject {
        put("relayProvider", relayProvider)
        put("publicOrigin", publicOrigin)
        put("routeId", routeId)
        relayPin?.let { put("relayPin", it) }
    }
}

sealed interface StandaloneGroupInspection {
    data object Absent : StandaloneGroupInspection
    data class Valid(val binding: StandaloneRelayBinding, val lanOrigin: String? = null) : StandaloneGroupInspection
    data class Invalid(val failure: StandaloneFailureInfo) : StandaloneGroupInspection
}

sealed interface StandaloneSessionState {
    data object Disabled : StandaloneSessionState
    data class Active(val binding: StandaloneRelayBinding, val lanOrigin: String? = null) : StandaloneSessionState
    data class Blocked(val failure: StandaloneFailureInfo) : StandaloneSessionState
}

/**
 * Missing whole group => legacy Absent. Any partial/unknown/conflicting group => Invalid (never legacy fallback).
 * `origin` is allowed to hold the valid LAN hint; `relayOrigin` (when present) must equal `publicOrigin`.
 */
fun inspectStandaloneGroup(
    relayProvider: String?,
    publicOrigin: String?,
    routeId: String?,
    relayPin: String?,
    origin: String? = null,
    relayOrigin: String? = null,
): StandaloneGroupInspection {
    if (relayProvider == null && publicOrigin == null && routeId == null && relayPin == null) {
        return StandaloneGroupInspection.Absent
    }
    if (relayProvider == null || publicOrigin == null || routeId == null) {
        return StandaloneGroupInspection.Invalid(StandaloneFailureInfo(StandaloneErrorCode.BINDING_INCOMPLETE))
    }
    val binding = try {
        StandaloneRelayBinding(relayProvider, publicOrigin, routeId, relayPin).validated()
    } catch (e: StandaloneBindingException) {
        return StandaloneGroupInspection.Invalid(e.info)
    } catch (_: Exception) {
        return StandaloneGroupInspection.Invalid(StandaloneFailureInfo(StandaloneErrorCode.BINDING_INCOMPLETE))
    }
    if (relayOrigin != null && StandaloneOrigin.endpointComparisonKey(relayOrigin) != StandaloneOrigin.endpointComparisonKey(binding.publicOrigin)) {
        return StandaloneGroupInspection.Invalid(StandaloneFailureInfo(StandaloneErrorCode.BINDING_INCOMPLETE))
    }
    var lan: String? = null
    if (origin != null) {
        val originKey = StandaloneOrigin.endpointComparisonKey(origin)
        if (originKey == StandaloneOrigin.endpointComparisonKey(binding.publicOrigin)) {
            lan = null
        } else {
            lan = StandaloneOrigin.normalizeLanHint(origin)
                ?: return StandaloneGroupInspection.Invalid(StandaloneFailureInfo(StandaloneErrorCode.BINDING_INCOMPLETE))
        }
    }
    return StandaloneGroupInspection.Valid(binding, lan)
}

/** Canonical session-local candidates for standalone. Never includes an official origin. */
fun standaloneCandidates(binding: StandaloneRelayBinding, lanOrigin: String? = null): List<RouteCandidate> {
    val checked = binding.validated()
    val host = StandaloneOrigin.hostOf(checked.publicOrigin)
    val family = when {
        isIpv4Literal(host) -> AddressFamily.IPV4
        host.contains(':') -> AddressFamily.IPV6
        else -> AddressFamily.ANY
    }
    val relay = RouteCandidate(
        origin = checked.publicOrigin,
        tier = 3,
        candidateType = CandidateType.RELAY,
        addressFamily = family,
        transport = TransportKind.TCP,
        carrier = CarrierKind.WEBSOCKET,
        tcpMode = TcpMode.PASSIVE,
        candidateId = stableCandidateId(
            CandidateType.RELAY, family, TransportKind.TCP, CarrierKind.WEBSOCKET, TcpMode.PASSIVE,
            checked.publicOrigin, 3, scope = checked.candidateScope,
        ),
        source = "legacy",
        relayProvider = checked.relayProvider,
        routeId = checked.routeId,
        relayPin = checked.relayPin,
    )
    val lan = StandaloneOrigin.normalizeLanHint(lanOrigin)?.let { lanClean ->
        RouteCandidate.legacyDirect(lanClean)?.copy(
            candidateId = stableCandidateId(
                CandidateType.HOST, AddressFamily.IPV4, TransportKind.TCP, CarrierKind.WEBSOCKET, TcpMode.PASSIVE,
                lanClean, 0, scope = checked.candidateScope,
            ),
            relayProvider = checked.relayProvider,
            routeId = null,
            relayPin = null,
        )
    }
    return listOfNotNull(lan, relay)
}