package com.duckchess.live.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads the official Stockfish.js 19.0.2 single-threaded Full engine.
 * Files are stored privately and are only exposed to the isolated local WebView worker.
 */
object StockfishEngineAssets {
    private const val RELEASE = "https://github.com/nmrugg/stockfish.js/releases/download/v19.0.2"
    private const val FULL_JS = "stockfish-19-single.js"
    private const val FULL_WASM = "stockfish-19-single.wasm"
    private const val FULL_WASM_BYTES = 99_169_054L
    private val mainHandler = Handler(Looper.getMainLooper())

    fun engineDirectory(context: Context): File =
        File(context.applicationContext.filesDir, "stockfish19").apply { mkdirs() }

    fun isFullInstalled(context: Context): Boolean {
        val dir = engineDirectory(context)
        return File(dir, FULL_JS).length() > 20_000L &&
            File(dir, FULL_WASM).length() == FULL_WASM_BYTES
    }

    fun downloadFull(
        context: Context,
        onProgress: (Long, Long) -> Unit,
        onComplete: (Boolean) -> Unit
    ) {
        Thread({
            var success = false
            try {
                val dir = engineDirectory(context)
                download("$RELEASE/$FULL_JS", File(dir, "$FULL_JS.part"), 28_260L, onProgress)
                download("$RELEASE/$FULL_WASM", File(dir, "$FULL_WASM.part"), FULL_WASM_BYTES, onProgress)
                val jsPart = File(dir, "$FULL_JS.part")
                val wasmPart = File(dir, "$FULL_WASM.part")
                check(jsPart.length() > 20_000L)
                check(wasmPart.length() == FULL_WASM_BYTES)
                File(dir, FULL_JS).delete()
                File(dir, FULL_WASM).delete()
                check(jsPart.renameTo(File(dir, FULL_JS)))
                check(wasmPart.renameTo(File(dir, FULL_WASM)))
                success = true
            } catch (_: Throwable) {
                File(engineDirectory(context), "$FULL_JS.part").delete()
                File(engineDirectory(context), "$FULL_WASM.part").delete()
            }
            val result = success
            mainHandler.post { onComplete(result) }
        }, "stockfish-full-download").apply { isDaemon = true }.start()
    }

    private fun download(url: String, target: File, expectedBytes: Long, onProgress: (Long, Long) -> Unit) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 120_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "duckchess-android")
        }
        try {
            connection.connect()
            check(connection.responseCode in 200..299)
            val total = connection.contentLengthLong.takeIf { it > 0L } ?: expectedBytes
            connection.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var received = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        check(received <= expectedBytes)
                        output.write(buffer, 0, count)
                        if ((received and ((1L shl 20) - 1L)) < buffer.size) {
                            mainHandler.post { onProgress(received, total) }
                        }
                    }
                    output.fd.sync()
                    check(received == expectedBytes)
                    mainHandler.post { onProgress(received, total) }
                }
            }
        } finally {
            connection.disconnect()
        }
    }
}
