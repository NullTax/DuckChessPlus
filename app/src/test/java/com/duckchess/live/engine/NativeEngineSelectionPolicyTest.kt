package com.duckchess.live.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeEngineSelectionPolicyTest {
    @Test
    fun fastAndBalancedCanSelectNativeFull() {
        assertEquals("full", NativeEngineSelectionPolicy.selectedMode("full"))
        assertEquals("full", NativeEngineSelectionPolicy.selectedMode("full"))
    }

    @Test
    fun fastAndBalancedCanStillSelectLite() {
        assertEquals("lite", NativeEngineSelectionPolicy.selectedMode("lite"))
        assertEquals("lite", NativeEngineSelectionPolicy.selectedMode("lite"))
    }

    @Test
    fun maximumAndUltraRespectTheSelectedLiteOrFullBackend() {
        assertEquals("lite", NativeEngineSelectionPolicy.selectedMode("lite"))
        assertEquals("lite", NativeEngineSelectionPolicy.selectedMode("lite"))
        assertEquals("full", NativeEngineSelectionPolicy.selectedMode("full"))
        assertEquals("full", NativeEngineSelectionPolicy.selectedMode("full"))
    }

    @Test
    fun confirmedMoveHistoryIsExclusiveToUltra() {
        assertEquals(false, NativeEngineSelectionPolicy.usesConfirmedMoveHistory("maximum"))
        assertEquals(true, NativeEngineSelectionPolicy.usesConfirmedMoveHistory("ultra"))
        assertEquals(false, NativeEngineSelectionPolicy.usesConfirmedMoveHistory("fast"))
        assertEquals(false, NativeEngineSelectionPolicy.usesConfirmedMoveHistory("balanced"))
    }

    @Test
    fun maximumAndUltraKeepTheirSeparateHashCeilings() {
        assertEquals(878, NativeEngineSelectionPolicy.hashCeiling("maximum", 878) ?: -1)
        assertEquals(878, NativeEngineSelectionPolicy.hashCeiling("maximum", 1_024) ?: -1)
        assertEquals(878, NativeEngineSelectionPolicy.hashCeiling("maximum", 512) ?: -1)
        assertEquals(1_024, NativeEngineSelectionPolicy.hashCeiling("ultra", 1_024) ?: -1)
        assertEquals(1_024, NativeEngineSelectionPolicy.hashCeiling("ultra", 768) ?: -1)
        assertEquals(1_024, NativeEngineSelectionPolicy.hashCeiling("ultra", 512) ?: -1)
        assertEquals(1_024, NativeEngineSelectionPolicy.hashCeiling("ultra", null) ?: -1)
        assertNull(NativeEngineSelectionPolicy.hashCeiling("balanced", 512))
    }

    @Test
    fun fastAndBalancedShowTheirActualThinkingLevelInEngineStatus() {
        assertEquals("Fast", NativeEngineSelectionPolicy.thinkingLevelLabel("fast"))
        assertEquals("Balanced", NativeEngineSelectionPolicy.thinkingLevelLabel("balanced"))
    }
}
