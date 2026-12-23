package com.duckchess.live.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Build
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile

/**
 * Manages Stockfish 19 Full WASM downloads and the stable native ARM64 executable
 * packaged in the APK. The native resolver also handles APKs where Android did not
 * expose the executable in ApplicationInfo.nativeLibraryDir.
 */
object StockfishEngineAssets {
    private const val RELEASE = "https://github.com/nmrugg/stockfish.js/releases/download/v19.0.2"
    private const val FULL_JS = "stockfish-19-single.js"
    private const val FULL_WASM = "stockfish-19-single.wasm"
    private const val FULL_WASM_BYTES = 99_169_054L
    private const val NATIVE_FILE = "libstockfish.so"
    private const val NATIVE_APK_ENTRY = "lib/arm64-v8a/libstockfish.so"
    private const val MIN_NATIVE_BYTES = 10_000_000L
    private const val MAX_NATIVE_BYTES = 256L * 1024L * 1024L
    private val mainHandler = Handler(Looper.getMainLooper())

    fun engineDirectory(context: Context): File =
        File(context.applicationContext.filesDir, "stockfish19").apply { mkdirs() }

    fun isFullInstalled(context: Context): Boolean {
        val dir = engineDirectory(context)
        return File(dir, FULL_JS).length() > 20_000L &&
            File(dir, FULL_WASM).length() == FULL_WASM_BYTES
    }

    /**
     * Checks the real packaged ARM64 executable, not just the device ABI.
     * This keeps the Engine panel from claiming Full is built in when the APK
     * was produced without the native Stockfish packaging task.
     */
    fun isNativeFullPackaged(context: Context): Boolean {
        if (!supportsNativeArm64()) return false
        val nativeDir = context.applicationInfo?.nativeLibraryDir
        if (!nativeDir.isNullOrBlank() && isValidNativeBinary(File(nativeDir, NATIVE_FILE))) {
            return true
        }
        return packagedApks(context).any { apk ->
            try {
                ZipFile(apk).use { zip ->
                    val entry = zip.getEntry(NATIVE_APK_ENTRY) ?: return@use false
                    if (entry.isDirectory || entry.size !in MIN_NATIVE_BYTES..MAX_NATIVE_BYTES) {
                        return@use false
                    }
                    zip.getInputStream(entry).use { isArm64Elf(it) }
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * Returns a runnable stable Full executable. Prefer Android's extracted native
     * library directory, then an already extracted private copy, and finally extract
     * the verified ARM64 ELF from the base/split APK into app-private storage.
     */
    fun resolveNativeFullBinary(context: Context): File? {
        if (!supportsNativeArm64()) return null
        val appContext = context.applicationContext
        val nativeDir = appContext.applicationInfo?.nativeLibraryDir
        if (!nativeDir.isNullOrBlank()) {
            val packaged = File(nativeDir, NATIVE_FILE)
            if (isValidNativeBinary(packaged)) return packaged
        }

        val destinationDir = File(appContext.filesDir, "stockfish19-native")
        val destination = File(destinationDir, NATIVE_FILE)
        if (isValidNativeBinary(destination)) {
            destination.setExecutable(true, false)
            return destination
        }

        if (!destinationDir.exists() && !destinationDir.mkdirs()) return null
        val partial = File(destinationDir, "$NATIVE_FILE.part")
        for (apk in packagedApks(appContext)) {
            try {
                val extracted = ZipFile(apk).use { zip ->
                    val entry = zip.getEntry(NATIVE_APK_ENTRY) ?: return@use false
                    if (entry.isDirectory || entry.size !in MIN_NATIVE_BYTES..MAX_NATIVE_BYTES) {
                        return@use false
                    }
                    partial.delete()
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(partial).use { output ->
                            val buffer = ByteArray(128 * 1024)
                            var copied = 0L
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                copied += count
                                check(copied <= MAX_NATIVE_BYTES) { "Bundled Stockfish executable exceeded its size limit." }
                                output.write(buffer, 0, count)
                            }
                            output.fd.sync()
                            check(copied == entry.size) { "Bundled Stockfish executable was truncated." }
                        }
                    }
                    check(isValidNativeBinary(partial)) { "Bundled Stockfish executable is not an ARM64 ELF binary." }
                    true
                }
                if (extracted) {
                    check(partial.setReadable(true, false))
                    check(partial.setExecutable(true, false))
                    check(partial.setWritable(false, false))
                    destination.delete()
                    check(partial.renameTo(destination))
                    if (isValidNativeBinary(destination)) return destination
                }
            } catch (_: Exception) {
                partial.delete()
            }
        }
        partial.delete()
        return null
    }

    private fun supportsNativeArm64(): Boolean =
        Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }

    private fun packagedApks(context: Context): List<File> {
        val info = context.applicationInfo ?: return emptyList()
        val result = ArrayList<File>(1 + (info.splitSourceDirs?.size ?: 0))
        if (!info.sourceDir.isNullOrBlank()) result.add(File(info.sourceDir))
        info.splitSourceDirs?.forEach { path ->
            if (!path.isNullOrBlank()) result.add(File(path))
        }
        return result.filter { it.isFile }
    }

    private fun isValidNativeBinary(file: File): Boolean {
        if (!file.isFile || file.length() !in MIN_NATIVE_BYTES..MAX_NATIVE_BYTES) return false
        return try {
            FileInputStream(file).use { isArm64Elf(it) }
        } catch (_: Exception) {
            false
        }
    }

    private fun isArm64Elf(input: InputStream): Boolean {
        val header = ByteArray(20)
        var offset = 0
        while (offset < header.size) {
            val count = input.read(header, offset, header.size - offset)
            if (count < 0) return false
            offset += count
        }
        return isArm64ElfHeader(header)
    }

    internal fun isArm64ElfHeader(header: ByteArray): Boolean {
        if (header.size < 20) return false
        val isElf64LittleEndian =
            header[0] == 0x7f.toByte() &&
            header[1] == 'E'.code.toByte() &&
            header[2] == 'L'.code.toByte() &&
            header[3] == 'F'.code.toByte() &&
            header[4] == 2.toByte() &&
            header[5] == 1.toByte()
        val machine = (header[18].toInt() and 0xff) or
            ((header[19].toInt() and 0xff) shl 8)
        return isElf64LittleEndian && machine == 183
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
