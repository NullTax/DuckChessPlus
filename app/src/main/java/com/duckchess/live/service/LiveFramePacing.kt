package com.duckchess.live.service

internal object LiveFramePacing {
    const val IDLE_PROBE_INTERVAL_MS = 1_000L
    const val BOARD_OCCLUSION_PROBE_INTERVAL_MS = 250L
    const val BOARD_OCCLUSION_GRACE_MS = 2_500L
    private const val MOVING_GAP_MS = 20L

    fun isBoardOcclusionProbeDue(nowMs: Long, lastProbeAtMs: Long): Boolean =
        lastProbeAtMs <= 0L || nowMs < lastProbeAtMs ||
            nowMs - lastProbeAtMs >= BOARD_OCCLUSION_PROBE_INTERVAL_MS

    fun hasBoardGeometryChanged(
        oldLeft: Int,
        oldTop: Int,
        oldSize: Int,
        newLeft: Int,
        newTop: Int,
        newSize: Int,
        tolerancePx: Int
    ): Boolean {
        val tolerance = tolerancePx.coerceAtLeast(0)
        return kotlin.math.abs(oldLeft - newLeft) > tolerance ||
            kotlin.math.abs(oldTop - newTop) > tolerance ||
            kotlin.math.abs(oldSize - newSize) > tolerance
    }

    fun shouldSkipBoardOcclusionCallback(nowMs: Long, lastProbeAtMs: Long): Boolean =
        lastProbeAtMs > 0L && !isBoardOcclusionProbeDue(nowMs, lastProbeAtMs)

    fun shouldEnterDeepIdleAfterOcclusion(nowMs: Long, occlusionSinceMs: Long): Boolean =
        occlusionSinceMs > 0L && nowMs >= occlusionSinceMs &&
            nowMs - occlusionSinceMs >= BOARD_OCCLUSION_GRACE_MS

    fun shouldSkipCaptureCallback(
        forceSyncPending: Boolean,
        hudDragging: Boolean,
        deepIdle: Boolean,
        boardOcclusionProbePending: Boolean
    ): Boolean = !forceSyncPending &&
        (hudDragging || deepIdle || boardOcclusionProbePending)

    fun shouldDecodeFrame(
        hasValidBoardSync: Boolean,
        pendingSync: Boolean,
        nowMs: Long,
        lastIdleProbeAtMs: Long
    ): Boolean = hasValidBoardSync || pendingSync || lastIdleProbeAtMs <= 0L ||
        nowMs < lastIdleProbeAtMs || nowMs - lastIdleProbeAtMs >= IDLE_PROBE_INTERVAL_MS

    fun idleProbeDelayMs(nowMs: Long, lastIdleProbeAtMs: Long): Long =
        if (lastIdleProbeAtMs <= 0L || nowMs < lastIdleProbeAtMs) 0L
        else (IDLE_PROBE_INTERVAL_MS - (nowMs - lastIdleProbeAtMs)).coerceIn(80L, IDLE_PROBE_INTERVAL_MS)

    fun shouldPauseForHudDrag(
        dragActive: Boolean,
        nowMs: Long,
        quietUntilMs: Long,
        forceSyncPending: Boolean = false
    ): Boolean = !forceSyncPending && (dragActive || nowMs < quietUntilMs)
    private const val FOLLOW_UP_GAP_MS = 14L
    private const val STALLED_REDRAW_MS = 120L

    fun hasUnprocessedFrame(latestSequence: Long, processedSequence: Long): Boolean =
        latestSequence > 0L && latestSequence > processedSequence

    fun skippedFrames(latestSequence: Long, processedSequence: Long): Long =
        (latestSequence - processedSequence - 1L).coerceAtLeast(0L)

    fun remainingGapMs(nowMs: Long, lastRecognitionMs: Long, followUp: Boolean): Long {
        val gapMs = if (followUp) FOLLOW_UP_GAP_MS else MOVING_GAP_MS
        return (gapMs - (nowMs - lastRecognitionMs)).coerceIn(0L, gapMs)
    }

    fun shouldUseFollowUpGap(requested: Boolean, urgentUntilMs: Long, nowMs: Long): Boolean =
        requested || (urgentUntilMs > 0L && nowMs < urgentUntilMs)

    fun isRedrawDue(nowMs: Long, lastRecognitionMs: Long, lastRedrawMs: Long): Boolean =
        nowMs - lastRecognitionMs >= STALLED_REDRAW_MS && nowMs - lastRedrawMs >= STALLED_REDRAW_MS

    fun isCleanOnePlyScreenRead(
        overallConfidence: Float,
        changedSquareCount: Int,
        minimumChangedSquareConfidence: Float,
        uncertainChangedSquares: Int,
        unclearProtectionEnabled: Boolean,
        legalCorrectionApplied: Boolean
    ): Boolean =
        !unclearProtectionEnabled && !legalCorrectionApplied &&
            overallConfidence.isFinite() && overallConfidence >= 0.94f &&
            changedSquareCount in 2..4 &&
            minimumChangedSquareConfidence.isFinite() &&
            minimumChangedSquareConfidence >= 0.92f &&
            uncertainChangedSquares == 0

    fun shouldReattachCaptureSurface(
        serviceAlive: Boolean,
        hasValidBoardSync: Boolean,
        pendingSync: Boolean,
        screenInteractive: Boolean,
        mainActivityVisible: Boolean,
        latestFrameSequence: Long,
        latestFrameAgeMs: Long,
        nowMs: Long,
        lastReattachMs: Long,
        minimumFrameAgeMs: Long = 120L,
        cooldownMs: Long = 500L
    ): Boolean =
        serviceAlive && hasValidBoardSync && !pendingSync &&
            screenInteractive && !mainActivityVisible &&
            latestFrameSequence > 0L && latestFrameAgeMs >= minimumFrameAgeMs &&
            (lastReattachMs <= 0L || nowMs - lastReattachMs >= cooldownMs)
}

internal object LiveOverlayMaskPolicy {
    fun excludesPixel(
        index: Int,
        currentMask: BooleanArray?,
        baselineMask: BooleanArray?
    ): Boolean =
        index >= 0 &&
            (currentMask?.getOrNull(index) == true || baselineMask?.getOrNull(index) == true)
}

internal object LiveReconciliationPolicy {
    const val VISUAL_MISMATCH_THRESHOLD = 1.25f

    fun shouldAcceptUnchangedVisualBaseline(deltaFromTrustedBaseline: Float): Boolean =
        deltaFromTrustedBaseline.isFinite() &&
            deltaFromTrustedBaseline >= 0f &&
            deltaFromTrustedBaseline <= VISUAL_MISMATCH_THRESHOLD
}

/**
 * Keeps unresolved live observations active long enough to request fresh frames and
 * escalates to a clean sync instead of allowing a stale board baseline to become permanent.
 */
internal class LiveReconciliationWatchdog(
    private val nudgeIntervalMs: Long = 120L,
    private val cleanSyncAfterMs: Long = 900L
) {
    private var unresolvedSinceMs = 0L
    private var lastNudgeAtMs = Long.MIN_VALUE

    val isActive: Boolean
        get() = unresolvedSinceMs > 0L

    fun noteUnresolved(nowMs: Long): Boolean {
        val now = nowMs.coerceAtLeast(1L)
        if (unresolvedSinceMs == 0L) {
            unresolvedSinceMs = now
            lastNudgeAtMs = Long.MIN_VALUE
        }
        if (lastNudgeAtMs == Long.MIN_VALUE || now - lastNudgeAtMs >= nudgeIntervalMs) {
            lastNudgeAtMs = now
            return true
        }
        return false
    }

    fun shouldEscalate(nowMs: Long): Boolean =
        unresolvedSinceMs > 0L && nowMs - unresolvedSinceMs >= cleanSyncAfterMs

    fun unresolvedAgeMs(nowMs: Long): Long =
        if (unresolvedSinceMs == 0L) 0L else (nowMs - unresolvedSinceMs).coerceAtLeast(0L)

    fun reset() {
        unresolvedSinceMs = 0L
        lastNudgeAtMs = Long.MIN_VALUE
    }
}

/** Requires a stable board reading from distinct, increasing capture frames. */
internal class ForceSyncConsensus(private val requiredFrames: Int = 3) {
    private var candidateFen: String? = null
    private var candidateOrientation: String? = null
    private var lastSequence = 0L
    var consecutiveCount: Int = 0
        private set

    fun reset() {
        candidateFen = null
        candidateOrientation = null
        lastSequence = 0L
        consecutiveCount = 0
    }

    fun observe(frameSequence: Long, boardFen: String, orientation: String): Boolean {
        if (frameSequence <= lastSequence || frameSequence <= 0L) return false
        lastSequence = frameSequence
        if (candidateFen == boardFen && candidateOrientation == orientation) {
            consecutiveCount++
        } else {
            candidateFen = boardFen
            candidateOrientation = orientation
            consecutiveCount = 1
        }
        return consecutiveCount >= requiredFrames
    }
}


/**
 * Tracks the newest provisional screen-read generation. A verification result is useful
 * only when it belongs to the current generation and comes from a strictly newer frame.
 */
internal class ProvisionalFrameGuard {
    data class Token(val generation: Long, val sourceFrameSequence: Long)

    private var generation = 0L
    private var latestSourceSequence = 0L
    private var current: Token? = null

    @Synchronized
    fun begin(sourceFrameSequence: Long): Token? {
        if (sourceFrameSequence <= 0L || sourceFrameSequence <= latestSourceSequence) return null
        latestSourceSequence = sourceFrameSequence
        generation++
        return Token(generation, sourceFrameSequence).also { current = it }
    }

    @Synchronized
    fun accepts(token: Token, verificationFrameSequence: Long): Boolean =
        current == token && verificationFrameSequence > token.sourceFrameSequence

    @Synchronized
    fun confirm(token: Token, verificationFrameSequence: Long): Boolean {
        if (!accepts(token, verificationFrameSequence)) return false
        current = null
        return true
    }

    @Synchronized
    fun isCurrent(token: Token): Boolean = current == token

    @Synchronized
    fun invalidate() {
        generation++
        current = null
    }
}

/** Validated reusable-bitmap layout for an RGBA_8888 ImageReader plane. */
internal data class CapturePlaneLayout(
    val width: Int,
    val height: Int,
    val paddedWidth: Int,
    val requiredBytes: Int
)

internal object CapturePlaneLayoutResolver {
    fun resolve(width: Int, height: Int, pixelStride: Int, rowStride: Int): CapturePlaneLayout? {
        if (width <= 0 || height <= 0 || pixelStride != 4 || rowStride <= 0) return null
        val minimumRowBytes = width.toLong() * pixelStride.toLong()
        if (minimumRowBytes > Int.MAX_VALUE || rowStride.toLong() < minimumRowBytes) return null
        if (rowStride % pixelStride != 0) return null
        val requiredBytes = rowStride.toLong() * height.toLong()
        if (requiredBytes > Int.MAX_VALUE) return null
        return CapturePlaneLayout(width, height, rowStride / pixelStride, requiredBytes.toInt())
    }
}
