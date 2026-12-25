package dev.dsh.whale.core

class SeqTracker {
    sealed interface Verdict {
        data object Opened : Verdict
        data object Contiguous : Verdict
        data class Gap(val expected: Long, val received: Long) : Verdict
        data class Duplicate(val received: Long) : Verdict
    }

    private var expectedNext = 1L
    private var exhausted = false
    var observedCount: Long = 0
        private set
    val nextExpected: Long get() = expectedNext

    @Synchronized
    fun observe(seq: Long): Verdict {
        val expected = expectedNext
        if (exhausted || seq < expected) return Verdict.Duplicate(seq)
        observedCount += 1
        if (seq < Long.MAX_VALUE) expectedNext = seq + 1 else exhausted = true
        return when {
            expected == 1L && seq == 1L -> Verdict.Opened
            seq == expected -> Verdict.Contiguous
            else -> Verdict.Gap(expected, seq)
        }
    }

    @Synchronized
    fun reset() {
        expectedNext = 1
        exhausted = false
        observedCount = 0
    }
}
