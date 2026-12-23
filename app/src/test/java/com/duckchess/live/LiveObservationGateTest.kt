package com.duckchess.live

import com.duckchess.live.chess.RustChessCore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class LiveObservationGateTest {
    @Before
    fun resetBeforeTest() {
        RustChessCore.resetLiveObservationGate()
    }

    @After
    fun resetAfterTest() {
        RustChessCore.resetLiveObservationGate()
    }

    @Test
    fun cachedFrameCannotConfirmBoardChange() {
        assertEquals(
            RustChessCore.OBSERVATION_PENDING,
            RustChessCore.confirmLiveObservation(1, 1_000, "old", "new", 2)
        )
        assertEquals(
            RustChessCore.OBSERVATION_STALE,
            RustChessCore.confirmLiveObservation(1, 1_000, "old", "new", 2)
        )
        assertEquals(
            RustChessCore.OBSERVATION_CONFIRMED,
            RustChessCore.confirmLiveObservation(2, 2_000, "old", "new", 2)
        )
    }

    @Test
    fun lowerConfidenceCandidateNeedsThreeIndependentFrames() {
        assertEquals(0, RustChessCore.confirmLiveObservation(1, 1_000, "old", "new", 3))
        assertEquals(0, RustChessCore.confirmLiveObservation(2, 2_000, "old", "new", 3))
        assertEquals(1, RustChessCore.confirmLiveObservation(3, 3_000, "old", "new", 3))
    }

    @Test
    fun candidateChangeAndReturnToCurrentPositionResetConfirmation() {
        assertEquals(0, RustChessCore.confirmLiveObservation(1, 1_000, "old", "candidate-a", 2))
        assertEquals(0, RustChessCore.confirmLiveObservation(2, 2_000, "old", "candidate-b", 2))
        assertEquals(2, RustChessCore.confirmLiveObservation(3, 3_000, "old", "old", 2))
        assertEquals(0, RustChessCore.confirmLiveObservation(4, 4_000, "old", "candidate-b", 2))
        assertEquals(1, RustChessCore.confirmLiveObservation(5, 5_000, "old", "candidate-b", 2))
    }

    @Test
    fun outOfOrderTimestampCannotConfirmBoardChange() {
        assertEquals(0, RustChessCore.confirmLiveObservation(1, 2_000, "old", "new", 2))
        assertEquals(
            RustChessCore.OBSERVATION_STALE,
            RustChessCore.confirmLiveObservation(2, 1_500, "old", "new", 2)
        )
        assertEquals(1, RustChessCore.confirmLiveObservation(3, 3_000, "old", "new", 2))
    }
}
