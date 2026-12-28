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

    fun readLine(handle: Long, timeoutMs: Long): String? {
        if (!loaded || handle <= 0L) throw java.io.IOException("Native Stockfish transport unavailable")
        val result = runCatching { nativeReadLine(handle, timeoutMs.coerceIn(1L, 120_000L)) }
            .getOrElse { throw java.io.IOException("Native Stockfish read failed", it) }
        return when {
            result == null -> null
            result == EOF -> throw java.io.IOException("Native Stockfish output stream closed")
            result.startsWith(ERROR_PREFIX) -> throw java.io.IOException(result.removePrefix(ERROR_PREFIX))
            else -> result
        }
    }

    fun beginSearch(handle: Long): Boolean =
        loaded && handle > 0L && runCatching { nativeBeginSearch(handle) }.getOrDefault(false)

    fun endSearch(handle: Long) {
        if (loaded && handle > 0L) runCatching { nativeEndSearch(handle) }
    }

    fun search(
        handle: Long,
        positionCommand: String,
        movetimeMs: Long,
        multipv: Int,
        elo: Int?,
        continuous: Boolean,
        onInfo: java.util.function.Consumer<String>
    ): String {
        if (!loaded || handle <= 0L) throw java.io.IOException("Native Stockfish transport unavailable")
        val result = runCatching {
            nativeSearch(handle, positionCommand, movetimeMs, multipv, elo ?: -1, continuous, onInfo)
        }.getOrElse { throw java.io.IOException("Rust Stockfish search failed", it) }
            ?: throw java.io.IOException("Rust Stockfish search returned no result")
        if (result.startsWith(ERROR_PREFIX)) throw java.io.IOException(result.removePrefix(ERROR_PREFIX))
        return result
    }

    fun destroy(handle: Long) {
        if (loaded && handle > 0L) runCatching { nativeDestroy(handle) }
    }

    private const val EOF = "\u0000EOF"
    private const val ERROR_PREFIX = "\u0000ERROR:"
    @JvmStatic private external fun nativeStart(handle: Long, executablePath: String, threads: Int, hashMb: Int): String?
    @JvmStatic private external fun nativeIsAlive(handle: Long): Boolean
    @JvmStatic private external fun nativeWrite(handle: Long, command: String): Boolean
    @JvmStatic private external fun nativeReadLine(handle: Long, timeoutMs: Long): String?
    @JvmStatic private external fun nativeBeginSearch(handle: Long): Boolean
    @JvmStatic private external fun nativeEndSearch(handle: Long)
    @JvmStatic private external fun nativeSearch(
        handle: Long, positionCommand: String, movetimeMs: Long, multipv: Int,
        elo: Int, continuous: Boolean, onInfo: java.util.function.Consumer<String>
    ): String?
    @JvmStatic private external fun nativeDestroy(handle: Long)
}
