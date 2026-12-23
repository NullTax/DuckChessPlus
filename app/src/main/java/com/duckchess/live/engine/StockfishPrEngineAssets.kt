package com.duckchess.live.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Optional, SHA-256-pinned ARM64 Stockfish development build.
 * The archive is verified before extracting one known executable into app-private storage.
 */
object StockfishPrEngineAssets {
    private const val ARCHIVE_URL =
        "https://github.com/official-stockfish/Stockfish/releases/download/stockfish-dev-20261221-358d1948/stockfish-android-arm64-universal.tar.gz"
    private const val ARCHIVE_SHA256 =
        "52e7c12247248d16dabeca42c41a7f91b7d6278d774b45632c8a87bc4aebc8cc"
    private const val EXECUTABLE_MEMBER = "stockfish/stockfish-android-arm64-universal"
    private const val MIN_EXECUTABLE_BYTES = 10_000_000L
    private const val MAX_ARCHIVE_BYTES = 256L * 1024L * 1024L
    private const val BLOCK_BYTES = 512

    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloading = AtomicBoolean(false)

    fun nativeBinary(context: Context): File =
        File(File(context.applicationContext.filesDir, "stockfish-pr"), "libstockfish.so")

    fun isInstalled(context: Context): Boolean {
        val binary = nativeBinary(context)
        if (!binary.isFile || binary.length() < MIN_EXECUTABLE_BYTES) return false
        return isArm64Elf(binary)
    }

    fun download(
        context: Context,
        onProgress: (Long, Long) -> Unit,
        onComplete: (Boolean) -> Unit
    ) {
        if (!downloading.compareAndSet(false, true)) {
            mainHandler.post { onComplete(false) }
            return
        }
        val appContext = context.applicationContext
        Thread({
            var success = false
            val directory = File(appContext.filesDir, "stockfish-pr")
            val archive = File(directory, "stockfish-pr.tar.gz.part")
            val finalArchive = File(directory, "stockfish-pr.tar.gz")
            val extractedPart = File(directory, "libstockfish.so.part")
            try {
                directory.mkdirs()
                archive.delete()
                downloadArchive(archive, onProgress)
                check(sha256(archive) == ARCHIVE_SHA256) {
                    "The official Stockfish PR archive checksum did not match."
                }
                if (!archive.renameTo(finalArchive)) {
                    throw IllegalStateException("Could not finalize the verified engine archive.")
                }
                extractExecutable(finalArchive, extractedPart)
                check(extractedPart.length() >= MIN_EXECUTABLE_BYTES)
                check(isArm64Elf(extractedPart))
                check(extractedPart.setReadable(true, false))
                check(extractedPart.setExecutable(true, false))
                check(extractedPart.setWritable(false, false))
                val destination = nativeBinary(appContext)
                destination.delete()
                check(extractedPart.renameTo(destination))
                check(destination.setExecutable(true, false))
                check(isInstalled(appContext))
                success = true
            } catch (_: Exception) {
                extractedPart.delete()
                archive.delete()
                nativeBinary(appContext).takeIf { !isInstalled(appContext) }?.delete()
            } finally {
                finalArchive.delete()
                downloading.set(false)
            }
            val result = success
            mainHandler.post { onComplete(result) }
        }, "stockfish-pr-download").apply { isDaemon = true }.start()
    }

    private fun downloadArchive(target: File, onProgress: (Long, Long) -> Unit) {
        val connection = (URL(ARCHIVE_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 180_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "DuckChessPlus-Android")
        }
        try {
            connection.connect()
            check(connection.responseCode in 200..299)
            val total = connection.contentLengthLong.takeIf { it > 0L } ?: -1L
            connection.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var received = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        check(received <= MAX_ARCHIVE_BYTES) { "Engine archive exceeded the size limit." }
                        output.write(buffer, 0, count)
                        if (total > 0L && (received and 0xFFFFFL) < buffer.size) {
                            mainHandler.post { onProgress(received, total) }
                        }
                    }
                    output.fd.sync()
                    check(received > 0L && (total <= 0L || received == total))
                    mainHandler.post { onProgress(received, total.takeIf { it > 0L } ?: received) }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun extractExecutable(archive: File, outputFile: File) {
        var found = false
        GZIPInputStream(BufferedInputStream(FileInputStream(archive)), 64 * 1024).use { input ->
            while (true) {
                val header = ByteArray(BLOCK_BYTES)
                val first = input.read()
                if (first < 0) break
                header[0] = first.toByte()
                readFully(input, header, 1, BLOCK_BYTES - 1)
                if (header.all { it == 0.toByte() }) break

                val name = tarString(header, 0, 100)
                val prefix = tarString(header, 345, 155)
                val member = if (prefix.isEmpty()) name else "$prefix/$name"
                val size = parseTarSize(header, 124, 12)
                check(size >= 0L && size <= MAX_ARCHIVE_BYTES)
                val type = header[156].toInt().toChar()
                val isRegularFile = type == '0' || type == '\u0000'
                if (isRegularFile && (member == EXECUTABLE_MEMBER || member.endsWith("/$EXECUTABLE_MEMBER"))) {
                    check(!found) { "Archive contains duplicate engine executable entries." }
                    check(size >= MIN_EXECUTABLE_BYTES)
                    outputFile.delete()
                    FileOutputStream(outputFile).use { output ->
                        copyExactly(input, output, size)
                        output.fd.sync()
                    }
                    skipFully(input, (BLOCK_BYTES - (size % BLOCK_BYTES)) % BLOCK_BYTES)
                    found = true
                    break
                } else {
                    skipFully(input, size + (BLOCK_BYTES - (size % BLOCK_BYTES)) % BLOCK_BYTES)
                }
            }
        }
        check(found) { "The expected ARM64 executable was not found in the archive." }
    }

    private fun tarString(bytes: ByteArray, offset: Int, length: Int): String {
        return String(bytes, offset, length, Charsets.UTF_8).trimEnd('\u0000', ' ')
    }

    private fun parseTarSize(bytes: ByteArray, offset: Int, length: Int): Long {
        val raw = String(bytes, offset, length, Charsets.US_ASCII)
            .trim('\u0000', ' ', '\n', '\r', '\t')
        if (raw.isEmpty()) return 0L
        return raw.toLongOrNull(8) ?: throw IllegalStateException("Invalid tar member size.")
    }

    private fun readFully(input: java.io.InputStream, buffer: ByteArray, offset: Int, length: Int) {
        var position = offset
        val end = offset + length
        while (position < end) {
            val count = input.read(buffer, position, end - position)
            if (count < 0) throw IllegalStateException("Truncated engine archive.")
            position += count
        }
    }

    private fun copyExactly(input: java.io.InputStream, output: java.io.OutputStream, bytes: Long) {
        val buffer = ByteArray(64 * 1024)
        var remaining = bytes
        while (remaining > 0L) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw IllegalStateException("Truncated Stockfish executable.")
            output.write(buffer, 0, count)
            remaining -= count.toLong()
        }
    }

    private fun skipFully(input: java.io.InputStream, bytes: Long) {
        var remaining = bytes
        val buffer = ByteArray(32 * 1024)
        while (remaining > 0L) {
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count < 0) throw IllegalStateException("Truncated tar archive.")
            remaining -= count.toLong()
        }
    }

    private fun isArm64Elf(file: File): Boolean {
        return try {
            FileInputStream(file).use { input ->
                val header = ByteArray(20)
                var offset = 0
                var complete = true
                while (offset < header.size) {
                    val count = input.read(header, offset, header.size - offset)
                    if (count < 0) {
                        complete = false
                        break
                    }
                    offset += count
                }
                val isElf = complete &&
                    header[0] == 0x7f.toByte() &&
                    header[1] == 'E'.code.toByte() &&
                    header[2] == 'L'.code.toByte() &&
                    header[3] == 'F'.code.toByte()
                val machine = (header[18].toInt() and 0xff) or ((header[19].toInt() and 0xff) shl 8)
                isElf && machine == 183
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }
}
