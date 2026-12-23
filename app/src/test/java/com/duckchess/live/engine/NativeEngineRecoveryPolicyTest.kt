package com.duckchess.live.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeEngineRecoveryPolicyTest {
    @Test
    fun retryDelayUsesBoundedExponentialBackoff() {
        assertEquals(1_000L, NativeEngineRecoveryPolicy.retryDelayMs(1))
        assertEquals(2_000L, NativeEngineRecoveryPolicy.retryDelayMs(2))
        assertEquals(4_000L, NativeEngineRecoveryPolicy.retryDelayMs(3))
        assertEquals(8_000L, NativeEngineRecoveryPolicy.retryDelayMs(4))
        assertEquals(16_000L, NativeEngineRecoveryPolicy.retryDelayMs(5))
        assertEquals(30_000L, NativeEngineRecoveryPolicy.retryDelayMs(6))
        assertEquals(30_000L, NativeEngineRecoveryPolicy.retryDelayMs(20))
    }

    @Test
    fun retryIsNotAllowedBeforeCooldownExpires() {
        assertFalse(NativeEngineRecoveryPolicy.shouldRetry(999L, 1_000L))
        assertTrue(NativeEngineRecoveryPolicy.shouldRetry(1_000L, 1_000L))
        assertTrue(NativeEngineRecoveryPolicy.shouldRetry(1_001L, 1_000L))
    }

    @Test
    fun remainingCooldownNeverBecomesNegative() {
        assertEquals(250L, NativeEngineRecoveryPolicy.remainingDelayMs(750L, 1_000L))
        assertEquals(0L, NativeEngineRecoveryPolicy.remainingDelayMs(1_000L, 1_000L))
        assertEquals(0L, NativeEngineRecoveryPolicy.remainingDelayMs(1_500L, 1_000L))
    }
}
