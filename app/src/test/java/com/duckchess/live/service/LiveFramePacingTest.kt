package com.duckchess.live.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveFramePacingTest {
    @Test
    fun throttledFinalFrameStaysPendingUntilRecognized() {
        assertTrue(LiveFramePacing.hasUnprocessedFrame(8L, 7L))
        assertEquals(10L, LiveFramePacing.remainingGapMs(1010L, 1000L, false))
        assertEquals(0L, LiveFramePacing.remainingGapMs(1020L, 1000L, false))
        assertTrue(LiveFramePacing.hasUnprocessedFrame(8L, 7L))
    }

    @Test
    fun skippedFrameCountReportsOnlyFramesBetweenObservedSequences() {
        assertEquals(0L, LiveFramePacing.skippedFrames(10L, 9L))
        assertEquals(3L, LiveFramePacing.skippedFrames(13L, 9L))
        assertEquals(0L, LiveFramePacing.skippedFrames(8L, 9L))
    }

    @Test
    fun capturePlaneLayoutAccountsForRowPaddingWithoutAllocatingPerFrame() {
        val tight = CapturePlaneLayoutResolver.resolve(640, 480, 4, 640 * 4)
        assertNotNull(tight)
        assertEquals(640, tight?.paddedWidth)
        assertEquals(640 * 480 * 4, tight?.requiredBytes)

        val padded = CapturePlaneLayoutResolver.resolve(640, 480, 4, 644 * 4)
        assertNotNull(padded)
        assertEquals(644, padded?.paddedWidth)
        assertEquals(644 * 480 * 4, padded?.requiredBytes)
    }

    @Test
    fun invalidCapturePlaneLayoutsAreRejected() {
        assertNull(CapturePlaneLayoutResolver.resolve(0, 480, 4, 2560))
        assertNull(CapturePlaneLayoutResolver.resolve(640, -1, 4, 2560))
        assertNull(CapturePlaneLayoutResolver.resolve(640, 480, 2, 1280))
        assertNull(CapturePlaneLayoutResolver.resolve(640, 480, 4, 2559))
        assertNull(CapturePlaneLayoutResolver.resolve(640, 480, 4, Int.MAX_VALUE))
        assertNull(CapturePlaneLayoutResolver.resolve(1, 2, 4, Int.MAX_VALUE - 3))
    }

    @Test
    fun duplicateAndMissingFramesAreNeverPending() {
        assertFalse(LiveFramePacing.hasUnprocessedFrame(7L, 7L))
        assertFalse(LiveFramePacing.hasUnprocessedFrame(6L, 7L))
        assertFalse(LiveFramePacing.hasUnprocessedFrame(0L, -1L))
    }

    @Test
    fun followUpUsesShorterGap() {
        assertEquals(4L, LiveFramePacing.remainingGapMs(1010L, 1000L, true))
    }

    @Test
    fun adaptiveUrgencyUsesFollowUpGapOnlyDuringItsWindow() {
        assertTrue(LiveFramePacing.shouldUseFollowUpGap(false, 1500L, 1200L))
        assertFalse(LiveFramePacing.shouldUseFollowUpGap(false, 1500L, 1500L))
        assertTrue(LiveFramePacing.shouldUseFollowUpGap(true, 0L, 1500L))
    }

    @Test
    fun forceSyncRequiresThreeDistinctMatchingBoardFrames() {
        val consensus = ForceSyncConsensus(3)
        assertFalse(consensus.observe(10L, "fen-a", "white"))
        assertFalse(consensus.observe(10L, "fen-a", "white")) // duplicate frame
        assertFalse(consensus.observe(11L, "fen-a", "white"))
        assertFalse(consensus.observe(12L, "fen-b", "white")) // changed board resets count
        assertFalse(consensus.observe(13L, "fen-a", "white"))
        assertFalse(consensus.observe(14L, "fen-a", "black")) // orientation must also agree
        assertFalse(consensus.observe(15L, "fen-a", "white"))
        assertFalse(consensus.observe(16L, "fen-a", "white"))
        assertTrue(consensus.observe(17L, "fen-a", "white"))
        assertFalse(consensus.observe(16L, "fen-a", "white")) // out-of-order frame
        consensus.reset()
        assertFalse(consensus.observe(18L, "fen-a", "white"))
    }

    @Test
    fun stalledFollowUpRequestsBoundedRedraws() {
        assertFalse(LiveFramePacing.isRedrawDue(1100L, 1000L, 0L))
        assertTrue(LiveFramePacing.isRedrawDue(1120L, 1000L, 0L))
        assertFalse(LiveFramePacing.isRedrawDue(1200L, 1000L, 1120L))
        assertTrue(LiveFramePacing.isRedrawDue(1240L, 1000L, 1120L))
    }
}
