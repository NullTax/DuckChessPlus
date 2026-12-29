package com.duckchess.live.chess

import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion

data class OpeningEntry(val label: String, val key: String)

object OpeningBook {
    val WARNING_OPENING_KEYS: Set<String> = setOf("alien_gambit", "bongcloud", "dog_gambit")

    val WHITE_OPENINGS: List<OpeningEntry> = listOf(
        OpeningEntry("None (Default)", ""),
        OpeningEntry("Italian Game (1.e4 e5 2.Nf3 Nc6 3.Bc4)", "italian"),
        OpeningEntry("Ruy Lopez (1.e4 e5 2.Nf3 Nc6 3.Bb5)", "ruy_lopez"),
        OpeningEntry("Queen's Gambit (1.d4 d5 2.c4)", "queens_gambit"),
        OpeningEntry("London System (1.d4 ... 2.Bf4 3.e3)", "london"),
        OpeningEntry("English Opening (1.c4)", "english"),
        OpeningEntry("Vienna Game (1.e4 e5 2.Nc3)", "vienna"),
        OpeningEntry("Scotch Game (1.e4 e5 2.Nf3 Nc6 3.d4)", "scotch"),
        OpeningEntry("King's Gambit (1.e4 e5 2.f4)", "kings_gambit"),
        OpeningEntry("Evans Gambit (1.e4 e5 2.Nf3 Nc6 3.Bc4 Bc5 4.b4)", "evans_gambit"),
        OpeningEntry("Four Knights — Four Knights (1.e4 e5 2.Nf3 Nc6 3.Nc3 Nf6)", "four_knights"),
        OpeningEntry("Ponziani Opening (1.e4 e5 2.Nf3 Nc6 3.c3)", "ponziani"),
        OpeningEntry("Sicilian Alapin (1.e4 c5 2.c3)", "alapin"),
        OpeningEntry("Smith-Morra Gambit (1.e4 c5 2.d4 cxd4 3.c3)", "smith_morra"),
        OpeningEntry("Grand Prix Attack (1.e4 c5 2.Nc3 ... 3.f4)", "grand_prix"),
        OpeningEntry("Catalan Opening (1.d4 Nf6 2.c4 e6 3.g3)", "catalan"),
        OpeningEntry("Jobava London (1.d4 ... 2.Nc3 3.Bf4)", "jobava_london"),
        OpeningEntry("Trompowsky Attack (1.d4 Nf6 2.Bg5)", "trompowsky"),
        OpeningEntry("Réti Opening (1.Nf3 d5 2.c4)", "reti"),
        OpeningEntry("King's Indian Attack (1.Nf3 ... 2.g3 3.Bg2)", "kia"),
        OpeningEntry("Nimzo-Larsen Attack (1.b3)", "nimzo_larsen"),
        OpeningEntry("Colle System (1.d4 d5 2.Nf3 Nf6 3.e3)", "colle_system"),
        OpeningEntry("Alien Gambit — Forced Knight Sacrifice (Ng5 → Nxf7!!)", "alien_gambit"),
        OpeningEntry("Bongcloud — Troll (1.e4 ... 2.Ke2)", "bongcloud"),
        OpeningEntry("Dog Gambit — Troll (1.c3 ... 2.Na3 3.Nc2)", "dog_gambit")
    )

    val BLACK_OPENINGS: List<OpeningEntry> = listOf(
        OpeningEntry("None (Default)", ""),
        OpeningEntry("Sicilian Defense (1.e4 c5)", "sicilian"),
        OpeningEntry("French Defense (1.e4 e6 2...d5)", "french"),
        OpeningEntry("Caro-Kann Defense (1.e4 c6 2...d5)", "caro_kann"),
        OpeningEntry("King's Indian Defense (1...Nf6 2...g6 3...Bg7)", "kings_indian"),
        OpeningEntry("Queen's Gambit Declined (1.d4 d5 2...e6)", "queens_gambit_declined"),
        OpeningEntry("Scandinavian Defense (1.e4 d5)", "scandinavian"),
        OpeningEntry("Pirc Defense (1...d6 2...Nf6 3...g6)", "pirc"),
        OpeningEntry("Sicilian Najdorf (1.e4 c5 ... 5...a6)", "sicilian_najdorf"),
        OpeningEntry("Sicilian Dragon — Dragon (1.e4 c5 ... 5...g6)", "sicilian_dragon"),
        OpeningEntry("Accelerated Dragon — Accelerated Dragon (1.e4 c5 2.Nf3 Nc6 3.d4 cxd4 4.Nxd4 g6)", "accelerated_dragon"),
        OpeningEntry("Petrov — Petrov Defense (1.e4 e5 2.Nf3 Nf6)", "petrov"),
        OpeningEntry("Philidor Defense (1.e4 e5 2.Nf3 d6)", "philidor"),
        OpeningEntry("Stafford Gambit (1.e4 e5 2.Nf3 Nf6 3.Nxe5 Nc6)", "stafford"),
        OpeningEntry("Alekhine Defense (1.e4 Nf6)", "alekhine"),
        OpeningEntry("Modern Defense (1.e4 g6 2.d4 Bg7)", "modern"),
        OpeningEntry("Slav Defense (1.d4 d5 2.c4 c6)", "slav"),
        OpeningEntry("Queen's Gambit Accepted (1.d4 d5 2.c4 dxc4)", "queens_gambit_accepted"),
        OpeningEntry("Nimzo-Indian Defense (1.d4 Nf6 2.c4 e6 3.Nc3 Bb4)", "nimzo_indian"),
        OpeningEntry("Grünfeld Defense (1.d4 Nf6 2.c4 g6 3.Nc3 d5)", "grunfeld"),
        OpeningEntry("Dutch Defense — Dutch Defense (1.d4 f5)", "dutch"),
        OpeningEntry("Budapest Gambit (1.d4 Nf6 2.c4 e5)", "budapest")
    )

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
