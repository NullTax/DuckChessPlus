package com.duckchess.live.chess

/**
 * A replayable UCI position context built only from transitions already accepted by Rust.
 * When history cannot be replayed exactly, the context safely falls back to the current FEN.
 */
internal data class UciPositionHistory(
    val anchorFen: String,
    val moves: List<String>
) {
    val cacheKey: String
        get() = anchorFen + "|" + moves.joinToString(" ")

    fun commandFor(currentFen: String): String {
        val anchor = ChessPosition.fromFen(anchorFen) ?: return "position fen " + currentFen
        var replay = anchor
        for (uci in moves) {
            replay = replay.applyUci(uci) ?: return "position fen " + currentFen
        }
        if (replay.toFen() != currentFen) return "position fen " + currentFen
        val command = if (moves.isEmpty()) {
            "position fen " + anchorFen
        } else {
            "position fen " + anchorFen + " moves " + moves.joinToString(" ")
        }
        return if (command.length <= MAX_POSITION_COMMAND_CHARS) command
            else "position fen " + currentFen
    }

    companion object {
        private const val MAX_POSITION_COMMAND_CHARS = 8_192
    }
}

/**
 * Mirrors the confirmed game path for Stockfish's repetition context. Rust remains the
 * authoritative board-state owner: this tracker accepts only Rust-accepted move transitions,
 * replays them against the previous trusted FEN, and re-anchors on corrections or uncertainty.
 */
internal class ConfirmedMoveHistory {
    private var anchorFen: String? = null
    private val confirmedMoves = ArrayList<String>()

    @Synchronized
    fun accept(
        previousFen: String?,
        currentFen: String,
        status: String,
        boardChanged: Boolean,
        acceptedMoves: List<String>
    ): UciPositionHistory {
        if (currentFen.isBlank()) return resetAndSnapshot(currentFen)
        if (status == "ACCEPTED_DUCKFUSION_CORRECTION" ||
            status == "ACCEPTED_SYNC" ||
            status == "ACCEPTED_FORCE_RECOVERY"
        ) return resetAndSnapshot(currentFen)

        if (!boardChanged) {
            val existing = replay(anchorFen, confirmedMoves)
            if (existing == null || existing.toFen() != currentFen) {
                return resetAndSnapshot(currentFen)
            }
            return snapshotUnchecked()
        }

        if (status != "ACCEPTED_MOVE" || previousFen.isNullOrBlank() || acceptedMoves.isEmpty()) {
            return resetAndSnapshot(currentFen)
        }

        if (anchorFen == null) anchorFen = previousFen
        var previousReplay = replay(anchorFen, confirmedMoves)
        if (previousReplay == null || previousReplay.toFen() != previousFen) {
            anchorFen = previousFen
            confirmedMoves.clear()
            previousReplay = ChessPosition.fromFen(previousFen)
        }
        var next = previousReplay ?: return resetAndSnapshot(currentFen)

        for (uci in acceptedMoves) {
            next = next.applyUci(uci) ?: return resetAndSnapshot(currentFen)
        }
        if (next.toFen() != currentFen) return resetAndSnapshot(currentFen)

        confirmedMoves.addAll(acceptedMoves)
        if (confirmedMoves.size > MAX_CONFIRMED_HALF_MOVES) {
            return resetAndSnapshot(currentFen)
        }
        return snapshotUnchecked()
    }

    @Synchronized
    fun snapshot(currentFen: String): UciPositionHistory {
        val replay = replay(anchorFen, confirmedMoves)
        if (replay == null || replay.toFen() != currentFen) return resetAndSnapshot(currentFen)
        return snapshotUnchecked()
    }

    @Synchronized
    fun reset(currentFen: String): UciPositionHistory = resetAndSnapshot(currentFen)

    private fun resetAndSnapshot(fen: String): UciPositionHistory {
        anchorFen = fen
        confirmedMoves.clear()
        return snapshotUnchecked()
    }

    private fun snapshotUnchecked(): UciPositionHistory =
        UciPositionHistory(anchorFen ?: "", confirmedMoves.toList())

    private fun replay(anchor: String?, moves: List<String>): ChessPosition? {
        val anchorFen = anchor ?: return null
        var position = ChessPosition.fromFen(anchorFen) ?: return null
        for (uci in moves) {
            position = position.applyUci(uci) ?: return null
        }
        return position
    }

    companion object {
        private const val MAX_CONFIRMED_HALF_MOVES = 384
    }
}
