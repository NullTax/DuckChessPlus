package com.duckchess.live.vision

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Generates baseline 36x36 2-channel piece shape priors in pure Kotlin
 * so mid-game first-time sync works even before a theme is calibrated.
 * Uses geometric silhouette approximations for P, N, B, R, Q, K (white & black).
 */
object UniversalPiecePriors {
    private const val SIG = 36

    fun buildBaselinePrototypes(): Map<Char, List<FloatArray>> {
        val result = HashMap<Char, List<FloatArray>>(12)
        val pieces = "PNBRQKpnbrqk"
        for (ch in pieces) {
            val isWhite = ch.isUpperCase()
            val kind = ch.lowercaseChar()
            val tileLight = renderSyntheticSquare(kind, isWhite, tileLuma = 0.85f)
            val tileDark = renderSyntheticSquare(kind, isWhite, tileLuma = 0.45f)
            result[ch] = listOf(
                DuckVisionEngine.computeSquareSignature(tileLight, 48, null, 0f),
                DuckVisionEngine.computeSquareSignature(tileDark, 48, null, 0f)
            )
        }
        return result
    }

    private fun renderSyntheticSquare(kind: Char, isWhite: Boolean, tileLuma: Float): FloatArray {
        val size = 48
        val img = FloatArray(size * size) { tileLuma }
        val fill = if (isWhite) 0.96f else 0.16f
        val stroke = if (isWhite) 0.12f else 0.06f

        for (y in 0 until size) {
            val ny = y.toFloat() / size
            for (x in 0 until size) {
                val nx = x.toFloat() / size
                val d = sdfPiece(kind, nx, ny)
                if (d < 0f) {
                    img[y * size + x] = if (d > -0.045f) stroke else fill
                }
            }
        }
        return img
    }

    private fun sdfPiece(kind: Char, x: Float, y: Float): Float {
        val dx = abs(x - 0.5f)
        return when (kind) {
            'p' -> {
                val head = hypot((x - 0.5f).toDouble(), (y - 0.30f).toDouble()).toFloat() - 0.11f
                val body = max(y - 0.84f, max(0.38f - y, dx - (0.08f + 0.19f * (y - 0.38f).coerceAtLeast(0f) / 0.46f)))
                min(head, body)
            }
            'r' -> {
                val base = max(abs(y - 0.78f) - 0.08f, dx - 0.25f)
                val tower = max(abs(y - 0.52f) - 0.22f, dx - 0.16f)
                val crown = max(abs(y - 0.24f) - 0.08f, dx - 0.22f)
                min(base, min(tower, crown))
            }
            'n' -> {
                val base = max(abs(y - 0.78f) - 0.08f, dx - 0.24f)
                val neck = hypot(((x - 0.52f) * 1.1f).toDouble(), ((y - 0.46f) * 0.85f).toDouble()).toFloat() - 0.21f
                val snout = hypot(((x - 0.36f) * 1.3f).toDouble(), ((y - 0.34f) * 1.6f).toDouble()).toFloat() - 0.12f
                min(base, min(neck, snout))
            }
            'b' -> {
                val base = max(abs(y - 0.79f) - 0.07f, dx - 0.24f)
                val mitre = hypot(((x - 0.5f) * 1.25f).toDouble(), ((y - 0.48f) * 0.9f).toDouble()).toFloat() - 0.18f
                val finial = hypot((x - 0.5f).toDouble(), (y - 0.20f).toDouble()).toFloat() - 0.06f
                min(base, min(mitre, finial))
            }
            'q' -> {
                val base = max(abs(y - 0.79f) - 0.07f, dx - 0.26f)
                val body = max(y - 0.75f, max(0.32f - y, dx - (0.12f + 0.14f * (0.75f - y) / 0.43f)))
                val crown = hypot((x - 0.5f).toDouble(), (y - 0.22f).toDouble()).toFloat() - 0.06f
                min(base, min(body, crown))
            }
            else -> { // 'k'
                val base = max(abs(y - 0.79f) - 0.07f, dx - 0.26f)
                val body = max(abs(y - 0.53f) - 0.20f, dx - 0.20f)
                val crossV = max(abs(y - 0.20f) - 0.10f, dx - 0.04f)
                val crossH = max(abs(y - 0.18f) - 0.04f, dx - 0.10f)
                min(min(base, body), min(crossV, crossH))
            }
        }
    }
}
