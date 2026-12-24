package com.duckchess.live.overlay

import com.duckchess.live.chess.ChessPosition

/**
 * Canonical Kotlin geometry for drawing move arrows. Native coordinates are accepted only
 * when they agree with this orientation mapping; a native mismatch falls back safely.
 */
internal object OverlayArrowGeometry {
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
