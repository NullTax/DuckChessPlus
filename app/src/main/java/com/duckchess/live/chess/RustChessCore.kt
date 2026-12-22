package com.duckchess.live.chess

/**
 * Rust-backed move-geometry verifier. Kotlin retains a fallback for unsupported devices
 * and JVM unit tests where the Android native library is not loaded.
 */
internal data class RustPositionAnalysis(
    val whiteAttacks: Long,
    val blackAttacks: Long,
    val plausible: Boolean
)

internal object RustChessCore {
    private val available: Boolean = try {
        System.loadLibrary("duckchess_core")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    fun locateBoard(argb: IntArray, width: Int, height: Int): IntArray? {
        if (!available || width < 160 || height < 160 || argb.size < width * height) return null
        return try {
            nativeLocateBoard(argb, width, height)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun isCenterModalOccluded(argb: IntArray, width: Int, height: Int, left: Int, top: Int, size: Int): Boolean? {
        if (!available || width < 160 || height < 160 || left < 0 || top < 0 || size < 120) return null
        if (left.toLong() + size > width || top.toLong() + size > height || argb.size.toLong() < width.toLong() * height) return null
        return try {
            nativeIsCenterModalOccluded(argb, width, height, left, top, size)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun verifyCachedRegion(argb: IntArray, width: Int, height: Int, left: Int, top: Int, size: Int): Boolean? {
        if (!available || width < 160 || height < 160 || left < 0 || top < 0 || size < 120) return null
        if (left.toLong() + size > width || top.toLong() + size > height || argb.size.toLong() < width.toLong() * height) return null
        return try {
            nativeVerifyCachedRegion(argb, width, height, left, top, size)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun applyMove(
        board: CharArray,
        whiteToMove: Boolean,
        castlingMask: Int,
        epSquare: Int,
        halfmoveClock: Int,
        fullmoveNumber: Int,
        from: Int,
        to: Int,
        promotion: Char
    ): LongArray? {
        if (!available || board.size != 64) return null
        return try {
            nativeApplyMove(board.concatToString(), whiteToMove, castlingMask, epSquare,
                halfmoveClock, fullmoveNumber, from, to, promotion)
                .takeIf { it.size == 69 }
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun legalMoves(board: CharArray, whiteToMove: Boolean, castlingMask: Int, epSquare: Int): IntArray? {
        if (!available || board.size != 64) return null
        return try {
            nativeLegalMoves(board.concatToString(), whiteToMove, castlingMask, epSquare)
                .takeIf { it.size % 3 == 0 }
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun matchesMoveGeometry(board: CharArray?, piece: Char, from: Int, to: Int): Boolean? {
        if (!available) return null
        val cells = board ?: CharArray(64) { '.' }
        if (cells.size != 64) return null
        return try {
            nativeMatchesMoveGeometry(cells.concatToString(), piece, from, to)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun isPlausiblePosition(board: CharArray): Boolean? {
        if (!available || board.size != 64) return null
        return try {
            nativeIsPlausiblePosition(board.concatToString())
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun attackMap(board: CharArray, byWhite: Boolean): Long? {
        val analysis = analyzePosition(board) ?: return null
        return if (byWhite) analysis.whiteAttacks else analysis.blackAttacks
    }

    fun analyzePosition(board: CharArray): RustPositionAnalysis? {
        if (!available || board.size != 64) return null
        return try {
            val result = nativeAnalyzePosition(board.concatToString())
            if (result.size < 3) null else RustPositionAnalysis(
                whiteAttacks = result[0],
                blackAttacks = result[1],
                plausible = result[2] != 0L
            )
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun rgbToLabBatch(argb: IntArray): FloatArray? {
        if (!available || argb.isEmpty()) return null
        return try {
            nativeRgbToLabBatch(argb).takeIf { it.size == argb.size * 3 }
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun repairMaterialOverflow(board: CharArray, costs: FloatArray): CharArray? {
        if (!available || board.size != 64 || costs.size != 64 * 13) return null
        return try {
            nativeRepairMaterialOverflow(board.concatToString(), costs)
                .takeIf { it.length == 64 }
                ?.toCharArray()
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    @JvmStatic
    private external fun nativeApplyMove(
        board: String, whiteToMove: Boolean, castlingMask: Int, epSquare: Int,
        halfmoveClock: Int, fullmoveNumber: Int, from: Int, to: Int, promotion: Char
    ): LongArray

    @JvmStatic
    private external fun nativeLegalMoves(board: String, whiteToMove: Boolean, castlingMask: Int, epSquare: Int): IntArray

    @JvmStatic
    private external fun nativeIsCenterModalOccluded(argb: IntArray, width: Int, height: Int, left: Int, top: Int, size: Int): Boolean

    @JvmStatic
    private external fun nativeVerifyCachedRegion(argb: IntArray, width: Int, height: Int, left: Int, top: Int, size: Int): Boolean

    @JvmStatic
    private external fun nativeLocateBoard(argb: IntArray, width: Int, height: Int): IntArray

    @JvmStatic
    private external fun nativeRgbToLabBatch(argb: IntArray): FloatArray

    @JvmStatic
    private external fun nativeAnalyzePosition(board: String): LongArray

    @JvmStatic
    private external fun nativeRepairMaterialOverflow(board: String, costs: FloatArray): String

    @JvmStatic
    private external fun nativeIsPlausiblePosition(board: String): Boolean

    @JvmStatic
    private external fun nativeMatchesMoveGeometry(board: String, piece: Char, from: Int, to: Int): Boolean

    @JvmStatic
    private external fun nativeAttackMap(board: String, byWhite: Boolean): Long
}
