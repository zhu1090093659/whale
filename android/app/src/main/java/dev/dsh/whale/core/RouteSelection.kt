package dev.dsh.whale.core

import java.net.URI

enum class SkipReason {
    PINNED_OVERRIDE,
    EXPIRED,
    INVALID_CANDIDATE,
    CAPABILITY_NOT_INTERSECTED,
    UNIMPLEMENTED_TRANSPORT,
    LOOPBACK_NOT_ALLOWED,
    LAN_NOT_ELIGIBLE,
    CREDENTIAL_FAILED,
    BACKOFF_ACTIVE,
}

data class SkippedCandidate(val candidateId: String, val reason: SkipReason)

data class SelectionResult(
    val orderedEligible: List<RouteCandidate>,
    val skipped: List<SkippedCandidate>,
)

object RouteSelection {
    private const val TRANSPORT_P2P_CAPABILITY = "transport.p2p.v1"

    fun legacyCandidates(
        directOrigins: List<String>,
        relayOrigin: String?,
        fallbackOrigin: String?,
    ): List<RouteCandidate> {
        // A self-hosted relay has no known DNS suffix. Do not race the same endpoint as both
        // a direct host and a relay: the endpoint key includes its candidate type.
        val relay = relayOrigin?.let(RouteCandidate::legacyRelay)
        val direct = (directOrigins + listOfNotNull(fallbackOrigin)).mapNotNull(RouteCandidate::legacyAuto)
            .filterNot { it.origin == relay?.origin }
        return deduplicate(direct + listOfNotNull(relay))
    }

    fun deduplicate(candidates: List<RouteCandidate>): List<RouteCandidate> {
        val grouped = candidates.groupBy(::endpointKey)
        val resolved = grouped.values.flatMap { group ->
            val signatures = group.map(::conflictSignature).toSet()
            if (signatures.size > 1) {
                emptyList()
            } else {
                val chosen = group.sortedWith(
                    compareBy<RouteCandidate> {
                        when (it.source) {
                            "structured" -> 0
                            "inband" -> 1
                            else -> 2
                        }
                    }.thenByDescending { it.bundleGeneration }
                        .thenByDescending { it.expiresAt ?: Long.MIN_VALUE }
                        .thenBy { it.candidateId },
                ).first()
                listOf(chosen)
            }
        }
        return resolved.distinctBy { it.candidateId }
    }

    fun select(
        nowMs: Long,
        localCapabilities: Set<String>,
        peerCapabilities: Set<String>? = null,
        candidates: List<RouteCandidate>,
        activeCandidateId: String? = null,
        preferredSameTierCandidateId: String? = null,
        pinnedOverrideOrigin: String? = null,
        lanContextAvailable: Boolean = true,
        allowLoopback: Boolean = false,
        credentialFailedIds: Set<String> = emptySet(),
        backoffUntilMs: Map<String, Long> = emptyMap(),
    ): SelectionResult {
        val deduped = deduplicate(candidates)
        if (!pinnedOverrideOrigin.isNullOrBlank()) {
            val pinned = runCatching { BridgeClient.normalizeOrigin(pinnedOverrideOrigin) }.getOrNull()
                ?.let(RouteCandidate::legacyAuto)
            val skipped = deduped.filter { it.candidateId != pinned?.candidateId }
                .map { SkippedCandidate(it.candidateId, SkipReason.PINNED_OVERRIDE) }
            return SelectionResult(if (pinned != null) listOf(pinned) else emptyList(), skipped)
        }
        val eligible = mutableListOf<RouteCandidate>()
        val skipped = mutableListOf<SkippedCandidate>()
        for (candidate in deduped) {
            val reason = skipReason(
                candidate, nowMs, localCapabilities, peerCapabilities, activeCandidateId,
                lanContextAvailable, allowLoopback, credentialFailedIds, backoffUntilMs,
            )
            if (reason == null) eligible.add(candidate) else skipped.add(SkippedCandidate(candidate.candidateId, reason))
        }
        val comparator = compareBy<RouteCandidate> { it.tier }
            .thenBy { it.priority }
            .thenBy { if (it.candidateId == activeCandidateId) 0 else 1 }
            .thenBy { if (it.candidateId == preferredSameTierCandidateId) 0 else 1 }
            .thenBy { it.rttMillis ?: Long.MAX_VALUE }
            .thenBy { it.candidateId }
        return SelectionResult(eligible.sortedWith(comparator), skipped)
    }

    private fun skipReason(
        candidate: RouteCandidate,
        nowMs: Long,
        localCapabilities: Set<String>,
        peerCapabilities: Set<String>?,
        activeCandidateId: String?,
        lanContextAvailable: Boolean,
        allowLoopback: Boolean,
        credentialFailedIds: Set<String>,
        backoffUntilMs: Map<String, Long>,
    ): SkipReason? {
        if (candidate.expiresAt != null && nowMs >= candidate.expiresAt) return SkipReason.EXPIRED
        val uri = runCatching { URI.create(candidate.origin) }.getOrNull() ?: return SkipReason.INVALID_CANDIDATE
        val scheme = uri.scheme?.lowercase() ?: return SkipReason.INVALID_CANDIDATE
        val host = uri.host?.removePrefix("[")?.removeSuffix("]") ?: return SkipReason.INVALID_CANDIDATE
        if (scheme != "ws" && scheme != "wss") return SkipReason.INVALID_CANDIDATE
        if (!validCombination(candidate.candidateType, candidate.transport, candidate.carrier, candidate.tcpMode)) {
            return SkipReason.INVALID_CANDIDATE
        }
        val recomputed = canonicalTier(
            candidate.candidateType, candidate.transport, candidate.carrier, candidate.tcpMode, scheme, host,
        ) ?: return SkipReason.INVALID_CANDIDATE
        if (recomputed != candidate.tier || candidate.tier !in 0..3) return SkipReason.INVALID_CANDIDATE
        if (candidate.carrier == CarrierKind.QUIC || candidate.transport == TransportKind.UDP ||
            candidate.tcpMode == TcpMode.SIMULTANEOUS_OPEN || candidate.candidateType == CandidateType.SERVER_REFLEXIVE
        ) {
            return SkipReason.UNIMPLEMENTED_TRANSPORT
        }
        if (candidate.source != "legacy") {
            if (TRANSPORT_P2P_CAPABILITY !in localCapabilities) return SkipReason.CAPABILITY_NOT_INTERSECTED
            if (peerCapabilities != null && TRANSPORT_P2P_CAPABILITY !in peerCapabilities) {
                return SkipReason.CAPABILITY_NOT_INTERSECTED
            }
            if (isLoopbackHost(host) && !allowLoopback) return SkipReason.LOOPBACK_NOT_ALLOWED
        }
        if (candidate.tier == 0 && !lanContextAvailable && !isLoopbackHost(host)) return SkipReason.LAN_NOT_ELIGIBLE
        if (candidate.candidateId in credentialFailedIds) return SkipReason.CREDENTIAL_FAILED
        val backoff = backoffUntilMs[candidate.candidateId]
        if (backoff != null && backoff > nowMs && candidate.candidateId != activeCandidateId) return SkipReason.BACKOFF_ACTIVE
        return null
    }

    private fun endpointKey(candidate: RouteCandidate): String {
        val uri = runCatching { URI.create(candidate.origin) }.getOrNull()
        val scheme = uri?.scheme?.lowercase() ?: "invalid"
        val host = uri?.host?.removePrefix("[")?.removeSuffix("]")?.lowercase() ?: candidate.origin.lowercase()
        val port = uri?.port?.takeIf { it > 0 } ?: if (scheme == "wss") 443 else 80
        val formattedHost = if (host.contains(':')) "[$host]" else host
        return "$scheme://$formattedHost:$port|${candidate.transport.wire}|${candidate.carrier.wire}|${candidate.candidateType.wire}|${candidate.relayProvider.orEmpty()}|${candidate.routeId.orEmpty()}"
    }

    private fun conflictSignature(candidate: RouteCandidate): String = listOf(
        candidate.candidateType.wire,
        candidate.addressFamily.wire,
        candidate.transport.wire,
        candidate.carrier.wire,
        candidate.tcpMode?.wire.orEmpty(),
        candidate.tier.toString(),
        endpointKey(candidate),
        candidate.relayProvider.orEmpty(),
        candidate.routeId.orEmpty(),
    ).joinToString("|")
}
