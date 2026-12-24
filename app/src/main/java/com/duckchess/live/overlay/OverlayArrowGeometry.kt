package com.duckchess.live.overlay

import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.NormalizedRect

/**
 * Canonical Kotlin geometry for drawing move arrows. Native coordinates are accepted only
 * when they agree with this orientation mapping; a native mismatch falls back safely.
 */
internal data class OverlayBoardBounds(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
)

internal object OverlayArrowGeometry {
    /**
     * Converts a board rectangle measured in the full capture/display coordinate space
     * into this View's local Canvas space. The view origin is subtracted after scaling
     * against the same source dimensions used when the rectangle was detected.
     *
     * This avoids stretching capture coordinates to a shorter/inset overlay viewport.
     */
    fun mapCaptureRectToView(
        rect: NormalizedRect,
        captureWidth: Int,
        captureHeight: Int,
        viewOriginX: Int,
        viewOriginY: Int
    ): OverlayBoardBounds? {
        if (captureWidth <= 0 || captureHeight <= 0 ||
            !rect.left.isFinite() || !rect.top.isFinite() ||
            !rect.right.isFinite() || !rect.bottom.isFinite() ||
            rect.left < 0f || rect.top < 0f ||
            rect.right > 1f || rect.bottom > 1f ||
            rect.right <= rect.left || rect.bottom <= rect.top
        ) return null

        val left = rect.left * captureWidth - viewOriginX
        val top = rect.top * captureHeight - viewOriginY
        val width = (rect.right - rect.left) * captureWidth
        val height = (rect.bottom - rect.top) * captureHeight
        if (!left.isFinite() || !top.isFinite() ||
            !width.isFinite() || !height.isFinite() ||
            width <= 0f || height <= 0f
        ) return null
        return OverlayBoardBounds(left, top, width, height)
    }

    fun normalizedCoordinates(squarePairs: IntArray, orientation: String): FloatArray? {
        if (squarePairs.isEmpty() || squarePairs.size % 2 != 0 ||
            squarePairs.size > 96 || squarePairs.any { it !in 0..63 }
        ) return null

        val output = FloatArray((squarePairs.size / 2) * 4)
        for (pairIndex in 0 until squarePairs.size / 2) {
            val from = squarePairs[pairIndex * 2]
            val to = squarePairs[pairIndex * 2 + 1]
            if (from == to) return null
            val fromVisual = ChessPosition.squareToVisualIndex(from, orientation)
            val toVisual = ChessPosition.squareToVisualIndex(to, orientation)
            val offset = pairIndex * 4
            output[offset] = ((fromVisual % 8) + 0.5f) / 8f
            output[offset + 1] = ((fromVisual / 8) + 0.5f) / 8f
            output[offset + 2] = ((toVisual % 8) + 0.5f) / 8f
            output[offset + 3] = ((toVisual / 8) + 0.5f) / 8f
        }
        return output
    }

    fun nativeMatchesFallback(native: FloatArray, fallback: FloatArray): Boolean {
        if (native.size != fallback.size || native.isEmpty()) return false
        return native.indices.all { index ->
            native[index].isFinite() && fallback[index].isFinite() &&
                kotlin.math.abs(native[index] - fallback[index]) <= 0.0001f
        }
    }
}
