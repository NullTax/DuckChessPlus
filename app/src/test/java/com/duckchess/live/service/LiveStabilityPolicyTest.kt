package com.duckchess.live.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveStabilityPolicyTest {
    @Test
    fun retainsTrustedArrowsAcrossEmptyPositionHandoff() {
        val previous = listOf("e2e4", "d2d4")
        assertEquals(previous, LiveStabilityPolicy.arrowsForPositionTransition(previous, emptyList(), true))
    }

    @Test
    fun newAnalysisAtomicallyReplacesPreviousArrows() {
        val previous = listOf("e2e4")
        val fresh = listOf("g1f3")
        assertEquals(fresh, LiveStabilityPolicy.arrowsForPositionTransition(previous, fresh, true))
    }

    @Test
    fun doesNotRetainArrowsWhenThereIsNoTrustedBoard() {
        val previous = listOf("e2e4")
        assertTrue(LiveStabilityPolicy.arrowsForPositionTransition(previous, emptyList(), false).isEmpty())
    }

    @Test
    fun duplicateAutomaticSyncIsCoalescedButManualSyncCanUpgrade() {
        assertFalse(LiveStabilityPolicy.shouldStartSync(pending = true, manualRequest = false))
        assertTrue(LiveStabilityPolicy.shouldStartSync(pending = true, manualRequest = true))
        assertTrue(LiveStabilityPolicy.shouldStartSync(pending = false, manualRequest = false))
    }

    @Test
    fun verificationWakeOnlyOccursOnSessionEntry() {
        assertTrue(LiveStabilityPolicy.shouldWakeVerification(newlyActive = true))
        assertFalse(LiveStabilityPolicy.shouldWakeVerification(newlyActive = false))
    }
}
