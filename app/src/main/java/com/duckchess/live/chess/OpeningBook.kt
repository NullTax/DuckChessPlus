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

    private val bongcloudReplies = listOf("e7e5", "c7c5", "e7e6", "c7c6", "d7d5", "g8f6", "b8c6", "g7g6", "d7d6")
    private val dogReplies = listOf("e7e5", "d7d5", "c7c5", "e7e6", "c7c6", "g8f6", "g7g6", "d7d6", "b8c6")

    private val alienGambitLines: List<List<String>> = listOf(
        // 1. Witty_Alien's signature Caro-Kann Alien Gambit + Rxe6!! Immortal line
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "e7e6", "f1c4", "c6c5", "f3e5", "f7g8", "e1g1", "b8c6", "e5g6", "c5d4", "f1e1", "f8d6", "e1e6", "c8e6", "c4e6", "g8h7", "d1d3"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "e7e6", "f1c4", "f8d6", "e1g1", "h8e8", "f3e5", "f7g8", "f1e1"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "e7e6", "f1c4", "b8d7", "e1g1", "f8d6", "f1e1", "h8e8", "f3e5", "f7g8", "c1f4"),

        // 2. GothamChess 7...Bg4?? trap (#1 most common online blunder — wins Bishop)
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8g4", "f3e5", "f7g8", "e5g4", "f6g4", "d1g4"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8g4", "f3e5", "f7e8", "e5g4", "f6g4", "d1g4"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8g4", "f3e5", "f7e6", "f1c4", "f6d5", "d1g4"),

        // 3. GothamChess 7...Bf5 active Bishop refutation (8.Ne5+! 9.Bc4+! 10.g4! / 10.Qd3!)
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8f5", "f3e5", "f7g8", "f1c4", "e7e6", "g2g4", "f5e4", "c4e6", "g8h7", "g4g5"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8f5", "f3e5", "f7g8", "f1c4", "e7e6", "g2g4", "f5h7", "c4e6"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8f5", "f3e5", "f7g8", "f1c4", "g8h7", "d1d3", "d8c8", "c4f7"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8f5", "f3e5", "f7g8", "f1c4", "f6d5", "e1g1", "e7e6", "d1h5"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8f5", "f3e5", "f7e8", "f1c4", "e7e6", "g2g4", "f5h7", "c4e6"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8f5", "f3e5", "f7e6", "f1c4", "f6d5", "e1g1"),

        // 4. GothamChess 7...Nbd7 Turtle/Cocoon setup (8.Bd3! e6 9.O-O Bd6 10.Re1! -> Bxh6!!)
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "b8d7", "f1d3", "e7e6", "e1g1", "f8d6", "f1e1", "h8f8", "f3e5", "f7g8", "c2c4", "d6e5", "d4e5", "f6d5", "d1h5", "d8e8", "c1h6"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "b8d7", "f1d3", "e7e6", "e1g1", "f8d6", "f1e1", "h8e8", "f3e5", "f7g8", "c2c4", "d6e5", "d4e5"),

        // 5. Other 7th-move Black responses after 6.Nxf7!! Kxf7 7.Nf3
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "f7g8", "f1c4", "e7e6", "e1g1"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "f7g8", "f1c4", "f6d5", "f3e5"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "f7e8", "f3e5", "b8d7", "f1d3"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "g7g6", "f3e5", "f7g7", "f1c4"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "d8d5", "f3e5", "f7g8", "f1c4"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c6c5", "f1c4", "e7e6", "f3e5", "f7g8", "e1g1"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "c8e6", "f3e5", "f7g8", "f1d3"),

        // 6. All other 5th-move Black replies after 4...Nf6 5.Ng5 -> ALWAYS 6.Nxf7!! (or 6.Bd2 -> 7.Nxf7!! vs Qa5+)
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "c8f5", "g5f7", "e8f7", "g1f3", "b8d7", "f1c4", "e7e6", "e1g1"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "c8g4", "g5f7", "g4d1", "f7d8", "e8d8", "e1d1"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "c8g4", "g5f7", "e8f7", "g1f3"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "e7e6", "g5f7", "e8f7", "g1f3", "f8d6", "f1d3", "h8e8", "f3e5", "f7g8", "e1g1"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "b8d7", "g5f7", "e8f7", "g1f3", "e7e6", "f1c4"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "g7g6", "g5f7", "e8f7", "f1c4", "f7g7", "g1f3"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "c6c5", "g5f7", "e8f7", "f1c4", "e7e6", "g1f3"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "d8d5", "g5f7", "d5f7", "g1f3"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "d8a5", "c1d2", "a5d5", "g5f7", "d5f7", "g1f3"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "d8a5", "c1d2", "h7h6", "g5f7", "e8f7", "f1c4"),

        // 7. Classical Caro-Kann (4...Bf5) & Karpov Caro-Kann (4...Nd7) -> 5.Ng5! -> Nxf7!! / Ne6!!
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "c8f5", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "b8d7", "f1c4", "e7e6", "e1g1"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "c8f5", "e4g5", "g8f6", "g5f7", "e8f7", "g1f3", "e7e6", "f3e5", "f7g8", "f1c4"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "c8f5", "e4g5", "e7e6", "g5f7", "e8f7", "g1f3", "g8f6", "f3e5", "f7g8", "f1c4"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "c8f5", "e4g5", "b8d7", "g5f7", "e8f7", "f1c4", "e7e6", "g1f3"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "c8f5", "e4g5", "f5g6", "g5f7", "g6f7", "g1f3", "g8f6", "f1d3"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "b8d7", "e4g5", "g8f6", "g5f7", "e8f7", "g1f3", "e7e6", "f1c4"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "b8d7", "e4g5", "h7h6", "g5e6", "f7e6", "d1h5", "g7g6", "h5g6"),
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "b8d7", "e4g5", "e7e6", "g5f7", "e8f7", "g1f3", "g8f6", "f3g5", "f7g8", "f1c4"),

        // 8. Transposition support if player manually chose 3.Nd2
        listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1d2", "d5e4", "d2e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3"),

        // 9. French Defense (1...e6) -> French Alien Gambit Nxf7!!
        listOf("e2e4", "e7e6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3", "f8d6", "f1d3"),
        listOf("e2e4", "e7e6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "b8d7", "e4g5", "g8f6", "g5f7", "e8f7", "g1f3"),
        listOf("e2e4", "e7e6", "d2d4", "d7d5", "b1c3", "g8f6", "e4e5", "f6d7", "g1f3", "c7c5", "f3g5", "h7h6", "g5f7", "e8f7", "f1d3"),
        listOf("e2e4", "e7e6", "d2d4", "d7d5", "b1c3", "f8b4", "g1f3", "d5e4", "f3g5", "g8f6", "g5f7", "e8f7", "f1c4"),
        listOf("e2e4", "e7e6", "d2d4", "d7d5", "b1c3", "f8b4", "g1f3", "g8f6", "f3g5", "h7h6", "g5f7", "e8f7", "f1d3"),

        // 10. Open Game (1...e5) -> Fried Liver / Cochrane / Italian Alien Nxf7!!
        listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "g8f6", "f3g5", "d7d5", "e4d5", "f6d5", "g5f7", "e8f7", "d1f3", "f7e6", "b1c3"),
        listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "g8f6", "f3g5", "d7d5", "e4d5", "c6a5", "g5f7", "e8f7", "c4b3"),
        listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "g8f6", "f3g5", "f8c5", "g5f7", "c5f2", "e1f2", "f6e4", "f2g1"),
        listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "g8f6", "f3g5", "h7h6", "g5f7", "d8e7", "f7h8"),
        listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "f8c5", "d2d3", "g8f6", "f3g5", "e8g8", "g5f7", "f8f7", "c4f7", "g8f7"),
        listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "f8c5", "d2d3", "d7d6", "f3g5", "g8h6", "g5f7", "h6f7", "c4f7", "e8f7"),
        listOf("e2e4", "e7e5", "g1f3", "g8f6", "f3e5", "d7d6", "e5f7", "e8f7", "f1c4", "c8e6", "c4e6", "f7e6", "d2d4"),
        listOf("e2e4", "e7e5", "g1f3", "g8f6", "f3e5", "b8c6", "e5f7", "e8f7", "f1c4"),
        listOf("e2e4", "e7e5", "g1f3", "g8f6", "f3e5", "f6e4", "e5f7", "d8e7", "f7h8"),
        listOf("e2e4", "e7e5", "g1f3", "d7d6", "d2d4", "e5d4", "f3g5", "g8f6", "g5f7", "e8f7", "f1c4"),
        listOf("e2e4", "e7e5", "g1f3", "d7d6", "d2d4", "g8f6", "f3g5", "h7h6", "g5f7", "e8f7", "f1c4"),

        // 11. Sicilian Defense (1...c5) -> Sicilian Alien Nxf7!!
        listOf("e2e4", "c7c5", "g1f3", "b8c6", "d2d4", "c5d4", "f3g5", "h7h6", "g5f7", "e8f7", "f1c4", "e7e6", "e1g1"),
        listOf("e2e4", "c7c5", "g1f3", "b8c6", "d2d4", "c5d4", "f3g5", "g8f6", "g5f7", "e8f7", "f1c4", "e7e6", "e1g1"),
        listOf("e2e4", "c7c5", "g1f3", "b8c6", "d2d4", "c5d4", "f3g5", "e7e6", "g5f7", "e8f7", "f1d3"),
        listOf("e2e4", "c7c5", "g1f3", "d7d6", "d2d4", "c5d4", "f3g5", "g8f6", "g5f7", "e8f7", "f1c4", "e7e6", "e1g1"),
        listOf("e2e4", "c7c5", "g1f3", "d7d6", "d2d4", "c5d4", "f3g5", "h7h6", "g5f7", "e8f7", "f1c4"),
        listOf("e2e4", "c7c5", "g1f3", "e7e6", "d2d4", "c5d4", "f3g5", "h7h6", "g5f7", "e8f7", "f1d3"),
        listOf("e2e4", "c7c5", "g1f3", "e7e6", "d2d4", "c5d4", "f3g5", "g8f6", "g5f7", "e8f7", "f1d3"),

        // 12. Scandinavian (1...d5), Pirc (1...d6), Modern (1...g6), Alekhine (1...Nf6), Nimzowitsch (1...Nc6)
        listOf("e2e4", "d7d5", "e4d5", "d8d5", "b1c3", "d5a5", "d2d4", "g8f6", "g1f3", "c7c6", "f3g5", "h7h6", "g5f7", "e8f7", "f1c4"),
        listOf("e2e4", "d7d5", "e4d5", "d8d5", "b1c3", "d5d8", "d2d4", "g8f6", "g1f3", "c7c6", "f3g5", "h7h6", "g5f7", "e8f7", "f1c4"),
        listOf("e2e4", "d7d5", "e4d5", "g8f6", "b1c3", "f6d5", "g1f3", "c8f5", "f3g5", "h7h6", "g5f7", "e8f7", "f1c4"),
        listOf("e2e4", "d7d6", "d2d4", "g8f6", "b1c3", "g7g6", "g1f3", "f8g7", "f3g5", "h7h6", "g5f7", "e8f7", "f1c4"),
        listOf("e2e4", "g7g6", "d2d4", "f8g7", "g1f3", "d7d6", "f3g5", "h7h6", "g5f7", "e8f7", "f1c4"),
        listOf("e2e4", "g8f6", "b1c3", "d7d5", "e4d5", "f6d5", "g1f3", "c8f5", "f3g5", "h7h6", "g5f7", "e8f7", "f1c4"),
        listOf("e2e4", "b8c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "g8f6", "e4g5", "h7h6", "g5f7", "e8f7", "g1f3")
    )

    private val whiteLines: Map<String, List<List<String>>> = mapOf(
        "italian" to listOf(
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "f8c5", "c2c3", "g8f6", "d2d4"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "f8c5", "d2d3", "g8f6", "e1g1"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "g8f6", "d2d3", "f8c5", "c2c3"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "g8f6", "f3g5", "d7d5", "e4d5"),
            listOf("e2e4", "e7e5", "g1f3", "d7d6", "f1c4", "f8e7", "d2d4"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "f8e7", "d2d4")
        ),
        "ruy_lopez" to listOf(
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1b5", "a7a6", "b5a4", "g8f6", "e1g1", "f8e7", "f1e1"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1b5", "a7a6", "b5a4", "d7d6", "c2c3"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1b5", "g8f6", "e1g1", "f6e4", "d2d4"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1b5", "d7d6", "d2d4"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1b5", "f8c5", "c2c3")
        ),
        "queens_gambit" to listOf(
            listOf("d2d4", "d7d5", "c2c4", "e7e6", "b1c3", "g8f6", "c1g5", "f8e7", "e2e3"),
            listOf("d2d4", "d7d5", "c2c4", "e7e6", "b1c3", "g8f6", "c4d5", "e6d5", "c1g5"),
            listOf("d2d4", "d7d5", "c2c4", "c7c6", "g1f3", "g8f6", "b1c3"),
            listOf("d2d4", "d7d5", "c2c4", "c7c6", "b1c3", "g8f6", "g1f3"),
            listOf("d2d4", "d7d5", "c2c4", "d5c4", "g1f3", "g8f6", "e2e3"),
            listOf("d2d4", "d7d5", "c2c4", "d5c4", "e2e3", "g8f6", "f1c4"),
            listOf("d2d4", "g8f6", "c2c4", "e7e6", "b1c3"),
            listOf("d2d4", "g8f6", "c2c4", "g7g6", "b1c3")
        ),
        "london" to listOf(
            listOf("d2d4", "d7d5", "c1f4", "g8f6", "e2e3", "e7e6", "g1f3", "f8d6", "f4g3"),
            listOf("d2d4", "d7d5", "c1f4", "c7c5", "e2e3", "b8c6", "c2c3"),
            listOf("d2d4", "d7d5", "c1f4", "c7c5", "c2c3", "b8c6", "e2e3"),
            listOf("d2d4", "g8f6", "c1f4", "g7g6", "e2e3", "f8g7", "g1f3"),
            listOf("d2d4", "g8f6", "c1f4", "e7e6", "e2e3", "d7d5", "g1f3"),
            listOf("d2d4", "g8f6", "c1f4", "d7d5", "e2e3")
        ),
        "english" to listOf(
            listOf("c2c4", "e7e5", "b1c3", "g8f6", "g2g3", "f8b4", "f1g2"),
            listOf("c2c4", "e7e5", "b1c3", "b8c6", "g2g3", "g7g6", "f1g2"),
            listOf("c2c4", "c7c5", "b1c3", "b8c6", "g2g3", "g7g6", "f1g2"),
            listOf("c2c4", "g8f6", "b1c3", "e7e6", "g1f3"),
            listOf("c2c4", "e7e6", "b1c3", "d7d5", "d2d4")
        ),
        "vienna" to listOf(
            listOf("e2e4", "e7e5", "b1c3", "g8f6", "f1c4", "f6e4", "d1h5"),
            listOf("e2e4", "e7e5", "b1c3", "g8f6", "f2f4", "d7d5", "f4e5"),
            listOf("e2e4", "e7e5", "b1c3", "b8c6", "f1c4", "f8c5", "d1g4"),
            listOf("e2e4", "e7e5", "b1c3", "f8c5", "f1c4", "g8f6", "d2d3")
        ),
        "scotch" to listOf(
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "d2d4", "e5d4", "f3d4", "f8c5", "c1e3"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "d2d4", "e5d4", "f3d4", "f8c5", "d4c6"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "d2d4", "e5d4", "f3d4", "g8f6", "d4c6")
        ),
        "kings_gambit" to listOf(
            listOf("e2e4", "e7e5", "f2f4", "e5f4", "g1f3", "g7g5"),
            listOf("e2e4", "e7e5", "f2f4", "e5f4", "f1c4", "g8f6")
        ),
        "evans_gambit" to listOf(
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "f8c5", "b2b4", "c5b4"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "f1c4", "f8c5", "b2b4", "c5b6", "d2d4")
        ),
        "four_knights" to listOf(
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "b1c3", "g8f6", "f1b5", "f8b4"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "b1c3", "g8f6", "d2d4", "e5d4")
        ),
        "ponziani" to listOf(
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "c2c3", "g8f6"),
            listOf("e2e4", "e7e5", "g1f3", "b8c6", "c2c3", "f8c5")
        ),
        "alapin" to listOf(
            listOf("e2e4", "c7c5", "c2c3", "g8f6", "e4e5", "f6d5"),
            listOf("e2e4", "c7c5", "c2c3", "d7d5", "e4d5", "d8d5")
        ),
        "smith_morra" to listOf(
            listOf("e2e4", "c7c5", "d2d4", "c5d4", "c2c3", "d4c3", "b1c3", "b8c6"),
            listOf("e2e4", "c7c5", "d2d4", "c5d4", "c2c3", "d4c3", "b1c3", "d7d6")
        ),
        "grand_prix" to listOf(
            listOf("e2e4", "c7c5", "b1c3", "d7d6", "f2f4", "g8f6"),
            listOf("e2e4", "c7c5", "b1c3", "b8c6", "f2f4", "g7g6")
        ),
        "catalan" to listOf(
            listOf("d2d4", "g8f6", "c2c4", "e7e6", "g2g3", "d7d5", "f1g2", "f8e7"),
            listOf("d2d4", "g8f6", "c2c4", "e7e6", "g2g3", "d7d5", "f1g2", "d5c4")
        ),
        "jobava_london" to listOf(
            listOf("d2d4", "g8f6", "b1c3", "d7d5", "c1f4", "c7c6"),
            listOf("d2d4", "g8f6", "b1c3", "e7e6", "c1f4", "d7d5")
        ),
        "trompowsky" to listOf(
            listOf("d2d4", "g8f6", "c1g5", "d7d5", "e2e3", "c7c5"),
            listOf("d2d4", "g8f6", "c1g5", "f6e4", "g5h4", "d7d5")
        ),
        "reti" to listOf(
            listOf("g1f3", "d7d5", "c2c4", "d5d4", "b2b4", "g8f6"),
            listOf("g1f3", "d7d5", "c2c4", "e7e6", "g2g3", "g8f6")
        ),
        "kia" to listOf(
            listOf("g1f3", "d7d5", "g2g3", "g8f6", "f1g2", "e7e6"),
            listOf("g1f3", "g8f6", "g2g3", "g7g6", "f1g2", "f8g7")
        ),
        "nimzo_larsen" to listOf(
            listOf("b2b3", "d7d5", "c1b2", "g8f6", "g1f3", "e7e6"),
            listOf("b2b3", "e7e5", "c1b2", "b8c6", "g1f3", "f8d6")
        ),
        "colle_system" to listOf(
            listOf("d2d4", "d7d5", "g1f3", "g8f6", "e2e3", "e7e6", "f1d3", "c7c5", "c2c3", "b8c6", "b1d2"),
            listOf("d2d4", "g8f6", "g1f3", "d7d5", "e2e3", "c7c5", "c2c3", "b8c6", "f1d3"),
            listOf("d2d4", "d7d5", "g1f3", "c7c5", "e2e3", "b8c6", "c2c3", "g8f6", "f1d3")
        ),
        "alien_gambit" to alienGambitLines,
        "bongcloud" to bongcloudReplies.map { listOf("e2e4", it, "e1e2") } + listOf(
            listOf("e2e4", "e7e5", "e1e2", "b8c6", "e2e3", "g8f6", "d2d3"),
            listOf("e2e4", "e7e5", "e1e2", "g8f6", "e2e3", "b8c6", "d2d3"),
            listOf("e2e4", "e7e5", "e1e2", "d7d5", "e4d5", "d8d5", "e2e1")
        ),
        "dog_gambit" to dogReplies.map { listOf("c2c3", it, "b1a3") } + listOf(
            listOf("c2c3", "e7e5", "b1a3", "d7d5", "a3c2", "g8f6", "d2d4"),
            listOf("c2c3", "e7e5", "b1a3", "g8f6", "a3c2", "b8c6", "d2d4"),
            listOf("c2c3", "e7e5", "b1a3", "b8c6", "a3c2", "g8f6", "d2d4"),
            listOf("c2c3", "d7d5", "b1a3", "e7e5", "a3c2", "g8f6", "d2d4"),
            listOf("c2c3", "d7d5", "b1a3", "g8f6", "a3c2", "c7c5", "d2d4"),
            listOf("c2c3", "c7c5", "b1a3", "b8c6", "a3c2", "g8f6", "d2d4"),
            listOf("c2c3", "g8f6", "b1a3", "d7d5", "a3c2", "c7c5", "d2d4"),
            listOf("c2c3", "g8f6", "b1a3", "e7e5", "a3c2", "b8c6", "d2d4")
        )
    )

    private val blackLines: Map<String, List<List<String>>> = mapOf(
        "sicilian" to listOf(
            listOf("e2e4", "c7c5", "g1f3", "d7d6", "d2d4", "c5d4", "f3d4", "g8f6", "b1c3", "a7a6"),
            listOf("e2e4", "c7c5", "g1f3", "b8c6", "d2d4", "c5d4", "f3d4", "g8f6"),
            listOf("e2e4", "c7c5", "b1c3", "b8c6", "g2g3", "g7g6")
        ),
        "french" to listOf(
            listOf("e2e4", "e7e6", "d2d4", "d7d5", "b1c3", "g8f6"),
            listOf("e2e4", "e7e6", "d2d4", "d7d5", "e4e5", "c7c5"),
            listOf("e2e4", "e7e6", "d2d4", "d7d5", "e4d5", "e6d5")
        ),
        "caro_kann" to listOf(
            listOf("e2e4", "c7c6", "d2d4", "d7d5", "b1c3", "d5e4", "c3e4", "c8f5"),
            listOf("e2e4", "c7c6", "d2d4", "d7d5", "e4e5", "c8f5"),
            listOf("e2e4", "c7c6", "d2d4", "d7d5", "e4d5", "c6d5")
        ),
        "kings_indian" to listOf(
            listOf("d2d4", "g8f6", "c2c4", "g7g6", "b1c3", "f8g7", "e2e4", "d7d6", "g1f3", "e8g8"),
            listOf("c2c4", "g8f6", "b1c3", "g7g6", "d2d4", "f8g7")
        ),
        "queens_gambit_declined" to listOf(
            listOf("d2d4", "d7d5", "c2c4", "e7e6", "b1c3", "g8f6", "c1g5", "f8e7", "e2e3", "e8g8"),
            listOf("d2d4", "d7d5", "g1f3", "g8f6", "c2c4", "e7e6")
        ),
        "scandinavian" to listOf(
            listOf("e2e4", "d7d5", "e4d5", "d8d5", "b1c3", "d5a5"),
            listOf("e2e4", "d7d5", "e4d5", "g8f6")
        ),
        "pirc" to listOf(
            listOf("e2e4", "d7d6", "d2d4", "g8f6", "b1c3", "g7g6", "g1f3", "f8g7")
        ),
        "sicilian_najdorf" to listOf(
            listOf("e2e4", "c7c5", "g1f3", "d7d6", "d2d4", "c5d4", "f3d4", "g8f6", "b1c3", "a7a6"),
            listOf("e2e4", "c7c5", "g1f3", "d7d6", "d2d4", "c5d4", "f3d4", "g8f6", "b1c3", "e7e5")
        ),
        "sicilian_dragon" to listOf(
            listOf("e2e4", "c7c5", "g1f3", "d7d6", "d2d4", "c5d4", "f3d4", "g8f6", "b1c3", "g7g6", "c1e3", "f8g7"),
            listOf("e2e4", "c7c5", "g1f3", "d7d6", "d2d4", "c5d4", "f3d4", "g8f6", "b1c3", "g7g6", "f1e2", "f8g7")
        ),
        "accelerated_dragon" to listOf(
            listOf("e2e4", "c7c5", "g1f3", "b8c6", "d2d4", "c5d4", "f3d4", "g7g6", "b1c3", "f8g7"),
            listOf("e2e4", "c7c5", "g1f3", "b8c6", "d2d4", "c5d4", "f3d4", "g7g6", "c2c4", "f8g7")
        ),
        "petrov" to listOf(
            listOf("e2e4", "e7e5", "g1f3", "g8f6", "f3e5", "d7d6"),
            listOf("e2e4", "e7e5", "g1f3", "g8f6", "f3e5", "d8e7")
        ),
        "philidor" to listOf(
            listOf("e2e4", "e7e5", "g1f3", "d7d6", "d2d4", "e5d4"),
            listOf("e2e4", "e7e5", "g1f3", "d7d6", "f1c4", "c7c6")
        ),
        "stafford" to listOf(
            listOf("e2e4", "e7e5", "g1f3", "g8f6", "f3e5", "b8c6", "e5c6", "d7c6"),
            listOf("e2e4", "e7e5", "g1f3", "g8f6", "f3e5", "b8c6", "d2d4", "d7d6")
        ),
        "alekhine" to listOf(
            listOf("e2e4", "g8f6", "e4e5", "f6d5", "d2d4", "d7d6"),
            listOf("e2e4", "g8f6", "e4e5", "f6d5", "g1f3", "d7d6")
        ),
        "modern" to listOf(
            listOf("e2e4", "g7g6", "d2d4", "f8g7", "b1c3", "d7d6"),
            listOf("e2e4", "g7g6", "d2d4", "f8g7", "g1f3", "d7d6")
        ),
        "slav" to listOf(
            listOf("d2d4", "d7d5", "c2c4", "c7c6", "g1f3", "g8f6"),
            listOf("d2d4", "d7d5", "c2c4", "c7c6", "b1c3", "g8f6")
        ),
        "queens_gambit_accepted" to listOf(
            listOf("d2d4", "d7d5", "c2c4", "d5c4", "e2e3", "g8f6"),
            listOf("d2d4", "d7d5", "c2c4", "d5c4", "g1f3", "g8f6")
        ),
        "nimzo_indian" to listOf(
            listOf("d2d4", "g8f6", "c2c4", "e7e6", "b1c3", "f8b4", "e2e3", "e8g8"),
            listOf("d2d4", "g8f6", "c2c4", "e7e6", "b1c3", "f8b4", "a2a3", "b4c3")
        ),
        "grunfeld" to listOf(
            listOf("d2d4", "g8f6", "c2c4", "g7g6", "b1c3", "d7d5", "c4d5", "f6d5"),
            listOf("d2d4", "g8f6", "c2c4", "g7g6", "b1c3", "d7d5", "e2e4", "d5e4")
        ),
        "dutch" to listOf(
            listOf("d2d4", "f7f5", "c2c4", "g8f6", "b1c3", "e7e6"),
            listOf("d2d4", "f7f5", "g1f3", "g8f6", "g2g3", "e7e6")
        ),
        "budapest" to listOf(
            listOf("d2d4", "g8f6", "c2c4", "e7e5", "d4e5", "f6g4"),
            listOf("d2d4", "g8f6", "c2c4", "e7e5", "d4e5", "f6e4")
        )
    )

    private val fallbackWhiteBook: Map<String, Map<String, String>> by lazy { buildFallbackBooks(whiteLines) }
    private val fallbackBlackBook: Map<String, Map<String, String>> by lazy { buildFallbackBooks(blackLines) }

    private fun buildFallbackBooks(linesByOpening: Map<String, List<List<String>>>): Map<String, Map<String, String>> {
        return linesByOpening.mapValues { (_, lines) ->
            val positions = HashMap<String, String>()
            for (line in lines) {
                var current = ChessPosition.start()
                for (uci in line) {
                    val key = current.posKey()
                    val move = current.parseUciMove(uci) ?: break
                    if (!positions.containsKey(key)) positions[key] = uci
                    current = current.applyMove(move)
                }
            }
            positions
        }
    }

    private fun rustPreferredMove(pos: ChessPosition, openingKey: String): String? {
        if (RustChessCore.isNativeAvailable) {
            val encoded = RustChessCore.openingLines(pos.whiteToMove, openingKey) ?: return null
            return RustChessCore.preferredOpeningMove(pos.toFen(), encoded)
        }
        val lines = (if (pos.whiteToMove) whiteLines else blackLines)[openingKey] ?: return null
        return (if (pos.whiteToMove) fallbackWhiteBook else fallbackBlackBook)[openingKey]?.get(pos.posKey())
    }

    fun preferredOpeningMoves(pos: ChessPosition, openingKey: String): List<String> {
        if (openingKey.isEmpty() || pos.fullmoveNumber > 16) return emptyList()
        val uci = rustPreferredMove(pos, openingKey)
        if (uci != null && pos.parseUciMove(uci) != null) {
            return listOf(uci)
        }
        if (openingKey == "alien_gambit" && pos.whiteToMove) {
            val dyn = findDynamicAlienGambitMove(pos)
            if (dyn != null) return listOf(dyn.uci)
        }
        return emptyList()
    }

    fun applyOpeningPreference(
        pos: ChessPosition,
        suggestions: List<MoveSuggestion>,
        openingKey: String
    ): List<MoveSuggestion> {
        if (openingKey.isEmpty()) return suggestions

        val byMove = suggestions.associateBy { it.move }
        val fallbackEval = suggestions.firstOrNull()?.evaluation

        // 1. Exact single-arrow book guidance (up to Move 16)
        if (pos.fullmoveNumber <= 16) {
            val uci = rustPreferredMove(pos, openingKey)
            if (uci != null) {
                val move = pos.parseUciMove(uci)
                if (move != null) {
                    val existing = byMove[uci]
                    val san = existing?.san ?: pos.toSan(move)
                    val (cat, reason) = classifyBookGuidance(pos, move, uci, openingKey)
                    return listOf(
                        MoveSuggestion(
                            move = uci,
                            san = san,
                            category = cat,
                            evaluation = existing?.evaluation ?: fallbackEval,
                            depth = existing?.depth ?: 0,
                            lossCp = existing?.lossCp ?: 0,
                            reason = reason
                        )
                    )
                }
            }
        }

        // 2. Mandatory Alien Gambit Knight-Sacrifice Guide when opponent deviates off-book
        if (openingKey == "alien_gambit" && pos.whiteToMove) {
            val dyn = findDynamicAlienGambitMove(pos)
            if (dyn != null) {
                val move = pos.parseUciMove(dyn.uci)
                if (move != null) {
                    val existing = byMove[dyn.uci]
                    val san = existing?.san ?: pos.toSan(move)
                    return listOf(
                        MoveSuggestion(
                            move = dyn.uci,
                            san = san,
                            category = dyn.category,
                            evaluation = existing?.evaluation ?: fallbackEval,
                            depth = existing?.depth ?: 0,
                            lossCp = existing?.lossCp ?: 0,
                            reason = dyn.reason
                        )
                    )
                }
            }
            // Keep single-arrow laser focus during early post-sacrifice Alien Gambit attack (moves 1..10)
            val occupiedCount = java.lang.Long.bitCount(pos.occupiedBitboard)
            if (pos.fullmoveNumber <= 10 && occupiedCount >= 24 && suggestions.isNotEmpty()) {
                return listOf(suggestions.first())
            }
        }

        return suggestions
    }

    private data class AlienGuidedMove(
        val uci: String,
        val category: MoveCategory,
        val reason: String
    )

    private val ALIEN_BRILLIANT_SAC_MOVES = setOf(
        "g5f7", "e5f7", "g5e6", "e1e6", "c1h6", "c4f7"
    )

    private fun classifyBookGuidance(
        pos: ChessPosition,
        move: ChessPosition.Move,
        uci: String,
        openingKey: String
    ): Pair<MoveCategory, String> {
        if (RustChessCore.isNativeAvailable) {
            RustChessCore.classifyOpeningGuidance(pos.toFen(), uci, openingKey)?.let {
                return (if (it.brilliant) MoveCategory.BRILLIANT else MoveCategory.BEST) to it.reason
            }
        }
        if (openingKey == "alien_gambit") {
            val piece = pos.pieceAt(move.from)
            val isSac = uci in ALIEN_BRILLIANT_SAC_MOVES ||
                (piece == 'N' && (move.to == 53 || move.to == 44)) ||
                (uci == "c4e6" && pos.pieceAt(44) == 'p')
            return if (isSac) {
                MoveCategory.BRILLIANT to "Alien Gambit · Forced Knight Sacrifice!!"
            } else {
                MoveCategory.BEST to "Alien Gambit guidance"
            }
        }
        return MoveCategory.BEST to "In opening book"
    }

    /**
     * Off-book dynamic Alien Gambit guide:
     * - Hunts and forces a mandatory White Knight sacrifice on f7 (or e6/d6+) regardless of Black's defense.
     * - Never blunders the Knight for free to Qd8/Qa5 on g5 before reaching f7 (opens Bc1 or blocks first).
     * - Always returns a single authoritative guiding move.
     */
    private fun findDynamicAlienGambitMove(pos: ChessPosition): AlienGuidedMove? {
        if (!pos.whiteToMove || pos.fullmoveNumber > 12) return null
        if (RustChessCore.isNativeAvailable) {
            return RustChessCore.alienGambitGuidance(pos.toFen())?.let {
                AlienGuidedMove(
                    it.uci,
                    if (it.brilliant) MoveCategory.BRILLIANT else MoveCategory.BEST,
                    it.reason
                )
            }
        }
        val occupiedCount = java.lang.Long.bitCount(pos.occupiedBitboard)
        if (occupiedCount < 26) return null

        val legal = pos.legalMoves()
        if (legal.isEmpty()) return null
        val legalByUci = legal.associateBy { it.uci() }

        val whiteKnights = java.lang.Long.bitCount(pos.whiteBitboard and pos.knightsBitboard)
        val blackKingSq = pos.kingSquare(false)
        val sacrificePending = whiteKnights >= 2 &&
            occupiedCount >= 27 &&
            (blackKingSq == 60 || pos.pieceAt(53) == 'p')

        if (!sacrificePending) {
            // Immediate post-sacrifice rule: develop g1 Knight to f3 if still home!
            if (whiteKnights == 1 && pos.fullmoveNumber <= 10 && pos.pieceAt(6) == 'N' && !pos.isInCheck(true)) {
                val nf3 = legalByUci["g1f3"]
                if (nf3 != null && isSafeSetupMove(pos, nf3)) {
                    return AlienGuidedMove("g1f3", MoveCategory.BEST, "Alien Gambit guidance")
                }
            }
            return null
        }

        // 1. MANDATORY KNIGHT SACRIFICE ON f7 (sq 53)!
        val nxf7 = legal.firstOrNull { pos.pieceAt(it.from) == 'N' && it.to == 53 }
        if (nxf7 != null) {
            return AlienGuidedMove(nxf7.uci(), MoveCategory.BRILLIANT, "Alien Gambit · Forced Knight Sacrifice f7!!")
        }

        // 2. Alternative Knight sacrifice on e6 (sq 44) / h7 (sq 55) if Knight is already on g5 (sq 38)
        if (pos.pieceAt(38) == 'N') {
            val ne6 = legalByUci["g5e6"]
            if (ne6 != null) {
                return AlienGuidedMove("g5e6", MoveCategory.BRILLIANT, "Alien Gambit · Forced Knight Sacrifice e6!!")
            }
            val nxh7 = legalByUci["g5h7"]
            if (nxh7 != null && pos.pieceAt(55) != '.') {
                return AlienGuidedMove("g5h7", MoveCategory.BRILLIANT, "Alien Gambit · Forced Knight Sacrifice h7!!")
            }
        }

        // 3. If in check while a Knight is poised on g5 (38) or e5 (36), answer check without retreating that Knight
        if (pos.isInCheck(true) && (pos.pieceAt(38) == 'N' || pos.pieceAt(36) == 'N')) {
            for (pref in listOf("c1d2", "c2c3", "b1c3", "f1e2", "d1d2")) {
                val mv = legalByUci[pref]
                if (mv != null) {
                    return AlienGuidedMove(pref, MoveCategory.BEST, "Alien Gambit guidance")
                }
            }
            val keepPoised = legal.firstOrNull { it.from != 38 && it.from != 36 }
            if (keepPoised != null) {
                return AlienGuidedMove(keepPoised.uci(), MoveCategory.BEST, "Alien Gambit guidance")
            }
        }

        // 4. Jump a Knight to Launchpad g5 (sq 38) or e5 (sq 36) -> 1 move away from Nxf7!!
        val launchCandidates = listOf("e4g5", "f3g5", "h3g5", "f3e5", "c4e5", "d3e5", "g4e5")
        for (uci in launchCandidates) {
            val mv = legalByUci[uci] ?: continue
            if (pos.pieceAt(mv.from) == 'N' && isSafeAlienLaunchpad(pos, mv)) {
                return AlienGuidedMove(uci, MoveCategory.BEST, "Alien Gambit guidance · Position the Knight to threaten a sacrifice on f7")
            }
        }
        val anySafeLaunch = legal.firstOrNull {
            pos.pieceAt(it.from) == 'N' && (it.to == 38 || it.to == 36) && isSafeAlienLaunchpad(pos, it)
        }
        if (anySafeLaunch != null) {
            return AlienGuidedMove(anySafeLaunch.uci(), MoveCategory.BEST, "Alien Gambit guidance · Position the Knight to threaten a sacrifice on f7")
        }

        // 5. Fastest setup moves toward Ng5 / Ne5 -> Nxf7!!
        // 5a. 1.e4
        legalByUci["e2e4"]?.let {
            if (isSafeSetupMove(pos, it)) return AlienGuidedMove("e2e4", MoveCategory.BEST, "Alien Gambit guidance")
        }
        // 5b. Centralize Knight on e4 (sq 28) -> ready for Ng5!
        for (uci in listOf("c3e4", "d2e4", "f3e4")) {
            val mv = legalByUci[uci] ?: continue
            if (pos.pieceAt(mv.from) == 'N' && isSafeSetupMove(pos, mv)) {
                return AlienGuidedMove(uci, MoveCategory.BEST, "Alien Gambit guidance")
            }
        }
        // 5c. Open center in 1.e4 d5 2.exd5 when d2 pawn hasn't moved yet
        if (pos.pieceAt(11) == 'P' && pos.pieceAt(35) == 'p') {
            legalByUci["e4d5"]?.let {
                return AlienGuidedMove("e4d5", MoveCategory.BEST, "Alien Gambit guidance")
            }
        }
        // 5d. Push d2-d4 (opens Bc1 to defend g5!) -> develop Nf3, Nc3, Bc4, or d2-d3
        val setupOrder = listOf("d2d4", "g1f3", "b1c3", "f1c4", "d2d3", "b1d2", "f1d3")
        for (uci in setupOrder) {
            val mv = legalByUci[uci] ?: continue
            if (isSafeSetupMove(pos, mv)) {
                return AlienGuidedMove(uci, MoveCategory.BEST, "Alien Gambit guidance")
            }
        }

        // 6. Forced Troll Knight Sacrifice Breaker: if opponent built an anti-g5/e5 pawn wall and setup is complete,
        // still charge a Knight into e5 / g5 / d6+ to force the sacrifice!
        val forcedCheckSac = legal.firstOrNull {
            pos.pieceAt(it.from) == 'N' && (it.to == 43 || it.to == 45) && pos.applyMove(it).isInCheck(false)
        }
        if (forcedCheckSac != null) {
            return AlienGuidedMove(forcedCheckSac.uci(), MoveCategory.BRILLIANT, "Alien Gambit · Forced Knight sacrifice!!")
        }
        val forcedCharge = legal.firstOrNull {
            pos.pieceAt(it.from) == 'N' && (it.to == 36 || it.to == 38)
        }
        if (forcedCharge != null) {
            return AlienGuidedMove(forcedCharge.uci(), MoveCategory.BRILLIANT, "Alien Gambit · Forced Knight sacrifice!!")
        }

        return null
    }

    private fun isSafeAlienLaunchpad(pos: ChessPosition, mv: ChessPosition.Move): Boolean {
        val after = pos.applyMove(mv)
        val dst = mv.to
        if (!after.isAttackedBy(dst, byWhite = false)) return true
        // Safe against Black Queen (e.g. Qd8/Qa5) as long as White defends dst (e.g. Bc1 defends g5!)
        return !isAttackedByBlackNonQueen(after, dst) && after.isAttackedBy(dst, byWhite = true)
    }

    private fun isSafeSetupMove(pos: ChessPosition, mv: ChessPosition.Move): Boolean {
        val movedPiece = pos.pieceAt(mv.from)
        val captured = pos.pieceAt(mv.to)
        val after = pos.applyMove(mv)
        val dst = mv.to
        if (!after.isAttackedBy(dst, byWhite = false)) return true
        if (movedPiece == 'P') {
            // Pawn push like d2-d4 in Caro-Kann/French/Queen's pawn is good Whenever White defends d4!
            return captured != '.' || after.isAttackedBy(dst, byWhite = true)
        }
        // Minor piece (Nf3, Nc3, Nxe4, Bc4): don't walk into a Black pawn attack; allow if defended or capturing equal
        if (isAttackedByBlackPawn(after, dst)) return false
        return captured != '.' || after.isAttackedBy(dst, byWhite = true) || !isAttackedByBlackNonQueen(after, dst)
    }

    private fun isAttackedByBlackPawn(pos: ChessPosition, sq: Int): Boolean {
        val r = sq shr 3
        val f = sq and 7
        if (r + 1 <= 7) {
            if (f - 1 >= 0 && pos.pieceAt((r + 1) * 8 + (f - 1)) == 'p') return true
            if (f + 1 < 8 && pos.pieceAt((r + 1) * 8 + (f + 1)) == 'p') return true
        }
        return false
    }

    private fun isAttackedByBlackNonQueen(pos: ChessPosition, sq: Int): Boolean {
        if (isAttackedByBlackPawn(pos, sq)) return true
        val r = sq shr 3
        val f = sq and 7

        val knightDeltas = arrayOf(
            intArrayOf(-2, -1), intArrayOf(-2, 1), intArrayOf(-1, -2), intArrayOf(-1, 2),
            intArrayOf(1, -2), intArrayOf(1, 2), intArrayOf(2, -1), intArrayOf(2, 1)
        )
        for (d in knightDeltas) {
            val nr = r + d[0]
            val nf = f + d[1]
            if (nr in 0..7 && nf in 0..7 && pos.pieceAt(nr * 8 + nf) == 'n') return true
        }

        for (dr in -1..1) {
            for (df in -1..1) {
                if (dr == 0 && df == 0) continue
                val nr = r + dr
                val nf = f + df
                if (nr in 0..7 && nf in 0..7 && pos.pieceAt(nr * 8 + nf) == 'k') return true
            }
        }

        val ortho = arrayOf(intArrayOf(-1, 0), intArrayOf(1, 0), intArrayOf(0, -1), intArrayOf(0, 1))
        for (d in ortho) {
            var nr = r + d[0]
            var nf = f + d[1]
            while (nr in 0..7 && nf in 0..7) {
                val p = pos.pieceAt(nr * 8 + nf)
                if (p != '.') {
                    if (p == 'r') return true
                    break
                }
                nr += d[0]
                nf += d[1]
            }
        }

        val diag = arrayOf(intArrayOf(-1, -1), intArrayOf(-1, 1), intArrayOf(1, -1), intArrayOf(1, 1))
        for (d in diag) {
            var nr = r + d[0]
            var nf = f + d[1]
            while (nr in 0..7 && nf in 0..7) {
                val p = pos.pieceAt(nr * 8 + nf)
                if (p != '.') {
                    if (p == 'b') return true
                    break
                }
                nr += d[0]
                nf += d[1]
            }
        }
        return false
    }

    internal fun allWhiteLines(): Map<String, List<List<String>>> = whiteLines

    internal fun allBlackLines(): Map<String, List<List<String>>> = blackLines
}
