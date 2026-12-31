package dev.dsh.whale

import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenModeTest {
    private val current = ScreenMode(1080, 2400, 60f)

    @Test fun highestRateAtCurrentResolutionWithoutForcingAnotherMode() {
        val modes = listOf(current, current.copy(hz = 120f), ScreenMode(720, 1600, 165f))
        assertEquals(120f, current.preferredRate(modes), 0f)
        assertEquals(144f, current.preferredRate(modes + current.copy(hz = 144f)), 0f)
    }

    @Test fun leaveTheWindowUnconstrainedOnStandardDisplays() {
        assertEquals(0f, current.preferredRate(emptyList()), 0f)
        assertEquals(0f, current.preferredRate(listOf(current, current.copy(hz = 48f))), 0f)
    }
}
