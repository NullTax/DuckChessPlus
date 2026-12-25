package com.duckchess.live.service

import com.duckchess.live.chess.ChessPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangedSquareMoveMatcherTest {
    private fun position(fen: String) = requireNotNull(ChessPosition.fromFen(fen))
    private fun changed(before: ChessPosition, after: ChessPosition): Set<Int> =
        (0 until 64).filterTo(LinkedHashSet()) { before.board[it] != after.board[it] }

    @Test
    fun proposesUniqueSingleMoveFromTrustedPosition() {
        val before = ChessPosition.start()
        val after = requireNotNull(before.applyUci("e2e4"))
        val result = ChangedSquareMoveMatcher.propose(before, after.board, changed(before, after))
        assertTrue(result.isUnique)
        assertEquals(listOf("e2e4"), result.proposedMoves)
        assertEquals(setOf(12, 28), result.observedChangedSquares)
    }

    @Test
    fun handlesCastlingIncludingBothRookSquares() {
        val before = position("r3k2r/8/8/8/8/8/8/R3K2R w KQkq - 0 1")
        val after = requireNotNull(before.applyUci("e1g1"))
        val result = ChangedSquareMoveMatcher.propose(before, after.board, changed(before, after))
        assertTrue(result.isUnique)
        assertEquals(listOf("e1g1"), result.proposedMoves)
        assertEquals(4, result.observedChangedSquares.size)
    }

    @Test
    fun handlesEnPassantWithThreeChangedSquares() {
        val before = position("4k3/8/8/3pP3/8/8/8/4K3 w - d6 0 1")
        val after = requireNotNull(before.applyUci("e5d6"))
        val result = ChangedSquareMoveMatcher.propose(before, after.board, changed(before, after))
        assertTrue(result.isUnique)
        assertEquals(listOf("e5d6"), result.proposedMoves)
        assertEquals(3, result.observedChangedSquares.size)
    }

    @Test
    fun handlesPromotionAndPromotionPieceIdentity() {
        val before = position("4k3/P7/8/8/8/8/8/4K3 w - - 0 1")
        val after = requireNotNull(before.applyUci("a7a8q"))
        val result = ChangedSquareMoveMatcher.propose(before, after.board, changed(before, after))
        assertTrue(result.isUnique)
        assertEquals(listOf("a7a8q"), result.proposedMoves)
        assertEquals('Q', after.board[56])
    }

    @Test
    fun handlesTwoConsecutivePliesAsOneObservedTransition() {
        val before = ChessPosition.start()
        val afterWhite = requireNotNull(before.applyUci("e2e4"))
        val afterBlack = requireNotNull(afterWhite.applyUci("e7e5"))
        val result = ChangedSquareMoveMatcher.propose(before, afterBlack.board, changed(before, afterBlack))
        assertTrue(result.isUnique)
        assertEquals(listOf("e2e4", "e7e5"), result.proposedMoves)
    }

    @Test
    fun missingChangedSquareEvidenceNeverProducesAProposal() {
        val before = ChessPosition.start()
        val after = requireNotNull(before.applyUci("e2e4"))
        val result = ChangedSquareMoveMatcher.propose(before, after.board, setOf(28))
        assertFalse(result.isUnique)
        assertNull(result.proposedMoves)
    }

    @Test
    fun extraHighlightSquareChangesDoNotInvalidateAUniqueLegalMove() {
        val before = ChessPosition.start()
        val after = requireNotNull(before.applyUci("e2e4"))
        val changed = changed(before, after) + 40
        val result = ChangedSquareMoveMatcher.propose(before, after.board, changed)
        assertTrue(result.isUnique)
        assertEquals(listOf("e2e4"), result.proposedMoves)
    }

    @Test
    fun pixelDiffDetectsSquareChangesAndIgnoresArrowMaskedPixels() {
        val before = IntArray(128 * 128)
        val after = before.copyOf()
        // Visual e2 and e4 for white orientation.
        for (y in 96 + 2 until 112 - 2) for (x in 64 + 2 until 80 - 2) {
            after[y * 128 + x] = 0xFFFFFFFF.toInt()
        }
        val changed = ChangedSquareMoveMatcher.detectChangedSquares(
            before, after, null, null, "white"
        )
        assertTrue(changed.contains(12))
        assertFalse(changed.contains(28))
        val masked = BooleanArray(128 * 128) { true }
        assertTrue(ChangedSquareMoveMatcher.detectChangedSquares(
            before, after, null, masked, "white"
        ).isEmpty())
    }
}
