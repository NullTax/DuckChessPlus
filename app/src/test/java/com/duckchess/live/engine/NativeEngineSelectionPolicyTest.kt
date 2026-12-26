package com.duckchess.live.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class NativeEngineSelectionPolicyTest {
    @Test
    fun fastAndBalancedCanSelectNativeFull() {
        assertEquals("full", NativeEngineSelectionPolicy.selectedMode("fast", "full"))
        assertEquals("full", NativeEngineSelectionPolicy.selectedMode("balanced", "full"))
    }

    @Test
    fun fastAndBalancedCanStillSelectLite() {
        assertEquals("lite", NativeEngineSelectionPolicy.selectedMode("fast", "lite"))
        assertEquals("lite", NativeEngineSelectionPolicy.selectedMode("balanced", "lite"))
    }

    @Test
    fun maximumAndUltraKeepTheirFullEngineOverride() {
        assertEquals("full", NativeEngineSelectionPolicy.selectedMode("maximum", "lite"))
        assertEquals("full", NativeEngineSelectionPolicy.selectedMode("ultra", "lite"))
    }

    @Test
    fun fastAndBalancedShowTheirActualThinkingLevelInEngineStatus() {
        assertEquals("Fast", NativeEngineSelectionPolicy.thinkingLevelLabel("fast"))
        assertEquals("Balanced", NativeEngineSelectionPolicy.thinkingLevelLabel("balanced"))
    }
}
