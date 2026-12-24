package com.duckchess.live.vision

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max

/**
 * Very small candidate-only screen probe used while the full analyzer is asleep.
 *
 * It samples a 64x64 color grid and looks for a square 8x8 alternating-color
 * pattern. A positive result is NOT a board recognition result: callers must
 * still run BoardDetector.locateBoard and its normal verification gates.
 */
internal object BoardPresenceSentinel {
    private const val SAMPLE_SIZE = 64
    private const val MIN_WINDOW = 9
    private const val COLOR_SEPARATION = 28
    private const val MAX_CLASS_ERROR_RATIO = 0.82f

    private var samplePixels = IntArray(SAMPLE_SIZE * SAMPLE_SIZE)

    @Synchronized
    fun mightContainBoard(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width < 160 || bitmap.height < 160) return false
        if (samplePixels.size != SAMPLE_SIZE * SAMPLE_SIZE) {
            samplePixels = IntArray(SAMPLE_SIZE * SAMPLE_SIZE)
        }

        // Sample the frame uniformly without allocating a full-resolution pixel array.
        for (y in 0 until SAMPLE_SIZE) {
            val sourceY = ((y + 0.5f) * bitmap.height / SAMPLE_SIZE).toInt()
                .coerceIn(0, bitmap.height - 1)
            for (x in 0 until SAMPLE_SIZE) {
                val sourceX = ((x + 0.5f) * bitmap.width / SAMPLE_SIZE).toInt()
                    .coerceIn(0, bitmap.width - 1)
                samplePixels[y * SAMPLE_SIZE + x] = bitmap.getPixel(sourceX, sourceY)
            }
        }
        return containsAlternatingBoardPattern(samplePixels, SAMPLE_SIZE, SAMPLE_SIZE)
    }

    internal fun containsAlternatingBoardPattern(pixels: IntArray, width: Int, height: Int): Boolean {
        if (width < MIN_WINDOW || height < MIN_WINDOW || pixels.size < width * height) return false
        val maxWindow = minOf(width, height)
        var window = MIN_WINDOW
        while (window <= maxWindow) {
            val step = max(2, window / 4)
            var top = 0
            while (top + window <= height) {
                var left = 0
                while (left + window <= width) {
                    if (scoreWindow(pixels, width, left, top, window)) return true
                    left += step
                }
                top += step
            }
            window += max(2, window / 6)
        }
        return false
    }

    private fun scoreWindow(
        pixels: IntArray,
        stride: Int,
        left: Int,
        top: Int,
        size: Int
    ): Boolean {
        var evenR = 0L; var evenG = 0L; var evenB = 0L; var evenN = 0
        var oddR = 0L; var oddG = 0L; var oddB = 0L; var oddN = 0
        for (rank in 0 until 8) {
            val y = top + ((rank + 0.5f) * size / 8f).toInt().coerceIn(0, size - 1)
            for (file in 0 until 8) {
                val x = left + ((file + 0.5f) * size / 8f).toInt().coerceIn(0, size - 1)
                val color = pixels[y * stride + x]
                val red = (color ushr 16) and 0xff
                val green = (color ushr 8) and 0xff
                val blue = color and 0xff
                if (((rank + file) and 1) == 0) {
                    evenR += red; evenG += green; evenB += blue; evenN++
                } else {
                    oddR += red; oddG += green; oddB += blue; oddN++
                }
            }
        }
        val er = (evenR / evenN).toInt(); val eg = (evenG / evenN).toInt(); val eb = (evenB / evenN).toInt()
        val or = (oddR / oddN).toInt(); val og = (oddG / oddN).toInt(); val ob = (oddB / oddN).toInt()
        val separation = abs(er - or) + abs(eg - og) + abs(eb - ob)
        if (separation < COLOR_SEPARATION) return false

        var error = 0L
        for (rank in 0 until 8) {
            val y = top + ((rank + 0.5f) * size / 8f).toInt().coerceIn(0, size - 1)
            for (file in 0 until 8) {
                val x = left + ((file + 0.5f) * size / 8f).toInt().coerceIn(0, size - 1)
                val color = pixels[y * stride + x]
                val red = (color ushr 16) and 0xff
                val green = (color ushr 8) and 0xff
                val blue = color and 0xff
                val expected = if (((rank + file) and 1) == 0) {
                    abs(red - er) + abs(green - eg) + abs(blue - eb)
                } else {
                    abs(red - or) + abs(green - og) + abs(blue - ob)
                }
                error += expected
            }
        }
        val averageError = error / 64L
        return averageError < separation * MAX_CLASS_ERROR_RATIO
    }
}
