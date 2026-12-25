package dev.dsh.whale.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SeqTrackerTest {
    @Test fun sequenceIsScopedToOneConnection() {
        val tracker = SeqTracker()
        assertEquals(SeqTracker.Verdict.Opened, tracker.observe(1))
        assertEquals(SeqTracker.Verdict.Contiguous, tracker.observe(2))
        assertEquals(SeqTracker.Verdict.Gap(3, 8), tracker.observe(8))
        assertTrue(tracker.observe(8) is SeqTracker.Verdict.Duplicate)
        tracker.reset()
        assertEquals(SeqTracker.Verdict.Opened, tracker.observe(1))
    }

    @Test fun maximumSequenceDoesNotOverflow() {
        val tracker = SeqTracker()
        tracker.observe(Long.MAX_VALUE)
        assertTrue(tracker.observe(Long.MAX_VALUE) is SeqTracker.Verdict.Duplicate)
    }
}
