package com.duckchess.live.engine

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.RustChessCore
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EngineLine
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.service.NativeLivePipeline
import org.json.JSONObject

/**
 * Pure-Kotlin tactical alpha-beta fallback (used ONLY on x86_64 emulators or devices
 * where ARM native libstockfish.so cannot execute).
 */
class FallbackTacticalEngine {
    private fun analyzeWithRust(pos: ChessPosition, movetimeMs: Int, multipv: Int): AnalysisSnapshot? {
        val raw = RustChessCore.fallbackTacticalSearch(pos.toFen(), movetimeMs, multipv) ?: return null
        return try {
            val root = JSONObject(raw)
            val array = root.optJSONArray("lines") ?: return null
            val depth = root.optInt("depth", 0).coerceAtLeast(0)
            if (array.length() == 0) {
                val eval = if (pos.isInCheck()) {
                    EvalScore(EvalType.MATE, if (pos.whiteToMove) -1 else 1)
                } else {
                    EvalScore(EvalType.CP, 0)
                }
                return AnalysisSnapshot(pos.toFen(), null, null, eval, 0, emptyList())
            }
            val lines = ArrayList<EngineLine>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: return null
                val evaluation = when (item.optString("score_type")) {
                    "MATE" -> EvalScore(EvalType.MATE, item.optInt("score_value"))
                    "CP" -> EvalScore(EvalType.CP, item.optInt("score_value"))
                    else -> null
                }
                val pvJson = item.optJSONArray("pv") ?: return null
                val pv = List(pvJson.length()) { pvJson.optString(it) }
                lines.add(
                    EngineLine(
                        rank = item.optInt("rank", index + 1),
                        move = item.optString("move"),
                        san = item.optString("san"),
                        evaluation = evaluation,
                        depth = item.optInt("depth", depth),
                        pv = pv
                    )
                )
            }
            val suggestions = NativeLivePipeline.classifyEngineLines(
                pos.toFen(), lines, multipv.coerceIn(1, 6)
            ).orEmpty()
            val best = lines.firstOrNull()
            AnalysisSnapshot(
                fen = pos.toFen(),
                bestMove = best?.move,
                bestSan = best?.san,
                evaluation = best?.evaluation,
                depth = depth,
                suggestions = suggestions
            )
        } catch (_: Exception) {
            null
        }
    }

    fun analyze(pos: ChessPosition, movetimeMs: Int, multipv: Int): AnalysisSnapshot {
        analyzeWithRust(pos, movetimeMs, multipv)?.let { return it }
        val legal = pos.legalMoves()
        if (legal.isEmpty()) {
            val eval = if (pos.isInCheck()) {
                EvalScore(EvalType.MATE, if (pos.whiteToMove) -1 else 1)
            } else {
                EvalScore(EvalType.CP, 0)
            }
            return AnalysisSnapshot(pos.toFen(), null, null, eval, 0, emptyList())
        }

        val deadline = System.currentTimeMillis() + movetimeMs.coerceIn(100, 1200)
        val depth = if (movetimeMs >= 600) 4 else 3
        val orderedRoot = legal.sortedByDescending { m ->
            val cap = pos.pieceAt(m.to)
            val capVal = if (cap != '.') pieceVal(cap) * 12 - pieceVal(pos.pieceAt(m.from)) else 0
            val promoVal = if (m.promotion != '\u0000') 800 else 0
            capVal + promoVal
        }
        val scored = ArrayList<Pair<ChessPosition.Move, Int>>(orderedRoot.size)
        for (mv in orderedRoot) {
            if (System.currentTimeMillis() > deadline && scored.isNotEmpty()) break
            val next = pos.applyMove(mv)
            val s = -negamax(next, depth - 1, -100_000, 100_000, deadline)
            scored.add(mv to s)
        }
        scored.sortByDescending { it.second }

        val sign = if (pos.whiteToMove) 1 else -1
        val lines = scored.take(multipv.coerceIn(1, 6)).mapIndexed { idx, (mv, s) ->
            val whiteCp = s * sign
            val eval = if (kotlin.math.abs(whiteCp) > 90_000) {
                EvalScore(EvalType.MATE, if (whiteCp > 0) 1 else -1)
            } else {
                EvalScore(EvalType.CP, whiteCp)
            }
            EngineLine(
                rank = idx + 1,
                move = mv.uci(),
                san = pos.toSan(mv),
                evaluation = eval,
                depth = depth,
                pv = listOf(mv.uci())
            )
        }

        val suggestions = NativeLivePipeline.classifyEngineLines(
            pos.toFen(), lines, multipv.coerceIn(1, 6)
        ).orEmpty()
        val best = lines.firstOrNull()
        return AnalysisSnapshot(
            fen = pos.toFen(),
            bestMove = best?.move,
            bestSan = best?.san,
            evaluation = best?.evaluation,
            depth = depth,
            suggestions = suggestions
        )
    }

    private fun negamax(pos: ChessPosition, depth: Int, alpha0: Int, beta: Int, deadline: Long): Int {
        if (System.currentTimeMillis() > deadline) {
            return evaluate(pos)
        }
        if (depth <= 0) {
            return quiesce(pos, alpha0, beta, 3, deadline)
        }
        val moves = pos.legalMoves()
        if (moves.isEmpty()) {
            return if (pos.isInCheck()) -95_000 - depth else 0
        }
        val ordered = moves.sortedByDescending { m ->
            val cap = pos.pieceAt(m.to)
            val capVal = if (cap != '.') pieceVal(cap) * 12 - pieceVal(pos.pieceAt(m.from)) else 0
            val promoVal = if (m.promotion != '\u0000') 800 else 0
            capVal + promoVal
        }
        var alpha = alpha0
        var best = -100_000
        for (mv in ordered) {
            val score = -negamax(pos.applyMove(mv), depth - 1, -beta, -alpha, deadline)
            if (score > best) best = score
            if (score > alpha) alpha = score
            if (alpha >= beta) break
        }
        return best
    }

    private fun quiesce(pos: ChessPosition, alpha0: Int, beta: Int, qDepth: Int, deadline: Long): Int {
        val standPat = evaluate(pos)
        if (qDepth <= 0 || System.currentTimeMillis() > deadline) return standPat
        if (standPat >= beta) return beta
        var alpha = maxOf(alpha0, standPat)
        val captures = pos.legalMoves().filter { pos.pieceAt(it.to) != '.' || it.promotion != '\u0000' }
            .sortedByDescending { pieceVal(pos.pieceAt(it.to)) * 10 - pieceVal(pos.pieceAt(it.from)) }
        for (mv in captures) {
            val score = -quiesce(pos.applyMove(mv), -beta, -alpha, qDepth - 1, deadline)
            if (score >= beta) return beta
            if (score > alpha) alpha = score
        }
        return alpha
    }

    private fun evaluate(pos: ChessPosition): Int {
        var whiteScore = 0
        for (sq in 0 until 64) {
            val ch = pos.pieceAt(sq)
            if (ch == '.') continue
            val isW = ch.isUpperCase()
            val pstSq = if (isW) sq else ((7 - (sq / 8)) * 8 + (sq % 8))
            val v = pieceVal(ch) + pstBonus(ch.lowercaseChar(), pstSq)
            if (isW) whiteScore += v else whiteScore -= v
        }
        return if (pos.whiteToMove) whiteScore else -whiteScore
    }

    private fun pstBonus(kind: Char, sq: Int): Int {
        val rank = sq / 8
        val file = sq % 8
        val centerDist = kotlin.math.abs(3.5f - file) + kotlin.math.abs(3.5f - rank)
        return when (kind) {
            'p' -> PAWN_PST[sq]
            'n' -> KNIGHT_PST[sq]
            'b' -> (14 - (centerDist * 4).toInt())
            'r' -> if (rank == 6) 22 else if (file == 3 || file == 4) 8 else 0
            'q' -> (10 - (centerDist * 3).toInt())
            'k' -> if (rank == 0 && (file == 6 || file == 2)) 24 else if (rank > 1) -20 else 0
            else -> 0
        }
    }

    companion object {
        private val PAWN_PST = intArrayOf(
            0,  0,  0,  0,  0,  0,  0,  0,
            5, 10, 10,-20,-20, 10, 10,  5,
            5, -5,-10,  0,  0,-10, -5,  5,
            0,  0,  0, 22, 22,  0,  0,  0,
            5,  5, 12, 26, 26, 12,  5,  5,
           10, 10, 20, 30, 30, 20, 10, 10,
           50, 50, 50, 50, 50, 50, 50, 50,
            0,  0,  0,  0,  0,  0,  0,  0
        )

        private val KNIGHT_PST = intArrayOf(
           -50,-40,-30,-30,-30,-30,-40,-50,
           -40,-20,  0,  5,  5,  0,-20,-40,
           -30,  5, 12, 16, 16, 12,  5,-30,
           -30,  0, 16, 22, 22, 16,  0,-30,
           -30,  5, 16, 22, 22, 16,  5,-30,
           -30,  0, 12, 16, 16, 12,  0,-30,
           -40,-20,  0,  0,  0,  0,-20,-40,
           -50,-40,-30,-30,-30,-30,-40,-50
        )
    }

    private fun pieceVal(ch: Char): Int = when (ch.lowercaseChar()) {
        'p' -> 100
        'n' -> 320
        'b' -> 330
        'r' -> 500
        'q' -> 900
        else -> 0
    }
}
