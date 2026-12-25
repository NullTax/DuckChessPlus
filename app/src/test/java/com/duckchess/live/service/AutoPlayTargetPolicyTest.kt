package com.duckchess.live.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPlayTargetPolicyTest {
    @Test
    fun ratedComputerLabelIsAcceptedOnlyInsideSupportedChessPackages() {
        val decision = AutoPlayTargetPolicy.evaluate("com.chess", "Computer (2100)")
        assertTrue(decision.allowed)
        assertEquals("com.chess", decision.packageName)
    }

    @Test
    fun inAppChessWindowAcceptsRatedComputerOpponentLabel() {
        val decision = AutoPlayTargetPolicy.evaluate("com.duckchess.plus", "Computer (2100)")
        assertTrue(decision.allowed)
        assertEquals("com.duckchess.plus", decision.packageName)
    }

    @Test
    fun debugBuildPackageUsesTheSameRatedBotOnlyGate() {
        assertTrue(AutoPlayTargetPolicy.evaluate(
            "com.duckchess.plus.debug", "Computer (2100)"
        ).allowed)
    }

    @Test
    fun inAppWindowStillRejectsScreensWithoutRatedBotLabel() {
        val decision = AutoPlayTargetPolicy.evaluate("com.duckchess.plus", "Opponent: Alex")
        assertFalse(decision.allowed)
        assertEquals(AutoPlayTargetPolicy.BlockReason.BOT_NOT_DETECTED, decision.reason)
    }

    @Test
    fun usernameContainingComputerDoesNotPassBotGate() {
        val decision = AutoPlayTargetPolicy.evaluate("com.chess", "ComputerFan99")
        assertFalse(decision.allowed)
        assertEquals(AutoPlayTargetPolicy.BlockReason.BOT_NOT_DETECTED, decision.reason)
    }

    @Test
    fun unsupportedPackageRemainsBlockedEvenWithBotText() {
        val decision = AutoPlayTargetPolicy.evaluate("com.example.chess", "Computer (2100)")
        assertFalse(decision.allowed)
        assertEquals(AutoPlayTargetPolicy.BlockReason.UNSUPPORTED_APP, decision.reason)
    }

    @Test
    fun missingWindowAndMissingBotHaveDifferentReasons() {
        assertEquals(
            AutoPlayTargetPolicy.BlockReason.NO_ACTIVE_WINDOW,
            AutoPlayTargetPolicy.evaluate(null, "Computer (2100)").reason
        )
        assertEquals(
            AutoPlayTargetPolicy.BlockReason.BOT_NOT_DETECTED,
            AutoPlayTargetPolicy.evaluate("com.chess", "Opponent: Alex").reason
        )
    }

    @Test
    fun explicitBotOpponentPhrasesRemainSupported() {
        assertTrue(AutoPlayTargetPolicy.evaluate(
            "org.lichess.mobileapp", "Playing against computer"
        ).allowed)
        assertTrue(AutoPlayTargetPolicy.evaluate(
            "com.chess", "Computer opponent"
        ).allowed)
    }
}
