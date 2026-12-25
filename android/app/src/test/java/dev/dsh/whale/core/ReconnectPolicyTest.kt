package dev.dsh.whale.core

import org.junit.Assert.assertEquals
import org.junit.Test

class ReconnectPolicyTest {
    @Test fun delayIsExponentialAndCapped() {
        val policy = ReconnectPolicy()
        assertEquals(500, policy.delay(1))
        assertEquals(1_000, policy.delay(2))
        assertEquals(15_000, policy.delay(100))
        assertEquals(400, policy.jittered(500, 1.0))
        assertEquals(true, policy.shouldRetry(8))
        assertEquals(false, policy.shouldRetry(9))
    }
}
