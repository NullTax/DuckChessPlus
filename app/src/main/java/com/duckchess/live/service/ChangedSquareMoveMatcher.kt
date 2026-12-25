package com.duckchess.live.service

import com.duckchess.live.chess.ChessPosition

/**
 * Shadow-mode move proposer. It never mutates the authoritative game state.
 * Pixel changes are evidence only; legal move simulation decides whether the observed
 * piece placement can be explained by one or two plies from the trusted position.
 */
internal object ChangedSquareMoveMatcher {
    data class Result(
        val candidatePaths: List<List<String>>,
        val observedChangedSquares: Set<Int>
    ) {
        val isUnique: Boolean get() = candidatePaths.size == 1
        val proposedMoves: List<String>? get() = candidatePaths.singleOrNull()
    }

    fun detectChangedSquares(
        previousPixels: IntArray,
        currentPixels: IntArray,
        previousArrowMask: BooleanArray?,
        currentArrowMask: BooleanArray?,
        orientation: String,
        boardSize: Int = kotlin.math.sqrt(previousPixels.size.toDouble()).toInt()
    ): Set<Int> {
        if (boardSize <= 0 || previousPixels.size != boardSize * boardSize ||
            currentPixels.size != previousPixels.size
        ) return emptySet()
        if (previousArrowMask != null && previousArrowMask.size != previousPixels.size) return emptySet()
        if (currentArrowMask != null && currentArrowMask.size != previousPixels.size) return emptySet()

        val changed = LinkedHashSet<Int>()
        val cell = boardSize / 8
        if (cell < 4) return emptySet()
        val margin = maxOf(1, cell / 8)
        val threshold = maxOf(3, ((cell - margin * 2) * (cell - margin * 2)) / 100)
        for (visualIndex in 0 until 64) {
            val row = visualIndex / 8
            val col = visualIndex % 8
            var different = 0
            for (y in row * cell + margin until (row + 1) * cell - margin) {
                val offset = y * boardSize + col * cell + margin
                for (x in margin until cell - margin) {
                    val index = offset + x - margin
                    if (previousArrowMask?.get(index) == true ||
                        currentArrowMask?.get(index) == true
                    ) continue
                    if (previousPixels[index] != currentPixels[index]) different++
                }
            }
            if (different >= threshold) {
                changed += ChessPosition.visualIndexToSquare(visualIndex, orientation)
            }
        }
        return changed
    }

    fun propose(
        trustedPosition: ChessPosition,
        observedBoard: CharArray,
        pixelChangedSquares: Set<Int>,
        maxPlies: Int = 2
    ): Result {
        if (observedBoard.size != 64 || pixelChangedSquares.any { it !in 0..63 }) {
            return Result(emptyList(), emptySet())
        }
        val trustedBoard = trustedPosition.board
        val observedChanged = (0 until 64).filterTo(LinkedHashSet()) {
            trustedBoard[it] != observedBoard[it]
        }
        if (observedChanged.isEmpty() || !pixelChangedSquares.containsAll(observedChanged)) {
            return Result(emptyList(), observedChanged)
        }

        val limit = maxPlies.coerceIn(1, 2)
        val candidates = LinkedHashSet<List<String>>()
        fun search(position: ChessPosition, path: List<String>, remaining: Int) {
            if (candidates.size >= 32 || remaining <= 0) return
            for (move in position.legalMoves()) {
                val next = position.applyMove(move)
                val nextPath = path + move.uci()
                if (next.board.contentEquals(observedBoard)) {
                    candidates += nextPath
                    if (candidates.size >= 32) return
                } else if (remaining > 1) {
                    search(next, nextPath, remaining - 1)
                    if (candidates.size >= 32) return
                }
            }
        }
        search(trustedPosition, emptyList(), limit)
        return Result(candidates.toList(), observedChanged)
    }
}
