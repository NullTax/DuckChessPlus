package com.duckchess.live.vision

import android.media.Image
import com.duckchess.live.chess.RustChessCore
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
    private const val MIN_WINDOW = 10
    private const val COLOR_SEPARATION = 28
    private const val MAX_CLASS_ERROR_RATIO = 0.82f
    private val SAMPLE_OFFSETS = intArrayOf(25, 75)

    private var samplePixels = IntArray(SAMPLE_SIZE * SAMPLE_SIZE)

    @Synchronized
    fun mightContainBoard(image: Image): Boolean {
        return try {
            if (image.width < 160 || image.height < 160) return false
            val planes = image.planes
            if (planes.isEmpty()) return false
            val plane = planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            // The capture surface is explicitly RGBA_8888. Reject unexpected plane layouts
            // instead of indexing a malformed buffer and risking a capture-worker crash.
            if (pixelStride != 4 || rowStride < image.width * pixelStride) return false
            val buffer = plane.buffer.duplicate()
            val base = buffer.position()
            val limit = buffer.limit()
            for (y in 0 until SAMPLE_SIZE) {
                val sourceY = ((y + 0.5f) * image.height / SAMPLE_SIZE).toInt()
                    .coerceIn(0, image.height - 1)
                for (x in 0 until SAMPLE_SIZE) {
                    val sourceX = ((x + 0.5f) * image.width / SAMPLE_SIZE).toInt()
                        .coerceIn(0, image.width - 1)
                    val offset = base + sourceY * rowStride + sourceX * pixelStride
                    if (offset < base || offset + 2 >= limit) return false
                    val first = buffer.get(offset).toInt() and 0xff
                    val second = buffer.get(offset + 1).toInt() and 0xff
                    val third = buffer.get(offset + 2).toInt() and 0xff
                    // Channel order is immaterial to the RGB-distance checkerboard score.
                    samplePixels[y * SAMPLE_SIZE + x] =
                        (0xff shl 24) or (first shl 16) or (second shl 8) or third
                }
            }
            // Treat native and Kotlin probes as independent positive hints. A native
            // negative must not suppress the compatibility detector's candidate result.
            RustChessCore.mightContainBoardPattern(samplePixels, SAMPLE_SIZE, SAMPLE_SIZE) == true ||
                containsAlternatingBoardPattern(samplePixels, SAMPLE_SIZE, SAMPLE_SIZE)
        } catch (_: IllegalStateException) {
            // A projection may be torn down while Android is dispatching a buffer callback.
            false
        } catch (_: IndexOutOfBoundsException) {
            false
        }
    }

    internal fun containsAlternatingBoardPattern(pixels: IntArray, width: Int, height: Int): Boolean {
        if (width < MIN_WINDOW || height < MIN_WINDOW || pixels.size < width * height) return false
        val maxWindow = minOf(width, height)
        fun scanWindow(window: Int): Boolean {
            if (window > maxWindow) return false
            // Coarse overlapping placements keep the sentinel bounded to a small number
            // of candidate windows; the full locator handles exact board geometry later.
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
            return false
        }

        var window = MIN_WINDOW
        while (window <= maxWindow) {
            if (scanWindow(window)) return true
            window += 4
        }
        // Always include the largest possible window, even when it is off the 4px grid.
        if ((maxWindow - MIN_WINDOW) % 4 != 0 && scanWindow(maxWindow)) return true
        return false
    }

    // Average four off-centre samples so piece artwork at square centres is less likely
    // to hide the alternating board colors.
    private fun sampleSquareColor(
        pixels: IntArray,
        stride: Int,
        left: Int,
        top: Int,
        size: Int,
        rank: Int,
        file: Int
    ): Int {
        var red = 0; var green = 0; var blue = 0
        for (fy in SAMPLE_OFFSETS) {
            val y = top + ((rank + fy / 100f) * size / 8f).toInt().coerceIn(0, size - 1)
            for (fx in SAMPLE_OFFSETS) {
                val x = left + ((file + fx / 100f) * size / 8f).toInt().coerceIn(0, size - 1)
                val color = pixels[y * stride + x]
                red += (color ushr 16) and 0xff
                green += (color ushr 8) and 0xff
                blue += color and 0xff
            }
        }
        return (0xff shl 24) or ((red / 4) shl 16) or ((green / 4) shl 8) or (blue / 4)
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
            for (file in 0 until 8) {
                val color = sampleSquareColor(pixels, stride, left, top, size, rank, file)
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
            for (file in 0 until 8) {
                val color = sampleSquareColor(pixels, stride, left, top, size, rank, file)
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
        return averageError.toFloat() < separation * MAX_CLASS_ERROR_RATIO
    }
}
