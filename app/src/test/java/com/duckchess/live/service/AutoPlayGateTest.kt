package com.duckchess.live.service

import org.junit.Assert.*
import org.junit.Test

class AutoPlayGateTest {
    private val fen = "local-position"
    private val move = AutoPlayGate.Suggestion("e2e4", fen)
    private fun board(stable: Boolean = true, ended: Boolean = false, position: String = fen) =
        AutoPlayGate.BoardStatus(position, stable, ended)
    private val legal: (String, String) -> Boolean = { _, uci -> uci == "e2e4" }

    @Test fun onlyLocalOfflineTargetCanQueue() {
        val gate = AutoPlayGate()
        gate.setEnabled(true)
        val result = gate.offer(AutoPlayGate.Target.UNSUPPORTED, AutoPlayGate.Mode.FAST,
            board(), listOf(move), 100L, legal)
        assertEquals(AutoPlayGate.CancelReason.UNSUPPORTED_TARGET,
            (result as AutoPlayGate.Result.Cancelled).reason)
        assertFalse(gate.hasPending())
    }

    @Test fun duplicateSuggestionDoesNotResetCountdown() {
        val gate = AutoPlayGate()
        gate.setEnabled(true)
        gate.offer(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, AutoPlayGate.Mode.FAST,
            board(), listOf(move), 100L, legal)
        val repeated = gate.offer(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, AutoPlayGate.Mode.FAST,
            board(), listOf(move), 2_000L, legal)
        assertEquals(3_100L, (repeated as AutoPlayGate.Result.Countdown).remainingMillis)
    }

    @Test fun fastFallsThroughInvalidTopCandidateButMaximumDoesNot() {
        val gate = AutoPlayGate()
        gate.setEnabled(true)
        val bad = AutoPlayGate.Suggestion("a1a8", fen)
        val ranked = listOf(bad, move)
        assertTrue(gate.offer(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, AutoPlayGate.Mode.FAST,
            board(), ranked, 0L, legal) is AutoPlayGate.Result.Countdown)
        assertEquals(AutoPlayGate.CancelReason.INVALID_MOVE,
            (gate.offer(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, AutoPlayGate.Mode.MAXIMUM,
                board(), ranked, 0L, legal) as AutoPlayGate.Result.Cancelled).reason)
    }

    @Test fun staleBoardCancelsAndNoIntentIsReleased() {
        val gate = AutoPlayGate()
        gate.setEnabled(true)
        gate.offer(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, AutoPlayGate.Mode.FAST,
            board(), listOf(move), 0L, legal)
        val result = gate.poll(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD,
            board(position = "changed-position"), 6_000L, legal)
        assertEquals(AutoPlayGate.CancelReason.POSITION_MISMATCH,
            (result as AutoPlayGate.Result.Cancelled).reason)
    }

    @Test fun pauseAndGameEndCancelPending() {
        val gate = AutoPlayGate()
        gate.setEnabled(true)
        gate.offer(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, AutoPlayGate.Mode.FAST,
            board(), listOf(move), 0L, legal)
        assertEquals(AutoPlayGate.CancelReason.PAUSED,
            (gate.setPaused(true) as AutoPlayGate.Result.Cancelled).reason)
        gate.setPaused(false)
        gate.offer(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, AutoPlayGate.Mode.FAST,
            board(), listOf(move), 0L, legal)
        assertEquals(AutoPlayGate.CancelReason.GAME_ENDED,
            (gate.poll(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, board(ended = true),
                6_000L, legal) as AutoPlayGate.Result.Cancelled).reason)
    }

    @Test fun readyIntentIsOneShotAndOnlyAfterFiveSeconds() {
        val gate = AutoPlayGate()
        gate.setEnabled(true)
        gate.offer(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, AutoPlayGate.Mode.FAST,
            board(), listOf(move), 100L, legal)
        assertTrue(gate.poll(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, board(),
            5_099L, legal) is AutoPlayGate.Result.Countdown)
        assertEquals(move, (gate.poll(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, board(),
            5_100L, legal) as AutoPlayGate.Result.Ready).suggestion)
        assertTrue(gate.poll(AutoPlayGate.Target.LOCAL_OFFLINE_BOARD, board(),
            6_000L, legal) is AutoPlayGate.Result.Idle)
    }
}
