package com.duckchess.live.vision

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.RustChessCore
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Canonical-board exclusion mask for DuckChess+'s own overlay.
 * Rust performs the normal rasterization path; this matching Kotlin path is retained
 * for JVM tests and devices where the native library cannot be loaded.
 */
object GeometricArrowMask {
    fun buildMask(
        boardSize: Int,
        orientation: String,
        suggestions: List<MoveSuggestion>,
        showArrows: Boolean
    ): BooleanArray? {
        if (!showArrows || suggestions.isEmpty() || boardSize < 64 || boardSize % 8 != 0) return null
        val fromSquares = IntArray(suggestions.size)
        val toSquares = IntArray(suggestions.size)
        val categories = IntArray(suggestions.size)
        val promotions = BooleanArray(suggestions.size)
        for ((index, suggestion) in suggestions.withIndex()) {
            if (suggestion.move.length < 4) return buildFallbackMask(boardSize, orientation, suggestions)
            val from = ChessPosition.parseSquare(suggestion.move.substring(0, 2))
            val to = ChessPosition.parseSquare(suggestion.move.substring(2, 4))
            if (from !in 0..63 || to !in 0..63 || from == to) {
                return buildFallbackMask(boardSize, orientation, suggestions)
            }
            fromSquares[index] = from
            toSquares[index] = to
            categories[index] = when (suggestion.category) {
                MoveCategory.BRILLIANT -> 0
                MoveCategory.BEST -> 1
                MoveCategory.GOOD -> 2
                MoveCategory.PREMOVE -> 3
            }
            promotions[index] = suggestion.promotionBadgeLabel() != null
        }
        RustChessCore.buildOverlayArrowMask(
            boardSize, fromSquares, toSquares, categories, promotions, orientation == "black"
        )?.let { return it }
        return buildFallbackMask(boardSize, orientation, suggestions)
    }

    private fun buildFallbackMask(
        boardSize: Int,
        orientation: String,
        suggestions: List<MoveSuggestion>
    ): BooleanArray {
        val mask = BooleanArray(boardSize * boardSize)
        val cell = boardSize / 8f
        for ((index, suggestion) in suggestions.withIndex()) {
            if (suggestion.move.length < 4) continue
            val from = ChessPosition.parseSquare(suggestion.move.substring(0, 2))
            val to = ChessPosition.parseSquare(suggestion.move.substring(2, 4))
            if (from !in 0..63 || to !in 0..63 || from == to) continue
            val fromVisual = ChessPosition.squareToVisualIndex(from, orientation)
            val toVisual = ChessPosition.squareToVisualIndex(to, orientation)
            val x1 = ((fromVisual % 8) + 0.5f) * cell
            val y1 = ((fromVisual / 8) + 0.5f) * cell
            val x2 = ((toVisual % 8) + 0.5f) * cell
            val y2 = ((toVisual / 8) + 0.5f) * cell
            val promotion = suggestion.promotionBadgeLabel() != null
            val duplicateRank = if (promotion) {
                (0 until index).count {
                    suggestions[it].move.length >= 4 &&
                        suggestions[it].move.substring(0, 4) == suggestion.move.substring(0, 4)
                }
            } else 0

            if (suggestion.category == MoveCategory.PREMOVE) {
                // Premove indicators are perimeter strokes, so leave the piece interior untouched.
                paintSquareTintBorder(mask, boardSize, fromVisual, cell)
                paintSquareTintBorder(mask, boardSize, toVisual, cell)
            }

            val dx = x2 - x1
            val dy = y2 - y1
            val length = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (length < 1f) continue
            val ux = dx / length
            val uy = dy / length
            val shift = if (duplicateRank > 0) {
                (if (duplicateRank % 2 == 1) 1f else -1f) *
                    ((duplicateRank + 1) / 2) * (cell * 0.055f)
            } else 0f
            val sx1 = x1 - uy * shift
            val sy1 = y1 + ux * shift
            val sx2 = x2 - uy * shift
            val sy2 = y2 + ux * shift
            val widthScale = when (suggestion.category) {
                MoveCategory.BRILLIANT -> 0.125f
                MoveCategory.BEST -> if (index == 0) 0.12f else 0.105f
                MoveCategory.GOOD -> 0.10f
                MoveCategory.PREMOVE -> 0.12f
            }
            val tipBack = cell * (0.13f + 0.04f * min(2, duplicateRank))
            val tipX = sx2 - ux * tipBack
            val tipY = sy2 - uy * tipBack
            val lineEndX = tipX - ux * (cell * 0.23f)
            val lineEndY = tipY - uy * (cell * 0.23f)
            if (suggestion.category == MoveCategory.BRILLIANT) {
                val glowRadius = max(3.5f, cell * widthScale * 2.1f * 0.5f) + 2f
                paintCapsule(mask, boardSize, sx1, sy1, lineEndX, lineEndY, glowRadius)
            }
            val shaftRadius = max(1.75f, cell * widthScale * 0.5f) + 2f
            paintCapsule(mask, boardSize, sx1, sy1, lineEndX, lineEndY, shaftRadius)
            val nx = -uy * (cell * 0.20f)
            val ny = ux * (cell * 0.20f)
            paintTriangle(
                mask, boardSize,
                tipX, tipY,
                lineEndX + nx, lineEndY + ny,
                lineEndX - nx, lineEndY - ny
            )

            if (promotion) {
                val badgeShift = if (duplicateRank > 0) {
                    (if (duplicateRank % 2 == 1) -1f else 1f) * cell * 0.045f
                } else 0f
                val radius = if (duplicateRank > 0) cell * 0.16f else cell * 0.195f
                paintCircle(mask, boardSize, x2 + cell * 0.21f + badgeShift, y2 - cell * 0.21f, radius + 2.5f)
            } else if (suggestion.category != MoveCategory.PREMOVE) {
                paintCircle(mask, boardSize, x2 + cell * 0.21f, y2 - cell * 0.21f, max(7f, cell * 0.17f) + 3f)
            }
        }
        return mask
    }

    private fun paintSquareTintBorder(mask: BooleanArray, size: Int, visualIndex: Int, cell: Float) {
        val col = visualIndex % 8
        val row = visualIndex / 8
        val x0 = (col * cell).roundToInt().coerceIn(0, size - 1)
        val x1 = ((col + 1) * cell).roundToInt().coerceIn(x0 + 1, size)
        val y0 = (row * cell).roundToInt().coerceIn(0, size - 1)
        val y1 = ((row + 1) * cell).roundToInt().coerceIn(y0 + 1, size)
        val border = max(2, (cell * 0.04f).roundToInt() + 2)
        for (y in y0 until y1) {
            val rowOffset = y * size
            for (x in x0 until x1) {
                if (x - x0 < border || x1 - 1 - x < border ||
                    y - y0 < border || y1 - 1 - y < border
                ) mask[rowOffset + x] = true
            }
        }
    }

    private fun paintTriangle(
        mask: BooleanArray, size: Int,
        ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float
    ) {
        val minX = max(0, min(ax, min(bx, cx)).toInt() - 1)
        val maxX = min(size - 1, max(ax, max(bx, cx)).toInt() + 1)
        val minY = max(0, min(ay, min(by, cy)).toInt() - 1)
        val maxY = min(size - 1, max(ay, max(by, cy)).toInt() + 1)
        fun edge(x1: Float, y1: Float, x2: Float, y2: Float, px: Float, py: Float) =
            (px - x1) * (y2 - y1) - (py - y1) * (x2 - x1)
        for (y in minY..maxY) {
            val py = y + 0.5f
            val rowOffset = y * size
            for (x in minX..maxX) {
                val px = x + 0.5f
                val e1 = edge(ax, ay, bx, by, px, py)
                val e2 = edge(bx, by, cx, cy, px, py)
                val e3 = edge(cx, cy, ax, ay, px, py)
                val hasNegative = e1 < 0f || e2 < 0f || e3 < 0f
                val hasPositive = e1 > 0f || e2 > 0f || e3 > 0f
                if (!(hasNegative && hasPositive)) mask[rowOffset + x] = true
            }
        }
    }

    private fun paintCircle(mask: BooleanArray, size: Int, cx: Float, cy: Float, radius: Float) {
        val radiusSquared = radius * radius
        val minX = max(0, (cx - radius).toInt())
        val maxX = min(size - 1, (cx + radius).toInt() + 1)
        val minY = max(0, (cy - radius).toInt())
        val maxY = min(size - 1, (cy + radius).toInt() + 1)
        for (y in minY..maxY) {
            val dy = y + 0.5f - cy
            val rowOffset = y * size
            for (x in minX..maxX) {
                val dx = x + 0.5f - cx
                if (dx * dx + dy * dy <= radiusSquared) mask[rowOffset + x] = true
            }
        }
    }

    private fun paintCapsule(
        mask: BooleanArray, size: Int,
        x1: Float, y1: Float, x2: Float, y2: Float, radius: Float
    ) {
        val dx = x2 - x1
        val dy = y2 - y1
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared < 1f) {
            paintCircle(mask, size, x1, y1, radius)
            return
        }
        val radiusSquared = radius * radius
        val minX = max(0, (min(x1, x2) - radius).roundToInt())
        val maxX = min(size - 1, (max(x1, x2) + radius).roundToInt())
        val minY = max(0, (min(y1, y2) - radius).roundToInt())
        val maxY = min(size - 1, (max(y1, y2) + radius).roundToInt())
        for (y in minY..maxY) {
            val rowOffset = y * size
            for (x in minX..maxX) {
                val px = x + 0.5f
                val py = y + 0.5f
                val t = (((px - x1) * dx + (py - y1) * dy) / lengthSquared).coerceIn(0f, 1f)
                val ox = px - (x1 + t * dx)
                val oy = py - (y1 + t * dy)
                if (ox * ox + oy * oy <= radiusSquared) mask[rowOffset + x] = true
            }
        }
    }
}
