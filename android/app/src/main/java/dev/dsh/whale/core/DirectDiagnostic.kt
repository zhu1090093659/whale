package dev.dsh.whale.core

import java.net.InetAddress
import java.net.InetSocketAddress

enum class DirectStatusCode(val wire: String) {
    UDP_ACTIVE("udp-active"),
    PROBING("probing"),
    CAPABILITY_MISSING("capability-missing"),
    HOST_POLICY_OFF("host-policy-off"),
    HOST_POLICY_LAN_ONLY("host-policy-lan-only"),
    BACKGROUND_PAUSED("background-paused"),
    LOW_POWER_PAUSED("low-power-paused"),
    ROUTE_MODE_RESTRICTED("route-mode-restricted"),
    NO_SIGNALING_PATH("no-signaling-path"),
    NO_LAN_CANDIDATE("no-lan-candidate"),
    NO_PUBLIC_IPV6("no-public-ipv6"),
    STUN_DNS_FAILED("stun-dns-failed"),
    STUN_TIMEOUT("stun-timeout"),
    STUN_UNROUTABLE("stun-unroutable"),
    SYMMETRIC_NAT_BACKOFF("symmetric-nat-backoff"),
    EXCHANGE_FAILED("exchange-failed"),
    UDP_SEND_FAILED("udp-send-failed"),
    PROBE_TIMEOUT("probe-timeout"),
    AUTH_REJECTED("auth-rejected"),
    MAPPING_EXPIRED("mapping-expired"),
    UDP_CONGESTED("udp-congested"),
}

enum class NatMappingBehavior(val wire: String) {
    UNKNOWN("unknown"),
    SINGLE_SAMPLE("single-sample"),
    CONE("cone"),
    LINEAR_SYMMETRIC("linear-symmetric"),
    RANDOM_SYMMETRIC("random-symmetric"),
}

data class DirectDiagnostic(
    val code: DirectStatusCode,
    val natBehavior: NatMappingBehavior = NatMappingBehavior.UNKNOWN,
) {
    // Strictly redacted: never include IP, port, tokens or certificates.
    fun logLine(): String = "direct: code=${code.wire} nat=${natBehavior.wire}"
}

data class StunEndpoint(val host: String, val port: Int = 3478)

private val STUN_TOKEN_SPLIT = Regex("[,\\s]+")
private val STUN_HOST_PATTERN = Regex("^[A-Za-z0-9.-]+$")

fun parseCustomStunServers(raw: String, allowLoopback: Boolean = false): List<StunEndpoint> {
    if (raw.isBlank()) return emptyList()
    val result = ArrayList<StunEndpoint>(6)
    val seen = HashSet<String>()
    for (token in raw.trim().split(STUN_TOKEN_SPLIT)) {
        if (token.isEmpty()) continue
        if ("://" in token || '/' in token || '@' in token || '?' in token || '#' in token || ' ' in token) continue
        val host: String
        val port: Int
        val lastColon = token.lastIndexOf(':')
        if (lastColon >= 0) {
            if (token.indexOf(':') != lastColon) continue
            host = token.substring(0, lastColon).trim().lowercase()
            val portStr = token.substring(lastColon + 1).trim()
            port = portStr.toIntOrNull()?.takeIf { it in 1..65535 && it.toString() == portStr } ?: continue
        } else {
            host = token.trim().lowercase()
            port = 3478
        }
        if (host.isEmpty() || host.length > 253 || !STUN_HOST_PATTERN.matches(host)) continue
        if (host.startsWith('.') || host.endsWith('.') || ".." in host) continue
        if (!allowLoopback && isLoopbackHost(host)) continue
        val key = "$host:$port"
        if (seen.add(key)) {
            result.add(StunEndpoint(host, port))
            if (result.size >= 6) break
        }
    }
    return result
}

internal data class NatClassification(
    val endpoint: InetSocketAddress?,
    val behavior: NatMappingBehavior,
)

internal fun classifyNatMapping(samples: List<InetSocketAddress>): NatClassification {
    if (samples.isEmpty()) return NatClassification(null, NatMappingBehavior.UNKNOWN)
    if (samples.size == 1) return NatClassification(samples[0], NatMappingBehavior.SINGLE_SAMPLE)
    val first = samples[0]
    val second = samples[1]
    if (first.address == second.address && first.port == second.port) {
        return NatClassification(first, NatMappingBehavior.CONE)
    }
    if (first.address == second.address && first.port != second.port) {
        val delta = second.port - first.port
        val predicted = second.port + delta
        if (delta in -4..4 && delta != 0 && predicted in 1024..65535) {
            return NatClassification(InetSocketAddress(second.address, predicted), NatMappingBehavior.LINEAR_SYMMETRIC)
        }
    }
    return NatClassification(null, NatMappingBehavior.RANDOM_SYMMETRIC)
}

internal class StunDnsCache(
    private val ttlMs: Long = 300_000L,
    private val maxEntries: Int = 32,
) {
    private data class CacheKey(val networkGeneration: Long, val host: String)
    private data class CacheEntry(val address: InetAddress, val cachedAtMs: Long)

    private val entries = LinkedHashMap<CacheKey, CacheEntry>(16, 0.75f, true)

    @Synchronized
    fun get(networkGeneration: Long, host: String, nowMs: Long): InetAddress? {
        val key = CacheKey(networkGeneration, host.lowercase())
        val entry = entries[key] ?: return null
        if (nowMs < entry.cachedAtMs || nowMs - entry.cachedAtMs > ttlMs) {
            entries.remove(key)
            return null
        }
        return entry.address
    }

    @Synchronized
    fun put(networkGeneration: Long, host: String, address: InetAddress, nowMs: Long) {
        val key = CacheKey(networkGeneration, host.lowercase())
        entries.entries.removeAll { it.key.networkGeneration != networkGeneration || nowMs - it.value.cachedAtMs > ttlMs }
        entries[key] = CacheEntry(address, nowMs)
        while (entries.size > maxEntries) {
            val eldest = entries.entries.iterator()
            if (eldest.hasNext()) {
                eldest.next()
                eldest.remove()
            } else break
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }
}
