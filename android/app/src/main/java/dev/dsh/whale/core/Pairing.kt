package dev.dsh.whale.core

import java.net.URI
import java.net.URLDecoder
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
) {
    val directOrigins: List<String>
        get() = candidates.filter { it.tier < 3 && !RelaySuffixes.isOfficialOrigin(it.origin) }.map { it.origin }

    companion object {}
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
            origin = parsed.origin,
        )
        log.write("PAIR", "pair.finish ok deviceId=${outcome.deviceId} signer=${outcome.signerKind.wireName}")
        return outcome
    }
}

fun BootstrapToken.Companion.parse(raw: String): BootstrapToken? {
    val text = raw.trim()
    if (text.isEmpty()) return null
    try {
        val obj = WireJson.parseToJsonElement(text) as? kotlinx.serialization.json.JsonObject
        val token = obj?.string("token")?.takeIf { it.isNotEmpty() }
        if (obj != null && token != null) {
            val dial = obj.string("url")?.let(::originOf)
            val relay = obj.string("origin")?.let(::originOf)
            val usableDial = dial?.takeUnless { isLoopbackOrigin(it) }
            val structured = obj.array("candidates")?.mapNotNull { element ->
                (element as? kotlinx.serialization.json.JsonObject)?.let(RouteCandidate::fromJson)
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
                return null
            }
            val fallback = relay ?: ordered.firstOrNull { it.tier == 3 || RelaySuffixes.isOfficialOrigin(it.origin) }?.origin
            return BootstrapToken(token, preferred, fallback, ordered, keyPair.first, keyPair.second)
        }
    } catch (_: Exception) {
        // A hand-entered token or URL is not JSON.
    }
    val uri = runCatching { URI.create(text) }.getOrNull()
    val scheme = uri?.scheme?.lowercase()
    if (scheme != null && scheme in setOf("ws", "wss", "http", "https")) {
        fun parseParams(raw: String?): Map<String, String> = raw.orEmpty().split("&").mapNotNull {
            val pieces = it.split("=", limit = 2)
            if (pieces.size != 2) return@mapNotNull null
            val key = runCatching { URLDecoder.decode(pieces[0], "UTF-8") }.getOrNull()
            val value = runCatching { URLDecoder.decode(pieces[1], "UTF-8") }.getOrNull()
            if (key != null && value != null) key to value else null
        }.toMap()
        val query = parseParams(uri.rawQuery)
        val fragment = parseParams(uri.rawFragment)
        val token = query["token"]?.takeIf { it.isNotEmpty() }
            ?: fragment["token"]?.takeIf { it.isNotEmpty() }
            ?: return null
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
                return BootstrapToken(token, direct.origin, relay.origin, listOf(direct, relay))
            }
            // Without a LAN hint a custom relay has no recognizable DNS suffix. Keep the public
            // QR entry as the fallback, not as an already established peer-to-peer connection.
            if (relay != null && uri.rawPath == ProtocolV1.WS_PATH && uri.rawQuery == null &&
                !RelaySuffixes.isOfficialOrigin(origin)) {
                return BootstrapToken(token, relay.origin, relay.origin, listOf(relay))
            }
        }
        return BootstrapToken(token, origin, candidates = listOfNotNull(origin?.let(RouteCandidate::legacyAuto)))
    }
    if (text.any(Char::isWhitespace)) return null
    return BootstrapToken(text)
}

private fun originOf(text: String): String? = runCatching { BridgeClient.normalizeOrigin(text) }.getOrNull()
private fun isLoopbackOrigin(origin: String): Boolean = runCatching {
    URI.create(origin).host?.removePrefix("[")?.removeSuffix("]")?.lowercase() in setOf("localhost", "127.0.0.1", "::1")
}.getOrDefault(false)
