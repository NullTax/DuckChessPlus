package com.duckchess.live.engine

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.RustChessCore
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EngineTelemetry
import com.duckchess.live.model.EngineLine
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.service.NativeLivePipeline
import com.duckchess.live.storage.ChessPlusStorage
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.LinkedHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min

internal object NativeEngineRecoveryPolicy {
    fun retryDelayMs(failureCount: Int): Long {
        val exponent = (failureCount.coerceAtLeast(1) - 1).coerceAtMost(5)
        return (1_000L shl exponent).coerceAtMost(30_000L)
    }

    fun shouldRetry(nowElapsedMs: Long, retryAtElapsedMs: Long): Boolean =
        nowElapsedMs >= retryAtElapsedMs

    fun remainingDelayMs(nowElapsedMs: Long, retryAtElapsedMs: Long): Long =
        (retryAtElapsedMs - nowElapsedMs).coerceAtLeast(0L)
}

internal object NativeEngineStopPolicy {
    const val ACK_TIMEOUT_MS = 2_500L
    fun shouldRestart(activeSearchGeneration: Long, currentGeneration: Long, pendingBestMoves: Int, searchActive: Boolean): Boolean =
        searchActive && pendingBestMoves > 0 && activeSearchGeneration >= 0L && activeSearchGeneration != currentGeneration
}

internal object NativeEngineSelectionPolicy {
    fun selectedMode(configuredEngineMode: String): String {
        return if (configuredEngineMode == "full") "full" else "lite"
    }

    fun usesConfirmedMoveHistory(thinkingLevel: String): Boolean = thinkingLevel == "ultra"

    fun thinkingLevelLabel(thinkingLevel: String): String = when (thinkingLevel) {
        "fast" -> "Fast"
        "balanced" -> "Balanced"
        "maximum" -> "Maximum"
        "ultra" -> "Ultra"
        else -> "Analysis"
    }

    fun hashCeiling(thinkingLevel: String, requestedHashMb: Int?): Int? {
        val absoluteCeiling = when (thinkingLevel) {
            "maximum" -> 878
            "ultra" -> 1_024
            else -> return null
        }
        return requestedHashMb?.takeIf { it >= 32 }?.coerceAtMost(absoluteCeiling)
            ?: absoluteCeiling
    }
}

/**
 * Stockfish native ARM64 Universal UCI executable launched from app-private storage or nativeLibraryDir.
 * If native execution is unavailable or fails, analysis falls back to the Stockfish.js WebView engine
 * and then FallbackTacticalEngine.
 */
class StockfishUciEngine(private val context: Context) {
    private data class AnalysisCacheKey(
        val fen: String,
        val movetimeMs: Int,
        val multipv: Int,
        val elo: Int?,
        val thinkingLevel: String,
        val positionCommand: String
    )

    private data class PendingAnalysisRequest(
        val position: ChessPosition,
        val movetimeMs: Int,
        val multipv: Int,
        val elo: Int?,
        val continuous: Boolean,
        val onUpdate: ((AnalysisSnapshot) -> Unit)?,
        val onResult: (AnalysisSnapshot) -> Unit,
        val generation: Long,
        val submittedAtElapsedMs: Long,
        val hashMb: Int?,
        val positionCommand: String?
    )

    private val executor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(1),
        { r -> Thread(r, ENGINE_WORKER_THREAD_NAME).apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy()
    )

    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "duckchess-stockfish-watchdog").apply { isDaemon = true }
    }

    private val wasmEngine by lazy { WebViewStockfishEngine(context) }
    private val fallback = FallbackTacticalEngine()
    private val generation = AtomicLong(0L)

    private val cacheLock = Any()
    private val analysisCache = object : LinkedHashMap<AnalysisCacheKey, AnalysisSnapshot>(96, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<AnalysisCacheKey, AnalysisSnapshot>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    private val processLock = Any()
    private val writeLock = Any()

    @Volatile
    private var process: Process? = null

    @Volatile
    private var reader: BufferedReader? = null

    @Volatile
    private var writer: BufferedWriter? = null

    @Volatile private var nativeFailed = false
    @Volatile private var nativeFailureStreak = 0
    @Volatile private var nextNativeRetryAtMs = 0L
    private val nativeRecoverySessionId = NEXT_NATIVE_RECOVERY_SESSION_ID.getAndIncrement()
    @Volatile private var lastNativeFailureDetail: String? = null
    @Volatile private var lastNativeLaunchFailure: String? = null
    @Volatile private var latestAsyncRequest: PendingAnalysisRequest? = null
    @Volatile private var nativeRecoveryFuture: ScheduledFuture<*>? = null
    private val nativeRecoveryLock = Any()
    @Volatile private var activeEngineMode: String? = null
    @Volatile private var activeBackendStatus: String = "Engine idle"
    @Volatile private var activeNativeEngineName: String = "Stockfish native"
    @Volatile private var activeNativeEvalFile: String = "not reported"
    @Volatile private var activeNativeEvalFileSmall: String = "not reported"

    val engineStatus: String
        get() = activeBackendStatus

    /**
     * Snapshot of current device pressure and resources actually configured on the selected
     * running backend. These diagnostics are recorded separately from the requested cap.
     */
    fun resourceTrackingSnapshot(): JSONObject {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val memory = ActivityManager.MemoryInfo()
        runCatching { activityManager?.getMemoryInfo(memory) }
        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }
                .getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        } else PowerManager.THERMAL_STATUS_NONE
        val settings = SettingsStore.get(context).settings
        val nativeMode = settings.engineMode == "full"
        val activeNativeThreads = configuredNativeThreads.takeIf { nativeMode && it > 0 }
        val activeNativeHash = configuredNativeHashMb.takeIf { nativeMode && it > 0 }
        val activeWasmHash = configuredWasmHashMb.takeIf { !nativeMode && it > 0 }
        return JSONObject()
            .put("thinking_level", settings.thinkingLevel)
            .put("selected_engine_mode", settings.engineMode)
            .put("engine_status", activeBackendStatus)
            .put("last_native_engine_identity", activeNativeEngineName)
            .put("last_native_eval_file", activeNativeEvalFile)
            .put("last_native_eval_file_small", activeNativeEvalFileSmall)
            .put("native_engine_version_selection", settings.nativeEngineVersion)
            .put("native_process_alive", synchronized(processLock) { process?.isAlive == true })
            .put("device_total_ram_mb", (memory.totalMem / (1024L * 1024L)).coerceAtLeast(0L))
            .put("device_available_ram_mb", (memory.availMem / (1024L * 1024L)).coerceAtLeast(0L))
            .put("device_low_memory", memory.lowMemory || activityManager?.isLowRamDevice == true)
            .put("power_save", powerManager?.isPowerSaveMode == true)
            .put("thermal_status", thermalStatus)
            .put("available_cores", Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
            .put("max_hash_ceiling_mb", NativeEngineSelectionPolicy.hashCeiling(settings.thinkingLevel, null) ?: JSONObject.NULL)
            .put("configured_native_threads", activeNativeThreads ?: JSONObject.NULL)
            .put("configured_native_hash_mb", activeNativeHash ?: JSONObject.NULL)
            .put("configured_wasm_hash_mb", activeWasmHash ?: JSONObject.NULL)
    }
    private var configuredElo: Int? = Int.MIN_VALUE
    @Volatile private var configuredNativeThreads: Int = -1
    @Volatile private var configuredNativeHashMb: Int = -1
    private var configuredWasmSkill: Int = -1
    @Volatile private var configuredWasmHashMb: Int = -1
    @Volatile private var pendingNativeBestMoves: Int = 0
    private var pendingWasmBestMoves: Int = 0
    private var consecutiveWasmTimeouts: Int = 0

    @Volatile
    private var nativeSearchActive = false
    @Volatile private var activeNativeSearchGeneration = -1L
    @Volatile private var nativeGoCommandGeneration = -1L
    @Volatile private var stopRequestedForGeneration = -1L
    @Volatile private var nativeStopRequestedAtElapsedMs = 0L
    @Volatile private var nativeStopAcknowledgementFuture: ScheduledFuture<*>? = null

    @Volatile
    private var wasmSearchActive = false

    private fun resourceProfile(hashMbOverride: Int? = null): Pair<Int, Int> {
        val level = SettingsStore.get(context).settings.thinkingLevel
        val availableCores = Runtime.getRuntime().availableProcessors().coerceIn(1, 16)
        if (level == "fast") return 1 to 16
        if (level != "maximum" && level != "ultra") return min(2, availableCores) to 32
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val memoryInfo = ActivityManager.MemoryInfo()
        try { activityManager?.getMemoryInfo(memoryInfo) } catch (_: Throwable) { }
        val totalRamMb = (memoryInfo.totalMem / (1024L * 1024L))
            .takeIf { it > 0L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 2_048
        val availableRamMb = (memoryInfo.availMem / (1024L * 1024L))
            .takeIf { it > 0L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: totalRamMb
        val lowMemory = memoryInfo.lowMemory || activityManager?.isLowRamDevice == true
        val powerSave = powerManager?.isPowerSaveMode == true
        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try { powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }
            catch (_: Throwable) { PowerManager.THERMAL_STATUS_NONE }
        } else PowerManager.THERMAL_STATUS_NONE

        val hashCap = NativeEngineSelectionPolicy.hashCeiling(level, hashMbOverride)
        RustChessCore.computeNativeEngineResourceProfile(
            totalRamMb, availableRamMb, availableCores, lowMemory, powerSave, thermalStatus
        )?.let { computed ->
            return computed[0] to (hashCap?.let { cap -> min(computed[1], cap) } ?: computed[1])
        }

        // Conservative fallback for unsupported ABIs and JVM-only tests.
        var threads = min(8, availableCores)
        if (lowMemory || powerSave) threads = min(threads, max(1, availableCores / 2))
        if (thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) threads = min(threads, max(1, (availableCores * 3) / 4))
        if (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) threads = min(threads, 3)
        if (thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) threads = 1
        var maxHashMb = when {
            totalRamMb <= 4_096 -> 512
            totalRamMb <= 6_144 -> 768
            else -> 1_024
        }
        if (lowMemory) maxHashMb = min(maxHashMb, 256)
        if (powerSave) maxHashMb = min(maxHashMb, 512)
        if (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) maxHashMb = min(maxHashMb, 512)
        if (thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) maxHashMb = min(maxHashMb, 384)
        val physicalCeiling = min(totalRamMb - max(512, totalRamMb / 4),
            availableRamMb - max(384, totalRamMb / 8)).coerceAtLeast(32).coerceAtMost(maxHashMb)
        var fraction = 0.40
        if (lowMemory) fraction = min(fraction, 0.16)
        if (powerSave) fraction = min(fraction, 0.28)
        if (thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) fraction = min(fraction, 0.32)
        if (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) fraction = min(fraction, 0.24)
        if (thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) fraction = min(fraction, 0.16)
        val hashMb = (((totalRamMb * fraction).toInt() / 64) * 64).coerceAtLeast(32).coerceAtMost(physicalCeiling)
        return threads.coerceIn(1, availableCores) to (hashCap?.let { min(hashMb, it) } ?: hashMb)
    }
    private fun nativeBackendLabel(profile: Pair<Int, Int>): String {
        val level = SettingsStore.get(context).settings.thinkingLevel
        val levelLabel = NativeEngineSelectionPolicy.thinkingLevelLabel(level)
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val thermalLimited = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                (powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >=
                    PowerManager.THERMAL_STATUS_MODERATE
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }
        val batteryLimited = powerManager?.isPowerSaveMode == true
        val cap = when {
            thermalLimited -> " · thermal-aware"
            batteryLimited -> " · battery-saver profile"
            else -> ""
        }
        return "$levelLabel · $activeNativeEngineName · Native ARM64 · ${profile.first}T/${profile.second}MB" + cap
    }

    private fun getCachedAnalysis(key: AnalysisCacheKey): AnalysisSnapshot? {
        synchronized(cacheLock) {
            return analysisCache[key]
        }
    }

    private fun putCachedAnalysis(key: AnalysisCacheKey, snapshot: AnalysisSnapshot) {
        synchronized(cacheLock) {
            analysisCache[key] = snapshot
        }
    }

    fun stopCurrentSearch() {
        synchronized(nativeRecoveryLock) {
            generation.incrementAndGet()
            latestAsyncRequest = null
            nativeRecoveryFuture?.cancel(false)
            nativeRecoveryFuture = null
        }
        requestActiveSearchStop()
    }

    /** Stops both UCI backends for DuckIdler without shutting down the reusable worker. */
    fun suspendForDuckIdler() {
        synchronized(nativeRecoveryLock) {
            generation.incrementAndGet()
            latestAsyncRequest = null
            nativeRecoveryFuture?.cancel(false)
            nativeRecoveryFuture = null
            executor.queue.clear()
            executor.purge()
        }
        requestActiveSearchStop()
        destroyProcess()
        wasmEngine.destroy()
        nativeFailed = false
        nativeFailureStreak = 0
        nextNativeRetryAtMs = 0L
        activeEngineMode = null
        activeBackendStatus = "DuckIdler idle"
        synchronized(cacheLock) { analysisCache.clear() }
    }

    private fun requestActiveSearchStop() {
        if (nativeSearchActive) {
            val searchGeneration = activeNativeSearchGeneration
            if (searchGeneration >= 0L &&
                nativeGoCommandGeneration == searchGeneration &&
                stopRequestedForGeneration != searchGeneration
            ) {
                stopRequestedForGeneration = searchGeneration
                nativeStopRequestedAtElapsedMs = SystemClock.elapsedRealtime()
                val sent = sendCommand("stop")
                Log.i("DuckChessEngine", "native_stop_requested generation=${searchGeneration} sent=${sent} pendingBestmoves=${pendingNativeBestMoves}")
                val activeProc = synchronized(processLock) { process }
                if (activeProc != null) {
                    armNativeStopAcknowledgementWatchdog(activeProc, searchGeneration)
                }
            }
        }
        if (wasmSearchActive) wasmEngine.sendCommand("stop")
    }

    internal fun analyzeAsync(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        continuous: Boolean = false,
        onUpdate: ((AnalysisSnapshot) -> Unit)? = null,
        onResult: (AnalysisSnapshot) -> Unit,
        hashMb: Int? = null,
        positionCommand: String? = null
    ) {
        synchronized(nativeRecoveryLock) {
            val reqGen = generation.incrementAndGet()
            val submittedAtElapsedMs = SystemClock.elapsedRealtime()
            val request = PendingAnalysisRequest(
                pos, movetimeMs, multipv, elo, continuous, onUpdate, onResult,
                reqGen, submittedAtElapsedMs, hashMb, positionCommand
            )
            Log.i("DuckChessEngine", "analysis_queued generation=${reqGen} continuous=${continuous} multipv=${multipv}")
            latestAsyncRequest = request
            nativeRecoveryFuture?.cancel(false)
            nativeRecoveryFuture = null
            requestActiveSearchStop()
            enqueueAnalysisRequest(request)
        }
    }

    /** Must be called while holding nativeRecoveryLock. */
    private fun enqueueAnalysisRequest(request: PendingAnalysisRequest) {
        executor.queue.clear()
        executor.purge()
        try {
            executor.execute {
                if (request.generation != generation.get()) return@execute
                Log.i("DuckChessEngine", "analysis_worker_started generation=${request.generation} queueWaitMs=${SystemClock.elapsedRealtime() - request.submittedAtElapsedMs}")
                val result = analyzeSync(
                    request.position,
                    request.movetimeMs,
                    request.multipv,
                    request.elo,
                    request.generation,
                    request.continuous,
                    request.onUpdate,
                    request.hashMb,
                    request.positionCommand
                )
                if (request.generation == generation.get()) {
                    request.onResult(result)
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun analyzeSync(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        reqGen: Long = generation.get(),
        continuous: Boolean = false,
        onUpdate: ((AnalysisSnapshot) -> Unit)? = null,
        hashMbOverride: Int? = null,
        positionCommand: String? = null
    ): AnalysisSnapshot {
        check(Thread.currentThread().name == ENGINE_WORKER_THREAD_NAME) {
            "Stockfish UCI reads must remain on the single engine worker"
        }
        val currentSettings = SettingsStore.get(context).settings
        val thinkingLevel = currentSettings.thinkingLevel
        // The selected Lite/Full backend is honored in every thinking level. Maximum and Ultra
        // keep full-strength continuous search settings without replacing the selected backend.
        val selectedMode = NativeEngineSelectionPolicy.selectedMode(currentSettings.engineMode)
        val selectedEngineKey = selectedMode + ":" + currentSettings.nativeEngineVersion +
            when (thinkingLevel) {
                "maximum" -> ":maximum"
                "ultra" -> ":ultra"
                else -> ""
            }
        wasmEngine.setPreferFullEngine(selectedMode == "full")
        if (selectedEngineKey != activeEngineMode) {
            activeEngineMode = selectedEngineKey
            clearNativeFailureState()
            destroyProcess()
            wasmEngine.destroy()
            synchronized(cacheLock) { analysisCache.clear() }
        }
        val requestedPv = multipv.coerceIn(1, MAX_MULTIPV)
        val clampedCacheMovetime = movetimeMs.coerceIn(50, 120_000)
        val effectivePositionCommand = positionCommand?.takeIf {
            NativeEngineSelectionPolicy.usesConfirmedMoveHistory(thinkingLevel) &&
                it.startsWith("position fen ") && it.length <= MAX_UCI_CMD_LEN
        } ?: "position fen ${pos.toFen()}"
        val cacheKey = AnalysisCacheKey(
            pos.toFen(), clampedCacheMovetime, requestedPv, elo, thinkingLevel,
            effectivePositionCommand
        )

        // A native crash is recoverable: retry after a bounded cooldown instead of
        // permanently pinning this engine selection to Lite until the user changes settings.
        val recoveryNowMs = SystemClock.elapsedRealtime()
        val canRetryNative = RustChessCore.shouldRetryNativeEngine(nativeRecoverySessionId, recoveryNowMs)
            ?: NativeEngineRecoveryPolicy.shouldRetry(recoveryNowMs, nextNativeRetryAtMs)
        if (selectedMode == "full" && nativeFailed && canRetryNative) nativeFailed = false
        // Never let a cached Lite result short-circuit a scheduled native Full recovery.
        if (!continuous && !(selectedMode == "full" &&
                (nativeFailed || nativeFailureStreak > 0)
            )
        ) {
            getCachedAnalysis(cacheKey)?.let { return it }
        }
        if (selectedMode == "full" && !nativeFailed &&
            ensureNativeStartedOnce(currentSettings.nativeEngineVersion, hashMbOverride)) {
            val profile = resourceProfile(hashMbOverride)
            activeBackendStatus = nativeBackendLabel(profile)
            try {
                val snapshot = runUciSearch(pos, movetimeMs, requestedPv, elo, reqGen, cacheKey, continuous, onUpdate, effectivePositionCommand
                clearNativeFailureState()
                return snapshot
            } catch (e: Exception) {
                if (reqGen != generation.get()) {
                    activeBackendStatus = "Native search superseded"
                    return AnalysisSnapshot(pos.toFen(), null, null, null, 0, emptyList())
                }
                recordNativeFailure("native search failed", e)
                activeBackendStatus = "Native Full failed · attempting stable native engine"
                destroyProcess()
                val stableFallbackReady = currentSettings.nativeEngineVersion == "pr" &&
                    ensureNativeStartedOnce("stable")
                if (stableFallbackReady) {
                    activeBackendStatus = nativeBackendLabel(resourceProfile(hashMbOverride))
                    try {
                        val snapshot = runUciSearch(pos, movetimeMs, requestedPv, elo, reqGen, cacheKey, continuous, onUpdate, effectivePositionCommand
                        clearNativeFailureState()
                        return snapshot
                    } catch (e: Exception) {
                        if (reqGen != generation.get()) {
                            activeBackendStatus = "Native search superseded"
                            return AnalysisSnapshot(pos.toFen(), null, null, null, 0, emptyList())
                        }
                        recordNativeFailure("stable native retry failed", e)
                        destroyProcess()
                    }
                }
            }
        } else if (selectedMode == "full" && !nativeFailed) {
            markNativeUnavailable("native Full process could not be started")
        }

        // During native Full recovery, use Lite for analysis and keep a scheduled retry
        // for the newest trusted position instead of waiting for another player move.
        if (selectedMode == "full" && nativeFailed) {
            wasmEngine.setPreferFullEngine(false)
            scheduleNativeRecovery(reqGen, pos.toFen())
        }

        val nativeFullPackagedAvailable = selectedMode == "full" &&
            StockfishEngineAssets.isNativeFullPackaged(context)
        val nativeFullRunnableAvailable = selectedMode == "full" &&
            StockfishEngineAssets.isNativeFullRunnable(context)
        val fullWasmAvailable = selectedMode == "full" && !nativeFailed &&
            StockfishEngineAssets.isFullInstalled(context)
        val wasmHashMb = resourceProfile().second.coerceAtMost(128)
        val recoverySuffix = if (selectedMode == "full" && nativeFailed) {
            val retryNowMs = SystemClock.elapsedRealtime()
            val remainingMs = RustChessCore.remainingNativeEngineRetryMs(nativeRecoverySessionId, retryNowMs)
                ?: NativeEngineRecoveryPolicy.remainingDelayMs(retryNowMs, nextNativeRetryAtMs)
            " · Full retry in ${((remainingMs + 999L) / 1000L)}s"
        } else ""
        val levelLabel = NativeEngineSelectionPolicy.thinkingLevelLabel(thinkingLevel)
        // Native Full is authoritative for every Full/Maximum/Ultra selection.
        // Never silently publish Lite/WASM moves when the native process is unavailable.
        if (selectedMode == "full") {
            activeBackendStatus = when {
                nativeFailed -> "${levelLabel} · NATIVE UNAVAILABLE · ${nativeFailureSummary()}${recoverySuffix}"
                nativeFullPackagedAvailable && !nativeFullRunnableAvailable ->
                    "${levelLabel} · NATIVE UNAVAILABLE · Full binary is packaged but not runnable"
                nativeFullRunnableAvailable ->
                    "${levelLabel} · NATIVE UNAVAILABLE · native process could not start"
                else -> "${levelLabel} · NATIVE UNAVAILABLE · Full ARM64 binary not found"
            }
            return AnalysisSnapshot(pos.toFen(), null, null, null, 0, emptyList())
        }

        val wasReady = wasmEngine.isReady
        if (wasReady || wasmEngine.ensureStarted()) {
            if (!wasReady) {
                configuredWasmSkill = -1
                configuredWasmHashMb = -1
                pendingWasmBestMoves = 0
                consecutiveWasmTimeouts = 0
                ChessPlusStorage.recordEvent(
                    context, "engine_start",
                    JSONObject()
                        .put("backend", if (selectedMode == "full") "full_wasm" else "lite_wasm")
                        .put("engine_name", if (selectedMode == "full") "Stockfish.js 19 Full" else "Stockfish.js 19 Lite")
                        .put("threads", 1)
                        .put("hash_mb", wasmHashMb)
                )
            }
            activeBackendStatus = when {
                fullWasmAvailable -> "$levelLabel · Stockfish 19 Full · WASM · 1T/${wasmHashMb}MB"
                selectedMode == "full" && nativeFailed ->
                    "$levelLabel · Stockfish 19 Lite · WASM fallback · ${nativeFailureSummary()} · 1T/${wasmHashMb}MB"
                selectedMode == "full" && nativeFullPackagedAvailable && !nativeFullRunnableAvailable ->
                    "$levelLabel · Stockfish 19 Lite · WASM fallback · Full is in APK but not runnable · 1T/${wasmHashMb}MB"
                selectedMode == "full" && nativeFullRunnableAvailable ->
                    "$levelLabel · Stockfish 19 Lite · WASM fallback · native Full is unavailable · 1T/${wasmHashMb}MB"
                selectedMode == "full" ->
                    "$levelLabel · Stockfish 19 Lite · WASM fallback · Full binary not found in this APK · 1T/${wasmHashMb}MB"
                else -> "$levelLabel · Stockfish 19 Lite · WASM · 1T/${wasmHashMb}MB"
            } + recoverySuffix
            try {
                val result = runWasmUciSearch(pos, movetimeMs, requestedPv, elo, reqGen, cacheKey, continuous, onUpdate, effectivePositionCommand
                consecutiveWasmTimeouts = 0
                return result
            } catch (e: Exception) {
                consecutiveWasmTimeouts++
                ChessPlusStorage.recordEvent(
                    context, "engine_failure",
                    JSONObject()
                        .put("backend", "wasm")
                        .put("selected_mode", selectedMode)
                        .put("thinking_level", thinkingLevel)
                        .put("failure_streak", consecutiveWasmTimeouts)
                        .put("exception_type", e.javaClass.simpleName)
                        .put("message", e.message?.take(256) ?: JSONObject.NULL)
                        .put("generation", reqGen)
                )
                val fatalError = !wasmEngine.isReady || e is WasmEngineFatalException
                if (fatalError || consecutiveWasmTimeouts >= 2) {
                    consecutiveWasmTimeouts = 0
                    configuredWasmSkill = -1
                    configuredWasmHashMb = -1
                    pendingWasmBestMoves = 0
                    wasmEngine.destroy()
                }
            }
        }
        activeBackendStatus = when {
            selectedMode == "full" && nativeFailed ->
                "${nativeFailureSummary()} · WASM fallback unavailable"
            selectedMode == "full" && nativeFullPackagedAvailable && !nativeFullRunnableAvailable ->
                "Full is in the APK but Android did not extract it · reinstall v2.14"
            selectedMode == "full" && nativeFullRunnableAvailable ->
                "Bundled Stockfish Full failed to launch · WASM fallback unavailable"
            selectedMode == "full" && fullWasmAvailable ->
                "Stockfish Full WASM failed to start · tactical fallback active"
            selectedMode == "full" ->
                "Stockfish Full is missing from this APK · tactical fallback active"
            else -> "Fallback tactical analyzer · Stockfish unavailable"
        } + recoverySuffix
        return fallback.analyze(pos, clampedCacheMovetime, requestedPv)
    }

    /**
     * Perform one bounded launch check per analysis request. Repeated five-second sleeps
     * blocked the single engine worker and made live position updates appear frozen.
     * Transient failures are retried by the recovery backoff on later fresh requests.
     */
    private fun ensureNativeStartedOnce(nativeEngineVersion: String, hashMbOverride: Int? = null): Boolean =
        ensureStarted(nativeEngineVersion, hashMbOverride)

    private fun clearNativeFailureState() {
        nativeFailed = false
        nativeFailureStreak = 0
        nextNativeRetryAtMs = 0L
        lastNativeFailureDetail = null
        lastNativeLaunchFailure = null
        RustChessCore.resetNativeEngineRecovery(nativeRecoverySessionId)
    }

    private fun markNativeUnavailable(reason: String) {
        recordNativeFailure(reason, null)
    }

    private fun recordNativeFailure(reason: String, error: Throwable?) {
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val fallbackStreak = (nativeFailureStreak + 1).coerceAtMost(6)
        val rustState = RustChessCore.recordNativeEngineFailure(nativeRecoverySessionId, nowElapsedMs)
        val streak = rustState?.getOrNull(0)?.toInt()?.coerceIn(1, 6) ?: fallbackStreak
        val retryAt = rustState?.getOrNull(1) ?: (nowElapsedMs + NativeEngineRecoveryPolicy.retryDelayMs(streak))
        val delayMs = (retryAt - nowElapsedMs).coerceAtLeast(0L)
        nativeFailureStreak = streak
        nextNativeRetryAtMs = retryAt
        nativeFailed = true
        lastNativeFailureDetail = "$reason: ${error?.message ?: lastNativeLaunchFailure ?: "no additional error detail"}"
        ChessPlusStorage.recordEvent(
            context, "engine_failure",
            JSONObject()
                .put("backend", "native_full")
                .put("reason", reason.take(160))
                .put("exception_type", error?.javaClass?.simpleName ?: JSONObject.NULL)
                .put("message", error?.message?.take(256) ?: JSONObject.NULL)
                .put("failure_streak", streak)
                .put("retry_delay_ms", delayMs)
                .put("native_engine", activeNativeEngineName)
                .put("thinking_level", SettingsStore.get(context).settings.thinkingLevel)
                .put("generation", generation.get())
        )
        if (error == null) Log.w("DuckChessEngine", "$reason; retry in ${delayMs}ms")
        else Log.e("DuckChessEngine", "$reason; retry in ${delayMs}ms", error)
        activeBackendStatus = "Stockfish Full recovering · retry in ${delayMs / 1000}s"
    }

    private fun nativeFailureSummary(): String {
        val detail = lastNativeFailureDetail.orEmpty().lowercase()
        return when {
            detail.contains("permission denied") || detail.contains("eacces") || detail.contains("not readable/executable") -> "Full launch blocked"
            detail.contains("no executable") || detail.contains("binary does not exist") -> "Full binary missing"
            detail.contains("exec format") || detail.contains("wrong elf") || detail.contains("abi mismatch") -> "Full binary incompatible"
            detail.contains("stream closed") -> "Full UCI stream closed"
            detail.contains("process exited") -> "Full process exited"
            detail.contains("handshake") || detail.contains("ready") || detail.contains("deadline") -> "Full engine stalled"
            detail.contains("search") -> "Full search failed"
            detail.contains("launch") || detail.contains("could not be started") || detail.contains("cannot run program") -> "Full launch failed"
            else -> "Full engine recovering"
        }
    }

    /**
     * A continuous Lite fallback must not make Full recovery wait until the player moves.
     * Stop that fallback search after the backoff expires and retry the same trusted FEN.
     * Any newer board request cancels this scheduled retry and always wins.
     */
    private fun scheduleNativeRecovery(expectedGeneration: Long, expectedFen: String) {
        val request = latestAsyncRequest ?: return
        if (request.generation != expectedGeneration || request.position.toFen() != expectedFen) return
        val delayMs = (nextNativeRetryAtMs - SystemClock.elapsedRealtime()).coerceAtLeast(250L)
        synchronized(nativeRecoveryLock) {
            nativeRecoveryFuture?.cancel(false)
            nativeRecoveryFuture = try {
                watchdog.schedule({
                    synchronized(nativeRecoveryLock) {
                        val latest = latestAsyncRequest
                        if (generation.get() == expectedGeneration &&
                            latest != null && latest.generation == expectedGeneration &&
                            latest.position.toFen() == expectedFen
                        ) {
                            Log.i("DuckChessEngine", "Retrying native Full for the latest trusted position after cooldown")
                            // Reentrant monitor: analyzeAsync installs the new generation
                            // before any user position update can enter this critical section.
                            analyzeAsync(
                                latest.position,
                                latest.movetimeMs,
                                latest.multipv,
                                latest.elo,
                                latest.continuous,
                                latest.onUpdate,
                                latest.onResult,
                                latest.hashMb,
                                latest.positionCommand
                            )
                        }
                    }
                }, delayMs, TimeUnit.MILLISECONDS)
            } catch (_: RejectedExecutionException) {
                null
            }
        }
    }

    private fun ensureStarted(nativeEngineVersion: String, hashMbOverride: Int? = null): Boolean {
        lastNativeLaunchFailure = null
        val launchStartedAtMs = SystemClock.elapsedRealtime()
        val existing = synchronized(processLock) { process }
        if (existing != null) {
            val ready = synchronized(processLock) {
                existing.isAlive && writer != null && reader != null
            }
            if (ready) {
                val desiredProfile = resourceProfile(hashMbOverride)
                if (configuredNativeThreads == desiredProfile.first &&
                    configuredNativeHashMb == desiredProfile.second
                ) {
                    Log.i("DuckChessEngine", "native_process_reused warmReadyMs=${SystemClock.elapsedRealtime() - launchStartedAtMs} threads=${configuredNativeThreads} hashMb=${configuredNativeHashMb}")
                    return true
                }
                Log.i("DuckChessEngine", "native_resource_profile_refresh oldThreads=${configuredNativeThreads} oldHashMb=${configuredNativeHashMb} newThreads=${desiredProfile.first} newHashMb=${desiredProfile.second}")
            }
            destroyProcess()
        }
        val requestedBinary = if (
            nativeEngineVersion == "pr" && StockfishPrEngineAssets.isInstalled(context)
        ) {
            StockfishPrEngineAssets.nativeBinary(context)
        } else {
            null
        }
        val stableBinary = StockfishEngineAssets.resolveNativeFullBinary(context)
        val bin = requestedBinary ?: stableBinary ?: run {
            lastNativeLaunchFailure = "No executable Stockfish 19 Full ARM64 binary is available in Android nativeLibraryDir"
            Log.w("DuckChessEngine", lastNativeLaunchFailure!!)
            return false
        }
        if (!bin.exists()) {
            lastNativeLaunchFailure = "Selected Full executable does not exist: ${bin.absolutePath}"
            if (requestedBinary != null) return ensureStarted("stable", hashMbOverride)
            return false
        }
        if (!bin.canRead() || !bin.canExecute()) {
            lastNativeLaunchFailure = "Full executable is not readable/executable in Android nativeLibraryDir: ${bin.absolutePath}"
            Log.e("DuckChessEngine", "${lastNativeLaunchFailure}; size=${bin.length()}, readable=${bin.canRead()}, executable=${bin.canExecute()}, sdk=${Build.VERSION.SDK_INT}, abis=${Build.SUPPORTED_ABIS.joinToString()}")
            if (requestedBinary != null && requestedBinary != stableBinary) return ensureStarted("stable", hashMbOverride)
            return false
        }
        return try {
            Log.i("DuckChessEngine", "Starting native Stockfish: path=${bin.absolutePath}, bytes=${bin.length()}, sdk=${Build.VERSION.SDK_INT}, abis=${Build.SUPPORTED_ABIS.joinToString()}")
            val pb = ProcessBuilder(bin.absolutePath)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            Log.i("DuckChessEngine", "native_process_started launchMs=${SystemClock.elapsedRealtime() - launchStartedAtMs} bytes=${bin.length()}")
            val r = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8))
            val w = BufferedWriter(OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8))
            synchronized(processLock) {
                process = proc
                reader = r
                writer = w
                pendingNativeBestMoves = 0
            }

            sendCommandChecked("uci")
            var gotUciOk = false
            var detectedEngineName: String? = null
            var detectedEvalFile: String? = null
            var detectedEvalFileSmall: String? = null
            val uciDeadline = System.currentTimeMillis() + 5_000L
            withNativeWatchdog(proc, uciDeadline) {
                while (System.currentTimeMillis() < uciDeadline) {
                    val line = readBoundedNativeLine(r, uciDeadline) ?: break
                    if (line.startsWith("id name ")) {
                        detectedEngineName = line.removePrefix("id name ").trim().take(100)
                    }
                    if (line.startsWith("option name EvalFile ")) {
                        detectedEvalFile = line.substringAfter(" default ", "").trim().take(160)
                    }
                    if (line.startsWith("option name EvalFileSmall ")) {
                        detectedEvalFileSmall = line.substringAfter(" default ", "").trim().take(160)
                    }
                    if (line.trim() == "uciok") {
                        gotUciOk = true
                        break
                    }
                }
            }
            if (!gotUciOk) {
                lastNativeLaunchFailure = "Native Stockfish UCI handshake timed out from ${bin.absolutePath}"
                Log.e("DuckChessEngine", lastNativeLaunchFailure!!)
                destroyProcess()
                return if (nativeEngineVersion == "pr") ensureStarted("stable", hashMbOverride) else false
            }
            activeNativeEngineName = detectedEngineName?.takeIf { it.isNotBlank() }
                ?: "Unidentified Stockfish native"
            activeNativeEvalFile = detectedEvalFile?.takeIf { it.isNotBlank() } ?: "not reported"
            activeNativeEvalFileSmall = detectedEvalFileSmall?.takeIf { it.isNotBlank() } ?: "not reported"
            val profile = resourceProfile(hashMbOverride)
            sendCommandChecked("setoption name Threads value ${profile.first}")
            sendCommandChecked("setoption name Hash value ${profile.second}")
            sendCommandChecked("setoption name Skill Level value 20")
            sendCommandChecked("setoption name UCI_LimitStrength value false")
            sendCommandChecked("setoption name MultiPV value 1")
            sendCommandChecked("setoption name UCI_ShowWDL value true")
            sendCommandChecked("setoption name Ponder value false")
            if (!awaitNativeReady(proc, r, 12_000L)) {
                lastNativeLaunchFailure = "Native Stockfish initial resource allocation/isready handshake timed out from ${bin.absolutePath}"
                Log.e("DuckChessEngine", lastNativeLaunchFailure!!)
                destroyProcess()
                return if (nativeEngineVersion == "pr") ensureStarted("stable", hashMbOverride) else false
            }
            configuredNativeThreads = profile.first
            configuredNativeHashMb = profile.second
            configuredElo = Int.MIN_VALUE
            ChessPlusStorage.recordEvent(
                context, "engine_start",
                JSONObject()
                    .put("backend", "native_full")
                    .put("engine_name", activeNativeEngineName)
                    .put("eval_file", activeNativeEvalFile)
                    .put("eval_file_small", activeNativeEvalFileSmall)
                    .put("engine_version_selection", nativeEngineVersion)
                    .put("threads", profile.first)
                    .put("hash_mb", profile.second)
            )
            true
        } catch (error: Exception) {
            lastNativeLaunchFailure = "${error.javaClass.simpleName}: ${error.message ?: "Could not launch native Stockfish"}"
            Log.e("DuckChessEngine", "Could not launch native Stockfish from ${bin.absolutePath}; size=${bin.length()}, readable=${bin.canRead()}, executable=${bin.canExecute()}, sdk=${Build.VERSION.SDK_INT}, abis=${Build.SUPPORTED_ABIS.joinToString()}; using the fallback engine.", error)
            destroyProcess()
            if (requestedBinary != null && requestedBinary != stableBinary) {
                return ensureStarted("stable", hashMbOverride)
            }
            false
        }
    }

    private inline fun <T> withNativeWatchdog(proc: Process, deadlineMs: Long, block: () -> T): T {
        val guard = armNativeWatchdog(proc, deadlineMs)
        return try {
            block()
        } finally {
            guard?.cancel(false)
        }
    }

    private fun armNativeWatchdog(expectedProc: Process, deadlineMs: Long): ScheduledFuture<*>? {
        val delayMs = (deadlineMs - System.currentTimeMillis() + 50L).coerceAtLeast(1L)
        return try {
            watchdog.schedule({
                val cur = synchronized(processLock) { process }
                if (cur === expectedProc) {
                    destroyProcess(expectedProc)
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    private fun armNativeStopAcknowledgementWatchdog(expectedProcess: Process, expectedSearchGeneration: Long): ScheduledFuture<*>? {
        nativeStopAcknowledgementFuture?.cancel(false)
        return try {
            watchdog.schedule({
                val sameProcess = synchronized(processLock) { process === expectedProcess }
                if (sameProcess && NativeEngineStopPolicy.shouldRestart(
                        expectedSearchGeneration, generation.get(), pendingNativeBestMoves, nativeSearchActive
                    )
                ) {
                    Log.w("DuckChessEngine", "Native Stockfish did not acknowledge stop within ${NativeEngineStopPolicy.ACK_TIMEOUT_MS}ms; terminating stuck process")
                    destroyProcess(expectedProcess)
                }
            }, NativeEngineStopPolicy.ACK_TIMEOUT_MS, TimeUnit.MILLISECONDS).also {
                nativeStopAcknowledgementFuture = it
            }
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    private fun readBoundedNativeLine(r: BufferedReader, deadlineMs: Long): String? {
        if (System.currentTimeMillis() >= deadlineMs) {
            throw IOException("Native Stockfish read deadline exceeded")
        }
        val sb = StringBuilder(128)
        var overflowed = false
        var discarded = 0
        while (true) {
            val ch = r.read()
            if (ch == -1) {
                val active = synchronized(processLock) { process }
                val alive = active?.isAlive == true
                val exitCode = if (active != null && !alive) {
                    try { active.exitValue() } catch (_: IllegalThreadStateException) { null }
                } else null
                val state = when {
                    exitCode != null -> "process exited with code $exitCode"
                    alive -> "output stream closed while process still reported alive"
                    else -> "output stream closed after process teardown"
                }
                throw IOException("Native Stockfish UCI $state")
            }
            if (ch == '\n'.code) {
                return if (overflowed) "" else sb.toString()
            }
            if (ch == '\r'.code) {
                continue
            }
            if (!overflowed) {
                if (sb.length < MAX_UCI_LINE_LEN) {
                    sb.append(ch.toChar())
                } else {
                    overflowed = true
                    sb.setLength(0)
                }
            } else {
                discarded++
                if ((discarded and 0xFF) == 0 && System.currentTimeMillis() >= deadlineMs) {
                    throw IOException("Native Stockfish oversized line deadline exceeded")
                }
            }
        }
    }

    private fun runUciSearch(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        reqGen: Long,
        cacheKey: AnalysisCacheKey,
        continuous: Boolean = false,
        onUpdate: ((AnalysisSnapshot) -> Unit)? = null,
        positionCommand: String? = null
    ): AnalysisSnapshot {
        val legalCount = pos.legalMoves().size

        val (proc, r) = synchronized(processLock) {
            val p = process ?: throw IOException("Native Stockfish process unavailable")
            val rd = reader ?: throw IOException("Native Stockfish reader unavailable")
            p to rd
        }
        val preparationStartedAtMs = SystemClock.elapsedRealtime()

        if (pendingNativeBestMoves > 0) {
            val drainStartedAtMs = SystemClock.elapsedRealtime()
            val drainDeadline = System.currentTimeMillis() + 1500L
            withNativeWatchdog(proc, drainDeadline) {
                while (pendingNativeBestMoves > 0 && System.currentTimeMillis() < drainDeadline) {
                    val line = readBoundedNativeLine(r, drainDeadline)
                        ?: throw IOException("Native Stockfish stream closed during drain")
                    if (line.startsWith("bestmove ")) {
                        pendingNativeBestMoves = (pendingNativeBestMoves - 1).coerceAtLeast(0)
                        if (stopRequestedForGeneration >= 0L) {
                            Log.i("DuckChessEngine", "native_stop_acknowledged generation=${stopRequestedForGeneration} stopWaitMs=${SystemClock.elapsedRealtime() - nativeStopRequestedAtElapsedMs}")
                            stopRequestedForGeneration = -1L
                            nativeStopRequestedAtElapsedMs = 0L
                        }
                    }
                }
            }
            Log.i("DuckChessEngine", "native_stop_drain_complete drainMs=${SystemClock.elapsedRealtime() - drainStartedAtMs} pendingBestmoves=${pendingNativeBestMoves}")
            if (pendingNativeBestMoves > 0) {
                throw IOException("Native Stockfish failed to drain pending bestmove")
            }
        }

        if (!awaitNativeReady(proc, r, 5_000L)) {
            throw IOException("Native Stockfish failed isready sync")
        }

        // Threads and Hash remain stable for this process lifetime. Re-sizing Hash during
        // live position updates can stall UCI and discard useful transposition data.
        val profile = configuredNativeThreads to configuredNativeHashMb
        if (profile.first !in 1..16 || profile.second < 32) {
            throw IOException("Native Stockfish resource profile was not initialized")
        }
        activeBackendStatus = nativeBackendLabel(profile)

        if (elo != configuredElo) {
            if (elo == null) {
                sendCommandChecked("setoption name UCI_LimitStrength value false")
                sendCommandChecked("setoption name Skill Level value 20")
            } else {
                val clamped = elo.coerceIn(1320, 3190)
                sendCommandChecked("setoption name UCI_LimitStrength value true")
                sendCommandChecked("setoption name UCI_Elo value $clamped")
            }
            configuredElo = elo
        }

        val fullStrengthLevel = SettingsStore.get(context).settings.thinkingLevel == "maximum" ||
            SettingsStore.get(context).settings.thinkingLevel == "ultra"
        val searchPv = if (fullStrengthLevel) 1 else multipv.coerceIn(1, min(MAX_MULTIPV, legalCount.coerceAtLeast(1)))
        sendCommandChecked("setoption name MultiPV value $searchPv")
        val safePositionCommand = positionCommand
            ?.takeIf { it.startsWith("position fen ") && it.length <= MAX_UCI_CMD_LEN }
            ?: "position fen ${pos.toFen()}"
        sendCommandChecked(safePositionCommand)
        val clampedMovetime = movetimeMs.coerceIn(50, 120_000)
        activeNativeSearchGeneration = reqGen
        nativeSearchActive = true
        var sentStop = false
        try {
            pendingNativeBestMoves++
            val goSentAtMs = SystemClock.elapsedRealtime()
            sendCommandChecked(if (continuous) "go infinite" else "go movetime $clampedMovetime")
            nativeGoCommandGeneration = reqGen
            Log.i("DuckChessEngine", "native_go_sent generation=${reqGen} preparationMs=${goSentAtMs - preparationStartedAtMs} continuous=${continuous} movetimeMs=${clampedMovetime}")
            // Close the stop-before-go race without sending a second stop if the caller
            // already stopped this exact search while its replacement was being queued.
            if (reqGen != generation.get()) {
                if (stopRequestedForGeneration != reqGen) {
                    stopRequestedForGeneration = reqGen
                    nativeStopRequestedAtElapsedMs = SystemClock.elapsedRealtime()
                    val sent = sendCommand("stop")
                    Log.i("DuckChessEngine", "native_stop_requested generation=${reqGen} sent=${sent} phase=go_race")
                    armNativeStopAcknowledgementWatchdog(proc, reqGen)
                }
                sentStop = true
            }

            val pvMap = HashMap<Int, EngineLine>()
            var firstInfoLogged = false
            val turnSign = if (pos.whiteToMove) 1 else -1
            var bestMove: String? = null
            var gotBestMove = false
            var noLegalBestMove = false
            var sawMateZero = false
            // Continuous searches have no time ceiling: they end only when a newer position,
            // settings change or explicit stop advances the request generation. The idle watchdog
            // remains a recovery guard for a genuinely stalled native process.
            val timeoutAt = if (continuous) Long.MAX_VALUE else System.currentTimeMillis() + clampedMovetime + 2500L

            var lastUpdateAt = 0L
            var idleGuard = if (continuous) {
                armNativeWatchdog(proc, System.currentTimeMillis() + CONTINUOUS_IDLE_TIMEOUT_MS)
            } else null
            val fixedTimeoutGuard = if (continuous) null else armNativeWatchdog(proc, timeoutAt)
            try {
                    while (continuous || System.currentTimeMillis() < timeoutAt) {
                        if (!sentStop && reqGen != generation.get()) {
                            if (stopRequestedForGeneration != reqGen) {
                                stopRequestedForGeneration = reqGen
                                nativeStopRequestedAtElapsedMs = SystemClock.elapsedRealtime()
                                val sent = sendCommand("stop")
                                Log.i("DuckChessEngine", "native_stop_requested generation=${reqGen} sent=${sent} phase=search_loop")
                                armNativeStopAcknowledgementWatchdog(proc, reqGen)
                            }
                            sentStop = true
                        }
                        val line = readBoundedNativeLine(r, timeoutAt) ?: break
                        if (continuous) {
                            idleGuard?.cancel(false)
                            idleGuard = armNativeWatchdog(proc, System.currentTimeMillis() + CONTINUOUS_IDLE_TIMEOUT_MS)
                        }
                        if (line.startsWith("info ")) {
                            if (uciLineReportsMateZero(line)) sawMateZero = true
                            if (line.contains(" pv ")) {
                                val parsed = parseInfoLine(pos, line, turnSign)
                                if (parsed != null) {
                                    pvMap[parsed.rank] = parsed
                                    if (!firstInfoLogged) {
                                        firstInfoLogged = true
                                        Log.i("DuckChessEngine", "native_first_info generation=${reqGen} firstInfoMs=${SystemClock.elapsedRealtime() - goSentAtMs} depth=${parsed.depth}")
                                    }
                                    val now = System.currentTimeMillis()
                                    if (onUpdate != null && now - lastUpdateAt >= LIVE_UPDATE_INTERVAL_MS && reqGen == generation.get()) {
                                        lastUpdateAt = now
                                        onUpdate(buildSnapshotFromPvMap(pos, pvMap, null, multipv))
                                    }
                                }
                            }
                        } else if (line.startsWith("bestmove ")) {
                            pendingNativeBestMoves = (pendingNativeBestMoves - 1).coerceAtLeast(0)
                            if (stopRequestedForGeneration == reqGen) {
                                Log.i("DuckChessEngine", "native_stop_acknowledged generation=${reqGen} stopWaitMs=${SystemClock.elapsedRealtime() - nativeStopRequestedAtElapsedMs}")
                                stopRequestedForGeneration = -1L
                                nativeStopRequestedAtElapsedMs = 0L
                            }
                            gotBestMove = true
                            val parts = line.split(Regex("\\s+"))
                            noLegalBestMove = parts.getOrNull(1) == "(none)"
                            if (parts.size >= 2 && parts[1] != "(none)") {
                                bestMove = pos.parseUciMove(parts[1])?.uci()
                            }
                            break
                        }
                    }
            } finally {
                idleGuard?.cancel(false)
                fixedTimeoutGuard?.cancel(false)
            }

            if (!gotBestMove && (pvMap.isEmpty() || continuous)) {
                throw IOException("Native Stockfish ended continuous search before a clean bestmove")
            }

            val baseSnapshot = buildSnapshotFromPvMap(pos, pvMap, bestMove, multipv)
            val snapshot = if (sawMateZero && gotBestMove && noLegalBestMove) {
                baseSnapshot.copy(evaluation = EvalScore(EvalType.MATE, 0), isCheckmate = true)
            } else baseSnapshot
            if (!sentStop && gotBestMove && reqGen == generation.get() && snapshot.bestMove != null) {
                putCachedAnalysis(cacheKey, snapshot)
            }
            return snapshot
        } finally {
            nativeStopAcknowledgementFuture?.cancel(false)
            nativeStopAcknowledgementFuture = null
            if (stopRequestedForGeneration == reqGen) {
                stopRequestedForGeneration = -1L
                nativeStopRequestedAtElapsedMs = 0L
            }
            activeNativeSearchGeneration = -1L
            nativeGoCommandGeneration = -1L
            nativeSearchActive = false
        }
    }

    private fun awaitNativeReady(proc: Process, r: BufferedReader, timeoutMs: Long): Boolean {
        val readyStartedAtMs = SystemClock.elapsedRealtime()
        sendCommandChecked("isready")
        val deadline = System.currentTimeMillis() + timeoutMs
        val ready = withNativeWatchdog(proc, deadline) {
            var ok = false
            while (System.currentTimeMillis() < deadline) {
                val line = readBoundedNativeLine(r, deadline) ?: break
                if (line.startsWith("bestmove ")) {
                    pendingNativeBestMoves = (pendingNativeBestMoves - 1).coerceAtLeast(0)
                }
                if (line.trim() == "readyok") {
                    ok = true
                    break
                }
            }
            ok
        }
        Log.i("DuckChessEngine", "native_ready_sync readyMs=${SystemClock.elapsedRealtime() - readyStartedAtMs} ready=${ready}")
        return ready
    }

    private fun awaitWasmReady(timeoutMs: Long): Boolean {
        wasmEngine.sendCommand("isready")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            when (val ev = wasmEngine.pollEvent(100L)) {
                null -> continue
                is WebViewStockfishEngine.EngineEvent.Error -> return false
                WebViewStockfishEngine.EngineEvent.Booted -> continue
                is WebViewStockfishEngine.EngineEvent.UciLine -> {
                    val line = ev.text
                    if (line.startsWith("bestmove ")) {
                        pendingWasmBestMoves = (pendingWasmBestMoves - 1).coerceAtLeast(0)
                    }
                    if (line.trim() == "readyok") return true
                }
            }
        }
        return false
    }

    private fun runWasmUciSearch(
        pos: ChessPosition,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        reqGen: Long,
        cacheKey: AnalysisCacheKey,
        continuous: Boolean = false,
        onUpdate: ((AnalysisSnapshot) -> Unit)? = null,
        positionCommand: String? = null
    ): AnalysisSnapshot {
        val legalCount = pos.legalMoves().size

        // Drain any pending bestmove from a previously interrupted search BEFORE sending isready
        if (pendingWasmBestMoves > 0) {
            wasmEngine.sendCommand("stop")
            val drainDeadline = System.currentTimeMillis() + 1800L
            while (pendingWasmBestMoves > 0 && System.currentTimeMillis() < drainDeadline) {
                when (val ev = wasmEngine.pollEvent(80L)) {
                    null -> continue
                    is WebViewStockfishEngine.EngineEvent.Error -> throw WasmEngineFatalException(ev.reason)
                    WebViewStockfishEngine.EngineEvent.Booted -> continue
                    is WebViewStockfishEngine.EngineEvent.UciLine -> {
                        if (ev.text.startsWith("bestmove ")) {
                            pendingWasmBestMoves = (pendingWasmBestMoves - 1).coerceAtLeast(0)
                        }
                    }
                }
            }
            if (pendingWasmBestMoves > 0) {
                throw IOException("WASM Stockfish failed to drain pending bestmove")
            }
        }

        if (!awaitWasmReady(2200L)) {
            throw WasmEngineFatalException("WASM Stockfish failed isready sync")
        }
        if (pendingWasmBestMoves == 0) {
            wasmEngine.clearPendingEvents()
        }

        // stockfish.wasm supports Skill Level (0..20), NOT UCI_LimitStrength / UCI_Elo
        // Stockfish.js Lite and Full expose the same Skill Level range (0..20).
        // The UI maps its approximate 200..3150 strength scale onto that range.
        val targetSkill = if (elo == null) {
            20
        } else {
            (((elo.coerceIn(200, 3150) - 200) * 20) / (3150 - 200)).coerceIn(0, 20)
        }
        if (targetSkill != configuredWasmSkill) {
            wasmEngine.sendCommand("setoption name Skill Level value $targetSkill")
            configuredWasmSkill = targetSkill
        }

        wasmEngine.sendCommand("setoption name UCI_ShowWDL value true")
        val searchPv = multipv.coerceIn(1, min(MAX_MULTIPV, legalCount.coerceAtLeast(1)))
        val wasmHashMb = resourceProfile().second.coerceAtMost(128)
        if (wasmHashMb != configuredWasmHashMb) {
            wasmEngine.sendCommand("setoption name Hash value $wasmHashMb")
            configuredWasmHashMb = wasmHashMb
        }
        wasmEngine.sendCommand("setoption name MultiPV value $searchPv")
        val safePositionCommand = positionCommand
                ?.takeIf { it.startsWith("position fen ") && it.length <= MAX_UCI_CMD_LEN }
                ?: "position fen ${pos.toFen()}"
            wasmEngine.sendCommand(safePositionCommand)
        val clampedMovetime = movetimeMs.coerceIn(80, 120_000)
        wasmSearchActive = true
        var sentStop = false
        var stopRequestedAtMs = 0L
        try {
            pendingWasmBestMoves++
            wasmEngine.sendCommand(if (continuous) "go infinite" else "go movetime $clampedMovetime")
            // Mirror the native stop-before-go guard for the WASM engine path.
            if (reqGen != generation.get()) {
                wasmEngine.sendCommand("stop")
                sentStop = true
                stopRequestedAtMs = System.currentTimeMillis()
            }

            val pvMap = HashMap<Int, EngineLine>()
            val turnSign = if (pos.whiteToMove) 1 else -1
            var bestMove: String? = null
            var gotBestMove = false
            var noLegalBestMove = false
            var sawMateZero = false
            val timeoutAt = if (continuous) Long.MAX_VALUE else System.currentTimeMillis() + clampedMovetime + 2800L

            var lastUpdateAt = 0L
            var lastEngineActivityAt = System.currentTimeMillis()
            while (continuous || System.currentTimeMillis() < timeoutAt) {
                if (!sentStop && reqGen != generation.get()) {
                    wasmEngine.sendCommand("stop")
                    sentStop = true
                    stopRequestedAtMs = System.currentTimeMillis()
                }
                val ev = wasmEngine.pollEvent(100L)
                if (sentStop && !gotBestMove && stopRequestedAtMs > 0L &&
                    System.currentTimeMillis() - stopRequestedAtMs > NativeEngineStopPolicy.ACK_TIMEOUT_MS
                ) {
                    throw WasmEngineFatalException("WASM Stockfish did not acknowledge stop within ${NativeEngineStopPolicy.ACK_TIMEOUT_MS}ms")
                }
                if (ev == null) {
                    if (continuous && System.currentTimeMillis() - lastEngineActivityAt > CONTINUOUS_IDLE_TIMEOUT_MS) {
                        throw WasmEngineFatalException("WASM Stockfish stopped streaming analysis")
                    }
                    continue
                }
                lastEngineActivityAt = System.currentTimeMillis()
                when (ev) {
                    is WebViewStockfishEngine.EngineEvent.Error -> throw WasmEngineFatalException(ev.reason)
                    WebViewStockfishEngine.EngineEvent.Booted -> continue
                    is WebViewStockfishEngine.EngineEvent.UciLine -> {
                        val line = ev.text
                        if (line.startsWith("info ")) {
                            if (uciLineReportsMateZero(line)) sawMateZero = true
                            if (line.contains(" pv ")) {
                                val parsed = parseInfoLine(pos, line, turnSign)
                                if (parsed != null) {
                                    pvMap[parsed.rank] = parsed
                                    val now = System.currentTimeMillis()
                                    if (onUpdate != null && now - lastUpdateAt >= LIVE_UPDATE_INTERVAL_MS && reqGen == generation.get()) {
                                        lastUpdateAt = now
                                        onUpdate(buildSnapshotFromPvMap(pos, pvMap, null, multipv))
                                    }
                                }
                            }
                        } else if (line.startsWith("bestmove ")) {
                            pendingWasmBestMoves = (pendingWasmBestMoves - 1).coerceAtLeast(0)
                            gotBestMove = true
                            val parts = line.split(Regex("\\s+"))
                            noLegalBestMove = parts.getOrNull(1) == "(none)"
                            if (parts.size >= 2 && parts[1] != "(none)") {
                                bestMove = pos.parseUciMove(parts[1])?.uci()
                            }
                            break
                        }
                    }
                }
            }

            if (!gotBestMove && (pvMap.isEmpty() || continuous)) {
                throw IOException("WASM Stockfish ended continuous search before a clean bestmove")
            }

            val baseSnapshot = buildSnapshotFromPvMap(pos, pvMap, bestMove, multipv)
            val snapshot = if (sawMateZero && gotBestMove && noLegalBestMove) {
                baseSnapshot.copy(evaluation = EvalScore(EvalType.MATE, 0), isCheckmate = true)
            } else baseSnapshot
            if (!sentStop && gotBestMove && reqGen == generation.get() && snapshot.bestMove != null) {
                putCachedAnalysis(cacheKey, snapshot)
            }
            return snapshot
        } finally {
            wasmSearchActive = false
        }
    }

    private fun buildSnapshotFromPvMap(
        pos: ChessPosition,
        pvMap: Map<Int, EngineLine>,
        bestMove: String?,
        multipv: Int
    ): AnalysisSnapshot {
        val ordered = pvMap.entries.sortedBy { it.key }.map { it.value }
        val suggestions = NativeLivePipeline.classifyEngineLines(
            pos.toFen(), ordered, multipv.coerceIn(1, MAX_MULTIPV)
        ).orEmpty()
        val top = ordered.firstOrNull()
        val validatedBestMoveObj = bestMove?.let { pos.parseUciMove(it) }
            ?: top?.move?.let { pos.parseUciMove(it) }
        val chosenBest = validatedBestMoveObj?.uci()
        val chosenSan = validatedBestMoveObj?.let { pos.toSan(it) }

        return AnalysisSnapshot(
            fen = pos.toFen(),
            bestMove = chosenBest,
            bestSan = chosenSan,
            evaluation = top?.evaluation,
            depth = top?.depth ?: 0,
            suggestions = suggestions,
            telemetry = top?.telemetry
        )
    }

    private fun uciLineReportsMateZero(line: String): Boolean {
        if (!line.startsWith("info ") || line.length > MAX_UCI_LINE_LEN) return false
        val tokens = line.trim().split(Regex("\\s+"))
        val scoreIndex = tokens.indexOf("score")
        return scoreIndex >= 0 && scoreIndex + 2 < tokens.size &&
            tokens[scoreIndex + 1] == "mate" && tokens[scoreIndex + 2] == "0"
    }

    private fun parseInfoLine(pos: ChessPosition, line: String, turnSign: Int): EngineLine? {
        if (line.length > MAX_UCI_LINE_LEN) return null
        val tokens = line.trim().split(' ')
        var depth = 0
        var selDepth = 0
        var nodes = 0L
        var nodesPerSecond = 0L
        var hashFullPermille = 0
        var tablebaseHits = 0L
        var elapsedMs = 0L
        var multipv = 1
        var eval: EvalScore? = null
        var whiteExpectedScore: Float? = null
        var pvStart = -1
        var i = 1
        while (i < tokens.size) {
            when (tokens[i]) {
                "depth" -> if (i + 1 < tokens.size) {
                    depth = (tokens[i + 1].toIntOrNull() ?: depth).coerceIn(0, MAX_DEPTH)
                    i++
                }
                "seldepth" -> if (i + 1 < tokens.size) {
                    selDepth = (tokens[i + 1].toIntOrNull() ?: selDepth).coerceIn(0, MAX_DEPTH)
                    i++
                }
                "nodes" -> if (i + 1 < tokens.size) {
                    nodes = (tokens[i + 1].toLongOrNull() ?: nodes).coerceAtLeast(0L)
                    i++
                }
                "nps" -> if (i + 1 < tokens.size) {
                    nodesPerSecond = (tokens[i + 1].toLongOrNull() ?: nodesPerSecond).coerceAtLeast(0L)
                    i++
                }
                "hashfull" -> if (i + 1 < tokens.size) {
                    hashFullPermille = (tokens[i + 1].toIntOrNull() ?: hashFullPermille).coerceIn(0, 1_000)
                    i++
                }
                "tbhits" -> if (i + 1 < tokens.size) {
                    tablebaseHits = (tokens[i + 1].toLongOrNull() ?: tablebaseHits).coerceAtLeast(0L)
                    i++
                }
                "time" -> if (i + 1 < tokens.size) {
                    elapsedMs = (tokens[i + 1].toLongOrNull() ?: elapsedMs).coerceAtLeast(0L)
                    i++
                }
                "multipv" -> if (i + 1 < tokens.size) {
                    multipv = (tokens[i + 1].toIntOrNull() ?: 1).coerceIn(1, MAX_MULTIPV)
                    i++
                }
                "score" -> if (i + 2 < tokens.size) {
                    val kind = tokens[i + 1]
                    val rawVal = tokens[i + 2].toIntOrNull()
                    if (rawVal != null) {
                        eval = when (kind) {
                            "mate" -> EvalScore(EvalType.MATE, rawVal.coerceIn(-MAX_MATE_SCORE, MAX_MATE_SCORE) * turnSign)
                            "cp" -> EvalScore(EvalType.CP, rawVal.coerceIn(-MAX_CP_SCORE, MAX_CP_SCORE) * turnSign)
                            else -> null
                        }
                    }
                    i += 2
                }
                "wdl" -> if (i + 3 < tokens.size) {
                    val wins = tokens[i + 1].toIntOrNull()
                    val draws = tokens[i + 2].toIntOrNull()
                    val losses = tokens[i + 3].toIntOrNull()
                    if (wins != null && draws != null && losses != null &&
                        wins >= 0 && draws >= 0 && losses >= 0
                    ) {
                        val total = wins.toLong() + draws.toLong() + losses.toLong()
                        if (total > 0L) {
                            val sideExpected = (wins.toDouble() + draws.toDouble() * 0.5) / total.toDouble()
                            whiteExpectedScore = (if (turnSign >= 0) sideExpected else 1.0 - sideExpected).toFloat()
                                .coerceIn(0f, 1f)
                        }
                    }
                    i += 3
                }
                "pv" -> {
                    pvStart = i + 1
                    break
                }
            }
            i++
        }
        if (pvStart < 0 || pvStart >= tokens.size) return null
        val pvMoves = ArrayList<String>(min(MAX_PV_MOVES, tokens.size - pvStart))
        for (idx in pvStart until tokens.size) {
            val tok = tokens[idx]
            if (tok.isEmpty()) continue
            if (!isValidUciMoveToken(tok)) break
            pvMoves.add(tok)
            if (pvMoves.size >= MAX_PV_MOVES) break
        }
        if (pvMoves.isEmpty()) return null
        val moveObj = pos.parseUciMove(pvMoves[0]) ?: return null
        pvMoves[0] = moveObj.uci()
        return EngineLine(
            rank = multipv,
            move = moveObj.uci(),
            san = pos.toSan(moveObj),
            evaluation = eval?.copy(whiteExpectedScore = whiteExpectedScore),
            depth = depth,
            pv = pvMoves,
            telemetry = EngineTelemetry(selDepth, nodes, nodesPerSecond, hashFullPermille, tablebaseHits, elapsedMs)
        )
    }

    private fun isValidUciMoveToken(token: String): Boolean {
        val len = token.length
        if (len != 4 && len != 5) return false
        if (token[0] !in 'a'..'h' || token[1] !in '1'..'8' ||
            token[2] !in 'a'..'h' || token[3] !in '1'..'8'
        ) {
            return false
        }
        if (len == 5) {
            val promo = token[4]
            if (promo != 'q' && promo != 'r' && promo != 'b' && promo != 'n') return false
        }
        return true
    }

    private fun sendCommand(cmd: String): Boolean {
        if (cmd.isEmpty() || cmd.length > MAX_UCI_CMD_LEN || !cmd.all { it.code in 0x20..0x7E }) {
            return false
        }
        return synchronized(writeLock) {
            val w = writer ?: return@synchronized false
            try {
                w.write(cmd)
                w.write('\n'.code)
                w.flush()
                true
            } catch (error: Exception) {
                Log.e("DuckChessEngine", "Failed to write UCI command ${cmd.substringBefore(' ')}", error)
                false
            }
        }
    }

    private fun sendCommandChecked(cmd: String) {
        if (!sendCommand(cmd)) {
            throw IOException("Could not write UCI command ${cmd.substringBefore(' ')}")
        }
    }

    fun destroyProcess(expectedProcess: Process? = null) {
        val proc: Process?
        val r: BufferedReader?
        val w: BufferedWriter?
        synchronized(processLock) {
            if (expectedProcess != null && process !== expectedProcess) return
            proc = process
            r = reader
            w = writer
            process = null
            reader = null
            writer = null
            pendingNativeBestMoves = 0
            configuredNativeThreads = -1
            configuredNativeHashMb = -1
            configuredElo = Int.MIN_VALUE
        }
        nativeStopAcknowledgementFuture?.cancel(false)
        nativeStopAcknowledgementFuture = null
        synchronized(writeLock) {
            try {
                w?.write("quit\n")
                w?.flush()
            } catch (_: Exception) {
            }
            try {
                w?.close()
            } catch (_: Exception) {
            }
        }
        try {
            proc?.inputStream?.close()
        } catch (_: Exception) {
        }
        try {
            r?.close()
        } catch (_: Exception) {
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proc?.destroyForcibly()
            } else {
                proc?.destroy()
            }
        } catch (_: Exception) {
        }
    }

    fun shutdown() {
        stopCurrentSearch()
        destroyProcess()
        wasmEngine.destroy()
        RustChessCore.resetNativeEngineRecovery(nativeRecoverySessionId)
        executor.shutdownNow()
        watchdog.shutdownNow()
    }

    companion object {
        private val NEXT_NATIVE_RECOVERY_SESSION_ID = AtomicLong(1L)
        private const val ENGINE_WORKER_THREAD_NAME = "duckchess-stockfish"
        private const val CONTINUOUS_IDLE_TIMEOUT_MS = 120_000L
        private const val LIVE_UPDATE_INTERVAL_MS = 40L
        private const val MAX_CACHE_ENTRIES = 64
        private const val MAX_UCI_CMD_LEN = 8_192
        private const val MAX_UCI_LINE_LEN = 4096
        private const val MAX_DEPTH = 256
        private const val MAX_MULTIPV = 6
        private const val MAX_MATE_SCORE = 1_000
        private const val MAX_CP_SCORE = 100_000
        private const val MAX_PV_MOVES = 16
    }
}
