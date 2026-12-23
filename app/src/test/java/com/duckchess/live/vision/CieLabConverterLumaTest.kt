package com.duckchess.live.vision

import org.junit.Assert.assertEquals
import org.junit.Test

class CieLabConverterLumaTest {
    @Test
    fun batchLumaMatchesScalarCompatibilityFormula() {
        val pixels = intArrayOf(
            0xFF000000.toInt(),
            0xFFFFFFFF.toInt(),
            0xFFFF0000.toInt(),
            0xFF00FF00.toInt(),
            0xFF0000FF.toInt(),
            0xFF7F7F7F.toInt(),
            0xFF123456.toInt()
        )
        val batch = CieLabConverter.rgbPixelsToLuma(pixels)
        assertEquals(pixels.size, batch.size)
        pixels.forEachIndexed { index, pixel ->
            assertEquals(CieLabConverter.rgbToLuma(pixel), batch[index], 0.00001f)
        }
    }
}
