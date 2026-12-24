package com.duckchess.live.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.duckchess.live.model.NormalizedRect

class OverlayArrowGeometryTest {
    @Test
    fun whiteOrientationUsesCanonicalSquareCenters() {
        val coordinates = OverlayArrowGeometry.normalizedCoordinates(intArrayOf(0, 63, 8, 16), "white")
        requireNotNull(coordinates)
        assertEquals(0.0625f, coordinates[0], 0.000001f)
        assertEquals(0.9375f, coordinates[1], 0.000001f)
        assertEquals(0.9375f, coordinates[2], 0.000001f)
        assertEquals(0.0625f, coordinates[3], 0.000001f)
    }

    @Test
    fun blackOrientationUsesCanonicalSquareCenters() {
        val coordinates = OverlayArrowGeometry.normalizedCoordinates(intArrayOf(0, 63), "black")
        requireNotNull(coordinates)
        assertEquals(0.9375f, coordinates[0], 0.000001f)
        assertEquals(0.0625f, coordinates[1], 0.000001f)
        assertEquals(0.0625f, coordinates[2], 0.000001f)
        assertEquals(0.9375f, coordinates[3], 0.000001f)
    }

    @Test
    fun everySquareCenterMapsInsideTheOverlayViewportInBothOrientations() {
        // Thirty-two pairs cover all 64 squares once and stay within the native
        // geometry batch limit (48 pairs / 96 square indices).
        val pairs = IntArray(64) { index ->
            if (index % 2 == 0) index / 2 else index / 2 + 32
        }
        for (orientation in listOf("white", "black")) {
            val coordinates = requireNotNull(OverlayArrowGeometry.normalizedCoordinates(pairs, orientation))
            assertEquals(32 * 4, coordinates.size)
            assertTrue(coordinates.all { it.isFinite() && it > 0f && it < 1f })
        }
    }

    @Test
    fun captureRectMapsThroughTheMeasuredOverlayOriginWithoutViewportStretching() {
        val bounds = requireNotNull(
            OverlayArrowGeometry.mapCaptureRectToView(
                rect = NormalizedRect(0.20f, 0.25f, 0.70f, 0.50f),
                captureWidth = 1200,
                captureHeight = 2400,
                viewOriginX = 12,
                viewOriginY = 100
            )
        )
        assertEquals(228f, bounds.left, 0.0001f)
        assertEquals(500f, bounds.top, 0.0001f)
        assertEquals(600f, bounds.width, 0.0001f)
        assertEquals(600f, bounds.height, 0.0001f)
    }

    @Test
    fun invalidCaptureRectanglesAndViewportDimensionsAreRejected() {
        assertNull(
            OverlayArrowGeometry.mapCaptureRectToView(
                NormalizedRect(0.7f, 0.2f, 0.2f, 0.8f), 1200, 2400, 0, 0
            )
        )
        assertNull(
            OverlayArrowGeometry.mapCaptureRectToView(
                NormalizedRect(0f, 0f, 1f, 1f), 0, 2400, 0, 0
            )
        )
    }

    @Test
    fun invalidMovePairsAreRejected() {
        assertNull(OverlayArrowGeometry.normalizedCoordinates(intArrayOf(0), "white"))
        assertNull(OverlayArrowGeometry.normalizedCoordinates(intArrayOf(0, 64), "white"))
        assertNull(OverlayArrowGeometry.normalizedCoordinates(intArrayOf(4, 4), "white"))
        assertNull(OverlayArrowGeometry.normalizedCoordinates(IntArray(98), "white"))
    }

    @Test
    fun nativeCoordinatesMustMatchCanonicalFallback() {
        val fallback = requireNotNull(
            OverlayArrowGeometry.normalizedCoordinates(intArrayOf(0, 63), "white")
        )
        assertTrue(OverlayArrowGeometry.nativeMatchesFallback(fallback.copyOf(), fallback))
        val mismatch = fallback.copyOf().also { it[0] += 0.01f }
        assertFalse(OverlayArrowGeometry.nativeMatchesFallback(mismatch, fallback))
        assertFalse(OverlayArrowGeometry.nativeMatchesFallback(FloatArray(0), fallback))
        assertFalse(OverlayArrowGeometry.nativeMatchesFallback(
            floatArrayOf(Float.NaN, 0f, 1f, 1f), fallback
        ))
    }
}
