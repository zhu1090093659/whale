package dev.dsh.whale.security

import java.net.URI
import java.util.Locale

/** Pure pin-record lookup/matching shared by CredentialStore and JVM tests. Never cross-matches hosts on shared origins. */
object HostPinLookup {

    fun normalizeOriginOrNull(origin: String?): String? {
        if (origin.isNullOrBlank()) return null
        return runCatching {
            val uri = URI(origin.trim())
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return null
            val host = uri.host?.lowercase(Locale.US) ?: return null
            if (scheme !in setOf("ws", "wss")) return null
            URI(scheme, null, host, uri.port, null, null, null).toString()
        }.getOrNull()
    }

    fun sameOfficialRelayHost(one: String, other: String): Boolean {
        val left = relayHostId(one) ?: return false
        val right = relayHostId(other) ?: return false
        return left == right
    }

    fun find(
        records: Map<String, PinnedHostSecurity>,
        origin: String?,
        deviceId: String?,
        hostIdentity: String?,
    ): Map.Entry<String, PinnedHostSecurity>? {
        val cleanDevice = deviceId?.takeIf { it.isNotBlank() && it != "unknown" }
        val normalizedOrigin = normalizeOriginOrNull(origin)
        var best: Map.Entry<String, PinnedHostSecurity>? = null
        var bestScore = 0
        for (entry in records.entries) {
            val candidate = entry.value
            val score: Int = when {
                hostIdentity != null && candidate.hostIdentity == hostIdentity -> {
                    var s = 8
                    if (cleanDevice != null && candidate.deviceId == cleanDevice) s += 2
                    if (originMatchesExact(candidate.origin, normalizedOrigin)) s += 1
                    s
                }
                hostIdentity != null -> {
                    // Known target host identity but this record is a different (or unbound) host.
                    continue
                }
                cleanDevice != null -> {
                    if (candidate.deviceId == cleanDevice) 5 else continue
                }
                else -> {
                    // Query carries neither host identity nor a specific device id: only origin-only pins
                    // may match by origin. Never borrow another paired device's pin on a shared origin.
                    if (candidate.hostIdentity != null || candidate.deviceId != null) continue
                    if (originMatchesAlias(candidate.origin, normalizedOrigin)) 1 else continue
                }
            }
            if (score < bestScore || score == 0) continue
            if (score > bestScore) {
                bestScore = score
                best = entry
            }
        }
        return best
    }

    fun pinMatches(pin: PinnedHostSecurity, origin: String?, deviceId: String?, hostIdentity: String?): Boolean {
        val cleanDevice = deviceId?.takeIf { it.isNotBlank() && it != "unknown" }
        if (hostIdentity != null && pin.hostIdentity != null && pin.hostIdentity != hostIdentity) return false
        if (cleanDevice != null && pin.deviceId != null && pin.deviceId != cleanDevice) return false
        if (hostIdentity != null && pin.hostIdentity != null && pin.hostIdentity == hostIdentity) return true
        if (pin.deviceId != null && cleanDevice != null && pin.deviceId == cleanDevice) return true
        return pin.hostIdentity == null && pin.deviceId == null &&
            originMatchesExact(pin.origin, normalizeOriginOrNull(origin))
    }

    private fun originMatchesExact(left: String?, right: String?): Boolean =
        left != null && right != null && normalizeOriginOrNull(left) == right

    private fun originMatchesAlias(left: String?, right: String?): Boolean {
        if (left == null || right == null) return false
        val normalizedLeft = normalizeOriginOrNull(left) ?: return false
        return normalizedLeft == right || sameOfficialRelayHost(normalizedLeft, right)
    }

    private fun relayHostId(origin: String): String? {
        val host = runCatching { URI.create(origin).host?.lowercase(Locale.US) }.getOrNull() ?: return null
        val suffix = listOf(".relay.chatwithai.icu", ".dsh-market.com").firstOrNull { host.endsWith(it) } ?: return null
        val id = host.dropLast(suffix.length)
        return id.takeIf { it.length == 16 && it.all { ch -> ch in 'a'..'z' || ch in '0'..'9' } }
    }
}