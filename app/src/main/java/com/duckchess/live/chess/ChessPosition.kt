package com.duckchess.live.chess

/** Immutable position facade. Chess rules and position operations live in rust/chess-core. */
class ChessPosition private constructor(
    private val rawBoard: CharArray,
    val whiteToMove: Boolean,
    val castlingMask: Int,
    val epSquare: Int,
    val halfmoveClock: Int,
    val fullmoveNumber: Int
) {
    val board: CharArray get() = rawBoard.copyOf()
    data class Move(val from:Int,val to:Int,val promotion:Char='\u0000') {
        fun uci():String = squareName(from)+squareName(to)+(if(promotion!='\u0000') promotion.toString() else "")
    }
    val whiteBitboard:Long; val blackBitboard:Long; val occupiedBitboard:Long
    val pawnsBitboard:Long; val knightsBitboard:Long; val bishopsBitboard:Long
    val rooksBitboard:Long; val queensBitboard:Long; val kingsBitboard:Long
    init {
        var w=0L;var b=0L;var p=0L;var n=0L;var bi=0L;var r=0L;var q=0L;var king=0L
        for(sq in 0 until 64){val ch=rawBoard[sq];if(ch=='.')continue;val bit=1L shl sq
            if(ch.isUpperCase())w=w or bit else b=b or bit
            when(ch.lowercaseChar()){'p'->p=p or bit;'n'->n=n or bit;'b'->bi=bi or bit;'r'->r=r or bit;'q'->q=q or bit;'k'->king=king or bit}
        }
        whiteBitboard=w;blackBitboard=b;occupiedBitboard=w or b;pawnsBitboard=p;knightsBitboard=n
        bishopsBitboard=bi;rooksBitboard=r;queensBitboard=q;kingsBitboard=king
    }
    fun copy()=create(rawBoard.copyOf(),whiteToMove,castlingMask,epSquare,halfmoveClock,fullmoveNumber)
    fun withTurn(white:Boolean)=if(white==whiteToMove)this else create(rawBoard.copyOf(),white,castlingMask,-1,halfmoveClock,fullmoveNumber)
    fun isPlausiblePieceCounts()=RustChessCore.isPlausiblePosition(rawBoard)?:unavailable()
    fun isPlausibleForLiveBootstrap()=RustChessCore.isPlausibleBootstrapPosition(rawBoard)?:unavailable()
    fun withInferredHomeCastlingRights():ChessPosition {val mask=RustChessCore.inferHomeCastlingMask(rawBoard)?:unavailable()
        return if(mask==castlingMask)this else create(rawBoard.copyOf(),whiteToMove,mask,epSquare,halfmoveClock,fullmoveNumber)}
    fun pieceAt(sq:Int)=rawBoard[sq]
    fun matchesMoveGeometry(from:Int,to:Int,movedPiece:Char=if(to in 0..63)rawBoard[to] else '.')=matchesMoveGeometry(movedPiece,from,to)
    fun matchesMoveGeometry(piece:Char,from:Int,to:Int)=Companion.matchesMoveGeometry(piece,from,to,rawBoard)
    fun boardFen()=toFen().substringBefore(' ')
    fun toFen()=RustChessCore.formatFen(rawBoard,whiteToMove,castlingMask,epSquare,halfmoveClock,fullmoveNumber)?:unavailable()
    fun posKey()=RustChessCore.positionKey(rawBoard,whiteToMove)?:unavailable()
    fun kingSquare(white:Boolean)=rawBoard.indexOf(if(white)'K' else 'k')
    fun isAttackedBy(sq:Int,byWhite:Boolean):Boolean {if(sq !in 0..63)return false
        val map=RustChessCore.attackMap(rawBoard,byWhite)?:unavailable();return map and (1L shl sq)!=0L}
    fun isInCheck(white:Boolean=whiteToMove):Boolean {val king=kingSquare(white);return king>=0&&isAttackedBy(king,!white)}
    fun isValid()=RustChessCore.isValidPosition(rawBoard,whiteToMove)?:unavailable()
    fun legalMoves():List<Move>{val data=RustChessCore.legalMoves(rawBoard,whiteToMove,castlingMask,epSquare)?:unavailable()
        require(data.size%3==0);return ArrayList<Move>(data.size/3).also{out->var i=0;while(i<data.size){out.add(Move(data[i],data[i+1],if(data[i+2]==0)'\u0000' else data[i+2].toChar()));i+=3}}}
    fun parseUciMove(uci:String):Move? {if(uci.length !in 4..5)return null;val from=parseSquare(uci.substring(0,2));val to=parseSquare(uci.substring(2,4))
        if(from<0||to<0)return null;val promo=if(uci.length==5)uci[4].lowercaseChar() else '\u0000';return legalMoves().firstOrNull{it==Move(from,to,promo)}}
    fun isLegal(move:Move)=legalMoves().contains(move)
    fun isCapture(move:Move)=rawBoard[move.to]!='.'||(rawBoard[move.from].lowercaseChar()=='p'&&move.to==epSquare)
    fun givesCheck(move:Move)=applyMoveUnchecked(move).isInCheck(!whiteToMove)
    fun isCheckmate()=isInCheck()&&legalMoves().isEmpty()
    fun isStalemate()=!isInCheck()&&legalMoves().isEmpty()
    fun isGameOver()=legalMoves().isEmpty()
    fun applyMove(move:Move)=applyMoveUnchecked(move)
    fun applyUci(uci:String)=parseUciMove(uci)?.let(::applyMoveUnchecked)
    fun applyMoveUnchecked(move:Move):ChessPosition {val data=RustChessCore.applyMove(rawBoard,whiteToMove,castlingMask,epSquare,halfmoveClock,fullmoveNumber,move.from,move.to,move.promotion)?:unavailable()
        return fromNative(data)}
    fun toSan(move:Move)=RustChessCore.sanForMove(toFen(),move.uci())?:unavailable()

    companion object {
        const val STARTING_FEN="rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        const val STARTING_BOARD_FEN="rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"
        const val CASTLE_WK=1;const val CASTLE_WQ=2;const val CASTLE_BK=4;const val CASTLE_BQ=8
        fun start()=fromFen(STARTING_FEN)?:unavailable()
        fun inferHomeCastlingMask(board:CharArray)=RustChessCore.inferHomeCastlingMask(board)?:unavailable()
        fun inferHomeCastlingFen(board:CharArray):String {val m=inferHomeCastlingMask(board);return buildString{
            if(m and 1!=0)append('K');if(m and 2!=0)append('Q');if(m and 4!=0)append('k');if(m and 8!=0)append('q');if(isEmpty())append('-')}}
        fun fromFen(fen:String)=RustChessCore.parseFen(fen)?.let(::fromNative)
        fun squareName(sq:Int):String {require(sq in 0..63);return ('a'+(sq and 7)).toString()+('1'+(sq shr 3))}
        fun parseSquare(name:String):Int {if(name.length!=2)return -1;val f=name[0]-'a';val r=name[1]-'1';return if(f in 0..7&&r in 0..7)r*8+f else -1}
        fun visualIndexToSquare(visIdx:Int,orientation:String):Int {require(visIdx in 0..63);val row=visIdx/8;val col=visIdx%8
            return if(orientation=="black")row*8+7-col else (7-row)*8+col}
        fun squareToVisualIndex(sq:Int,orientation:String):Int {require(sq in 0..63);val rank=sq shr 3;val file=sq and 7
            return if(orientation=="black")rank*8+7-file else (7-rank)*8+file}
        fun matchesMoveGeometry(from:Int,to:Int,movedPiece:Char,board:CharArray?=null)=matchesMoveGeometry(movedPiece,from,to,board)
        @JvmOverloads fun matchesMoveGeometry(piece:Char,from:Int,to:Int,board:CharArray?=null)=RustChessCore.matchesMoveGeometry(board,piece,from,to)?:unavailable()
        private fun fromNative(data:LongArray):ChessPosition {require(data.size==69);return ChessPosition(CharArray(64){data[it].toInt().toChar()},
            data[64]!=0L,data[65].toInt(),data[66].toInt(),data[67].toInt(),data[68].toInt())}
        private fun create(b:CharArray,w:Boolean,c:Int,e:Int,h:Int,f:Int)=ChessPosition(b,w,c,e,h,f)
    }
}
private fun unavailable():Nothing=error("Rust chess core unavailable; Kotlin chess-rule fallback is disabled.")
