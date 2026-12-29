package com.duckchess.live.chess

import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion

data class OpeningEntry(val label: String, val key: String, val warning: Boolean)

object OpeningBook {
    private fun loadEntries(white: Boolean): List<OpeningEntry> =
        RustChessCore.openingEntries(white).orEmpty().map { entry ->
            OpeningEntry(entry.label, entry.key, entry.warning)
        }

    val WHITE_OPENINGS: List<OpeningEntry> = loadEntries(true)
    val BLACK_OPENINGS: List<OpeningEntry> = loadEntries(false)
    val WARNING_OPENING_KEYS: Set<String> = (WHITE_OPENINGS + BLACK_OPENINGS)
        .filter { it.warning }
        .map { it.key }
        .toSet()

    // Opening move sequences are stored and resolved only by the Rust catalogue.
    // Kotlin retains display labels above for the Android settings UI.
    private fun nativeLines(white: Boolean, entries: List<OpeningEntry>): Map<String, List<List<String>>> {
        if (!RustChessCore.isNativeAvailable) return emptyMap()
        return entries.asSequence()
            .filter { it.key.isNotEmpty() }
            .mapNotNull { entry ->
                val encoded = RustChessCore.openingLines(white, entry.key) ?: return@mapNotNull null
                val lines = encoded.lineSequence()
                    .map { line -> line.trim().split(Regex("\\s+")).filter(String::isNotEmpty) }
                    .filter { it.isNotEmpty() }
                    .toList()
                if (lines.isEmpty()) null else entry.key to lines
            }
            .toMap()
    }

    fun preferredOpeningMoves(pos: ChessPosition, openingKey: String): List<String> {
        if (openingKey.isEmpty() || pos.fullmoveNumber > 16) return emptyList()
        return RustChessCore.openingPreference(pos.toFen(), openingKey, false)
            ?.move?.let(::listOf).orEmpty()
    }

    fun applyOpeningPreference(
        pos: ChessPosition,
        suggestions: List<MoveSuggestion>,
        openingKey: String
    ): List<MoveSuggestion> {
        if (openingKey.isEmpty()) return suggestions
        val preference = RustChessCore.openingPreference(
            pos.toFen(), openingKey, suggestions.isNotEmpty()
        ) ?: return suggestions

        val guidedMove = preference.move
        if (guidedMove != null) {
            val move = pos.parseUciMove(guidedMove) ?: return suggestions
            val existing = suggestions.firstOrNull { it.move == guidedMove }
            return listOf(
                MoveSuggestion(
                    move = guidedMove,
                    san = existing?.san ?: pos.toSan(move),
                    category = if (preference.brilliant) MoveCategory.BRILLIANT else MoveCategory.BEST,
                    evaluation = existing?.evaluation ?: suggestions.firstOrNull()?.evaluation,
                    depth = existing?.depth ?: 0,
                    lossCp = existing?.lossCp ?: 0,
                    reason = preference.reason
                )
            )
        }

        if (preference.forceSingle && suggestions.isNotEmpty()) {
            return listOf(suggestions.first())
        }
        return suggestions
    }

    internal fun allWhiteLines(): Map<String, List<List<String>>> = nativeLines(true, WHITE_OPENINGS)

    internal fun allBlackLines(): Map<String, List<List<String>>> = nativeLines(false, BLACK_OPENINGS)
}
