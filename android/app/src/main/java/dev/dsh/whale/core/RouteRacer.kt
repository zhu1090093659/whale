package dev.dsh.whale.core

import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

const val RACE_MAX_IN_FLIGHT: Int = 4
const val RACE_STAGGER_MS: Long = 250L
const val RACE_TIER_GRACE_MS: Long = 1_200L
const val RACE_ATTEMPT_TIMEOUT_MS: Long = 8_000L

enum class RouteProbeFailureKind {
    ADDRESS,
    CREDENTIAL,
    TIMEOUT,
    UNAVAILABLE,
}

sealed interface RouteProbeResult {
    data class Ready(
        val rttMs: Long? = null,
        val payload: Any? = null,
    ) : RouteProbeResult

    data class Failed(
        val kind: RouteProbeFailureKind = RouteProbeFailureKind.ADDRESS,
    ) : RouteProbeResult
}

data class RaceWinner(
    val candidate: RouteCandidate,
    val rttMs: Long?,
    val payload: Any?,
    val networkGeneration: Long,
    val healthScore: Int,
)

enum class RouteRaceEndReason {
    ALL_FAILED,
    CREDENTIAL_FAILED,
    NETWORK_GENERATION_CHANGED,
}

sealed interface RouteRaceResult {
    val networkGeneration: Long

    val winnerOrNull: RaceWinner?
        get() = (this as? Won)?.winner

    data class Won(
        override val networkGeneration: Long,
        val winner: RaceWinner,
    ) : RouteRaceResult

    data class Ended(
        override val networkGeneration: Long,
        val reason: RouteRaceEndReason,
        val credentialFailedCandidateId: String? = null,
    ) : RouteRaceResult
}

class RouteRacer(
    maxInFlight: Int = RACE_MAX_IN_FLIGHT,
    staggerMs: Long = RACE_STAGGER_MS,
    tierGraceMs: Long = RACE_TIER_GRACE_MS,
    attemptTimeoutMs: Long = RACE_ATTEMPT_TIMEOUT_MS,
) {
    private val maxInFlightLimit: Int = maxInFlight.coerceIn(1, RACE_MAX_IN_FLIGHT)
    private val staggerDelayMs: Long = staggerMs.coerceAtLeast(0L)
    private val tierGraceDelayMs: Long = tierGraceMs.coerceAtLeast(0L)
    private val attemptTimeoutMsLimit: Long = attemptTimeoutMs.coerceIn(1L, RACE_ATTEMPT_TIMEOUT_MS)

    private val relayTier: Int = 3

    private sealed interface RaceEvent {
        data class ProbeFinished(
            val candidate: RouteCandidate,
            val result: RouteProbeResult,
        ) : RaceEvent

        data class StaggerRefilled(val tier: Int) : RaceEvent
        data class TierGraceElapsed(val tier: Int) : RaceEvent
        data object RelayFallbackElapsed : RaceEvent
        data class NetworkGenerationChanged(val generation: Long) : RaceEvent
    }

    private data class InFlightEntry(
        val job: Job,
        val originKey: String,
        val tier: Int,
    )

    suspend fun race(
        candidates: List<RouteCandidate>,
        networkGeneration: Long,
        networkGenerationFlow: StateFlow<Long>? = null,
        currentNetworkGeneration: (() -> Long)? = null,
        activeCandidateId: String? = null,
        preferredCandidateId: String? = null,
        healthScoreOf: (RouteCandidate) -> Int = { 0 },
        relayAlreadyLive: Boolean = false,
        relayFallbackAfterMs: Long? = null,
        onDiscard: suspend (RaceWinner) -> Unit = { _ -> },
        probe: suspend (RouteCandidate) -> RouteProbeResult,
    ): RouteRaceResult {
        val session = RaceSession(
            candidates = candidates,
            networkGeneration = networkGeneration,
            networkGenerationFlow = networkGenerationFlow,
            currentNetworkGeneration = currentNetworkGeneration,
            activeCandidateId = activeCandidateId,
            preferredCandidateId = preferredCandidateId,
            healthScoreOf = healthScoreOf,
            relayAlreadyLive = relayAlreadyLive,
            relayFallbackAfterMs = relayFallbackAfterMs,
            onDiscard = onDiscard,
            probe = probe,
        )
        return session.run()
    }

    private inner class RaceSession(
        candidates: List<RouteCandidate>,
        private val networkGeneration: Long,
        private val networkGenerationFlow: StateFlow<Long>?,
        private val currentNetworkGeneration: (() -> Long)?,
        private val activeCandidateId: String?,
        private val preferredCandidateId: String?,
        private val healthScoreOf: (RouteCandidate) -> Int,
        private val relayAlreadyLive: Boolean,
        relayFallbackAfterMs: Long?,
        private val onDiscard: suspend (RaceWinner) -> Unit,
        private val probe: suspend (RouteCandidate) -> RouteProbeResult,
    ) {
        private val relayFallbackMs: Long? = relayFallbackAfterMs?.coerceAtLeast(0L)
        private val events = Channel<RaceEvent>(Channel.UNLIMITED)
        private val pendingByTier = TreeMap<Int, ArrayDeque<RouteCandidate>>()
        private val nonRelayTiers: List<Int>
        private val openTiers = TreeSet<Int>()
        private val graceElapsedTiers = HashSet<Int>()
        private val staggerReadyTiers = HashSet<Int>()
        private val staggerRefillPendingTiers = HashSet<Int>()
        private val inFlight = HashMap<String, InFlightEntry>()
        private val inFlightCountByTier = HashMap<Int, Int>()
        private val inFlightOrigins = HashSet<String>()
        private val attemptedIds = HashSet<String>()
        private val readyById = LinkedHashMap<String, RaceWinner>()
        private val closedCandidateIds = HashSet<String>()
        private val closedLock = Any()
        private val winnerClaimed = AtomicBoolean(false)

        private var credentialFailedCandidateId: String? = null
        private var networkChanged = false
        private var relayFallbackElapsed = false

        init {
            val ordered = candidates
                .filter { it.tier in 0..relayTier && (!relayAlreadyLive || it.tier != relayTier) }
                .distinctBy { it.candidateId }
                .sortedWith(
                    compareBy<RouteCandidate> { it.tier }
                        .thenBy { it.priority }
                        .thenBy { if (it.candidateId == activeCandidateId || it.candidateId == preferredCandidateId) 0 else 1 }
                        .thenBy { it.rttMillis ?: Long.MAX_VALUE }
                        .thenBy { it.candidateId },
                )
            for (candidate in ordered) {
                pendingByTier.getOrPut(candidate.tier) { ArrayDeque() }.addLast(candidate)
            }
            nonRelayTiers = pendingByTier.keys.filter { it < relayTier }
        }

        suspend fun run(): RouteRaceResult = supervisorScope {
            val scope = this
            networkGenerationFlow?.let { flow ->
                scope.launch {
                    flow.collect { value ->
                        if (value != networkGeneration) {
                            events.trySend(RaceEvent.NetworkGenerationChanged(value))
                        }
                    }
                }
            }
            if (relayFallbackMs != null && relayTier in pendingByTier && !relayAlreadyLive) {
                scope.launch {
                    delay(relayFallbackMs)
                    events.trySend(RaceEvent.RelayFallbackElapsed)
                }
            }
            try {
                while (isActive) {
                    if (!isNetworkGenerationCurrent()) {
                        networkChanged = true
                        winnerClaimed.set(true)
                        cancelAllInFlight()
                        closeAllReadiesExcept(null)
                        return@supervisorScope RouteRaceResult.Ended(
                            networkGeneration = networkGeneration,
                            reason = RouteRaceEndReason.NETWORK_GENERATION_CHANGED,
                        )
                    }

                    if (credentialFailedCandidateId != null) {
                        winnerClaimed.set(true)
                        cancelAllInFlight()
                        closeAllReadiesExcept(null)
                        return@supervisorScope RouteRaceResult.Ended(
                            networkGeneration = networkGeneration,
                            reason = RouteRaceEndReason.CREDENTIAL_FAILED,
                            credentialFailedCandidateId = credentialFailedCandidateId,
                        )
                    }

                    if (readyById.isNotEmpty()) {
                        yield()
                        while (true) {
                            val queued = events.tryReceive().getOrNull() ?: break
                            applyEvent(queued)
                        }
                        if (!isNetworkGenerationCurrent() || credentialFailedCandidateId != null) continue
                        val best = selectBestWinner(readyById.values, activeCandidateId, preferredCandidateId)
                        if (best != null) {
                            winnerClaimed.set(true)
                            cancelAllInFlight()
                            closeAllReadiesExcept(best.candidate.candidateId)
                            if (!isNetworkGenerationCurrent()) {
                                closeWinnerAfterLateGenerationChange(best)
                                return@supervisorScope RouteRaceResult.Ended(
                                    networkGeneration = networkGeneration,
                                    reason = RouteRaceEndReason.NETWORK_GENERATION_CHANGED,
                                )
                            }
                            return@supervisorScope RouteRaceResult.Won(
                                networkGeneration = networkGeneration,
                                winner = best,
                            )
                        }
                    }

                    openNextTiersIfReady(scope)
                    launchEligibleProbes(scope)
                    if (!isNetworkGenerationCurrent()) continue

                    if (inFlight.isEmpty() && pendingByTier.values.all { it.isEmpty() }) {
                        closeAllReadiesExcept(null)
                        return@supervisorScope RouteRaceResult.Ended(
                            networkGeneration = networkGeneration,
                            reason = RouteRaceEndReason.ALL_FAILED,
                        )
                    }

                    applyEvent(events.receive())
                }
            } finally {
                winnerClaimed.set(true)
                cancelAllInFlight()
                coroutineContext.cancelChildren()
            }
            throw CancellationException("Route race cancelled before producing a result")
        }

        private fun isNetworkGenerationCurrent(): Boolean {
            if (networkChanged) return false
            if (networkGenerationFlow != null && networkGenerationFlow.value != networkGeneration) return false
            if (currentNetworkGeneration != null && currentNetworkGeneration.invoke() != networkGeneration) return false
            return true
        }

        private fun originKey(candidate: RouteCandidate): String =
            canonicalOriginKey(candidate.origin) ?: candidate.origin

        private fun tierExhausted(tier: Int): Boolean =
            pendingByTier[tier].isNullOrEmpty() && (inFlightCountByTier[tier] ?: 0) == 0

        private fun allHigherNonRelayExhausted(tier: Int): Boolean =
            nonRelayTiers.all { it >= tier || tierExhausted(it) }

        private fun openTier(scope: CoroutineScope, tier: Int) {
            openTiers.add(tier)
            staggerReadyTiers.add(tier)
            if (tier != relayTier) {
                scope.launch {
                    delay(tierGraceDelayMs)
                    events.trySend(RaceEvent.TierGraceElapsed(tier))
                }
            }
        }

        private fun openNextTiersIfReady(scope: CoroutineScope) {
            var lastOpenedTier: Int? = null
            for (tier in nonRelayTiers) {
                if (tier in openTiers) {
                    lastOpenedTier = tier
                    continue
                }
                val prev = lastOpenedTier
                val canOpen = if (prev == null) true else (prev in graceElapsedTiers || allHigherNonRelayExhausted(tier))
                if (canOpen) {
                    openTier(scope, tier)
                    lastOpenedTier = tier
                } else {
                    break
                }
            }
            if (relayTier in pendingByTier && relayTier !in openTiers) {
                if (nonRelayTiers.isEmpty() || allHigherNonRelayExhausted(relayTier) || relayFallbackElapsed) {
                    openTier(scope, relayTier)
                }
            }
        }

        private fun canStartCandidate(candidate: RouteCandidate): Boolean =
            candidate.candidateId !in attemptedIds && originKey(candidate) !in inFlightOrigins

        private fun launchEligibleProbes(scope: CoroutineScope) {
            while (inFlight.size < maxInFlightLimit) {
                if (!isNetworkGenerationCurrent()) return
                val tier = openTiers.firstOrNull { openTier ->
                    val queue = pendingByTier[openTier]
                    !queue.isNullOrEmpty() && openTier in staggerReadyTiers && queue.any { canStartCandidate(it) }
                } ?: return
                val queue = pendingByTier[tier] ?: return
                val index = queue.indexOfFirst { canStartCandidate(it) }
                if (index < 0) return
                val candidate = queue.removeAt(index)
                attemptedIds.add(candidate.candidateId)

                staggerReadyTiers.remove(tier)
                if (staggerDelayMs <= 0L) {
                    staggerReadyTiers.add(tier)
                } else if (tier !in staggerRefillPendingTiers) {
                    staggerRefillPendingTiers.add(tier)
                    scope.launch {
                        delay(staggerDelayMs)
                        events.trySend(RaceEvent.StaggerRefilled(tier))
                    }
                }

                val job = launchProbe(scope, candidate)
                inFlight[candidate.candidateId] = InFlightEntry(job, originKey(candidate), tier)
                inFlightOrigins.add(originKey(candidate))
                inFlightCountByTier[tier] = (inFlightCountByTier[tier] ?: 0) + 1
            }
        }

        private fun launchProbe(scope: CoroutineScope, candidate: RouteCandidate): Job = scope.launch {
            val outcome = try {
                withTimeoutOrNull(attemptTimeoutMsLimit) { probe(candidate) }
                    ?: RouteProbeResult.Failed(RouteProbeFailureKind.TIMEOUT)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                RouteProbeResult.Failed(RouteProbeFailureKind.ADDRESS)
            }
            if (outcome is RouteProbeResult.Ready) {
                val winner = RaceWinner(
                    candidate = candidate,
                    rttMs = outcome.rttMs ?: candidate.rttMillis,
                    payload = outcome.payload,
                    networkGeneration = networkGeneration,
                    healthScore = healthScoreOf(candidate),
                )
                if (winnerClaimed.get() || !currentCoroutineContext().isActive) {
                    discardSafely(winner)
                    return@launch
                }
                events.trySend(
                    RaceEvent.ProbeFinished(
                        candidate = candidate,
                        result = RouteProbeResult.Ready(
                            rttMs = winner.rttMs,
                            payload = outcome.payload,
                        ),
                    ),
                )
            } else {
                events.trySend(RaceEvent.ProbeFinished(candidate = candidate, result = outcome))
            }
        }

        private fun applyEvent(event: RaceEvent) {
            when (event) {
                is RaceEvent.ProbeFinished -> {
                    val entry = inFlight.remove(event.candidate.candidateId)
                    if (entry == null) {
                        if (event.result is RouteProbeResult.Ready) {
                            readyById[event.candidate.candidateId] = RaceWinner(
                                candidate = event.candidate,
                                rttMs = event.result.rttMs ?: event.candidate.rttMillis,
                                payload = event.result.payload,
                                networkGeneration = networkGeneration,
                                healthScore = healthScoreOf(event.candidate),
                            )
                        }
                        return
                    }
                    inFlightOrigins.remove(entry.originKey)
                    inFlightCountByTier[entry.tier] = ((inFlightCountByTier[entry.tier] ?: 1) - 1).coerceAtLeast(0)
                    when (val result = event.result) {
                        is RouteProbeResult.Ready -> {
                            readyById[event.candidate.candidateId] = RaceWinner(
                                candidate = event.candidate,
                                rttMs = result.rttMs ?: event.candidate.rttMillis,
                                payload = result.payload,
                                networkGeneration = networkGeneration,
                                healthScore = healthScoreOf(event.candidate),
                            )
                        }
                        is RouteProbeResult.Failed -> {
                            if (result.kind == RouteProbeFailureKind.CREDENTIAL && credentialFailedCandidateId == null) {
                                credentialFailedCandidateId = event.candidate.candidateId
                            }
                        }
                    }
                }
                is RaceEvent.StaggerRefilled -> {
                    staggerRefillPendingTiers.remove(event.tier)
                    staggerReadyTiers.add(event.tier)
                }
                is RaceEvent.TierGraceElapsed -> graceElapsedTiers.add(event.tier)
                RaceEvent.RelayFallbackElapsed -> relayFallbackElapsed = true
                is RaceEvent.NetworkGenerationChanged -> networkChanged = true
            }
        }

        private fun cancelAllInFlight() {
            for (entry in inFlight.values) entry.job.cancel()
            inFlight.clear()
            inFlightOrigins.clear()
            inFlightCountByTier.clear()
        }

        private suspend fun closeAllReadiesExcept(keepCandidateId: String?) {
            while (true) {
                val queued = events.tryReceive().getOrNull() ?: break
                if (queued is RaceEvent.ProbeFinished && queued.result is RouteProbeResult.Ready) {
                    val id = queued.candidate.candidateId
                    if (id != keepCandidateId && id !in closedCandidateIds) {
                        readyById[id] = RaceWinner(
                            candidate = queued.candidate,
                            rttMs = queued.result.rttMs ?: queued.candidate.rttMillis,
                            payload = queued.result.payload,
                            networkGeneration = networkGeneration,
                            healthScore = healthScoreOf(queued.candidate),
                        )
                    }
                }
            }
            val toClose = readyById.values.filter { it.candidate.candidateId != keepCandidateId }.toList()
            readyById.keys.toList().filter { it != keepCandidateId }.forEach { readyById.remove(it) }
            for (winner in toClose) discardSafely(winner)
        }

        private suspend fun closeWinnerAfterLateGenerationChange(winner: RaceWinner) {
            discardSafely(winner)
            closeAllReadiesExcept(null)
        }

        private suspend fun discardSafely(winner: RaceWinner) {
            val shouldClose = synchronized(closedLock) { closedCandidateIds.add(winner.candidate.candidateId) }
            if (!shouldClose) return
            withContext(NonCancellable) {
                try {
                    onDiscard(winner)
                } catch (e: Exception) {
                    // Cleanup must not break the winner commit path.
                }
            }
        }
    }

    companion object {
        fun selectBestWinner(
            winners: Collection<RaceWinner>,
            activeCandidateId: String? = null,
            preferredCandidateId: String? = null,
        ): RaceWinner? = winners.minWithOrNull(
            compareBy<RaceWinner> { it.candidate.tier }
                .thenBy { it.candidate.priority }
                .thenBy { if (it.candidate.candidateId == activeCandidateId || it.candidate.candidateId == preferredCandidateId) 0 else 1 }
                .thenByDescending { it.healthScore }
                .thenBy { it.candidate.candidateId },
        )
    }
}