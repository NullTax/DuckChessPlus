package com.duckchess.live.vision

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardPresenceSentinelTest {
    @Test
    fun detectsAlternatingEightByEightBoardPattern() {
        val pixels = IntArray(64 * 64)
        for (y in 0 until 64) {
            for (x in 0 until 64) {
                val light = ((x / 8) + (y / 8)) % 2 == 0
                pixels[y * 64 + x] = if (light) 0xffb8c98f.toInt() else 0xff587b45.toInt()
            }
        }
        assertTrue(BoardPresenceSentinel.containsAlternatingBoardPattern(pixels, 64, 64))
    }

    @Test
    fun pieceArtworkAtSquareCentersDoesNotHideBoardPattern() {
        val pixels = IntArray(64 * 64)
        for (y in 0 until 64) {
            for (x in 0 until 64) {
                val light = ((x / 8) + (y / 8)) % 2 == 0
                pixels[y * 64 + x] = if (light) 0xffb8c98f.toInt() else 0xff587b45.toInt()
            }
        }
        // Simulate contrasting piece silhouettes around each square centre.
        for (rank in 0 until 8) {
            for (file in 0 until 8) {
                val centerX = file * 8 + 4
                val centerY = rank * 8 + 4
                for (dy in -1..1) for (dx in -1..1) {
                    pixels[(centerY + dy) * 64 + centerX + dx] =
                        if ((rank + file) % 2 == 0) 0xffeeeeee.toInt() else 0xff222222.toInt()
                }
            }
        }
        assertTrue(BoardPresenceSentinel.containsAlternatingBoardPattern(pixels, 64, 64))
    }

    @Test
    fun rejectsUniformScreen() {
        val pixels = IntArray(64 * 64) { 0xff777777.toInt() }
        assertFalse(BoardPresenceSentinel.containsAlternatingBoardPattern(pixels, 64, 64))
    }

    @Test
    fun rejectsSimpleHorizontalStripes() {
        val pixels = IntArray(64 * 64)
        for (y in 0 until 64) {
            val color = if ((y / 8) % 2 == 0) 0xffeeeeee.toInt() else 0xff333333.toInt()
            for (x in 0 until 64) pixels[y * 64 + x] = color
        }
        assertFalse(BoardPresenceSentinel.containsAlternatingBoardPattern(pixels, 64, 64))
    }

    @Test
    fun rejectsInvalidBuffers() {
        assertFalse(BoardPresenceSentinel.containsAlternatingBoardPattern(IntArray(4), 64, 64))
        assertFalse(BoardPresenceSentinel.containsAlternatingBoardPattern(IntArray(64), 8, 8))
    }
}
