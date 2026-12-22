package com.duckchess.live

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.OpeningBook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpeningBookTest {
    @Test
    fun allWhiteAndBlackOpeningLinesAre100PercentLegal() {
        for ((key, lines) in OpeningBook.allWhiteLines()) {
            for (line in lines) {
                var pos = ChessPosition.start()
                for (uci in line) {
                    val mv = pos.parseUciMove(uci)
                    assertNotNull("Illegal move $uci in White opening '$key' at ${pos.toFen()}", mv)
                    pos = pos.applyMove(mv!!)
                }
            }
        }
        for ((key, lines) in OpeningBook.allBlackLines()) {
            for (line in lines) {
                var pos = ChessPosition.start()
                for (uci in line) {
                    val mv = pos.parseUciMove(uci)
                    assertNotNull("Illegal move $uci in Black opening '$key' at ${pos.toFen()}", mv)
                    pos = pos.applyMove(mv!!)
                }
            }
        }
        assertEquals(25, OpeningBook.WHITE_OPENINGS.size)
        assertEquals(22, OpeningBook.BLACK_OPENINGS.size)
    }

    @Test
    fun warningOpeningsAndTrollMovesWork() {
        assertTrue("alien_gambit" in OpeningBook.WARNING_OPENING_KEYS)
        assertTrue("bongcloud" in OpeningBook.WARNING_OPENING_KEYS)
        assertTrue("dog_gambit" in OpeningBook.WARNING_OPENING_KEYS)

        val afterE4E5 = ChessPosition.start().applyUci("e2e4")!!.applyUci("e7e5")!!
        val bongMoves = OpeningBook.preferredOpeningMoves(afterE4E5, "bongcloud")
        assertTrue("Expected e1e2 for Bongcloud, got $bongMoves", "e1e2" in bongMoves)

        val afterC3D5 = ChessPosition.start().applyUci("c2c3")!!.applyUci("d7d5")!!
        val dogMoves2 = OpeningBook.preferredOpeningMoves(afterC3D5, "dog_gambit")
        assertTrue("Expected b1a3 for Dog Gambit, got $dogMoves2", "b1a3" in dogMoves2)
    }
}
