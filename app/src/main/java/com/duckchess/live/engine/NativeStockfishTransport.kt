package com.duckchess.live.engine

import org.json.JSONObject

/** Rust-owned process and UCI stream transport for the native Stockfish backend. */
internal object NativeStockfishTransport {
    private val loaded = try {
        System.loadLibrary("duckchess_core")
        true
    } catch (_: UnsatisfiedLinkError) { false }
      catch (_: SecurityException) { false }

    fun start(handle: Long, executablePath: String, threads: Int, hashMb: Int): JSONObject {
        if (!loaded || handle <= 0L) throw java.io.IOException("Native Stockfish transport unavailable")
        val result = runCatching {
            nativeStart(handle, executablePath, threads, hashMb)
        }.getOrElse { throw java.io.IOException("Rust Stockfish startup failed", it) }
            ?: throw java.io.IOException("Rust Stockfish startup returned no result")
        if (result.startsWith(ERROR_PREFIX)) throw java.io.IOException(result.removePrefix(ERROR_PREFIX))
        return try { JSONObject(result) } catch (error: Exception) {
            throw java.io.IOException("Rust Stockfish startup returned invalid metadata", error)
        }
    }

    fun isAlive(handle: Long): Boolean =
        loaded && handle > 0L && runCatching { nativeIsAlive(handle) }.getOrDefault(false)

    fun write(handle: Long, command: String): Boolean =
        loaded && handle > 0L && runCatching { nativeWrite(handle, command) }.getOrDefault(false)

    fun search(
        handle: Long,
        positionCommand: String,
        fen: String,
        movetimeMs: Long,
        multipv: Int,
        elo: Int?,
        continuous: Boolean,
        streamUpdates: Boolean,
        onInfo: java.util.function.Consumer<String>
    ): String {
        if (!loaded || handle <= 0L) throw java.io.IOException("Native Stockfish transport unavailable")
        val result = runCatching {
            nativeSearch(handle, positionCommand, fen, movetimeMs, multipv, elo ?: -1, continuous, streamUpdates, onInfo)
        }.getOrElse { throw java.io.IOException("Rust Stockfish search failed", it) }
            ?: throw java.io.IOException("Rust Stockfish search returned no result")
        if (result.startsWith(ERROR_PREFIX)) throw java.io.IOException(result.removePrefix(ERROR_PREFIX))
        return result
    }

    fun destroy(handle: Long) {
        if (loaded && handle > 0L) runCatching { nativeDestroy(handle) }
    }

    private const val ERROR_PREFIX = "\u0000ERROR:"
    @JvmStatic private external fun nativeStart(handle: Long, executablePath: String, threads: Int, hashMb: Int): String?
    @JvmStatic private external fun nativeIsAlive(handle: Long): Boolean
    @JvmStatic private external fun nativeWrite(handle: Long, command: String): Boolean
    @JvmStatic private external fun nativeSearch(
        handle: Long, positionCommand: String, fen: String, movetimeMs: Long, multipv: Int,
        elo: Int, continuous: Boolean, streamUpdates: Boolean, onInfo: java.util.function.Consumer<String>
    ): String?
    @JvmStatic private external fun nativeDestroy(handle: Long)
}
