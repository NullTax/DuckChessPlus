package com.duckchess.live.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveFramePacingTest {
    @Test
    fun throttledFinalFrameStaysPendingUntilRecognized() {
        assertTrue(LiveFramePacing.hasUnprocessedFrame(8L, 7L))
        assertEquals(18L, LiveFramePacing.remainingGapMs(1010L, 1000L, false))
        assertEquals(0L, LiveFramePacing.remainingGapMs(1028L, 1000L, false))
        assertTrue(LiveFramePacing.hasUnprocessedFrame(8L, 7L))
    }

    @Test
    fun duplicateAndMissingFramesAreNeverPending() {
        assertFalse(LiveFramePacing.hasUnprocessedFrame(7L, 7L))
        assertFalse(LiveFramePacing.hasUnprocessedFrame(6L, 7L))
        assertFalse(LiveFramePacing.hasUnprocessedFrame(0L, -1L))
    }

    @Test
    fun followUpUsesShorterGap() {
        assertEquals(8L, LiveFramePacing.remainingGapMs(1010L, 1000L, true))
    }

    @Test
    fun adaptiveUrgencyUsesFollowUpGapOnlyDuringItsWindow() {
        assertTrue(LiveFramePacing.shouldUseFollowUpGap(false, 1500L, 1200L))
        assertFalse(LiveFramePacing.shouldUseFollowUpGap(false, 1500L, 1500L))
        assertTrue(LiveFramePacing.shouldUseFollowUpGap(true, 0L, 1500L))
    }

    @Test
    fun stalledFollowUpRequestsBoundedRedraws() {
        assertFalse(LiveFramePacing.isRedrawDue(1100L, 1000L, 0L))
        assertTrue(LiveFramePacing.isRedrawDue(1120L, 1000L, 0L))
        assertFalse(LiveFramePacing.isRedrawDue(1200L, 1000L, 1120L))
        assertTrue(LiveFramePacing.isRedrawDue(1240L, 1000L, 1120L))
    }
}
