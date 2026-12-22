package com.duckchess.live.vision

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.GameStateTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression for TikTok report (v2.4 floating overlay): the Black Queen on d8 was read as a
 * White Bishop, producing an impossible 17-vs-15 board that stuck until the Queen was captured.
 */
class MaterialRepairTest {

    private fun boardOf(boardFen: String): CharArray {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1")!!
        return CharArray(64) { pos.pieceAt(it) }
    }

    private val d8 = 7 * 8 + 3

    @Test
    fun blackQueenMisreadAsWhiteBishopOnD8IsRepairedToBlackQueen() {
        // Start position but d8 recognized as 'B' (White Bishop)
        val misread = "rnbBkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"
        val board = boardOf(misread)

        val pos = ChessPosition.fromFen("$misread w - - 0 1")!!
        assertFalse("17 White pieces must be implausible", pos.isPlausiblePieceCounts())

        // Prototype distances: d8 looks slightly more like 'B' than 'q' (the real-world confusion),
        // every other square matches its current label much better than any alternative.
        val fixes = DuckVisionEngine.repairArmyMaterialOverflow(board) { sq, ch ->
            when {
                sq == d8 && ch == 'B' -> 0.050f
                sq == d8 && ch == 'q' -> 0.056f
                sq == d8 -> 0.20f
                ch == board[sq] -> 0.02f
                else -> 0.30f
            }
        }
        assertEquals(mapOf(d8 to 'q'), fixes)

        board[d8] = fixes.getValue(d8)
        val repaired = ChessPosition.fromFen("${toBoardFen(board)} w KQkq - 0 1")!!
        assertEquals(ChessPosition.STARTING_BOARD_FEN, repaired.boardFen())
        assertTrue(repaired.isPlausiblePieceCounts())
    }

    @Test
    fun legalBoardsIncludingRealPromotionsAreNeverTouched() {
        val start = boardOf(ChessPosition.STARTING_BOARD_FEN)
        assertTrue(DuckVisionEngine.repairArmyMaterialOverflow(start) { _, _ -> 0.1f }.isEmpty())

        // White promoted a pawn to a third Bishop: 7 pawns + 3 bishops = legal
        val promoted = boardOf("4k3/8/8/8/8/2B5/PPPPPPP1/1BB1K3")
        assertTrue(ChessPosition.fromFen("4k3/8/8/8/8/2B5/PPPPPPP1/1BB1K3 w - - 0 1")!!.isPlausiblePieceCounts())
        assertTrue(DuckVisionEngine.repairArmyMaterialOverflow(promoted) { _, _ -> 0.1f }.isEmpty())
    }

    @Test
    fun threeBishopsWithEightPawnsIsImpossibleEvenWithSixteenPieces() {
        // 16 White pieces but 8 pawns + 3 bishops (no Queen): impossible without promotion
        val fen = "rnb1kbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBBKBNR"
        val pos = ChessPosition.fromFen("$fen w - - 0 1")!!
        assertFalse(pos.isPlausiblePieceCounts())
    }

    @Test
    fun trackerRefusesToResyncOntoImpossibleSeventeenPieceBoard() {
        val tracker = GameStateTracker()
        tracker.reset(ChessPosition.start())
        val accepted = tracker.resyncPiecePlacement("rnbBkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR", true)
        assertFalse("Tracker must never adopt a 17-piece White army", accepted)
        assertEquals(ChessPosition.STARTING_BOARD_FEN, tracker.position.boardFen())
    }

    private fun toBoardFen(board: CharArray): String {
        val sb = StringBuilder()
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0 until 8) {
                val ch = board[rank * 8 + file]
                if (ch == '.') {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(ch)
                }
            }
            if (empty > 0) sb.append(empty)
            if (rank > 0) sb.append('/')
        }
        return sb.toString()
    }
}
