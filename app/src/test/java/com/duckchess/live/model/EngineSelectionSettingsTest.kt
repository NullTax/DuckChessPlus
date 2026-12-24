package com.duckchess.live.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineSelectionSettingsTest {
    @Test
    fun switchingNativeBuildRequiresFreshAnalysis() {
        val stable = LiveSettings(engineMode = "full", nativeEngineVersion = "stable")
        val prerelease = stable.copy(nativeEngineVersion = "pr")
        assertTrue(prerelease.requiresEngineReanalysis(stable))
    }

    @Test
    fun unchangedEngineSelectionDoesNotForceReanalysis() {
        val selected = LiveSettings(engineMode = "full", nativeEngineVersion = "pr")
        assertFalse(selected.requiresEngineReanalysis(selected))
    }

    @Test
    fun defaultEngineSelectionRemainsBuiltInLite() {
        val settings = LiveSettings()
        assertEquals("lite", settings.engineMode)
        assertEquals("stable", settings.nativeEngineVersion)
    }

    @Test
    fun unclearProtectionIsEnabledByDefault() {
        assertTrue(LiveSettings().unclearProtectionEnabled)
    }

    @Test
    fun togglingUnclearProtectionDoesNotRestartStockfishAnalysis() {
        val enabled = LiveSettings()
        val disabled = enabled.copy(unclearProtectionEnabled = false)
        assertFalse(disabled.requiresEngineReanalysis(enabled))
    }
}
