package com.duckchess.live

import com.duckchess.live.chess.RustChessCore
import com.duckchess.live.chess.RustLiveObservationDecision
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LiveObservationGateTest {
    @Before fun resetBeforeTest() = RustChessCore.resetLiveObservationGate()
    @After fun resetAfterTest() = RustChessCore.resetLiveObservationGate()

    private fun emptyBoard() = CharArray(64) { '.' }

    private fun observe(
        sequence: Long, timestamp: Long, current: CharArray, observed: CharArray,
        confidence: Float = 0.90f, changedSquareConfidence: Float = 0.90f,
        blackOrientation: Boolean = false
    ): RustLiveObservationDecision {
        val perSquare = FloatArray(64) { confidence }
        perSquare[0] = changedSquareConfidence
        return RustChessCore.evaluateLiveObservation(
            sequence, timestamp, current, observed, perSquare, confidence, blackOrientation
        )
    }

    @Test fun liveTransitionGuardRejectsPhantomPiecesButAllowsMovesAndPromotion() {
        val current = CharArray(64) { '.' }.apply {
            this[4] = 'K'
            this[60] = 'k'
            this[12] = 'P'
            this[48] = 'P'
            this[52] = 'p'
        }
        val moved = current.copyOf().apply {
            this[12] = '.'
            this[28] = 'P'
        }
        assertTrue(RustChessCore.canAcceptLiveTransition(current, moved))

        val promoted = current.copyOf().apply {
            this[48] = '.'
            this[56] = 'Q'
        }
        assertTrue(RustChessCore.canAcceptLiveTransition(current, promoted))

        val phantom = current.copyOf().apply { this[20] = 'B' }
        assertTrue(!RustChessCore.canAcceptLiveTransition(current, phantom))
    }

    @Test fun cachedFrameCannotConfirmBoardChange() {
        val current = emptyBoard()
        val observed = current.copyOf().apply { this[56] = 'P' }
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(1, 1_000, current, observed).status)
        assertEquals(RustChessCore.OBSERVATION_STALE, observe(1, 1_000, current, observed).status)
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(2, 2_000, current, observed).status)
        assertEquals(RustChessCore.OBSERVATION_CONFIRMED, observe(3, 3_000, current, observed).status)
    }

    @Test fun highConfidenceOrdinaryMoveStillRequiresThreeIndependentFrames() {
        val current = emptyBoard().apply { this[12] = 'P' }
        val observed = current.copyOf().apply {
            this[12] = '.'
            this[28] = 'P'
        }
        val confidences = FloatArray(64) { 0.98f }
        val first = RustChessCore.evaluateLiveObservation(
            1, 1_000, current, observed, confidences, 0.97f, false
        )
        assertEquals(3, first.requiredFrames)
        assertEquals(RustChessCore.OBSERVATION_PENDING, first.status)
        val second = RustChessCore.evaluateLiveObservation(
            2, 2_000, current, observed, confidences, 0.97f, false
        )
        assertEquals(RustChessCore.OBSERVATION_PENDING, second.status)
        val third = RustChessCore.evaluateLiveObservation(
            3, 3_000, current, observed, confidences, 0.97f, false
        )
        assertEquals(RustChessCore.OBSERVATION_CONFIRMED, third.status)
    }

    @Test fun highOverallConfidenceDoesNotBypassLowChangedSquareConfidence() {
        val current = emptyBoard().apply { this[12] = 'P' }
        val observed = current.copyOf().apply {
            this[12] = '.'
            this[28] = 'P'
        }
        val confidences = FloatArray(64) { 0.98f }.apply {
            // Board squares 12 and 28 map to visual confidence indices 52 and 36
            // with White at the bottom.
            this[52] = 0.80f
            this[36] = 0.80f
        }
        val first = RustChessCore.evaluateLiveObservation(
            1, 1_000, current, observed, confidences, 0.97f, false
        )
        assertEquals(3, first.requiredFrames)
        assertEquals(RustChessCore.OBSERVATION_PENDING, first.status)
    }

    @Test fun lowerConfidenceCandidateNeedsThreeIndependentFrames() {
        val current = emptyBoard()
        val observed = current.copyOf().apply { this[56] = 'P' }
        val first = observe(1, 1_000, current, observed, changedSquareConfidence = 0.68f)
        assertEquals(3, first.requiredFrames)
        assertEquals(RustChessCore.OBSERVATION_PENDING, first.status)
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(2, 2_000, current, observed, changedSquareConfidence = 0.68f).status)
        assertEquals(RustChessCore.OBSERVATION_CONFIRMED, observe(3, 3_000, current, observed, changedSquareConfidence = 0.68f).status)
    }

    @Test fun candidateChangeAndReturnToCurrentPositionResetConfirmation() {
        val current = emptyBoard()
        val candidateA = current.copyOf().apply { this[56] = 'P' }
        val candidateB = current.copyOf().apply { this[57] = 'N' }
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(1, 1_000, current, candidateA).status)
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(2, 2_000, current, candidateB).status)
        assertEquals(RustChessCore.OBSERVATION_UNCHANGED, observe(3, 3_000, current, current).status)
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(4, 4_000, current, candidateB).status)
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(5, 5_000, current, candidateB).status)
        assertEquals(RustChessCore.OBSERVATION_CONFIRMED, observe(6, 6_000, current, candidateB).status)
    }

    @Test fun rejectedCandidateMustCollectThreeNewFrames() {
        val current = emptyBoard()
        val observed = current.copyOf().apply { this[56] = 'P' }
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(1, 1_000, current, observed).status)
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(2, 2_000, current, observed).status)
        RustChessCore.rejectLiveObservationCandidate()
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(3, 3_000, current, observed).status)
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(4, 4_000, current, observed).status)
        assertEquals(RustChessCore.OBSERVATION_CONFIRMED, observe(5, 5_000, current, observed).status)
    }

    @Test fun outOfOrderTimestampCannotConfirmBoardChange() {
        val current = emptyBoard()
        val observed = current.copyOf().apply { this[56] = 'P' }
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(1, 2_000, current, observed).status)
        assertEquals(RustChessCore.OBSERVATION_STALE, observe(2, 1_500, current, observed).status)
        assertEquals(RustChessCore.OBSERVATION_PENDING, observe(3, 3_000, current, observed).status)
        assertEquals(RustChessCore.OBSERVATION_CONFIRMED, observe(4, 4_000, current, observed).status)
    }

    @Test fun changedSquareConfidenceUsesTheSelectedBoardOrientation() {
        val current = emptyBoard()
        val observed = current.copyOf().apply { this[7] = 'p' }
        val black = observe(1, 1_000, current, observed, changedSquareConfidence = 0.60f, blackOrientation = true)
        val white = RustChessCore.evaluateLiveObservation(
            2, 2_000, current, observed, FloatArray(64) { 0.90f }.apply { this[0] = 0.60f },
            0.90f, false
        )
        assertEquals(1, black.changedSquares)
        assertEquals(3, black.requiredFrames)
        assertEquals(1, white.changedSquares)
        assertEquals(3, white.requiredFrames)
    }

    @Test fun unchangedBoardUsesOverallConfidenceForConfirmationRequirement() {
        val board = emptyBoard()
        val result = RustChessCore.evaluateLiveObservation(
            1, 1_000, board, board, FloatArray(64) { 0.10f }, 0.80f, false
        )
        assertEquals(0, result.changedSquares)
        assertEquals(3, result.requiredFrames)
        assertTrue(kotlin.math.abs(result.minimumChangedSquareConfidence - 0.80f) < 1e-6f)
        assertEquals(RustChessCore.OBSERVATION_UNCHANGED, result.status)
    }
}
