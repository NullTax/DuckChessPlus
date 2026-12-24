package com.duckchess.live.service

import com.duckchess.live.model.NormalizedRect
import kotlin.math.abs

/** Maps UCI squares to full-display pixel centers using the latest detected board rectangle. */
internal object BoardTapGeometry {
    data class Point(val x: Float, val y: Float)
    fun mapMove(uci: String, board: NormalizedRect, orientation: String, screenWidth: Int, screenHeight: Int): Pair<Point, Point>? {
        if (uci.length != 4 || orientation !in setOf("white", "black") || screenWidth <= 0 || screenHeight <= 0) return null
        val values = listOf(board.left, board.top, board.right, board.bottom)
        if (values.any { !it.isFinite() } || board.left < 0f || board.top < 0f || board.right > 1f || board.bottom > 1f || board.width() <= 0f || board.height() <= 0f) return null
        val left = board.left * screenWidth
        val top = board.top * screenHeight
        val width = board.width() * screenWidth
        val height = board.height() * screenHeight
        if (abs(width - height) / maxOf(width, height) > 0.15f) return null
        fun center(square: String): Point? {
            val file = square[0] - 'a'
            val rank = square[1] - '1'
            if (file !in 0..7 || rank !in 0..7) return null
            val col = if (orientation == "white") file else 7 - file
            val row = if (orientation == "white") 7 - rank else rank
            return Point(left + (col + 0.5f) * width / 8f, top + (row + 0.5f) * height / 8f)
        }
        val from = center(uci.substring(0, 2)) ?: return null
        val to = center(uci.substring(2, 4)) ?: return null
        return from to to
    }
}
