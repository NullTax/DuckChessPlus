package com.duckchess.live.storage

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Shared Chess+ storage. Android 11+ requires the user-granted All files access special access.
 * Chess functionality remains available if the user declines storage access.
 */
object ChessPlusStorage {
    private const val TAG = "ChessPlusStorage"
    private const val SETTINGS_FILE = "settings.json"
    private const val MAX_SETTINGS_BYTES = 64 * 1024
    private const val MAX_LOG_BYTES_PER_FILE = 1_048_576L
    private const val MAX_CRASH_FILES = 50
    private const val MAX_CRASH_REPORT_BYTES = 96 * 1024
    private const val MAX_BREADCRUMBS = 16

    private val mainHandler = Handler(Looper.getMainLooper())
    private val io = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(512),
        { task -> Thread(task, "duckchess-plus-storage").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )
    private val sessionStreams = HashMap<String, BufferedOutputStream>()
    private val sessionStreamBytes = HashMap<String, Long>()
    private val breadcrumbLock = Any()
    private val breadcrumbs = ArrayDeque<String>()
    @Volatile private var crashContext: Context? = null
    @Volatile private var previousCrashHandler: Thread.UncaughtExceptionHandler? = null
    @Volatile private var crashHandlerInstalled = false
    @Volatile private var trackingStartupCleanupAttempted = false
    @Volatile private var nnueStartupScanAttempted = false
    @Volatile private var lastEngineContext = "unknown"

    fun hasValidAccess(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager()
        }
        return Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED &&
            context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun sharedRoot(): File = File(Environment.getExternalStorageDirectory(), "Chess+")

    /** Initializes the shared folder tree and returns a bounded settings backup, if present. */
    fun initialize(context: Context, onComplete: (Boolean, JSONObject?) -> Unit) {
        val app = context.applicationContext
        if (!hasValidAccess(app)) {
            mainHandler.post { onComplete(false, null) }
            return
        }
        enqueue {
            try {
                val root = sharedRoot()
                // Rust idempotently creates Chess+ and its standard subfolders. Existing folders
                // and their contents are reused; no folder picker or replacement prompt is needed.
                val rustCreated = com.duckchess.live.chess.RustChessCore.ensureStorageDirectories(root.absolutePath)
                if (!rustCreated) {
                    throw IllegalStateException("Rust storage initializer is unavailable or could not create Chess+")
                }
                val shouldPruneTracking = synchronized(this) {
                    if (trackingStartupCleanupAttempted) false
                    else {
                        trackingStartupCleanupAttempted = true
                        true
                    }
                }
                if (shouldPruneTracking) {
                    val removed = com.duckchess.live.chess.RustChessCore
                        .cleanupTrackingAtStartup(root.absolutePath)
                    if (removed == null) {
                        Log.w(TAG, "Rust tracking cleanup was unavailable during app startup.")
                    } else {
                        Log.i(TAG, "Rust startup tracking cleanup removed $removed stale files.")
                    }
                }
                val config = requireWritableDirectory(File(root, "Config"))
                requireWritableDirectory(File(root, "Tracking"))
                requireWritableDirectory(File(root, "Tracking/search_sessions"))
                requireWritableDirectory(File(root, "Tracking/position_history"))
                requireWritableDirectory(File(root, "Tracking/resource_history"))
                requireWritableDirectory(File(root, "Games"))
                // Both Ultra backends share one bank; Rust inspects every candidate off the live path.
                val nnueDirectory = requireWritableDirectory(File(root, "NNUE"))
                try {
                    val installedNetworks = com.duckchess.live.engine.StockfishEngineAssets
                        .installBuiltinNnueAssets(app, nnueDirectory)
                    if (installedNetworks.isNotEmpty()) {
                        Log.i(TAG, "Installed verified built-in NNUE files: ${installedNetworks.joinToString()}")
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "Could not install one or more built-in NNUE files.", error)
                }
                val shouldScanNnue = synchronized(this) {
                    if (nnueStartupScanAttempted) false else {
                        nnueStartupScanAttempted = true
                        true
                    }
                }
                if (shouldScanNnue) {
                    listOf("ultra_full", "ultra_lite").forEach { target ->
                        val scan = com.duckchess.live.engine.NativeStockfishTransport
                            .scanUltraNnueBank(target, nnueDirectory.absolutePath)
                        if (scan == null) {
                            Log.w(TAG, "Rust NNUE bank scan unavailable for $target.")
                        } else {
                            Log.i(TAG, "Rust NNUE bank scan queued ${scan.optInt("queued", 0)} candidates for $target.")
                        }
                    }
                }
                requireWritableDirectory(File(root, "Diagnostics"))
                requireWritableDirectory(File(root, "Crash"))
                val settings = readJson(File(config, SETTINGS_FILE))
                writeDeviceProfile(app, config)
                mainHandler.post { onComplete(true, settings) }
            } catch (error: Exception) {
                Log.w(TAG, "Chess+ shared storage initialization failed.", error)
                mainHandler.post { onComplete(false, null) }
            }
        }
    }

    fun installCrashHandler(context: Context) {
        crashContext = context.applicationContext
        if (crashHandlerInstalled) return
        synchronized(this) {
            if (crashHandlerInstalled) return
            previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                writeCrashReportSynchronously(thread, error)
                val previous = previousCrashHandler
                if (previous != null) previous.uncaughtException(thread, error)
                else {
                    android.os.Process.killProcess(Process.myPid())
                    kotlin.system.exitProcess(10)
                }
            }
            crashHandlerInstalled = true
        }
        capturePreviousProcessExit(context.applicationContext)
    }

    /**
     * JVM handlers cannot observe native aborts or SIGSEGV. On the next launch, collect
     * Android's bounded historical exit record and tombstone trace for abnormal exits.
     */
    private fun capturePreviousProcessExit(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        enqueue {
            try {
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@enqueue
                if (hasValidAccess(context)) {
                    val created = com.duckchess.live.chess.RustChessCore.ensureStorageDirectories(
                        sharedRoot().absolutePath
                    )
                    if (!created) Log.w(TAG, "Rust could not prepare shared storage before reading prior exit details.")
                }
                val prefs = context.getSharedPreferences("chess_plus_crash_reports", Context.MODE_PRIVATE)
                val lastHandled = prefs.getLong("last_exit_timestamp", 0L)
                val exits = manager.getHistoricalProcessExitReasons(context.packageName, 0, 64)
                var newestHandled = lastHandled
                exits.filter { it.timestamp > lastHandled }
                    .filter {
                        it.reason == ApplicationExitInfo.REASON_CRASH ||
                            it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                            it.reason == ApplicationExitInfo.REASON_ANR ||
                            it.reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
                    }
                    .sortedBy { it.timestamp }
                    .forEach { exit ->
                        writePreviousExitReport(context, exit)
                        newestHandled = maxOf(newestHandled, exit.timestamp)
                    }
                val newestSeen = exits.maxOfOrNull { it.timestamp } ?: lastHandled
                prefs.edit().putLong("last_exit_timestamp", maxOf(newestHandled, newestSeen)).apply()
            } catch (error: Exception) {
                Log.w(TAG, "Could not inspect previous process exit details.", error)
            }
        }
    }

    private fun writePreviousExitReport(context: Context, exit: ApplicationExitInfo) {
        val root = if (hasValidAccess(context)) File(sharedRoot(), "Crash")
            else File(context.filesDir, "Crash")
        if (!root.exists() && !root.mkdirs() && !root.isDirectory) {
            throw IllegalStateException("Could not create previous-exit report directory")
        }
        requireWritableDirectory(root)
        val reason = when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH -> "java_crash"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "native_crash"
            ApplicationExitInfo.REASON_ANR -> "anr"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization_failure"
            else -> "other"
        }
        val report = StringBuilder()
            .append("DuckChess+ previous process exit report\n")
            .append("timestamp_ms=").append(exit.timestamp).append('\n')
            .append("reason=").append(reason).append('\n')
            .append("process=").append(exit.processName.orEmpty()).append('\n')
            .append("status=").append(exit.status).append('\n')
            .append("importance=").append(exit.importance).append('\n')
            .append("description=").append(exit.description.orEmpty().take(2000)).append('\n')
        val trace = exit.traceInputStream
        if (trace != null) {
            report.append("\nnative_or_system_trace:\n")
            trace.use { input ->
                val buffer = ByteArray(4096)
                var total = 0
                while (total < 64 * 1024) {
                    val count = input.read(buffer, 0, minOf(buffer.size, 64 * 1024 - total))
                    if (count <= 0) break
                    report.append(String(buffer, 0, count, Charsets.UTF_8))
                    total += count
                }
            }
        }
        // The synchronous JVM handler may already have persisted this same
        // process crash. Keep the Android historical trace only when it adds a
        // distinct report, avoiding duplicate startup dialogs for one incident.
        val matchingCrashAlreadySaved = root.listFiles()?.any { file ->
            file.isFile && file.name.startsWith("crash-") &&
                kotlin.math.abs(file.lastModified() - exit.timestamp) <= 15_000L
        } == true
        if (matchingCrashAlreadySaved) return
        val target = File(root, "previous-exit-${exit.timestamp}-$reason.txt")
        writeTextFile(target, report.toString())
        root.listFiles()?.filter { it.isFile && it.name.startsWith("previous-exit-") }
            ?.sortedByDescending { it.lastModified() }?.drop(MAX_CRASH_FILES)
            ?.forEach { runCatching { it.delete() } }
    }

    private fun writeCrashReportSynchronously(thread: Thread, error: Throwable) {
        val context = crashContext ?: return
        try {
            val root = if (hasValidAccess(context)) File(sharedRoot(), "Crash")
                else File(context.filesDir, "Crash")
            if (!root.exists() && !root.mkdirs() && !root.isDirectory) return
            val report = StringBuilder(12_000)
            report.append("DuckChess+ crash report\n")
            report.append("timestamp_utc=").append(timestampForFile()).append('\n')
            report.append("app_version=").append(appVersion(context)).append('\n')
            report.append("android_api=").append(Build.VERSION.SDK_INT).append('\n')
            report.append("device=").append(Build.MANUFACTURER.orEmpty()).append(' ')
                .append(Build.MODEL.orEmpty()).append('\n')
            report.append("process_id=").append(Process.myPid()).append('\n')
            report.append("thread=").append(thread.name).append(" (id=").append(thread.id).append(")\n")
            report.append("engine_context_at_crash=").append(lastEngineContext).append('\n')
            report.append("exception_type=").append(error.javaClass.name).append('\n')
            report.append("exception_message=").append(error.message.orEmpty().take(2000)).append("\n\n")
            report.append("exception_and_cause_stacktrace:\n")
            val trace = StringWriter()
            error.printStackTrace(java.io.PrintWriter(trace))
            report.append(trace.toString().take(64 * 1024))
            report.append("\nrecent_event_breadcrumbs (event names only):\n")
            synchronized(breadcrumbLock) {
                breadcrumbs.forEach { report.append(it).append('\n') }
            }
            val bytes = report.toString().toByteArray(Charsets.UTF_8)
                .let { if (it.size > MAX_CRASH_REPORT_BYTES) it.copyOf(MAX_CRASH_REPORT_BYTES) else it }
            val target = File(root, "crash-${timestampForFile()}-pid${Process.myPid()}.txt")
            val temp = File(root, target.name + ".tmp")
            FileOutputStream(temp).use { stream ->
                stream.write(bytes)
                stream.flush()
                stream.fd.sync()
            }
            if (!temp.renameTo(target)) {
                FileOutputStream(target).use { stream ->
                    stream.write(bytes)
                    stream.flush()
                    stream.fd.sync()
                }
                temp.delete()
            }
            root.listFiles()?.filter { it.isFile && it.name.startsWith("crash-") && it.name.endsWith(".txt") }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(MAX_CRASH_FILES)?.forEach { runCatching { it.delete() } }
        } catch (writeError: Throwable) {
            Log.e(TAG, "Unable to persist crash report.", writeError)
        }
    }

    /**
     * Returns the newest crash report not yet acknowledged by the user.
     * Both shared Chess+ storage and private app storage are checked so crash
     * reporting remains functional when All files access was declined.
     */
    fun pendingCrashReport(context: Context): Pair<String, String>? {
        val app = context.applicationContext
        val candidates = linkedSetOf<File>()
        if (hasValidAccess(app)) candidates += File(sharedRoot(), "Crash")
        candidates += File(app.filesDir, "Crash")
        val prefs = app.getSharedPreferences("chess_plus_crash_reports", Context.MODE_PRIVATE)
        val handled = prefs.getStringSet("acknowledged_reports", emptySet()).orEmpty()
        val report = candidates.asSequence()
            .filter { it.isDirectory }
            .flatMap { it.listFiles()?.asSequence() ?: emptySequence() }
            .filter { file ->
                file.isFile && file.length() in 1L..MAX_CRASH_REPORT_BYTES.toLong() &&
                    (file.name.startsWith("crash-") || file.name.startsWith("previous-exit-")) &&
                    file.name.endsWith(".txt") && file.absolutePath !in handled
            }
            .maxByOrNull { it.lastModified() } ?: return null
        val preview = runCatching {
            report.bufferedReader(Charsets.UTF_8).use { reader ->
                buildList {
                    repeat(5) {
                        val line = reader.readLine() ?: return@repeat
                        add(line.replace(Regex("[\\r\\n\\t]"), " ").take(180))
                    }
                }.joinToString("\n")
            }
        }.getOrDefault("")
        if (preview.isBlank()) return null
        return report.absolutePath to preview
    }

    /** Acknowledges one report without deleting the full diagnostic record. */
    fun acknowledgeCrashReport(context: Context, reportPath: String) {
        if (reportPath.isBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(
            "chess_plus_crash_reports", Context.MODE_PRIVATE
        )
        val updated = prefs.getStringSet("acknowledged_reports", emptySet()).orEmpty().toMutableSet()
        updated += reportPath
        prefs.edit().putStringSet("acknowledged_reports", updated).apply()
    }

    fun exportSettings(json: JSONObject) {
        val serialized = json.toString(2)
        enqueue {
            runCatching {
                val config = requireWritableDirectory(File(sharedRoot(), "Config"))
                writeTextFile(File(config, SETTINGS_FILE), serialized)
            }.onFailure { Log.w(TAG, "Could not export Chess+ settings.", it) }
        }
    }

    fun saveRustLogs(context: Context, logs: String): File? {
        return runCatching {
            val app = context.applicationContext
            val parent = if (hasValidAccess(app)) File(sharedRoot(), "Diagnostics")
                else File(app.filesDir, "Diagnostics")
            requireWritableDirectory(parent)
            val stamp = SimpleDateFormat("HH-mm", Locale.US).format(Date())
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val file = File(parent, "Logs($stamp)-($date).txt")
            writeTextFile(file, logs)
            file
        }.onFailure { Log.w(TAG, "Could not save Rust core logs.", it) }.getOrNull()
    }

    fun beginSession(context: Context) {
        recordEvent(context, "session_start", JSONObject()
            .put("app_version", appVersion(context))
            .put("android_api", Build.VERSION.SDK_INT))
        writeDeviceProfileAsync(context)
    }

    fun recordEvent(context: Context, type: String, details: JSONObject) {
        if (type.isBlank()) return
        addBreadcrumb(type)
        val payload = runCatching { JSONObject(details.toString()) }.getOrElse { JSONObject() }
        captureEngineContext(type, payload)
        enqueue { persistEvent(context.applicationContext, type, payload) }
    }

    fun recordEventDeferred(context: Context, type: String, details: () -> JSONObject) {
        if (type.isBlank()) return
        addBreadcrumb(type)
        val app = context.applicationContext
        enqueue {
            val payload = runCatching { JSONObject(details().toString()) }.getOrElse { JSONObject() }
            captureEngineContext(type, payload)
            persistEvent(app, type, payload)
        }
    }

    private fun captureEngineContext(type: String, payload: JSONObject) {
        if (type != "engine_start" && type != "engine_failure" && type != "engine_dispatch") return
        val fields = listOf("backend", "engine_name", "selected_mode", "thinking_level")
            .mapNotNull { key ->
                val value = payload.optString(key, "").take(80)
                if (value.isBlank() || value == "null") null else "$key=$value"
            }
        if (fields.isNotEmpty()) lastEngineContext = fields.joinToString(", ")
    }

    private fun addBreadcrumb(type: String) {
        val entry = "${System.currentTimeMillis()} ${safeFilePart(type).take(48)}"
        synchronized(breadcrumbLock) {
            if (breadcrumbs.size >= MAX_BREADCRUMBS) breadcrumbs.removeFirst()
            breadcrumbs.addLast(entry)
        }
    }

    private fun persistEvent(context: Context, type: String, payload: JSONObject) {
        try {
            if (!hasValidAccess(context)) return
            val root = sharedRoot()
            val tracking = requireWritableDirectory(File(root, "Tracking"))
            val category = when (type) {
                "position" -> "position_history"
                "resource" -> "resource_history"
                "search", "engine_dispatch", "engine_start" -> "search_sessions"
                else -> null
            }
            val parent = if (category != null) requireWritableDirectory(File(tracking, category))
                else requireWritableDirectory(File(root, "Diagnostics"))
            val event = JSONObject()
                .put("timestamp_ms", System.currentTimeMillis())
                .put("type", type.take(64))
                .put("data", payload)
            appendSessionLine(parent, type, event.toString())
        } catch (error: Exception) {
            Log.w(TAG, "Could not persist Chess+ tracking event '${type.take(64)}'.", error)
        }
    }

    private fun appendSessionLine(parent: File, category: String, line: String) {
        val key = "${parent.absolutePath}|$category"
        val encoded = (line + "\n").toByteArray(Charsets.UTF_8)
        if (encoded.size.toLong() > MAX_LOG_BYTES_PER_FILE) {
            Log.w(TAG, "Dropped an oversized tracking event for '${safeFilePart(category)}'.")
            return
        }

        var stream = sessionStreams[key]
        val currentBytes = sessionStreamBytes[key] ?: 0L
        if (stream == null || currentBytes + encoded.size > MAX_LOG_BYTES_PER_FILE) {
            runCatching { stream?.close() }
            sessionStreams.remove(key)
            sessionStreamBytes.remove(key)

            // Rotation happens at the 1 MiB boundary. Old files are intentionally left
            // untouched during the session; Rust prunes them only on the next app startup.
            val safeCategory = safeFilePart(category)
            val file = File(parent, "session-${timestampForFile()}-$safeCategory.jsonl")
            stream = BufferedOutputStream(FileOutputStream(file, false))
            sessionStreams[key] = stream
            sessionStreamBytes[key] = 0L
        }

        stream.write(encoded)
        stream.flush()
        sessionStreamBytes[key] = (sessionStreamBytes[key] ?: 0L) + encoded.size
    }

    private fun writeDeviceProfileAsync(context: Context) {
        val app = context.applicationContext
        enqueue {
            runCatching {
                if (!hasValidAccess(app)) return@runCatching
                val config = requireWritableDirectory(File(sharedRoot(), "Config"))
                writeDeviceProfile(app, config)
            }.onFailure { Log.w(TAG, "Could not persist the Chess+ device profile.", it) }
        }
    }

    private fun writeDeviceProfile(context: Context, config: File) {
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
        writeTextFile(File(config, "device_profile.json"), json.toString(2))
    }

    private fun readJson(file: File): JSONObject? {
        return try {
            if (!file.isFile || file.length() > MAX_SETTINGS_BYTES) return null
            val bytes = file.inputStream().use { input ->
                val output = ByteArrayOutputStream()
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
            }
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (error: Exception) {
            Log.w(TAG, "Existing Chess+ settings file could not be read.", error)
            null
        }
    }

    private fun writeTextFile(file: File, value: String) {
        val temp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temp).use { it.write(value.toByteArray(Charsets.UTF_8)); it.flush() }
        if (!temp.renameTo(file)) {
            FileOutputStream(file).use { it.write(value.toByteArray(Charsets.UTF_8)); it.flush() }
            temp.delete()
        }
    }

    private fun requireWritableDirectory(directory: File): File {
        if (!directory.isDirectory || !directory.canWrite()) {
            throw IllegalStateException("${directory.absolutePath} is not a writable directory")
        }
        return directory
    }

    private fun enqueue(action: () -> Unit) {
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
