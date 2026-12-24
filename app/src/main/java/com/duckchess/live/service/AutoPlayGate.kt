package com.duckchess.live.service

/**
 * Deterministic Auto Play beta gate. This class only releases a validated move intent;
 * a caller must execute it on its own local offline board. No screen gestures, WebView
 * interaction, or Accessibility APIs are used here.
 */
internal class AutoPlayGate(
    private val countdownMillis: Long = 5_000L
) {
    enum class Mode { FAST, BALANCED, MAXIMUM, ULTRA }
    enum class Target { LOCAL_OFFLINE_BOARD, UNSUPPORTED }
    enum class CancelReason {
        DISABLED, PAUSED, UNSUPPORTED_TARGET, UNSTABLE_BOARD, POSITION_MISMATCH,
        INVALID_MOVE, PROMOTION_REQUIRES_CHOICE, GAME_ENDED
    }

    data class Suggestion(
        val uci: String,
        val sourceFen: String,
        val requiresPromotionChoice: Boolean = false
    )

    data class BoardStatus(
        val fen: String,
        val stable: Boolean,
        val gameEnded: Boolean = false
    )

    sealed class Result {
        data class Countdown(val remainingMillis: Long) : Result()
        data class Ready(val suggestion: Suggestion) : Result()
        data class Cancelled(val reason: CancelReason) : Result()
        object Idle : Result()
    }

    private data class Pending(
        val suggestion: Suggestion,
        val signature: String,
        val deadline: Long
    )

    private var enabled = false
    private var paused = false
    private var pending: Pending? = null
    private var lastCancelled: CancelReason? = null

    @Synchronized
    fun setEnabled(value: Boolean): Result {
        enabled = value
        if (!value) return cancel(CancelReason.DISABLED)
        return Result.Idle
    }

    @Synchronized
    fun setPaused(value: Boolean): Result {
        paused = value
        if (value) return cancel(CancelReason.PAUSED)
        return Result.Idle
    }

    /**
     * A duplicate stable suggestion preserves its original deadline. Fast/Balanced
     * may fall through ranked candidates; Maximum/Ultra inspect only the first.
     */
    @Synchronized
    fun offer(
        target: Target,
        mode: Mode,
        board: BoardStatus,
        ranked: List<Suggestion>,
        nowMillis: Long,
        isLegal: (fen: String, uci: String) -> Boolean
    ): Result {
        val gateFailure = gateFailure(target, board)
        if (gateFailure != null) return cancel(gateFailure)
        if (!enabled) return cancel(CancelReason.DISABLED)
        if (paused) return cancel(CancelReason.PAUSED)

        val candidates = when (mode) {
            Mode.FAST, Mode.BALANCED -> ranked
            Mode.MAXIMUM, Mode.ULTRA -> ranked.take(1)
        }
        val selected = candidates.firstOrNull {
            it.sourceFen == board.fen &&
                !it.requiresPromotionChoice &&
                isLegal(board.fen, it.uci)
        } ?: return cancel(
            if (candidates.any { it.requiresPromotionChoice }) {
                CancelReason.PROMOTION_REQUIRES_CHOICE
            } else {
                CancelReason.INVALID_MOVE
            }
        )

        val signature = "${board.fen}|${selected.uci}"
        val current = pending
        if (current != null && current.signature == signature) {
            return Result.Countdown((current.deadline - nowMillis).coerceAtLeast(0L))
        }

        pending = Pending(selected, signature, nowMillis + countdownMillis)
        lastCancelled = null
        return Result.Countdown(countdownMillis)
    }

    /**
     * Returns a one-shot intent only for a still-stable, unchanged local board.
     * The caller must revalidate and apply it using its offline board rules.
     */
    @Synchronized
    fun poll(
        target: Target,
        board: BoardStatus,
        nowMillis: Long,
        isLegal: (fen: String, uci: String) -> Boolean
    ): Result {
        val gateFailure = gateFailure(target, board)
        if (gateFailure != null) return cancel(gateFailure)
        if (!enabled) return cancel(CancelReason.DISABLED)
        if (paused) return cancel(CancelReason.PAUSED)

        val current = pending ?: return Result.Idle
        if (board.fen != current.suggestion.sourceFen) {
            return cancel(CancelReason.POSITION_MISMATCH)
        }
        if (!isLegal(board.fen, current.suggestion.uci)) {
            return cancel(CancelReason.INVALID_MOVE)
        }
        val remaining = current.deadline - nowMillis
        if (remaining > 0L) return Result.Countdown(remaining)

        pending = null
        return Result.Ready(current.suggestion)
    }

    @Synchronized
    fun cancelPending(reason: CancelReason): Result = cancel(reason)

    @Synchronized
    fun hasPending(): Boolean = pending != null

    private fun gateFailure(target: Target, board: BoardStatus): CancelReason? = when {
        target != Target.LOCAL_OFFLINE_BOARD -> CancelReason.UNSUPPORTED_TARGET
        board.gameEnded -> CancelReason.GAME_ENDED
        !board.stable -> CancelReason.UNSTABLE_BOARD
        else -> null
    }

    private fun cancel(reason: CancelReason): Result {
        pending = null
        lastCancelled = reason
        return Result.Cancelled(reason)
    }
}
