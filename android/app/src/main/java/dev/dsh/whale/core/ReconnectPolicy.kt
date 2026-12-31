package dev.dsh.whale.core

import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

data class ReconnectPolicy(
    val baseDelayMillis: Long = 500,
    val maximumDelayMillis: Long = 15_000,
    val multiplier: Double = 2.0,
    val jitterFraction: Double = 0.2,
    val maximumAttempts: Int = 8,
) {
    fun delay(attempt: Int): Long {
        if (attempt <= 0) return baseDelayMillis
        if (baseDelayMillis <= 0 || maximumDelayMillis <= 0) return 0
        if (!multiplier.isFinite() || multiplier < 0) return min(baseDelayMillis, maximumDelayMillis)
        val value = baseDelayMillis.toDouble() * multiplier.pow((attempt - 1).toDouble())
        if (!value.isFinite() || value >= maximumDelayMillis) return maximumDelayMillis
        return value.coerceAtLeast(0.0).toLong()
    }

    fun jittered(delayMillis: Long, randomFraction: Double = Random.nextDouble()): Long {
        val scale = 1.0 - jitterFraction * randomFraction.coerceIn(0.0, 1.0)
        return (delayMillis * scale).toLong()
    }

    fun shouldRetry(attempts: Int): Boolean = attempts <= maximumAttempts
}

sealed interface LinkState {
    /** A real pre-upgrade HTTP response, never inferred from an exception or peer close text. */
    val gatewayStatus: Int? get() = null

    data object Idle : LinkState
    data object Connecting : LinkState
    data class Live(val paired: Boolean) : LinkState
    data class Retrying(
        val attempt: Int, val delayMillis: Long, val reason: String, override val gatewayStatus: Int? = null,
    ) : LinkState
    data class Failed(val reason: String, override val gatewayStatus: Int? = null) : LinkState
    data object Closed : LinkState
}
