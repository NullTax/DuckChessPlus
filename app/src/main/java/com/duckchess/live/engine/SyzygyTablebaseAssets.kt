package com.duckchess.live.engine

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque

/** Imports user-supplied Syzygy files without replacing existing tablebases. */
object SyzygyTablebaseAssets {
    data class Result(val imported: Int, val skipped: Int, val wdl: Int, val dtz: Int, val bytes: Long)

    fun importTree(context: Context, treeUri: Uri): Result {
        val resolver = context.contentResolver
        val destination = File(context.filesDir, "stockfish19/syzygy")
        check(destination.exists() || destination.mkdirs()) { "Cannot create private Syzygy directory" }
        val staging = File(destination, ".import-${System.currentTimeMillis()}")
        check(staging.mkdirs()) { "Cannot create Syzygy staging directory" }
        val pending = ArrayDeque<Pair<Uri, Int>>()
        pending.add(treeUri to 0)
        var visited = 0
        var imported = 0
        var skipped = 0
        var bytes = 0L
        try {
            while (pending.isNotEmpty()) {
                val (parent, depth) = pending.removeFirst()
                if (depth > 10) continue
                val parentId = if (parent == treeUri) {
                    DocumentsContract.getTreeDocumentId(treeUri)
                } else {
                    DocumentsContract.getDocumentId(parent)
                }
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
                resolver.query(childrenUri, arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                ), null, null, null)?.use { cursor ->
                    while (cursor.moveToNext()) {
                        check(++visited <= 50_000) { "Selected folder contains too many entries" }
                        val id = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        val mime = cursor.getString(2) ?: ""
                        val child = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            pending.add(child to depth + 1)
                            continue
                        }
                        if (!isValidTablebaseName(name)) continue
                        val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                        if (size < 64L) continue
                        check(StatFs(destination.absolutePath).availableBytes - size >= MIN_FREE_BYTES) {
                            "Not enough free storage to import $name"
                        }
                        val staged = File(staging, name.lowercase())
                        resolver.openInputStream(child)?.use { input ->
                            FileOutputStream(staged).use { output -> input.copyTo(output) }
                        } ?: continue
                        if (staged.length() < 64L) { staged.delete(); continue }
                        val target = File(destination, staged.name)
                        if (target.exists()) {
                            skipped++
                            staged.delete()
                        } else {
                            check(staged.renameTo(target)) { "Could not install ${staged.name}" }
                            imported++
                            bytes += target.length()
                        }
                    }
                }
            }
            val names = destination.listFiles()?.filter { isValidTablebaseName(it.name) && it.length() >= 64L }.orEmpty()
            val wdl = names.count { it.extension.equals("rtbw", true) }
            val dtz = names.count { it.extension.equals("rtbz", true) }
            check(wdl > 0) { "No valid WDL (.rtbw) tablebase files were found" }
            return Result(imported, skipped, wdl, dtz, bytes)
        } finally {
            staging.deleteRecursively()
        }
    }

    private val TABLE_NAME = Regex("(?i)K[A-Z0-9]{0,8}vK[A-Z0-9]{0,8}\\.(rtbw|rtbz)")
    private const val MIN_FREE_BYTES = 32L * 1024L * 1024L

    private fun isValidTablebaseName(name: String): Boolean {
        if (!TABLE_NAME.matches(name)) return false
        val sides = name.substringBeforeLast('.').lowercase().split('v')
        return sides.size == 2 && sides.all { side -> side.count { it == 'k' } == 1 } &&
            sides.sumOf(String::length) in 3..7
    }
}
