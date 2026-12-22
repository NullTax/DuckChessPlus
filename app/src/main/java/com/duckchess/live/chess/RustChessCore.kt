package com.duckchess.live.chess

/**
 * Rust-backed move-geometry verifier. Kotlin retains a fallback for unsupported devices
 * and JVM unit tests where the Android native library is not loaded.
 */
internal object RustChessCore {
    private val available: Boolean = try {
        System.loadLibrary("duckchess_core")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: SecurityException) {
        false
    }

    fun matchesMoveGeometry(board: CharArray?, piece: Char, from: Int, to: Int): Boolean? {
        if (!available) return null
        val cells = board ?: CharArray(64) { '.' }
        if (cells.size != 64) return null
        return try {
            nativeMatchesMoveGeometry(cells.concatToString(), piece, from, to)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun isPlausiblePosition(board: CharArray): Boolean? {
        if (!available || board.size != 64) return null
        return try {
            nativeIsPlausiblePosition(board.concatToString())
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun attackMap(board: CharArray, byWhite: Boolean): Long? {
        if (!available || board.size != 64) return null
        return try {
            nativeAttackMap(board.concatToString(), byWhite)
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    @JvmStatic
    private external fun nativeIsPlausiblePosition(board: String): Boolean

    @JvmStatic
    private external fun nativeMatchesMoveGeometry(board: String, piece: Char, from: Int, to: Int): Boolean

    @JvmStatic
    private external fun nativeAttackMap(board: String, byWhite: Boolean): Long
}
