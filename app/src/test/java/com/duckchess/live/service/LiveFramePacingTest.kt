package com.duckchess.live.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveFramePacingTest {
    @Test
    fun forceSyncAlwaysProcessesCaptureCallbacksEvenDuringHudDragOrIdleGates() {
        assertFalse(LiveFramePacing.shouldSkipCaptureCallback(
            forceSyncPending = true,
            hudDragging = true,
            deepIdle = true,
            boardOcclusionProbePending = true
        ))
        assertTrue(LiveFramePacing.shouldSkipCaptureCallback(
            forceSyncPending = false,
            hudDragging = true,
            deepIdle = false,
            boardOcclusionProbePending = false
        ))
        assertTrue(LiveFramePacing.shouldSkipCaptureCallback(
            forceSyncPending = false,
            hudDragging = false,
            deepIdle = true,
            boardOcclusionProbePending = false
        ))
        assertTrue(LiveFramePacing.shouldSkipCaptureCallback(
            forceSyncPending = false,
            hudDragging = false,
            deepIdle = false,
            boardOcclusionProbePending = true
        ))
        assertFalse(LiveFramePacing.shouldSkipCaptureCallback(
            forceSyncPending = false,
            hudDragging = false,
            deepIdle = false,
            boardOcclusionProbePending = false
        ))
    }

    @Test
    fun deepIdleDecodesOnlyAtTheProbeIntervalAndImmediatelyWhenSyncIsPending() {
        assertTrue(LiveFramePacing.shouldDecodeFrame(false, false, 1_000L, 0L))
        assertFalse(LiveFramePacing.shouldDecodeFrame(false, false, 1_999L, 1_000L))
        assertTrue(LiveFramePacing.shouldDecodeFrame(false, false, 2_000L, 1_000L))
        assertTrue(LiveFramePacing.shouldDecodeFrame(true, false, 1_100L, 1_000L))
        assertTrue(LiveFramePacing.shouldDecodeFrame(false, true, 1_100L, 1_000L))
        assertEquals(500L, LiveFramePacing.idleProbeDelayMs(1_500L, 1_000L))
        assertEquals(80L, LiveFramePacing.idleProbeDelayMs(2_500L, 1_000L))
    }

    @Test
    fun accessibilityWindowChangeAdvancesWakeRevision() {
        val before = AccessibilityWindowSignals.revision
        AccessibilityWindowSignals.recordWindowChange()
        assertTrue(AccessibilityWindowSignals.revision > before)
    }

    @Test
    fun hudDragAndItsQuietWindowPauseRecognitionWithoutChangingEngineSettings() {
        assertTrue(LiveFramePacing.shouldPauseForHudDrag(true, 1_000L, 0L))
        assertTrue(LiveFramePacing.shouldPauseForHudDrag(false, 1_000L, 1_450L))
        assertFalse(LiveFramePacing.shouldPauseForHudDrag(false, 1_000L, 1_450L, forceSyncPending = true))
        assertFalse(LiveFramePacing.shouldPauseForHudDrag(false, 1_450L, 1_450L))
        assertFalse(LiveFramePacing.shouldPauseForHudDrag(false, 2_000L, 1_450L))
    }

    @Test
    fun periodicFullFrameRelocationDetectsBoardMovementAndResizeBeyondTolerance() {
        assertFalse(LiveFramePacing.hasBoardGeometryChanged(100, 200, 400, 103, 202, 402, 4))
        assertTrue(LiveFramePacing.hasBoardGeometryChanged(100, 200, 400, 110, 202, 400, 4))
        assertTrue(LiveFramePacing.hasBoardGeometryChanged(100, 200, 400, 100, 200, 410, 4))
        assertFalse(LiveFramePacing.hasBoardGeometryChanged(100, 200, 400, 100, 200, 400, -1))
    }

    @Test
    fun temporaryBoardOcclusionUsesBoundedProbesBeforeDeepIdle() {
        assertTrue(LiveFramePacing.isBoardOcclusionProbeDue(1_000L, 0L))
        assertFalse(LiveFramePacing.isBoardOcclusionProbeDue(1_249L, 1_000L))
        assertTrue(LiveFramePacing.isBoardOcclusionProbeDue(1_250L, 1_000L))
        assertFalse(LiveFramePacing.shouldSkipBoardOcclusionCallback(1_000L, 0L))
        assertTrue(LiveFramePacing.shouldSkipBoardOcclusionCallback(1_100L, 1_000L))
        assertFalse(LiveFramePacing.shouldSkipBoardOcclusionCallback(1_250L, 1_000L))
        assertFalse(LiveFramePacing.shouldEnterDeepIdleAfterOcclusion(3_499L, 1_000L))
        assertTrue(LiveFramePacing.shouldEnterDeepIdleAfterOcclusion(3_500L, 1_000L))
        assertFalse(LiveFramePacing.shouldEnterDeepIdleAfterOcclusion(900L, 1_000L))
        assertFalse(LiveFramePacing.shouldEnterDeepIdleAfterOcclusion(3_500L, 0L))
    }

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
    fun oldOverlayBaselinePixelsRemainExcludedAfterCurrentMaskClears() {
        val baselineMask = booleanArrayOf(false, true, false)
        val currentMask = booleanArrayOf(false, false, false)
        assertTrue(LiveOverlayMaskPolicy.excludesPixel(1, currentMask, baselineMask))
        assertFalse(LiveOverlayMaskPolicy.excludesPixel(0, currentMask, baselineMask))
        assertFalse(LiveOverlayMaskPolicy.excludesPixel(2, null, null))
        assertTrue(LiveOverlayMaskPolicy.excludesPixel(1, null, baselineMask))
        assertTrue(LiveOverlayMaskPolicy.excludesPixel(0, booleanArrayOf(true), null))
        assertFalse(LiveOverlayMaskPolicy.excludesPixel(-1, currentMask, baselineMask))
    }

    @Test
    fun unchangedRecognitionCannotAcceptLargeTrustedVisualDelta() {
        assertTrue(LiveReconciliationPolicy.shouldAcceptUnchangedVisualBaseline(1.24f))
        assertTrue(LiveReconciliationPolicy.shouldAcceptUnchangedVisualBaseline(1.25f))
        assertFalse(LiveReconciliationPolicy.shouldAcceptUnchangedVisualBaseline(1.26f))
        assertFalse(LiveReconciliationPolicy.shouldAcceptUnchangedVisualBaseline(-0.01f))
        assertFalse(LiveReconciliationPolicy.shouldAcceptUnchangedVisualBaseline(Float.NaN))
        assertFalse(LiveReconciliationPolicy.shouldAcceptUnchangedVisualBaseline(Float.POSITIVE_INFINITY))
    }

    @Test
    fun unresolvedObservationNudgesAreThrottledAndEscalate() {
        val watchdog = LiveReconciliationWatchdog()
        assertFalse(watchdog.isActive)
        assertTrue(watchdog.noteUnresolved(1_000L))
        assertTrue(watchdog.isActive)
        assertEquals(0L, watchdog.unresolvedAgeMs(1_000L))
        assertFalse(watchdog.shouldEscalate(1_899L))
        assertFalse(watchdog.noteUnresolved(1_050L))
        assertTrue(watchdog.noteUnresolved(1_120L))
        assertTrue(watchdog.shouldEscalate(1_900L))
        assertEquals(900L, watchdog.unresolvedAgeMs(1_900L))

        watchdog.reset()
        assertFalse(watchdog.isActive)
        assertFalse(watchdog.shouldEscalate(5_000L))
        assertTrue(watchdog.noteUnresolved(5_000L))
    }

    @Test
    fun unresolvedObservationClockDoesNotEscalateBeforeItsDeadline() {
        val watchdog = LiveReconciliationWatchdog(nudgeIntervalMs = 100L, cleanSyncAfterMs = 500L)
        assertTrue(watchdog.noteUnresolved(10_000L))
        assertFalse(watchdog.shouldEscalate(10_499L))
        assertTrue(watchdog.shouldEscalate(10_500L))
    }

    @Test
    fun initialForceSyncAcceptsFirstValidatedFrameAndLeavesFollowUpToLiveVerifier() {
        val consensus = ForceSyncConsensus(1)
        assertTrue(consensus.observe(10L, "fen-a", "white"))
        assertFalse(consensus.observe(10L, "fen-a", "white")) // duplicate capture is not a new frame
        assertTrue(consensus.observe(11L, "fen-a", "white"))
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
    fun provisionalFastPathAcceptsOnlyCleanHighConfidenceOnePlyReads() {
        fun clean(
            confidence: Float = 0.95f,
            changed: Int = 2,
            minimum: Float = 0.93f,
            uncertain: Int = 0,
            unclear: Boolean = false,
            corrected: Boolean = false
        ) = LiveFramePacing.isCleanOnePlyScreenRead(
            overallConfidence = confidence,
            changedSquareCount = changed,
            minimumChangedSquareConfidence = minimum,
            uncertainChangedSquares = uncertain,
            unclearProtectionEnabled = unclear,
            legalCorrectionApplied = corrected
        )

        assertTrue(clean())
        assertFalse(clean(confidence = 0.939f))
        assertFalse(clean(changed = 1))
        assertFalse(clean(changed = 5))
        assertFalse(clean(minimum = 0.919f))
        assertFalse(clean(uncertain = 1))
        assertFalse(clean(unclear = true))
        assertFalse(clean(corrected = true))
        assertFalse(clean(confidence = Float.NaN))
    }

    @Test
    fun captureSurfaceRecoveryRequiresStallAndHonorsSafetyGatesAndCooldown() {
        fun eligible(
            alive: Boolean = true,
            synced: Boolean = true,
            pending: Boolean = false,
            interactive: Boolean = true,
            mainVisible: Boolean = false,
            sequence: Long = 10L,
            age: Long = 120L,
            now: Long = 1_000L,
            last: Long = 0L
        ) = LiveFramePacing.shouldReattachCaptureSurface(
            serviceAlive = alive,
            hasValidBoardSync = synced,
            pendingSync = pending,
            screenInteractive = interactive,
            mainActivityVisible = mainVisible,
            latestFrameSequence = sequence,
            latestFrameAgeMs = age,
            nowMs = now,
            lastReattachMs = last
        )

        assertTrue(eligible())
        assertFalse(eligible(age = 119L))
        assertFalse(eligible(alive = false))
        assertFalse(eligible(synced = false))
        assertFalse(eligible(pending = true))
        assertFalse(eligible(interactive = false))
        assertFalse(eligible(mainVisible = true))
        assertFalse(eligible(sequence = 0L))
        assertFalse(eligible(now = 1_499L, last = 1_000L))
        assertTrue(eligible(now = 1_500L, last = 1_000L))
    }

    @Test
    fun provisionalVerificationRejectsOlderGenerationsAndNonNewerFrames() {
        val guard = ProvisionalFrameGuard()
        val first = guard.begin(10L)!!
        assertFalse(guard.accepts(first, 10L))
        assertTrue(guard.accepts(first, 11L))

        val second = guard.begin(12L)!!
        assertTrue(second.generation > first.generation)
        assertFalse(guard.accepts(first, 13L))
        assertTrue(guard.accepts(second, 13L))
        assertFalse(guard.confirm(first, 13L))
        assertTrue(guard.confirm(second, 13L))
        assertFalse(guard.isCurrent(second))

        val third = guard.begin(14L)!!
        guard.invalidate()
        assertFalse(guard.accepts(third, 15L))
        assertFalse(guard.isCurrent(third))
    }

    @Test
    fun stalledFollowUpRequestsBoundedRedraws() {
        assertFalse(LiveFramePacing.isRedrawDue(1100L, 1000L, 0L))
        assertTrue(LiveFramePacing.isRedrawDue(1120L, 1000L, 0L))
        assertFalse(LiveFramePacing.isRedrawDue(1200L, 1000L, 1120L))
        assertTrue(LiveFramePacing.isRedrawDue(1240L, 1000L, 1120L))
    }
}
