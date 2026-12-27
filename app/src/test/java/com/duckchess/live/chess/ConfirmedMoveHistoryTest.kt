package com.duckchess.live.chess

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfirmedMoveHistoryTest {
    private val start = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

    @Test
    fun acceptedMovesAreReplayedFromTheirTrustedAnchor() {
        val history = ConfirmedMoveHistory()
        history.accept(null, start, "ACCEPTED_SYNC", false, emptyList())
        val afterWhite = ChessPosition.fromFen(start)!!.applyUci("e2e4")!!.toFen()
        history.accept(start, afterWhite, "ACCEPTED_MOVE", true, listOf("e2e4"))
        val afterBlack = ChessPosition.fromFen(afterWhite)!!.applyUci("e7e5")!!.toFen()
        val two = history.accept(afterWhite, afterBlack, "ACCEPTED_MOVE", true, listOf("e7e5"))

        assertEquals(start, two.anchorFen)
        assertEquals(listOf("e2e4", "e7e5"), two.moves)
        assertEquals("position fen " + start + " moves e2e4 e7e5", two.commandFor(afterBlack))
    }

    @Test
    fun unchangedAcceptedFramesPreserveTheConfirmedMoveChain() {
        val history = ConfirmedMoveHistory()
        history.accept(null, start, "ACCEPTED_SYNC", false, emptyList())
        val afterWhite = ChessPosition.fromFen(start)!!.applyUci("e2e4")!!.toFen()
        val tracked = history.accept(start, afterWhite, "ACCEPTED_MOVE", true, listOf("e2e4"))
        val unchanged = history.accept(afterWhite, afterWhite, "ACCEPTED_STABLE", false, emptyList())

        assertEquals(tracked, unchanged)
    }

    @Test
    fun duckFusionCorrectionReanchorsAndDiscardsEarlierHistory() {
        val history = ConfirmedMoveHistory()
        history.accept(null, start, "ACCEPTED_SYNC", false, emptyList())
        val afterMove = ChessPosition.fromFen(start)!!.applyUci("e2e4")!!.toFen()
        history.accept(start, afterMove, "ACCEPTED_MOVE", true, listOf("e2e4"))
        val corrected = ChessPosition.fromFen(start)!!.applyUci("d2d4")!!.toFen()
        val result = history.accept(afterMove, corrected, "ACCEPTED_DUCKFUSION_CORRECTION", true, emptyList())

        assertEquals(corrected, result.anchorFen)
        assertTrue(result.moves.isEmpty())
        assertEquals("position fen " + corrected, result.commandFor(corrected))
    }

    @Test
    fun forceRecoveryReanchorsEvenWhenPositionDidNotChange() {
        val history = ConfirmedMoveHistory()
        history.accept(null, start, "ACCEPTED_SYNC", false, emptyList())
        val afterWhite = ChessPosition.fromFen(start)!!.applyUci("e2e4")!!.toFen()
        history.accept(start, afterWhite, "ACCEPTED_MOVE", true, listOf("e2e4"))
        val recovered = history.accept(
            afterWhite, afterWhite, "ACCEPTED_FORCE_RECOVERY", false, emptyList()
        )
        assertEquals(afterWhite, recovered.anchorFen)
        assertTrue(recovered.moves.isEmpty())
    }

    @Test
    fun mismatchedMoveChainFallsBackToCurrentFen() {
        val history = ConfirmedMoveHistory()
        history.accept(null, start, "ACCEPTED_SYNC", false, emptyList())
        val unexpected = ChessPosition.fromFen(start)!!.applyUci("d2d4")!!.toFen()
        val result = history.accept(start, unexpected, "ACCEPTED_MOVE", true, listOf("e2e4"))
        assertEquals(unexpected, result.anchorFen)
        assertTrue(result.moves.isEmpty())
    }
}
