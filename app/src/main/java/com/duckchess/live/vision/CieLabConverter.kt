package com.duckchess.live.vision

import kotlin.math.cbrt
import kotlin.math.pow
import com.duckchess.live.chess.RustChessCore

/**
 * Fast lookup-table sRGB -> OpenCV-compatible CIE LAB converter.
 * Scale matches cv2.cvtColor(BGR2LAB) on uint8:
 *   L* in [0..255], a* in [0..255] (neutral 128), b* in [0..255] (neutral 128).
 */
object CieLabConverter {
    private val SRGB_TO_LINEAR = FloatArray(256) { i ->
        val c = i / 255.0
        if (c <= 0.04045) (c / 12.92).toFloat()
        else ((c + 0.055) / 1.055).pow(2.4).toFloat()
    }

    private const val F_LUT_SIZE = 4096
    private val F_LUT = FloatArray(F_LUT_SIZE + 1) { i ->
        val t = i.toDouble() / F_LUT_SIZE
        if (t > 0.008856) cbrt(t).toFloat()
        else (7.787 * t + 16.0 / 116.0).toFloat()
    }

    private fun f(t: Float): Float {
        if (t <= 0f) return 16f / 116f
        if (t >= 1f) return cbrt(t.toDouble()).toFloat()
        val idx = (t * F_LUT_SIZE).toInt().coerceIn(0, F_LUT_SIZE)
        return F_LUT[idx]
    }

    fun rgbToLab(argb: Int, out: FloatArray, offset: Int) {
        val r = SRGB_TO_LINEAR[(argb shr 16) and 0xFF]
        val g = SRGB_TO_LINEAR[(argb shr 8) and 0xFF]
        val b = SRGB_TO_LINEAR[argb and 0xFF]

        // D65 sRGB -> XYZ normalized by white point (0.950456, 1.000000, 1.088754)
        val x = (0.412453f * r + 0.357580f * g + 0.180423f * b) / 0.950456f
        val y = (0.212671f * r + 0.715160f * g + 0.072169f * b)
        val z = (0.019334f * r + 0.119193f * g + 0.950227f * b) / 1.088754f

        val fx = f(x)
        val fy = f(y)
        val fz = f(z)

        val lStar = if (y > 0.008856f) (116f * fy - 16f) else (903.3f * y)
        val aStar = 500f * (fx - fy)
        val bStar = 200f * (fy - fz)

        out[offset] = (lStar * (255f / 100f)).coerceIn(0f, 255f)
        out[offset + 1] = (aStar + 128f).coerceIn(0f, 255f)
        out[offset + 2] = (bStar + 128f).coerceIn(0f, 255f)
    }

    /**
     * Converts a complete ARGB frame in one native call when Rust is available.
     * The existing LUT implementation remains the exact compatibility fallback.
     */
    fun rgbPixelsToLab(argb: IntArray): FloatArray {
        RustChessCore.rgbToLabBatch(argb)?.let { return it }
        val out = FloatArray(argb.size * 3)
        for (i in argb.indices) rgbToLab(argb[i], out, i * 3)
        return out
    }

    fun rgbPixelsToLuma(argb: IntArray): FloatArray {
        RustChessCore.rgbToLumaBatch(argb)?.let { return it }
        return FloatArray(argb.size) { index -> rgbToLuma(argb[index]) }
    }

    fun rgbToLuma(argb: Int): Float {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return (0.299f * r + 0.587f * g + 0.114f * b) / 255f
    }
}
