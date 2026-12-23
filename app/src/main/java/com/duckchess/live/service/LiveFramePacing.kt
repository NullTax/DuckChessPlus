package com.duckchess.live.service

internal object LiveFramePacing {
    private const val MOVING_GAP_MS = 28L
    private const val FOLLOW_UP_GAP_MS = 18L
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
