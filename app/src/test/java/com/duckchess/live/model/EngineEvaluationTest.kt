package com.duckchess.live.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineEvaluationTest {
    @Test
    fun wdlExpectedScoreOverridesCentipawnApproximation() {
        val score = EvalScore(
            type = EvalType.CP,
            value = 900,
            whiteExpectedScore = 0.63f
        )
        assertEquals(0.63f, score.whiteFraction(), 0.0001f)
        assertEquals(63, score.whitePercent())
    }

    @Test
    fun wdlExpectedScoreIsClampedToVisibleEvalRange() {
        assertEquals(
            0.98f,
            EvalScore(EvalType.CP, 0, whiteExpectedScore = 1.4f).whiteFraction(),
            0.0001f
        )
        assertEquals(
            0.02f,
            EvalScore(EvalType.CP, 0, whiteExpectedScore = -0.4f).whiteFraction(),
            0.0001f
        )
    }

    @Test
    fun invalidWdlValueFallsBackToCentipawnCurve() {
        val withoutWdl = EvalScore(EvalType.CP, 175).whiteFraction()
        val invalidWdl = EvalScore(EvalType.CP, 175, whiteExpectedScore = Float.NaN).whiteFraction()
        assertEquals(withoutWdl, invalidWdl, 0.0001f)
        assertTrue(invalidWdl > 0.5f)
    }
}
