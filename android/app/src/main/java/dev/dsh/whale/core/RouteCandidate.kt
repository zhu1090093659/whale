package dev.dsh.whale.core

import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class CandidateType(val wire: String) {
    HOST("host"),
    SERVER_REFLEXIVE("server-reflexive"),
    RELAY("relay"),
    ;

    companion object {
        fun fromWire(value: String?): CandidateType? = entries.firstOrNull { it.wire == value }
    }
}

enum class AddressFamily(val wire: String) {
    IPV4("ipv4"),
    IPV6("ipv6"),
    ANY("any"),
    ;

    companion object {
        fun fromWire(value: String?): AddressFamily? = entries.firstOrNull { it.wire == value }
    }
}

enum class TransportKind(val wire: String) {
    TCP("tcp"),
    UDP("udp"),
    ;

    companion object {
        fun fromWire(value: String?): TransportKind? = entries.firstOrNull { it.wire == value }
    }
}

enum class CarrierKind(val wire: String) {
    WEBSOCKET("websocket"),
    QUIC("quic"),
    ;

    companion object {
        fun fromWire(value: String?): CarrierKind? = entries.firstOrNull { it.wire == value }
    }
}

enum class TcpMode(val wire: String) {
    PASSIVE("passive"),
    SIMULTANEOUS_OPEN("simultaneous-open"),
    ;

    companion object {
        fun fromWire(value: String?): TcpMode? = entries.firstOrNull { it.wire == value }
    }
}

data class RouteCandidate(
    val origin: String,
    val tier: Int,
    val candidateType: CandidateType = CandidateType.HOST,
    val addressFamily: AddressFamily = AddressFamily.IPV4,
    val transport: TransportKind = TransportKind.TCP,
    val carrier: CarrierKind = CarrierKind.WEBSOCKET,
    val tcpMode: TcpMode? = TcpMode.PASSIVE,
    val candidateId: String = stableCandidateId(candidateType, addressFamily, transport, carrier, tcpMode, origin, tier),
    val expiresAt: Long? = null,
    val priority: Int = 0,
    val rttMillis: Long? = null,
    val hostIdentity: String? = null,
    val bootId: String? = null,
    val bundleGeneration: Long = 0L,
    val source: String = "structured",
    /** Session-local standalone binding markers; never read from network route bundles. */
    val relayProvider: String? = null,
    val routeId: String? = null,
    val relayPin: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("candidateId", candidateId)
        put("candidateType", candidateType.wire)
        put("addressFamily", addressFamily.wire)
        put("transport", transport.wire)
        put("carrier", carrier.wire)
        if (tcpMode != null) put("tcpMode", tcpMode.wire)
        put("tier", tier)
        put("origin", origin)
        expiresAt?.let { put("expiresAt", it) }
    }

    companion object {
        fun fromJson(obj: JsonObject): RouteCandidate? {
            val candidateId = obj.string("candidateId")?.takeIf { CANDIDATE_ID_REGEX.matches(it) } ?: return null
            val type = CandidateType.fromWire(obj.string("candidateType")) ?: return null
            val family = AddressFamily.fromWire(obj.string("addressFamily")) ?: return null
            val transport = TransportKind.fromWire(obj.string("transport")) ?: return null
            val carrier = CarrierKind.fromWire(obj.string("carrier")) ?: return null
            val tcpMode: TcpMode? = when (transport) {
                TransportKind.TCP -> TcpMode.fromWire(obj.string("tcpMode")) ?: return null
                TransportKind.UDP -> {
                    val rawMode = obj["tcpMode"]
                    if (rawMode != null && rawMode !is JsonNull) return null
                    null
                }
            }
            if (!validCombination(type, transport, carrier, tcpMode)) return null
            val declaredTier = obj.int("tier") ?: return null
            val parsedOrigin = parseStrictOrigin(obj.string("origin") ?: return null, family) ?: return null
            val recomputed = canonicalTier(type, transport, carrier, tcpMode, parsedOrigin.scheme, parsedOrigin.host)
                ?: return null
            if (declaredTier != recomputed) return null
            val rawExpiry = obj["expiresAt"]
            val expiresAt: Long? = when {
                rawExpiry == null || rawExpiry is JsonNull -> null
                else -> obj.long("expiresAt")?.takeIf { it > 0L } ?: return null
            }
            return RouteCandidate(
                origin = parsedOrigin.normalized,
                tier = declaredTier,
                candidateType = type,
                addressFamily = family,
                transport = transport,
                carrier = carrier,
                tcpMode = tcpMode,
                candidateId = candidateId,
                expiresAt = expiresAt,
            )
        }

        fun fromBundle(obj: JsonObject, nowMs: Long): List<RouteCandidate>? {
            val version = obj.int("version") ?: return null
            if (version != 1) return null
            val hostIdentity = obj.string("hostIdentity")?.takeIf { it.isNotEmpty() } ?: return null
            val bootId = obj.string("bootId")?.takeIf { it.isNotEmpty() } ?: return null
            val generation = obj.long("generation")?.takeIf { it >= 1L } ?: return null
            val expiresAt = obj.long("expiresAt") ?: return null
            val issuedAt = obj.long("issuedAt")
            if (issuedAt == null || issuedAt > nowMs + 30_000L || issuedAt > expiresAt || expiresAt - issuedAt > 120_000L) return null
            if (nowMs >= expiresAt) return null
            val rawCandidates = obj.array("candidates")?.takeIf { it.size <= 32 } ?: return null
            val parsed = rawCandidates.mapNotNull { element ->
                val candidateObj = element as? JsonObject ?: return@mapNotNull null
                val candidate = RouteCandidate.fromJson(candidateObj) ?: return@mapNotNull null
                val effectiveExpiry = listOfNotNull(candidate.expiresAt, expiresAt).minOrNull()
                candidate.copy(
                    expiresAt = effectiveExpiry,
                    hostIdentity = hostIdentity,
                    bootId = bootId,
                    bundleGeneration = generation,
                    source = "structured",
                )
            }
            return RouteSelection.deduplicate(parsed)
        }

        fun legacyDirect(origin: String): RouteCandidate? = fromLegacy(origin, forcedRelay = false)

        fun legacyRelay(origin: String): RouteCandidate? = fromLegacy(origin, forcedRelay = true)

        fun legacyAuto(origin: String): RouteCandidate? = fromLegacy(origin, forcedRelay = null)

        private fun fromLegacy(raw: String, forcedRelay: Boolean?): RouteCandidate? {
            val normalized = runCatching { BridgeClient.normalizeOrigin(raw) }.getOrNull() ?: return null
            val uri = URI.create(normalized)
            val scheme = uri.scheme.lowercase()
            val host = uri.host.removePrefix("[").removeSuffix("]")
            val lowerHost = host.lowercase()
            val isRelayHost = RelaySuffixes.isOfficialRelayHost(lowerHost)
            val family = when {
                isIpv4Literal(host) -> AddressFamily.IPV4
                host.contains(':') -> AddressFamily.IPV6
                else -> AddressFamily.ANY
            }
            if (forcedRelay ?: isRelayHost) {
                val tier = canonicalTier(CandidateType.RELAY, TransportKind.TCP, CarrierKind.WEBSOCKET, TcpMode.PASSIVE, scheme, host)
                    ?: return null
                return RouteCandidate(
                    origin = normalized,
                    tier = tier,
                    candidateType = CandidateType.RELAY,
                    addressFamily = family,
                    transport = TransportKind.TCP,
                    carrier = CarrierKind.WEBSOCKET,
                    tcpMode = TcpMode.PASSIVE,
                    source = "legacy",
                )
            }
            val tier = canonicalTier(CandidateType.HOST, TransportKind.TCP, CarrierKind.WEBSOCKET, TcpMode.PASSIVE, scheme, host)
                ?: return null
            return RouteCandidate(
                origin = normalized,
                tier = tier,
                candidateType = CandidateType.HOST,
                addressFamily = family,
                transport = TransportKind.TCP,
                carrier = CarrierKind.WEBSOCKET,
                tcpMode = TcpMode.PASSIVE,
                source = "legacy",
            )
        }
    }
}

private val CANDIDATE_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

private data class ParsedOrigin(val normalized: String, val scheme: String, val host: String)

private fun parseStrictOrigin(raw: String, family: AddressFamily): ParsedOrigin? {
    if (raw.isEmpty() || raw != raw.trim()) return null
    val uri = runCatching { URI.create(raw) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "ws" && scheme != "wss") return null
    if (uri.userInfo != null || !uri.rawPath.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null) return null
    val port = uri.port
    if (port !in 1..65535) return null
    val rawHost = uri.host ?: return null
    val host = rawHost.removePrefix("[").removeSuffix("]")
    if (isWildcardHost(host) || !matchesFamily(host, family)) return null
    val authorityHost = if (host.contains(':')) "[$host]" else host.lowercase()
    val normalized = "$scheme://$authorityHost:$port"
    val verified = runCatching { URI.create(normalized) }.getOrNull() ?: return null
    if (verified.port != port || verified.host == null) return null
    return ParsedOrigin(normalized, scheme, host.lowercase())
}

fun matchesFamily(host: String, family: AddressFamily): Boolean = when (family) {
    AddressFamily.IPV4 -> isIpv4Literal(host)
    AddressFamily.IPV6 -> host.contains(':') && host.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' }
    AddressFamily.ANY -> !isIpv4Literal(host) && !host.contains(':') && host.isNotEmpty() &&
        host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }
}

fun isIpv4Literal(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        part.isNotEmpty() && part.all { it.isDigit() } && (part.length == 1 || part[0] != '0') && part.toIntOrNull() in 0..255
    }
}

fun isWildcardHost(host: String): Boolean {
    val bare = host.removePrefix("[").removeSuffix("]")
    return bare == "0.0.0.0" || bare == "::"
}

fun isLoopbackHost(host: String): Boolean {
    val bare = host.removePrefix("[").removeSuffix("]").lowercase()
    return bare == "localhost" || bare == "::1" || (isIpv4Literal(bare) && bare.split('.')[0].toInt() == 127)
}

fun isLanHost(host: String): Boolean {
    val bare = host.removePrefix("[").removeSuffix("]").lowercase()
    if (isIpv4Literal(bare)) {
        val octets = bare.split('.').map { it.toInt() }
        return octets[0] == 10 || octets[0] == 127 ||
            (octets[0] == 169 && octets[1] == 254) ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
    }
    if (bare.contains(':')) {
        val firstGroup = bare.substringBefore(':').toIntOrNull(16) ?: 0
        return (firstGroup and 0xfe00 == 0xfc00) || (firstGroup and 0xffc0 == 0xfe80)
    }
    return bare.endsWith(".local") || bare == "localhost"
}

fun validCombination(
    type: CandidateType,
    transport: TransportKind,
    carrier: CarrierKind,
    tcpMode: TcpMode?,
): Boolean = when {
    transport == TransportKind.TCP && carrier != CarrierKind.WEBSOCKET -> false
    transport == TransportKind.UDP && carrier != CarrierKind.QUIC -> false
    transport == TransportKind.TCP && tcpMode == null -> false
    transport == TransportKind.UDP && tcpMode != null -> false
    type == CandidateType.RELAY && (transport != TransportKind.TCP || carrier != CarrierKind.WEBSOCKET || tcpMode != TcpMode.PASSIVE) -> false
    else -> true
}

fun canonicalTier(
    candidateType: CandidateType,
    transport: TransportKind,
    carrier: CarrierKind,
    tcpMode: TcpMode?,
    scheme: String,
    host: String,
): Int? {
    if (isWildcardHost(host)) return null
    if (!validCombination(candidateType, transport, carrier, tcpMode)) return null
    val normalizedScheme = scheme.lowercase()
    if (normalizedScheme != "ws" && normalizedScheme != "wss") return null
    val loopback = isLoopbackHost(host)
    val lan = isLanHost(host) || loopback
    if (candidateType == CandidateType.RELAY) {
        if (normalizedScheme != "wss" && !(normalizedScheme == "ws" && loopback)) return null
        return if (lan && !loopback) null else 3
    }
    if (transport == TransportKind.UDP) {
        return if (!lan) 2 else null
    }
    if (lan) return 0
    return if (normalizedScheme == "wss") 1 else null
}

object RelaySuffixes {
    val suffixes = listOf(".relay.chatwithai.icu", ".dsh-market.com")
    fun isOfficialRelayHost(host: String): Boolean {
        val name = host.lowercase().trimEnd('.')
        return suffixes.any { name == it.drop(1) || name.endsWith(it) }
    }

    fun isOfficialOrigin(origin: String?): Boolean {
        if (origin.isNullOrBlank()) return false
        val normalized = runCatching { BridgeClient.normalizeOrigin(origin) }.getOrNull() ?: return false
        return isOfficialRelayHost(URI.create(normalized).host)
    }
}

fun stableCandidateId(
    candidateType: CandidateType,
    addressFamily: AddressFamily,
    transport: TransportKind,
    carrier: CarrierKind,
    tcpMode: TcpMode?,
    origin: String,
    tier: Int,
    scope: String = "",
): String {
    val uri = URI.create(origin)
    val scheme = uri.scheme.lowercase()
    val host = uri.host.removePrefix("[").removeSuffix("]").lowercase()
    val port = if (uri.port != -1) uri.port else if (scheme == "wss") 443 else 80
    val formattedHost = if (host.contains(':')) "[$host]" else host
    val baseTuple = listOf(
            JsonPrimitive(candidateType.wire),
            JsonPrimitive(addressFamily.wire),
            JsonPrimitive(transport.wire),
            JsonPrimitive(carrier.wire),
            JsonPrimitive(tcpMode?.wire.orEmpty()),
            JsonPrimitive("$scheme://$formattedHost"),
            JsonPrimitive(port),
            JsonPrimitive(tier),
        )
    val tuple = JsonArray(if (scope.isEmpty()) baseTuple else baseTuple + JsonPrimitive(scope))
    val digest = MessageDigest.getInstance("SHA-256").digest(tuple.toString().toByteArray(StandardCharsets.UTF_8))
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest).take(22)
}
