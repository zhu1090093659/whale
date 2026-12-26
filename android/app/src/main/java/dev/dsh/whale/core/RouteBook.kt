package dev.dsh.whale.core

import java.net.URI
import kotlin.math.round
import kotlin.random.Random

const val RECENT_SUCCESS_TTL_MS: Long = 24L * 60L * 60L * 1000L
const val RECENT_SUCCESS_MAX_PER_HOST: Int = 64
const val RECENT_SUCCESS_MAX_ACTIVE: Int = 8
const val RECENT_SUCCESS_FAILURE_THRESHOLD: Int = 3

data class RecentSuccessKey(
    val hostKey: String,
    val networkContextKey: String,
    val canonicalOrigin: String,
)

data class RecentSuccessEntry(
    val key: RecentSuccessKey,
    val candidateId: String,
    val lastSuccessAtMs: Long,
    val lastRttMs: Long,
    val hostIdentity: String?,
)

data class RouteSuccessEvidence(
    val helloOk: Boolean,
    val authPaired: Boolean,
    val identityMatched: Boolean = true,
    val secureSessionRequired: Boolean = false,
    val secureSessionActive: Boolean = false,
) {
    val isVerifiedPairedSuccess: Boolean
        get() = helloOk && authPaired && identityMatched && (!secureSessionRequired || secureSessionActive)
}

data class CandidateHealth(
    val candidateId: String,
    val consecutiveAddressFailures: Int = 0,
    val rttEwmaMs: Double? = null,
    val lastSuccessMonotonicMs: Long? = null,
    val backoffUntilMs: Long = 0L,
    val lastFailureNetworkGeneration: Long = 0L,
    val probeNetworkGeneration: Long? = null,
)

internal fun canonicalOriginKey(origin: String): String? {
    val uri = runCatching { URI.create(origin) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "ws" && scheme != "wss") return null
    if (uri.userInfo != null || !uri.rawQuery.isNullOrEmpty() || uri.rawFragment != null) return null
    val rawHost = uri.host?.removePrefix("[")?.removeSuffix("]")?.lowercase() ?: return null
    val port = if (uri.port in 1..65535) uri.port else if (scheme == "wss") 443 else 80
    val formattedHost = if (rawHost.contains(':')) "[$rawHost]" else rawHost
    return "$scheme://$formattedHost:$port"
}

class RouteBook(
    private val backoffBaseMs: Long = 1_000L,
    private val backoffMaxMs: Long = 30_000L,
    private val jitter: (Long) -> Long = { base ->
        (base * (0.8 + 0.4 * Random.nextDouble())).toLong()
    },
) {
    private val lock = Any()
    private val recent = LinkedHashMap<RecentSuccessKey, RecentSuccessEntry>()
    private val health = HashMap<String, CandidateHealth>()
    private val credentialFailures = LinkedHashSet<String>()
    private var currentNetworkGeneration: Long = 1L

    fun recordSuccess(
        candidate: RouteCandidate,
        hostKey: String,
        networkContextKey: String,
        rttMs: Long,
        evidence: RouteSuccessEvidence,
        networkGeneration: Long,
        nowMs: Long,
        nowMonotonicMs: Long = nowMs,
    ): Boolean {
        if (!evidence.isVerifiedPairedSuccess || rttMs < 0L) return false
        if (candidate.candidateType == CandidateType.RELAY || hostKey.isBlank() || networkContextKey.isBlank()) return false
        val canonicalOrigin = canonicalOriginKey(candidate.origin) ?: return false
        return synchronized(lock) {
            pruneRecentLocked(nowMs)
            val key = RecentSuccessKey(hostKey, networkContextKey, canonicalOrigin)
            recent[key] = RecentSuccessEntry(
                key = key,
                candidateId = candidate.candidateId,
                lastSuccessAtMs = nowMs,
                lastRttMs = rttMs,
                hostIdentity = candidate.hostIdentity,
            )
            enforcePerHostLimitLocked(hostKey)
            val existing = health[candidate.candidateId] ?: CandidateHealth(candidate.candidateId)
            health[candidate.candidateId] = existing.copy(
                consecutiveAddressFailures = 0,
                rttEwmaMs = updateEwma(existing.rttEwmaMs, rttMs.toDouble()),
                lastSuccessMonotonicMs = nowMonotonicMs,
                backoffUntilMs = 0L,
                probeNetworkGeneration = networkGeneration,
            )
            true
        }
    }

    fun recentSuccessEntries(
        hostKey: String,
        networkContextKey: String,
        networkGeneration: Long,
        nowMs: Long,
    ): List<RecentSuccessEntry> = synchronized(lock) {
        pruneRecentLocked(nowMs)
        recent.values
            .asSequence()
            .filter { it.key.hostKey == hostKey && it.key.networkContextKey == networkContextKey }
            .filter { entry ->
                (health[entry.candidateId]?.consecutiveAddressFailures ?: 0) < RECENT_SUCCESS_FAILURE_THRESHOLD
            }
            .sortedWith(compareByDescending<RecentSuccessEntry> { it.lastSuccessAtMs }.thenBy { it.lastRttMs })
            .take(RECENT_SUCCESS_MAX_ACTIVE)
            .toList()
    }

    fun recentSuccessCandidates(
        hostKey: String,
        networkContextKey: String,
        networkGeneration: Long,
        nowMs: Long,
    ): List<RouteCandidate> = recentSuccessEntries(hostKey, networkContextKey, networkGeneration, nowMs)
        .mapNotNull { RouteCandidate.legacyAuto(it.key.canonicalOrigin) }
        .filter { it.candidateType != CandidateType.RELAY && it.tier != 3 }

    fun mergeCandidates(
        structured: List<RouteCandidate>,
        discovered: List<RouteCandidate>,
        includeRecentSuccess: Boolean = true,
        hostKey: String? = null,
        networkContextKey: String? = null,
        networkGeneration: Long = 1L,
        nowMs: Long = 0L,
    ): List<RouteCandidate> {
        val recentCandidates = if (includeRecentSuccess && hostKey != null && networkContextKey != null) {
            recentSuccessCandidates(hostKey, networkContextKey, networkGeneration, nowMs)
        } else {
            emptyList()
        }
        return RouteSelection.deduplicate(structured + discovered + recentCandidates)
    }

    fun recordRttSample(candidateId: String, rttMs: Long): Unit = synchronized(lock) {
        if (rttMs < 0L) return@synchronized
        val existing = health[candidateId] ?: CandidateHealth(candidateId)
        health[candidateId] = existing.copy(rttEwmaMs = updateEwma(existing.rttEwmaMs, rttMs.toDouble()))
    }

    fun recordProbeSuccess(
        candidateId: String,
        rttMs: Long,
        networkGeneration: Long,
        nowMonotonicMs: Long,
    ): Unit = synchronized(lock) {
        val existing = health[candidateId] ?: CandidateHealth(candidateId)
        health[candidateId] = existing.copy(
            consecutiveAddressFailures = 0,
            rttEwmaMs = updateEwma(existing.rttEwmaMs, rttMs.toDouble()),
            lastSuccessMonotonicMs = nowMonotonicMs,
            backoffUntilMs = 0L,
            probeNetworkGeneration = networkGeneration,
        )
    }

    fun recordAddressFailure(
        candidateId: String,
        networkGeneration: Long,
        nowMs: Long,
    ): Long = synchronized(lock) {
        val existing = health[candidateId] ?: CandidateHealth(candidateId)
        val previousCount = if (existing.lastFailureNetworkGeneration != networkGeneration) {
            0
        } else {
            existing.consecutiveAddressFailures
        }
        val failures = previousCount + 1
        val factorShift = (failures - 1).coerceIn(0, 20)
        val rawDelay = (backoffBaseMs * (1L shl factorShift)).coerceAtMost(backoffMaxMs)
        val jittered = jitter(rawDelay).coerceAtLeast(0L)
        val backoffUntil = nowMs + jittered
        health[candidateId] = existing.copy(
            consecutiveAddressFailures = failures,
            backoffUntilMs = backoffUntil,
            lastFailureNetworkGeneration = networkGeneration,
        )
        backoffUntil
    }

    fun recordCredentialFailure(candidateId: String): Unit = synchronized(lock) {
        credentialFailures.add(candidateId)
    }

    fun clearCredentialFailure(candidateId: String): Unit = synchronized(lock) {
        credentialFailures.remove(candidateId)
    }

    fun credentialFailedIds(): Set<String> = synchronized(lock) { credentialFailures.toSet() }

    fun onNetworkGenerationChanged(newNetworkGeneration: Long, activeCandidateId: String? = null): Unit =
        synchronized(lock) {
            currentNetworkGeneration = newNetworkGeneration
            val iterator = health.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key == activeCandidateId) continue
                entry.setValue(
                    entry.value.copy(
                        consecutiveAddressFailures = 0,
                        backoffUntilMs = 0L,
                        lastFailureNetworkGeneration = newNetworkGeneration,
                    ),
                )
            }
        }

    fun wasProbedOnNetwork(candidateId: String, networkGeneration: Long): Boolean = synchronized(lock) {
        val h = health[candidateId]
        h != null && h.probeNetworkGeneration == networkGeneration && h.lastSuccessMonotonicMs != null
    }

    fun healthOf(candidateId: String): CandidateHealth? = synchronized(lock) { health[candidateId] }

    fun healthScore(
        candidateId: String,
        nowMonotonicMs: Long,
        activeCandidateId: String? = null,
        activeHeartbeatHealthy: Boolean = false,
    ): Int = synchronized(lock) {
        val h = health[candidateId] ?: return@synchronized computeHealthScore(null, 0, null, false)
        val age = h.lastSuccessMonotonicMs?.let { (nowMonotonicMs - it).coerceAtLeast(0L) }
        computeHealthScore(
            rttEwmaMs = h.rttEwmaMs,
            consecutiveAddressFailures = h.consecutiveAddressFailures,
            lastSuccessAgeMs = age,
            isActiveAndHealthy = candidateId == activeCandidateId && activeHeartbeatHealthy,
        )
    }

    fun backoffUntilMap(nowMs: Long): Map<String, Long> = synchronized(lock) {
        health.filterValues { it.backoffUntilMs > nowMs }.mapValues { it.value.backoffUntilMs }
    }

    private fun pruneRecentLocked(nowMs: Long) {
        val iterator = recent.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (nowMs - entry.lastSuccessAtMs >= RECENT_SUCCESS_TTL_MS) iterator.remove()
        }
    }

    private fun enforcePerHostLimitLocked(hostKey: String) {
        val hostEntries = recent.values.filter { it.key.hostKey == hostKey }
        if (hostEntries.size <= RECENT_SUCCESS_MAX_PER_HOST) return
        val toRemove = hostEntries
            .sortedWith(compareByDescending<RecentSuccessEntry> { it.lastSuccessAtMs }.thenBy { it.key.canonicalOrigin })
            .drop(RECENT_SUCCESS_MAX_PER_HOST)
        for (entry in toRemove) recent.remove(entry.key)
    }

    companion object {
        fun updateEwma(old: Double?, sample: Double): Double =
            if (old == null) sample else 0.8 * old + 0.2 * sample

        fun computeHealthScore(
            rttEwmaMs: Double?,
            consecutiveAddressFailures: Int,
            lastSuccessAgeMs: Long?,
            isActiveAndHealthy: Boolean,
        ): Int {
            val rttScore = when {
                rttEwmaMs == null -> 0
                rttEwmaMs <= 50.0 -> 400
                rttEwmaMs <= 400.0 -> round(400.0 - 300.0 * (rttEwmaMs - 50.0) / 350.0).toInt()
                else -> 0
            }
            val failureRatio = (consecutiveAddressFailures.coerceAtLeast(0) / 3.0).coerceAtMost(1.0)
            val stabilityScore = round(300.0 * (1.0 - failureRatio)).toInt()
            val freshnessScore = when {
                lastSuccessAgeMs == null -> 0
                lastSuccessAgeMs <= 30_000L -> 200
                lastSuccessAgeMs < 120_000L -> round(200.0 * (120_000.0 - lastSuccessAgeMs) / 90_000.0).toInt()
                else -> 0
            }
            val activeScore = if (isActiveAndHealthy) 100 else 0
            return rttScore + stabilityScore + freshnessScore + activeScore
        }
    }
}