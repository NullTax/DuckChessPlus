package com.duckchess.live.engine

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.RustChessCore
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EngineLine
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.service.NativeLivePipeline
import org.json.JSONObject

/**
 * Tactical fallback whose search and chess-position processing are Rust-owned.
 * Kotlin only decodes the native result into UI/domain models.
 */
class FallbackTacticalEngine {
    fun analyze(pos: ChessPosition, movetimeMs: Int, multipv: Int): AnalysisSnapshot {
        val fen = pos.toFen()
        val raw = RustChessCore.fallbackTacticalSearch(
            fen, movetimeMs.coerceIn(100, 1200), multipv.coerceIn(1, 6)
        ) ?: return AnalysisSnapshot(fen, null, null, null, 0, emptyList())

        return try {
            val root = JSONObject(raw)
            val array = root.optJSONArray("lines") ?: return AnalysisSnapshot(
                fen, null, null, null, 0, emptyList()
            )
            val depth = root.optInt("depth", 0).coerceAtLeast(0)
            val lines = ArrayList<EngineLine>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val evaluation = when (item.optString("score_type")) {
                    "MATE" -> EvalScore(EvalType.MATE, item.optInt("score_value"))
                    "CP" -> EvalScore(EvalType.CP, item.optInt("score_value"))
                    else -> null
                }
                val pvJson = item.optJSONArray("pv") ?: continue
                val pv = List(pvJson.length()) { pvJson.optString(it) }
                val move = item.optString("move")
                if (move.length !in 4..5 || pv.isEmpty() || pv.first() != move) continue
                lines.add(
                    EngineLine(
                        rank = item.optInt("rank", index + 1),
                        move = move,
                        san = item.optString("san"),
                        evaluation = evaluation,
                        depth = item.optInt("depth", depth),
                        pv = pv
                    )
                )
            }
            val suggestions = NativeLivePipeline.classifyEngineLines(
                fen, lines, multipv.coerceIn(1, 6)
            ).orEmpty()
            val best = lines.firstOrNull()
            AnalysisSnapshot(
                fen = fen,
                bestMove = best?.move,
                bestSan = best?.san,
                evaluation = best?.evaluation,
                depth = depth,
                suggestions = suggestions
            )
        } catch (_: Exception) {
            AnalysisSnapshot(fen, null, null, null, 0, emptyList())
        }
    }
}
