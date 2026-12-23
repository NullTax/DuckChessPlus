package com.duckchess.live.service

internal object LiveFramePacing {
    private const val MOVING_GAP_MS = 20L
    private const val FOLLOW_UP_GAP_MS = 14L
    private const val STALLED_REDRAW_MS = 120L

    fun hasUnprocessedFrame(latestSequence: Long, processedSequence: Long): Boolean =
        latestSequence > 0L && latestSequence > processedSequence

    fun remainingGapMs(nowMs: Long, lastRecognitionMs: Long, followUp: Boolean): Long {
        val gapMs = if (followUp) FOLLOW_UP_GAP_MS else MOVING_GAP_MS
        return (gapMs - (nowMs - lastRecognitionMs)).coerceIn(0L, gapMs)
    }

    fun shouldUseFollowUpGap(requested: Boolean, urgentUntilMs: Long, nowMs: Long): Boolean =
        requested || (urgentUntilMs > 0L && nowMs < urgentUntilMs)

    fun isRedrawDue(nowMs: Long, lastRecognitionMs: Long, lastRedrawMs: Long): Boolean =
        nowMs - lastRecognitionMs >= STALLED_REDRAW_MS && nowMs - lastRedrawMs >= STALLED_REDRAW_MS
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
