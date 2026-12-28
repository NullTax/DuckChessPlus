package com.duckchess.live.engine

/** Rust-owned process and UCI stream transport for the native Stockfish backend. */
internal object NativeStockfishTransport {
    private val loaded = try {
        System.loadLibrary("duckchess_core")
        true
    } catch (_: UnsatisfiedLinkError) { false }
      catch (_: SecurityException) { false }

    fun start(handle: Long, executablePath: String): Boolean =
        loaded && handle > 0L && runCatching { nativeStart(handle, executablePath) }.getOrDefault(false)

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

    fun destroy(handle: Long) {
        if (loaded && handle > 0L) runCatching { nativeDestroy(handle) }
    }

    private const val EOF = "\u0000EOF"
    private const val ERROR_PREFIX = "\u0000ERROR:"
    @JvmStatic private external fun nativeStart(handle: Long, executablePath: String): Boolean
    @JvmStatic private external fun nativeIsAlive(handle: Long): Boolean
    @JvmStatic private external fun nativeWrite(handle: Long, command: String): Boolean
    @JvmStatic private external fun nativeReadLine(handle: Long, timeoutMs: Long): String?
    @JvmStatic private external fun nativeDestroy(handle: Long)
}
