package com.duckchess.live.service

import com.duckchess.live.model.NormalizedRect
import org.junit.Assert.*
import org.junit.Test

class BoardTapGeometryTest {
    private val board = NormalizedRect(0.1f, 0.1f, 0.9f, 0.9f)
    @Test fun whiteOrientationMapsE2E4ToCorrectCenters() {
        val p = BoardTapGeometry.mapMove("e2e4", board, "white", 1000, 1000)!!
        assertEquals(550f, p.first.x, 0.1f); assertEquals(750f, p.first.y, 0.1f)
        assertEquals(550f, p.second.x, 0.1f); assertEquals(550f, p.second.y, 0.1f)
    }
    @Test fun blackOrientationMirrorsBothAxes() {
        val p = BoardTapGeometry.mapMove("e2e4", board, "black", 1000, 1000)!!
        assertEquals(450f, p.first.x, 0.1f); assertEquals(250f, p.first.y, 0.1f)
        assertEquals(450f, p.second.x, 0.1f); assertEquals(450f, p.second.y, 0.1f)
    }
    @Test fun rejectsMalformedMoveAndNonSquareBoard() {
        assertNull(BoardTapGeometry.mapMove("e2", board, "white", 1000, 1000))
        assertNull(BoardTapGeometry.mapMove("e2e4", NormalizedRect(0f, 0f, 0.8f, 0.4f), "white", 1000, 1000))
    }
}
