package com.duckchess.live.storage

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * User-selected, persistent SAF storage for settings exports and engine/position diagnostics.
 * Chess remains fully functional when external storage is not connected or a provider fails.
 */
object ChessPlusStorage {
    private const val TAG = "ChessPlusStorage"
    private const val PREFS = "chess_plus_storage"
    private const val KEY_TREE_URI = "tree_uri"
    private const val SETTINGS_FILE = "settings.json"
    private const val MAX_SETTINGS_BYTES = 64 * 1024
    private const val MAX_LOG_BYTES_PER_FILE = 1_048_576L
    private const val MAX_LOG_FILES_PER_EVENT_TYPE = 12

    private val mainHandler = Handler(Looper.getMainLooper())
    private val io = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(512),
        { task -> Thread(task, "duckchess-plus-storage").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )
    private val sessionStreams = HashMap<String, OutputStream>()
    private val sessionStreamBytes = HashMap<String, Long>()

    fun hasValidAccess(context: Context): Boolean {
        val app = context.applicationContext
        val uriText = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null) ?: return false
        val uri = runCatching { Uri.parse(uriText) }.getOrNull() ?: return false
        val persisted = runCatching {
            app.contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission && it.isWritePermission
            }
        }.getOrDefault(false)
        if (!persisted) return false
        return runCatching {
            val tree = DocumentFile.fromTreeUri(app, uri) ?: return false
            tree.exists() && tree.isDirectory && tree.canWrite()
        }.getOrDefault(false)
    }

    /**
     * Persists only the directory grant selected in Android's SAF picker. The app does not
     * request broad storage permission and cannot browse outside this selected subtree.
     */
    fun connect(
        context: Context,
        treeUri: Uri,
        grantedFlags: Int,
        onComplete: (Boolean, JSONObject?) -> Unit
    ) {
        val app = context.applicationContext
        val persistFlags = grantedFlags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try {
            require(
                persistFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 &&
                    persistFlags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0
            ) {
                "The selected folder did not grant both read and write access."
            }
            app.contentResolver.takePersistableUriPermission(treeUri, persistFlags)
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_TREE_URI, treeUri.toString())
                .apply()
        } catch (error: Exception) {
            Log.w(TAG, "Could not persist the selected Chess+ folder permission.", error)
            mainHandler.post { onComplete(false, null) }
            return
        }

        enqueue(app) {
            try {
                closeSessionStreams()
                val root = chessRoot(app) ?: throw IllegalStateException("Could not create the Chess+ folder.")
                val config = ensureDirectory(root, "Config")
                val tracking = ensureDirectory(root, "Tracking")
                ensureDirectory(tracking, "search_sessions")
                ensureDirectory(tracking, "position_history")
                ensureDirectory(tracking, "resource_history")
                ensureDirectory(root, "Games")
                ensureDirectory(root, "Diagnostics")
                ensureDirectory(root, "Crash")

                val settings = config.findFile(SETTINGS_FILE)
                    ?.let { readJson(app, it.uri) }
                writeDeviceProfile(app, config)
                mainHandler.post { onComplete(true, settings) }
            } catch (error: Exception) {
                Log.w(TAG, "Chess+ folder initialization failed; local app storage remains available.", error)
                mainHandler.post { onComplete(false, null) }
            }
        }
    }

    fun exportSettings(context: Context, json: JSONObject) {
        val serialized = json.toString(2)
        enqueue(context.applicationContext) {
            try {
                val root = chessRoot(context.applicationContext) ?: return@enqueue
                val config = ensureDirectory(root, "Config")
                writeTextDocument(context.applicationContext, config, SETTINGS_FILE, "application/json", serialized)
            } catch (error: Exception) {
                Log.w(TAG, "Could not export Chess+ settings.", error)
            }
        }
    }

    fun beginSession(context: Context) {
        recordEvent(context, "session_start", JSONObject()
            .put("app_version", appVersion(context))
            .put("android_api", Build.VERSION.SDK_INT))
        ensureCrashDirectoryAsync(context)
        writeDeviceProfileAsync(context)
    }

    /** Creates the crash-log destination for existing SAF connections as well as new ones. */
    private fun ensureCrashDirectoryAsync(context: Context) {
        val app = context.applicationContext
        enqueue(app) {
            runCatching {
                val root = chessRoot(app) ?: return@runCatching
                ensureDirectory(root, "Crash")
            }.onFailure { error ->
                Log.w(TAG, "Could not prepare the SAF crash folder.", error)
            }
        }
    }

    fun recordEvent(context: Context, type: String, details: JSONObject) {
        if (type.isBlank()) return
        val payload = runCatching { JSONObject(details.toString()) }.getOrElse { JSONObject() }
        enqueue(context.applicationContext) {
            persistEvent(context.applicationContext, type, payload)
        }
    }

    /**
     * Builds diagnostic payloads on the storage worker. Use this when collecting the
     * payload itself performs Android system queries or takes engine locks, so diagnostics
     * cannot delay a newly accepted board's search dispatch.
     */
    fun recordEventDeferred(context: Context, type: String, details: () -> JSONObject) {
        if (type.isBlank()) return
        val app = context.applicationContext
        enqueue(app) {
            val payload = runCatching { JSONObject(details().toString()) }
                .getOrElse { JSONObject() }
            persistEvent(app, type, payload)
        }
    }

    private fun persistEvent(context: Context, type: String, payload: JSONObject) {
        try {
            val root = chessRoot(context) ?: return
            val tracking = ensureDirectory(root, "Tracking")
            val category = when (type) {
                "position" -> "position_history"
                "resource" -> "resource_history"
                "search", "engine_dispatch", "engine_start" -> "search_sessions"
                else -> null
            }
            val parent = if (category != null) ensureDirectory(tracking, category)
                else ensureDirectory(root, "Diagnostics")
            val event = JSONObject()
                .put("timestamp_ms", System.currentTimeMillis())
                .put("type", type.take(64))
                .put("data", payload)
            appendSessionLine(context, parent, type, event.toString())
        } catch (error: Exception) {
            Log.w(TAG, "Could not persist Chess+ tracking event '$type'.", error)
        }
    }

    private fun appendSessionLine(context: Context, parent: DocumentFile, category: String, line: String) {
        val key = "${parent.uri}|$category"
        var stream = sessionStreams[key]
        if (stream == null || (sessionStreamBytes[key] ?: 0L) >= MAX_LOG_BYTES_PER_FILE) {
            runCatching { stream?.close() }
            sessionStreams.remove(key)
            sessionStreamBytes.remove(key)
            val safeCategory = safeFilePart(category)
            val existing = parent.listFiles()
                .filter { it.isFile && it.name?.startsWith("session-") == true &&
                    it.name?.endsWith("-" + safeCategory + ".jsonl") == true }
                .sortedBy { it.lastModified() }
            existing.take((existing.size - MAX_LOG_FILES_PER_EVENT_TYPE + 1).coerceAtLeast(0))
                .forEach { runCatching { it.delete() } }
            val fileName = "session-" + timestampForFile() + "-" + safeCategory + ".jsonl"
            val file = parent.createFile("application/x-ndjson", fileName)
                ?: throw IllegalStateException("Could not create $fileName")
            stream = BufferedOutputStream(context.contentResolver.openOutputStream(file.uri, "w")
                ?: throw IllegalStateException("Could not open $fileName"))
            sessionStreams[key] = stream
            sessionStreamBytes[key] = 0L
        }
        val encoded = (line + "\n").toByteArray(Charsets.UTF_8)
        stream!!.write(encoded)
        stream.flush()
        sessionStreamBytes[key] = (sessionStreamBytes[key] ?: 0L) + encoded.size
    }

    private fun writeDeviceProfileAsync(context: Context) {
        val app = context.applicationContext
        enqueue(app) {
            try {
                val root = chessRoot(app) ?: return@enqueue
                val config = ensureDirectory(root, "Config")
                writeDeviceProfile(app, config)
            } catch (error: Exception) {
                Log.w(TAG, "Could not persist the Chess+ device profile.", error)
            }
        }
    }

    private fun writeDeviceProfile(context: Context, config: DocumentFile) {
        val memory = ActivityManager.MemoryInfo()
        runCatching {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(memory)
        }
        val json = JSONObject()
            .put("schema_version", 1)
            .put("manufacturer", Build.MANUFACTURER.orEmpty())
            .put("model", Build.MODEL.orEmpty())
            .put("android_api", Build.VERSION.SDK_INT)
            .put("supported_abis", org.json.JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("total_ram_mb", (memory.totalMem / (1024L * 1024L)).coerceAtLeast(0L))
            .put("recorded_at_ms", System.currentTimeMillis())
        writeTextDocument(context, config, "device_profile.json", "application/json", json.toString(2))
    }

    private fun readJson(context: Context, uri: Uri): JSONObject? {
        return try {
            val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_SETTINGS_BYTES) return null
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } ?: return null
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (error: Exception) {
            Log.w(TAG, "Existing Chess+ settings file could not be read.", error)
            null
        }
    }

    private fun writeTextDocument(
        context: Context,
        parent: DocumentFile,
        name: String,
        mimeType: String,
        value: String
    ) {
        val file = parent.findFile(name) ?: parent.createFile(mimeType, name)
            ?: throw IllegalStateException("Could not create $name")
        val output = context.contentResolver.openOutputStream(file.uri, "wt")
            ?: throw IllegalStateException("Could not open $name for writing")
        output.use { it.write(value.toByteArray(Charsets.UTF_8)); it.flush() }
    }

    private fun chessRoot(context: Context): DocumentFile? {
        val uriText = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TREE_URI, null) ?: return null
        val selected = DocumentFile.fromTreeUri(context, Uri.parse(uriText)) ?: return null
        if (!selected.exists() || !selected.isDirectory || !selected.canWrite()) return null
        return if (selected.name.equals("Chess+", ignoreCase = true)) {
            selected
        } else {
            selected.findFile("Chess+") ?: selected.createDirectory("Chess+")
        }
    }

    private fun ensureDirectory(parent: DocumentFile, name: String): DocumentFile {
        val existing = parent.findFile(name)
        if (existing != null && existing.isDirectory && existing.canWrite()) return existing
        if (existing != null) throw IllegalStateException("$name exists but is not a writable directory")
        return parent.createDirectory(name)
            ?: throw IllegalStateException("Could not create $name")
    }

    private fun closeSessionStreams() {
        sessionStreams.values.forEach { runCatching { it.close() } }
        sessionStreams.clear()
        sessionStreamBytes.clear()
    }

    private fun enqueue(context: Context, action: () -> Unit) {
        try {
            io.execute {
                try { action() } catch (error: Exception) {
                    Log.w(TAG, "Background storage operation failed.", error)
                }
            }
        } catch (_: RejectedExecutionException) {
            Log.w(TAG, "Chess+ storage queue is full; a tracking event was dropped.")
        }
    }

    private fun timestampForFile(): String =
        SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

    private fun safeFilePart(value: String): String =
        value.lowercase(Locale.US).replace(Regex("[^a-z0-9_-]"), "_").take(32)

    private fun appVersion(context: Context): String = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")
}
