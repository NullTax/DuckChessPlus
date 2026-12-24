package com.duckchess.live.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeEngineStopPolicyTest {
    @Test
    fun supersededActiveSearchWithPendingBestmoveMustBeRestarted() {
        assertTrue(
            NativeEngineStopPolicy.shouldRestart(
                activeSearchGeneration = 4L,
                currentGeneration = 5L,
                pendingBestMoves = 1,
                searchActive = true
            )
        )
    }

    @Test
    fun completedOrCurrentSearchMustNotBeRestarted() {
        assertFalse(NativeEngineStopPolicy.shouldRestart(5L, 5L, 1, true))
        assertFalse(NativeEngineStopPolicy.shouldRestart(4L, 5L, 0, true))
        assertFalse(NativeEngineStopPolicy.shouldRestart(4L, 5L, 1, false))
    }
}
