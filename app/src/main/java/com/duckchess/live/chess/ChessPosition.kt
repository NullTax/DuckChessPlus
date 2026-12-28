package com.duckchess.live.chess

/**
 * Immutable Android-facing position snapshot. All chess rules and board calculations
 * are performed by rust/chess-core; this class only transports native results to callers.
 */
class ChessPosition private constructor(
    private val rawBoard: CharArray,
    val whiteToMove: Boolean,
    val castlingMask: Int,
    val epSquare: Int,
    val halfmoveClock: Int,
    val fullmoveNumber: Int
) {
    val board: CharArray get() = rawBoard.copyOf()

    data class Move(val from: Int, val to: Int, val promotion: Char = '\u0000') {
        fun uci(): String = squareName(from) + squareName(to) +
            if (promotion != '\u0000') promotion.toString() else ""
    }

    private val analysis: RustPositionAnalysis by lazy(LazyThreadSafetyMode.PUBLICATION) {
        RustChessCore.analyzePosition(rawBoard) ?: rustUnavailable()
    }

    val whiteBitboard: Long get() = analysis.whiteBitboard
    val blackBitboard: Long get() = analysis.blackBitboard
    val occupiedBitboard: Long get() = analysis.occupiedBitboard
    val pawnsBitboard: Long get() = analysis.pawnsBitboard
    val knightsBitboard: Long get() = analysis.knightsBitboard
    val bishopsBitboard: Long get() = analysis.bishopsBitboard
    val rooksBitboard: Long get() = analysis.rooksBitboard
    val queensBitboard: Long get() = analysis.queensBitboard
    val kingsBitboard: Long get() = analysis.kingsBitboard

    fun copy() = create(rawBoard.copyOf(), whiteToMove, castlingMask, epSquare, halfmoveClock, fullmoveNumber)

    fun withTurn(newWhiteToMove: Boolean) =
        if (newWhiteToMove == whiteToMove) this
        else create(rawBoard.copyOf(), newWhiteToMove, castlingMask, -1, halfmoveClock, fullmoveNumber)

    fun isPlausiblePieceCounts(): Boolean = analysis.plausible

    fun isPlausibleForLiveBootstrap(): Boolean =
        RustChessCore.isPlausibleBootstrapPosition(rawBoard) ?: rustUnavailable()

    fun withInferredHomeCastlingRights(): ChessPosition {
        val inferred = castlingMask or (RustChessCore.inferHomeCastlingMask(rawBoard) ?: rustUnavailable())
        return if (inferred == castlingMask) this
        else create(rawBoard.copyOf(), whiteToMove, inferred, epSquare, halfmoveClock, fullmoveNumber)
    }

    fun pieceAt(sq: Int): Char = rawBoard[sq]

    fun matchesMoveGeometry(from: Int, to: Int, movedPiece: Char = if (to in 0..63) rawBoard[to] else '.') =
        matchesMoveGeometry(movedPiece, from, to)

    fun matchesMoveGeometry(piece: Char, from: Int, to: Int) =
        RustChessCore.matchesMoveGeometry(rawBoard, piece, from, to) ?: rustUnavailable()

    fun boardFen() = toFen().substringBefore(' ')

    fun toFen() = RustChessCore.formatFen(
        rawBoard, whiteToMove, castlingMask, epSquare, halfmoveClock, fullmoveNumber
    ) ?: rustUnavailable()

    fun posKey() = RustChessCore.positionKey(rawBoard, whiteToMove) ?: rustUnavailable()

    fun kingSquare(white: Boolean) =
        if (white) analysis.whiteKingSquare else analysis.blackKingSquare

    fun isAttackedBy(sq: Int, byWhite: Boolean): Boolean =
        sq in 0..63 && ((if (byWhite) analysis.whiteAttacks else analysis.blackAttacks) and (1L shl sq)) != 0L

    fun isInCheck(white: Boolean = whiteToMove): Boolean {
        val king = kingSquare(white)
        return king >= 0 && isAttackedBy(king, !white)
    }

    fun isValid() = RustChessCore.isValidPosition(rawBoard, whiteToMove) ?: rustUnavailable()

    fun legalMoves(): List<Move> {
        val encoded = RustChessCore.legalMoves(rawBoard, whiteToMove, castlingMask, epSquare) ?: rustUnavailable()
        require(encoded.size % 3 == 0) { "Rust returned malformed legal-move data." }
        return ArrayList<Move>(encoded.size / 3).also { out ->
            var i = 0
            while (i < encoded.size) {
                out.add(Move(encoded[i], encoded[i + 1],
                    if (encoded[i + 2] == 0) '\u0000' else encoded[i + 2].toChar()))
                i += 3
            }
        }
    }

    fun parseUciMove(uci: String): Move? {
        if (uci.length !in 4..5) return null
        val from = parseSquare(uci.substring(0, 2))
        val to = parseSquare(uci.substring(2, 4))
        if (from < 0 || to < 0) return null
        val promotion = if (uci.length == 5) uci[4].lowercaseChar() else '\u0000'
        val candidate = Move(from, to, promotion)
        return legalMoves().firstOrNull { it == candidate }
    }

    fun isLegal(move: Move) = legalMoves().contains(move)

    private fun status(move: Move? = null) = RustChessCore.positionStatus(
        rawBoard, whiteToMove, castlingMask, epSquare,
        move?.from ?: -1, move?.to ?: -1, move?.promotion ?: '\u0000'
    ) ?: rustUnavailable()

    fun isCapture(move: Move) = status(move)[4] != 0
    fun givesCheck(move: Move) = status(move)[5] != 0
    fun isCheckmate() = status()[1] != 0
    fun isStalemate() = status()[2] != 0
    fun isGameOver() = status()[3] != 0

    fun applyMove(move: Move) = applyMoveUnchecked(move)

    fun applyUci(uci: String) = parseUciMove(uci)?.let(::applyMoveUnchecked)

    fun applyMoveUnchecked(move: Move): ChessPosition {
        val state = RustChessCore.applyMove(
            rawBoard, whiteToMove, castlingMask, epSquare, halfmoveClock, fullmoveNumber,
            move.from, move.to, move.promotion
        ) ?: rustUnavailable()
        return fromNative(state)
    }

    fun toSan(move: Move) = RustChessCore.sanForMove(toFen(), move.uci()) ?: rustUnavailable()

    companion object {
        const val STARTING_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        const val STARTING_BOARD_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"
        const val CASTLE_WK = 1
        const val CASTLE_WQ = 2
        const val CASTLE_BK = 4
        const val CASTLE_BQ = 8

        fun start() = fromFen(STARTING_FEN) ?: rustUnavailable()

        fun inferHomeCastlingMask(board: CharArray) =
            RustChessCore.inferHomeCastlingMask(board) ?: rustUnavailable()

        fun inferHomeCastlingFen(board: CharArray): String {
            val mask = inferHomeCastlingMask(board)
            return buildString {
                if ((mask and CASTLE_WK) != 0) append('K')
                if ((mask and CASTLE_WQ) != 0) append('Q')
                if ((mask and CASTLE_BK) != 0) append('k')
                if ((mask and CASTLE_BQ) != 0) append('q')
                if (isEmpty()) append('-')
            }
        }

        fun fromFen(fen: String) = RustChessCore.parseFen(fen)?.let(::fromNative)

        fun squareName(sq: Int): String {
            require(sq in 0..63)
            return ('a' + (sq and 7)).toString() + ('1' + (sq shr 3)).toString()
        }

        fun parseSquare(name: String): Int {
            if (name.length != 2) return -1
            val file = name[0] - 'a'
            val rank = name[1] - '1'
            return if (file in 0..7 && rank in 0..7) rank * 8 + file else -1
        }

        fun visualIndexToSquare(visIdx: Int, orientation: String): Int {
            require(visIdx in 0..63)
            val row = visIdx / 8
            val col = visIdx % 8
            return if (orientation == "black") row * 8 + (7 - col) else (7 - row) * 8 + col
        }

        fun squareToVisualIndex(sq: Int, orientation: String): Int {
            require(sq in 0..63)
            val rank = sq shr 3
            val file = sq and 7
            return if (orientation == "black") rank * 8 + (7 - file) else (7 - rank) * 8 + file
        }

        fun matchesMoveGeometry(from: Int, to: Int, movedPiece: Char, board: CharArray? = null) =
            matchesMoveGeometry(movedPiece, from, to, board)

        @JvmOverloads
        fun matchesMoveGeometry(piece: Char, from: Int, to: Int, board: CharArray? = null) =
            RustChessCore.matchesMoveGeometry(board, piece, from, to) ?: rustUnavailable()

        private fun fromNative(data: LongArray): ChessPosition {
            require(data.size == 69) { "Rust returned malformed position state." }
            return create(
                CharArray(64) { data[it].toInt().toChar() },
                data[64] != 0L, data[65].toInt(), data[66].toInt(),
                data[67].toInt(), data[68].toInt()
            )
        }

        private fun create(board: CharArray, white: Boolean, castle: Int, ep: Int, half: Int, full: Int) =
            ChessPosition(board, white, castle, ep, half, full)
    }
}

private fun rustUnavailable(): Nothing =
    error("Rust chess core unavailable; Kotlin chess-rule fallback is disabled.")
