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
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * Manages Stockfish 19 Full WASM downloads and the stable native ARM64 executable
 * packaged in the APK. Package inspection diagnoses a missing extraction; ProcessBuilder
 * only receives the Android-managed nativeLibraryDir executable.
 */
object StockfishEngineAssets {
    private const val RELEASE = "https://github.com/nmrugg/stockfish.js/releases/download/v19.0.2"
    private const val FULL_JS = "stockfish-19-single.js"
    private const val FULL_WASM = "stockfish-19-single.wasm"
    private const val FULL_WASM_BYTES = 99_169_054L
    private const val FULL_JS_SHA256 = "e0e7d840d43fdd3070ff90390573dc75f89ff36798ac94b9daf1e5a83343fd08"
    private const val FULL_WASM_SHA256 = "991bede2f253ebb08ff01fcc48270f4b9c8e66b12d5bd5f8d6f52eb3e3b3a740"
    private const val NATIVE_FILE = "libstockfish.so"
    private const val NATIVE_APK_ENTRY = "lib/arm64-v8a/libstockfish.so"
    private const val MIN_NATIVE_BYTES = 10_000_000L
    private const val MAX_NATIVE_BYTES = 256L * 1024L * 1024L
    private val mainHandler = Handler(Looper.getMainLooper())

    fun engineDirectory(context: Context): File =
        File(context.applicationContext.filesDir, "stockfish19").apply { mkdirs() }

    fun isFullInstalled(context: Context): Boolean {
        val dir = engineDirectory(context)
        return File(dir, FULL_JS).length() == 28_260L &&
            File(dir, FULL_WASM).length() == FULL_WASM_BYTES
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val hex = "0123456789abcdef"
        return buildString(64) {
            digest.digest().forEach { byte ->
                val value = byte.toInt() and 0xff
                append(hex[value ushr 4])
                append(hex[value and 0x0f])
            }
        }
    }

    /** Installs the pinned Stockfish 19 Full and Lite weights into Chess+/NNUE. */
    fun installBuiltinNnueAssets(context: Context, directory: File): List<String> {
        check(directory.isDirectory || directory.mkdirs()) { "NNUE directory is unavailable" }
        val networks = listOf(
            Triple("builtin-stockfish19-full-1a298aa575a0.nnue", 98_511_183L,
                "1a298aa575a085434d29027978dc36867fe9c5bcea9376654b7a8eba1e52dfc2"),
            Triple("builtin-stockfish19-lite-61e7af4bb97d.nnue", 1_166_381L,
                "61e7af4bb97d51eeeb25d322916f86513b5cd3a827ce189c98c6e31946f99e5b")
        )
        val installed = ArrayList<String>(networks.size)
        networks.forEach { (name, expectedBytes, expectedHash) ->
            val target = File(directory, name)
            if (target.isFile && target.length() == expectedBytes && sha256(target) == expectedHash) return@forEach
            val part = File(directory, "$name.part")
            if (part.exists()) check(part.delete()) { "Could not clear stale NNUE temporary file" }
            try {
                context.applicationContext.assets.open("NNUE/$name").use { input ->
                    FileOutputStream(part).use { output -> input.copyTo(output, 1024 * 1024); output.fd.sync() }
                }
                check(part.length() == expectedBytes && sha256(part) == expectedHash) {
                    "Bundled Stockfish 19 NNUE failed size/SHA-256 verification: $name"
                }
                if (target.exists()) {
                    val backup = File(directory, "$name.invalid-${System.currentTimeMillis()}")
                    check(target.renameTo(backup)) { "Could not preserve existing NNUE file: $name" }
                }
                check(part.renameTo(target)) { "Could not install verified NNUE file: $name" }
                installed.add(name)
            } catch (error: Exception) {
                part.delete()
                throw error
            }
        }
        return installed
    }

    /**
     * Checks the real packaged ARM64 executable, not just the device ABI.
     * This keeps the Engine panel from claiming Full is built in when the APK
     * was produced without the native Stockfish packaging task.
     */
    fun isNativeFullPackaged(context: Context): Boolean {
        if (!supportsNativeArm64()) return false
        if (isNativeFullRunnable(context)) return true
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
     * ProcessBuilder must launch from Android's extracted native-library directory.
     * Android 10+ blocks executing app-written binaries from writable app-private storage,
     * so we never copy this executable into filesDir or codeCacheDir.
     */
    fun isNativeFullRunnable(context: Context): Boolean {
        if (!supportsNativeArm64()) return false
        val nativeDir = context.applicationInfo?.nativeLibraryDir ?: return false
        val binary = File(nativeDir, NATIVE_FILE)
        return isValidNativeBinary(binary) && binary.canExecute()
    }

    fun resolveNativeFullBinary(context: Context): File? {
        if (!supportsNativeArm64()) return null
        val nativeDir = context.applicationInfo?.nativeLibraryDir ?: return null
        val binary = File(nativeDir, NATIVE_FILE)
        return binary.takeIf { isValidNativeBinary(it) && it.canExecute() }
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
                check(jsPart.length() == 28_260L)
                check(wasmPart.length() == FULL_WASM_BYTES)
                check(sha256(jsPart) == FULL_JS_SHA256)
                check(sha256(wasmPart) == FULL_WASM_SHA256)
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
