package com.duckchess.live.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
