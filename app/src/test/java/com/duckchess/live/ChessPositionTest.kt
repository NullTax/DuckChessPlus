package com.duckchess.live

import com.duckchess.live.chess.ChessPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChessPositionTest {
    private fun perft(pos: ChessPosition, depth: Int): Long {
        if (depth == 0) return 1L
        val moves = pos.legalMoves()
        if (depth == 1) return moves.size.toLong()
        var nodes = 0L
        for (m in moves) {
            nodes += perft(pos.applyMove(m), depth - 1)
        }
        return nodes
    }

    @Test
    fun perftFromStartPos() {
        val start = ChessPosition.start()
        assertEquals(20L, perft(start, 1))
        assertEquals(400L, perft(start, 2))
        assertEquals(8902L, perft(start, 3))
    }

    @Test
    fun castlingEnPassantAndCheckmate() {
        val matePos = ChessPosition.fromFen("rnb1kbnr/pppp1ppp/8/4p3/6Pq/5P2/PPPPP2P/RNBQKBNR w KQkq - 1 3")!!
        assertTrue(matePos.isInCheck())
        assertTrue(matePos.isCheckmate())
        assertTrue(matePos.isGameOver())

        // En passant test
        val epPos = ChessPosition.fromFen("rnbqkbnr/ppp1pppp/8/3pP3/8/8/PPPP1PPP/RNBQKBNR w KQkq d6 0 3")!!
        val epMove = epPos.parseUciMove("e5d6")
        assertNotNull(epMove)
        assertTrue(epPos.isCapture(epMove!!))
        val afterEp = epPos.applyMove(epMove)
        assertEquals('.', afterEp.pieceAt(ChessPosition.parseSquare("d5")))
        assertEquals('P', afterEp.pieceAt(ChessPosition.parseSquare("d6")))
    }

    @Test
    fun visualIndexMapping() {
        val a1 = ChessPosition.parseSquare("a1")
        val h8 = ChessPosition.parseSquare("h8")
        assertEquals(56, ChessPosition.squareToVisualIndex(a1, "white"))
        assertEquals(7, ChessPosition.squareToVisualIndex(h8, "white"))
        assertEquals(7, ChessPosition.squareToVisualIndex(a1, "black"))
        assertEquals(56, ChessPosition.squareToVisualIndex(h8, "black"))
        assertFalse(ChessPosition.start().isCheckmate())
    }
}
