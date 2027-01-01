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
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.storage.ChessPlusStorage
import java.io.File
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal object NativeEngineRecoveryPolicy {
    fun retryDelayMs(failureCount: Int): Long =
        RustChessCore.engineRetryDelayMs(failureCount)
            ?: error("Rust native-engine retry policy is unavailable")

    fun shouldRetry(nowElapsedMs: Long, retryAtElapsedMs: Long): Boolean =
        RustChessCore.engineShouldRetry(nowElapsedMs, retryAtElapsedMs)
            ?: error("Rust native-engine retry policy is unavailable")

    fun remainingDelayMs(nowElapsedMs: Long, retryAtElapsedMs: Long): Long =
        RustChessCore.engineRemainingDelayMs(nowElapsedMs, retryAtElapsedMs)
            ?: error("Rust native-engine retry policy is unavailable")
}

internal object WasmEngineStopPolicy {
    const val ACK_TIMEOUT_MS = 2_500L
}

internal object NativeEngineSelectionPolicy {
    private fun policy(
        configuredEngineMode: String,
        thinkingLevel: String,
        requestedHashMb: Int? = null
    ) = RustChessCore.engineSelectionPolicy(configuredEngineMode, thinkingLevel, requestedHashMb)
        ?: error("Rust engine-selection policy is unavailable")

    fun selectedMode(configuredEngineMode: String): String =
        policy(configuredEngineMode, "balanced").selectedMode

    fun usesConfirmedMoveHistory(thinkingLevel: String): Boolean =
        policy("lite", thinkingLevel).usesConfirmedMoveHistory

    fun thinkingLevelLabel(thinkingLevel: String): String =
        policy("lite", thinkingLevel).thinkingLevelLabel

    fun hashCeiling(thinkingLevel: String, requestedHashMb: Int?): Int? =
        policy("lite", thinkingLevel, requestedHashMb).hashCeilingMb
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

    /** Rust is the sole authority for engine request generations and staleness. */
    private fun isCurrentRequest(requestGeneration: Long): Boolean =
        RustChessCore.isCurrentEngineRequest(nativeRecoverySessionId, requestGeneration) == true

    private fun invalidateCurrentRequest() {
        if (RustChessCore.invalidateEngineRequest(nativeRecoverySessionId) == null) {
            activeBackendStatus = "Rust engine request coordinator unavailable"
        }
    }

    private val processLock = Any()

    @Volatile
    private var nativeProcessHandle: Long? = null

    private val nativeRecoverySessionId = NEXT_NATIVE_RECOVERY_SESSION_ID.getAndIncrement()
    @Volatile private var lastNativeFailureDetail: String? = null
    @Volatile private var lastNativeLaunchFailure: String? = null
    @Volatile private var latestAsyncRequest: PendingAnalysisRequest? = null
    @Volatile private var nativeRecoveryFuture: ScheduledFuture<*>? = null
    private val nativeRecoveryLock = Any()
    @Volatile private var activeBackendStatus: String = "Engine idle"
    @Volatile private var activeNativeEngineName: String = "Stockfish native"
    @Volatile private var activeNativeEvalFile: String = "not reported"
    @Volatile private var activeNativeEvalFileSmall: String = "not reported"

    private fun nativeRecoveryState() =
        RustChessCore.nativeEngineRecoveryState(nativeRecoverySessionId)

    private fun nativeRecoveryFailed(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean {
        val state = nativeRecoveryState() ?: return true
        return state.failureCount > 0 && !state.retryDue(nowElapsedMs)
    }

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
        val nativeHandle = synchronized(processLock) { nativeProcessHandle }
        val nativeProfile = if (nativeMode && nativeHandle != null) {
            NativeStockfishTransport.resourceProfile(nativeHandle)
        } else null
        val activeNativeThreads = nativeProfile?.getOrNull(0)
        val activeNativeHash = nativeProfile?.getOrNull(1)
        val activeWasmHash = configuredWasmHashMb.takeIf { !nativeMode && it > 0 }
        return JSONObject()
            .put("thinking_level", settings.thinkingLevel)
            .put("selected_engine_mode", settings.engineMode)
            .put("engine_status", activeBackendStatus)
            .put("last_native_engine_identity", activeNativeEngineName)
            .put("last_native_eval_file", activeNativeEvalFile)
            .put("last_native_eval_file_small", activeNativeEvalFileSmall)
            .put("native_engine_version_selection", settings.nativeEngineVersion)
            .put("native_process_alive", nativeHandle?.let(NativeStockfishTransport::isAlive) == true)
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
    private var configuredWasmSkill: Int = -1
    @Volatile private var configuredWasmHashMb: Int = -1
    private var pendingWasmBestMoves: Int = 0
    private var consecutiveWasmTimeouts: Int = 0

    @Volatile
    private var wasmSearchActive = false

    private fun resourceProfile(hashMbOverride: Int? = null): Pair<Int, Int> {
        val level = SettingsStore.get(context).settings.thinkingLevel
        val effectiveHashOverride = hashMbOverride.takeUnless { level == "maximum" || level == "ultra" }
        val availableCores = Runtime.getRuntime().availableProcessors().coerceIn(1, 16)
        val memoryAware = level == "maximum" || level == "ultra"

        // Fast/Balanced keep their fixed profiles. Maximum/Ultra pass live Android
        // resource signals to Rust, where the complete thread/hash policy is evaluated.
        val activityManager = if (memoryAware) {
            context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        } else null
        val powerManager = if (memoryAware) {
            context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        } else null
        val memoryInfo = ActivityManager.MemoryInfo()
        if (memoryAware) {
            try { activityManager?.getMemoryInfo(memoryInfo) } catch (_: Throwable) { }
        }
        val totalRamMb = if (memoryAware) {
            (memoryInfo.totalMem / (1024L * 1024L))
                .takeIf { it > 0L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 2_048
        } else 2_048
        val availableRamMb = if (memoryAware) {
            (memoryInfo.availMem / (1024L * 1024L))
                .takeIf { it > 0L }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: totalRamMb
        } else totalRamMb
        val lowMemory = memoryAware && (memoryInfo.lowMemory || activityManager?.isLowRamDevice == true)
        val powerSave = memoryAware && powerManager?.isPowerSaveMode == true
        val thermalStatus = if (memoryAware && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try { powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE }
            catch (_: Throwable) { PowerManager.THERMAL_STATUS_NONE }
        } else PowerManager.THERMAL_STATUS_NONE

        val computed = RustChessCore.computeNativeEngineResourceProfile(
            totalRamMb, availableRamMb, availableCores, lowMemory, powerSave, thermalStatus,
            level, effectiveHashOverride ?: -1
        ) ?: error("Rust engine resource policy is unavailable")
        return computed[0] to computed[1]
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
        val payload = RustChessCore.getEngineAnalysisCache(
            nativeRecoverySessionId, key.fen, key.movetimeMs, key.multipv,
            key.elo, key.thinkingLevel, key.positionCommand
        ) ?: return null
        val position = ChessPosition.fromFen(key.fen) ?: return null
        return runCatching { decodeNativeAnalysisSnapshot(position, payload) }
            .onFailure { error ->
                Log.w("DuckChessEngine", "rust_analysis_cache_decode_failed", error)
            }
            .getOrNull()
    }

    private fun putCachedAnalysis(key: AnalysisCacheKey, payload: String) {
        RustChessCore.putEngineAnalysisCache(
            nativeRecoverySessionId, key.fen, key.movetimeMs, key.multipv,
            key.elo, key.thinkingLevel, key.positionCommand, payload
        )
    }

    fun stopCurrentSearch() {
        synchronized(nativeRecoveryLock) {
            invalidateCurrentRequest()
            latestAsyncRequest = null
            nativeRecoveryFuture?.cancel(false)
            nativeRecoveryFuture = null
        }
        requestActiveSearchStop()
    }

    /** Stops both UCI backends for DuckIdler without shutting down the reusable worker. */
    fun suspendForDuckIdler() {
        synchronized(nativeRecoveryLock) {
            invalidateCurrentRequest()
            latestAsyncRequest = null
            nativeRecoveryFuture?.cancel(false)
            nativeRecoveryFuture = null
            executor.queue.clear()
            executor.purge()
        }
        requestActiveSearchStop()
        destroyProcess()
        wasmEngine.destroy()
        RustChessCore.resetNativeEngineRecovery(nativeRecoverySessionId)
        lastNativeFailureDetail = null
        lastNativeLaunchFailure = null
        RustChessCore.clearEngineSelection(nativeRecoverySessionId)
        activeBackendStatus = "DuckIdler idle"
        RustChessCore.clearEngineAnalysisCache(nativeRecoverySessionId)
    }

    private fun requestActiveSearchStop() {
        val activeHandle = synchronized(processLock) { nativeProcessHandle }
        if (activeHandle != null) {
            val sent = NativeStockfishTransport.write(activeHandle, "stop")
            Log.i("DuckChessEngine", "native_stop_requested sent=${sent}")
        }
        if (wasmSearchActive) wasmEngine.sendCommand("stop")
    }

    /**
     * Start the selected native Full process before the first accepted board arrives.
     * This removes executable extraction, process spawn and UCI handshake from the
     * first-move critical path. Actual searching still begins only for a trusted FEN.
     */
    fun warmUpNativeAsync() {
        val settings = SettingsStore.get(context).settings
        val selectedMode = NativeEngineSelectionPolicy.selectedMode(settings.engineMode)
        if (selectedMode != "full") return
        try {
            executor.execute {
                if (nativeProcessHandle != null || nativeRecoveryFailed()) return@execute
                if (RustChessCore.updateEngineSelection(
                    nativeRecoverySessionId, settings.engineMode,
                    settings.nativeEngineVersion, settings.thinkingLevel
                ) == null) {
                    activeBackendStatus = "Rust engine selection coordinator unavailable"
                    Log.e("DuckChessEngine", "native_warmup_rejected reason=rust_selection_state_unavailable")
                    return@execute
                }
                if (ensureNativeStartedOnce(settings.nativeEngineVersion)) {
                    activeBackendStatus = "Stockfish 19 Native · Ready"
                    Log.i("DuckChessEngine", "native_warmup_ready version=${settings.nativeEngineVersion}")
                } else {
                    recordNativeFailure("native Full warm-up failed", null)
                }
            }
        } catch (_: RejectedExecutionException) {
        }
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
            val reqGen = RustChessCore.beginEngineRequest(nativeRecoverySessionId, pos.toFen(), 0L)
            if (reqGen == null) {
                activeBackendStatus = "Rust engine request coordinator unavailable"
                Log.e("DuckChessEngine", "analysis_request_rejected reason=rust_generation_unavailable")
                val rejected = AnalysisSnapshot(pos.toFen(), null, null, null, 0, emptyList())
                try {
                    onResult(rejected)
                } catch (callbackError: Exception) {
                    Log.e("DuckChessEngine", "analysis_rejection_callback_failed", callbackError)
                }
                return
            }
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
                if (!isCurrentRequest(request.generation)) return@execute
                Log.i("DuckChessEngine", "analysis_worker_started generation=${request.generation} queueWaitMs=${SystemClock.elapsedRealtime() - request.submittedAtElapsedMs}")
                val result = try {
                    analyzeSync(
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
                } catch (error: Exception) {
                    // A failed search must still complete its matching live-pipeline
                    // request. Otherwise Rust keeps this FEN marked as in-flight and
                    // begin_if_changed() refuses every retry for the same board.
                    Log.e(
                        "DuckChessEngine",
                        "analysis_worker_failed generation=${request.generation} fen=${request.position.toFen()}",
                        error
                    )
                    activeBackendStatus = "Stockfish search failed · retrying"
                    AnalysisSnapshot(request.position.toFen(), null, null, null, 0, emptyList())
                }
                if (isCurrentRequest(request.generation)) {
                    try {
                        request.onResult(result)
                    } catch (callbackError: Exception) {
                        Log.e(
                            "DuckChessEngine",
                            "analysis_result_callback_failed generation=${request.generation}",
                            callbackError
                        )
                    }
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
        reqGen: Long,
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
        wasmEngine.setPreferFullEngine(selectedMode == "full")
        val selectionChanged = RustChessCore.updateEngineSelection(
            nativeRecoverySessionId, currentSettings.engineMode,
            currentSettings.nativeEngineVersion, thinkingLevel
        ) ?: throw IllegalStateException("Rust engine selection coordinator is unavailable")
        if (selectionChanged) {
            clearNativeFailureState()
            destroyProcess()
            wasmEngine.destroy()
            RustChessCore.clearEngineAnalysisCache(nativeRecoverySessionId)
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
        var recoveryState = RustChessCore.nativeEngineRecoveryState(nativeRecoverySessionId)
        var nativeFailed = recoveryState == null ||
            (recoveryState.failureCount > 0 && !recoveryState.retryDue(recoveryNowMs))
        var nativeFailureStreak = recoveryState?.failureCount ?: 1
        // Never let a cached Lite result short-circuit a scheduled native Full recovery.
        if (!continuous && !(selectedMode == "full" &&
                (nativeFailed || nativeFailureStreak > 0)
            )
        ) {
            getCachedAnalysis(cacheKey)?.let { return it }
        }
        if (selectedMode == "full" && !nativeFailed &&
            ensureNativeStartedOnce(currentSettings.nativeEngineVersion, hashMbOverride)) {
            if (!isCurrentRequest(reqGen)) {
                return AnalysisSnapshot(pos.toFen(), null, null, null, 0, emptyList())
            }
            val profile = resourceProfile(hashMbOverride)
            activeBackendStatus = nativeBackendLabel(profile)
            try {
                val snapshot = runUciSearch(pos, movetimeMs, requestedPv, elo, reqGen, cacheKey, continuous, onUpdate, effectivePositionCommand)
                clearNativeFailureState()
                return snapshot
            } catch (e: Exception) {
                if (!isCurrentRequest(reqGen)) {
                    activeBackendStatus = "Native search superseded"
                    destroyProcess()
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
                        val snapshot = runUciSearch(pos, movetimeMs, requestedPv, elo, reqGen, cacheKey, continuous, onUpdate, effectivePositionCommand)
                        clearNativeFailureState()
                        return snapshot
                    } catch (e: Exception) {
                        if (!isCurrentRequest(reqGen)) {
                            activeBackendStatus = "Native search superseded"
                            destroyProcess()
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

        // Refresh after startup/search attempts because a failure may have just been recorded
        // by Rust during this request. Rust remains the source of truth for the recovery state.
        recoveryState = RustChessCore.nativeEngineRecoveryState(nativeRecoverySessionId)
        nativeFailed = recoveryState == null ||
            (recoveryState.failureCount > 0 &&
                !recoveryState.retryDue(SystemClock.elapsedRealtime()))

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
            val remainingMs = recoveryState?.remainingDelayMs(SystemClock.elapsedRealtime())
            if (remainingMs == null) " · Native retry coordinator unavailable"
            else " · Full retry in ${((remainingMs + 999L) / 1000L)}s"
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
            if (!isCurrentRequest(reqGen)) {
                return AnalysisSnapshot(pos.toFen(), null, null, null, 0, emptyList())
            }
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
                val result = runWasmUciSearch(pos, movetimeMs, requestedPv, elo, reqGen, cacheKey, continuous, onUpdate, effectivePositionCommand)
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
        lastNativeFailureDetail = null
        lastNativeLaunchFailure = null
        RustChessCore.resetNativeEngineRecovery(nativeRecoverySessionId)
    }

    private fun markNativeUnavailable(reason: String) {
        recordNativeFailure(reason, null)
    }

    private fun recordNativeFailure(reason: String, error: Throwable?) {
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val rustState = RustChessCore.recordNativeEngineFailure(nativeRecoverySessionId, nowElapsedMs)
        if (rustState == null) {
            lastNativeFailureDetail = "$reason: Rust recovery coordinator unavailable"
            activeBackendStatus = "Native Full failed · Rust recovery coordinator unavailable"
            Log.e("DuckChessEngine", activeBackendStatus, error)
            return
        }
        val streak = rustState.failureCount
        val delayMs = rustState.remainingDelayMs(nowElapsedMs)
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
                .put("generation", latestAsyncRequest?.generation ?: 0L)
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
        val state = nativeRecoveryState() ?: return
        if (state.failureCount == 0) return
        val request = latestAsyncRequest ?: return
        if (request.generation != expectedGeneration || request.position.toFen() != expectedFen) return
        val delayMs = state.remainingDelayMs(SystemClock.elapsedRealtime()).coerceAtLeast(250L)
        synchronized(nativeRecoveryLock) {
            nativeRecoveryFuture?.cancel(false)
            nativeRecoveryFuture = try {
                watchdog.schedule({
                    synchronized(nativeRecoveryLock) {
                        val latest = latestAsyncRequest
                        if (isCurrentRequest(expectedGeneration) &&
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

    /**
     * Updates the running, idle engine in place instead of restarting it. Maximum and Ultra
     * keep their fixed Hash size; device-pressure changes may adjust Threads without resizing Hash.
     */
    private fun applyResourceProfile(handle: Long, hashMbOverride: Int?): Boolean {
        val level = SettingsStore.get(context).settings.thinkingLevel
        val effectiveHashOverride = hashMbOverride.takeUnless { level == "maximum" || level == "ultra" }
        val (threads, hashMb) = resourceProfile(effectiveHashOverride)
        val key = "$level/$effectiveHashOverride"
        // Android supplies only the low-memory signal; Rust owns option-change policy and
        // the process's authoritative configured Threads/Hash values.
        return NativeStockfishTransport.applyResourceProfile(
            handle, threads, hashMb, key, systemLowOnMemory()
        ) != null
    }

    private fun systemLowOnMemory(): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val info = ActivityManager.MemoryInfo()
        return runCatching { manager.getMemoryInfo(info); info.lowMemory }.getOrDefault(false)
    }

    private fun ensureStarted(nativeEngineVersion: String, hashMbOverride: Int? = null): Boolean {
        lastNativeLaunchFailure = null
        val launchStartedAtMs = SystemClock.elapsedRealtime()
        val existing = synchronized(processLock) { nativeProcessHandle }
        if (existing != null) {
            val ready = NativeStockfishTransport.isAlive(existing)
            if (ready && applyResourceProfile(existing, hashMbOverride)) {
                val applied = NativeStockfishTransport.resourceProfile(existing)
                if (applied != null) {
                    Log.i("DuckChessEngine", "native_process_reused warmReadyMs=${SystemClock.elapsedRealtime() - launchStartedAtMs} threads=${applied[0]} hashMb=${applied[1]}")
                    return true
                }
            }
            destroyProcess()
        }
        val requestedBinary = if (
            nativeEngineVersion == "pr" && StockfishPrEngineAssets.isInstalled(context)
        ) StockfishPrEngineAssets.nativeBinary(context) else null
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
            val handle = nativeRecoverySessionId
            val profile = resourceProfile(hashMbOverride)
            val settings = SettingsStore.get(context).settings
            val effectiveHashOverride = hashMbOverride.takeUnless {
                settings.thinkingLevel == "maximum" || settings.thinkingLevel == "ultra"
            }
            val hashKey = "${settings.thinkingLevel}/$effectiveHashOverride"
            val startup = NativeStockfishTransport.start(
                handle,
                bin.absolutePath,
                hashKey,
                File(context.filesDir, "stockfish19/syzygy").absolutePath,
                profile.first,
                profile.second
            )
            synchronized(processLock) {
                nativeProcessHandle = handle
            }
            activeNativeEngineName = startup.optString("engine_name").takeIf { it.isNotBlank() }
                ?: "Unidentified Stockfish native"
            activeNativeEvalFile = startup.optString("eval_file").takeIf { it.isNotBlank() } ?: "not reported"
            activeNativeEvalFileSmall = startup.optString("eval_file_small").takeIf { it.isNotBlank() } ?: "not reported"
            val startedThreads = startup.optInt("threads", profile.first)
            val startedHashMb = startup.optInt("hash_mb", profile.second)
            Log.i("DuckChessEngine", "native_process_started_rust launchMs=${SystemClock.elapsedRealtime() - launchStartedAtMs} bytes=${bin.length()} threads=${startedThreads} hashMb=${startedHashMb}")
            val startedEngineName = activeNativeEngineName
            val startedEvalFile = activeNativeEvalFile
            val startedEvalFileSmall = activeNativeEvalFileSmall
            ChessPlusStorage.recordEventDeferred(context, "engine_start") {
                JSONObject()
                    .put("backend", "native_full")
                    .put("engine_name", startedEngineName)
                    .put("eval_file", startedEvalFile)
                    .put("eval_file_small", startedEvalFileSmall)
                    .put("engine_version_selection", nativeEngineVersion)
                    .put("threads", startedThreads)
                    .put("hash_mb", startedHashMb)
            }
            true
        } catch (error: Exception) {
            lastNativeLaunchFailure = "${error.javaClass.simpleName}: ${error.message ?: "Could not launch native Stockfish"}"
            Log.e("DuckChessEngine", "Could not launch native Stockfish from ${bin.absolutePath}; size=${bin.length()}, readable=${bin.canRead()}, executable=${bin.canExecute()}, sdk=${Build.VERSION.SDK_INT}, abis=${Build.SUPPORTED_ABIS.joinToString()}; using the fallback engine.", error)
            destroyProcess()
            if (requestedBinary != null && requestedBinary != stableBinary) return ensureStarted("stable", hashMbOverride)
            false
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
        val handle = synchronized(processLock) {
            nativeProcessHandle ?: throw IOException("Native Stockfish process unavailable")
        }
        val configuredProfile = NativeStockfishTransport.resourceProfile(handle)
            ?: throw IOException("Rust native Stockfish resource profile was not initialized")
        val profile = configuredProfile[0] to configuredProfile[1]
        if (profile.first !in 1..16 || profile.second !in 16..1_024) {
            throw IOException("Rust native Stockfish resource profile is invalid")
        }
        activeBackendStatus = nativeBackendLabel(profile)
        val fullStrengthLevel = SettingsStore.get(context).settings.thinkingLevel == "maximum" ||
            SettingsStore.get(context).settings.thinkingLevel == "ultra"
        // Rust clamps ordinary MultiPV against the legal-move count from the exact search FEN.
        // Maximum and Ultra remain fixed to one principal variation.
        val searchPv = if (fullStrengthLevel) 1 else multipv.coerceIn(1, MAX_MULTIPV)
        val safePositionCommand = positionCommand
            ?.takeIf { it.startsWith("position fen ") && it.length <= MAX_UCI_CMD_LEN }
            ?: "position fen ${pos.toFen()}"
        val clampedMovetime = movetimeMs.coerceIn(50, 120_000)
        val thinkingLevel = SettingsStore.get(context).settings.thinkingLevel
        val forcedDepth = RustChessCore.engineSearchDepth(thinkingLevel)
            ?: throw IOException("Rust engine search-depth policy is unavailable")
        // Rust acquires the exclusive native-process search lease inside nativeSearch().
        val searchStartedAtMs = SystemClock.elapsedRealtime()
        // A newer board may supersede this request between executor dispatch and
        // native search entry. Do not issue a stale go command.
        if (!isCurrentRequest(reqGen)) {
            Log.i("DuckChessEngine", "native_search_skipped_superseded generation=${reqGen}")
            return AnalysisSnapshot(pos.toFen(), null, null, null, 0, emptyList())
        }

        var firstInfoLogged = false
        val infoCallback = java.util.function.Consumer<String> { payload ->
            if (isCurrentRequest(reqGen)) {
                runCatching {
                    val snapshot = decodeNativeAnalysisSnapshot(pos, payload)
                    if (!firstInfoLogged && snapshot.depth > 0) {
                        firstInfoLogged = true
                        Log.i(
                            "DuckChessEngine",
                            "native_first_info generation=${reqGen} firstInfoMs=${SystemClock.elapsedRealtime() - searchStartedAtMs} depth=${snapshot.depth}"
                        )
                    }
                    onUpdate?.invoke(snapshot)
                }.onFailure { error ->
                    Log.w("DuckChessEngine", "native_analysis_snapshot_decode_failed generation=${reqGen}", error)
                }
            }
        }
        val snapshotPayload = NativeStockfishTransport.search(
            handle = handle,
            positionCommand = safePositionCommand,
            fen = pos.toFen(),
            movetimeMs = clampedMovetime.toLong(),
            multipv = searchPv,
            elo = elo,
            continuous = continuous,
            searchDepth = forcedDepth,
            streamUpdates = onUpdate != null,
            onInfo = infoCallback
        )
        val snapshot = try {
            decodeNativeAnalysisSnapshot(pos, snapshotPayload)
        } catch (error: Exception) {
            throw IOException("Rust Stockfish returned an invalid final analysis snapshot", error)
        }
        if (!isCurrentRequest(reqGen)) {
            return AnalysisSnapshot(pos.toFen(), null, null, null, 0, emptyList())
        }
        if (snapshot.bestMove != null) putCachedAnalysis(cacheKey, snapshotPayload)
        return snapshot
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
        val targetSkill = RustChessCore.wasmSkillLevel(elo)
            ?: throw IOException("Rust WASM skill policy is unavailable")
        if (targetSkill != configuredWasmSkill) {
            wasmEngine.sendCommand("setoption name Skill Level value $targetSkill")
            configuredWasmSkill = targetSkill
        }

        wasmEngine.sendCommand("setoption name UCI_ShowWDL value true")
        val searchPv = RustChessCore.clampUciMultiPv(pos.toFen(), multipv)
            ?: throw IOException("Rust WASM MultiPV policy is unavailable")
        val wasmHashMb = RustChessCore.wasmHashMb(resourceProfile().second)
            ?: throw IOException("Rust WASM Hash policy is unavailable")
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
        val forcedDepth = RustChessCore.engineSearchDepth(SettingsStore.get(context).settings.thinkingLevel)
            ?: throw IOException("Rust engine search-depth policy is unavailable")
        val goCommand = RustChessCore.stockfishGoCommand(forcedDepth, continuous, clampedMovetime)
            ?: throw IOException("Rust UCI go-command policy is unavailable")
        val searchStartedAtMs = SystemClock.elapsedRealtime()
        wasmSearchActive = true
        var sentStop = false
        var stopRequestedAtMs = 0L
        var wasmAccumulatorStarted = false
        try {
            if (!RustChessCore.beginWasmUciAccumulator(
                    nativeRecoverySessionId, reqGen, pos.toFen(), searchPv
                )
            ) {
                throw IOException("Rust WASM UCI accumulator could not be initialized")
            }
            wasmAccumulatorStarted = true
            pendingWasmBestMoves++
            wasmEngine.sendCommand(goCommand)
            // Mirror the native stop-before-go guard for the WASM engine path.
            if (!isCurrentRequest(reqGen)) {
                wasmEngine.sendCommand("stop")
                sentStop = true
                stopRequestedAtMs = System.currentTimeMillis()
            }

            var bestMove: String? = null
            var gotBestMove = false
            var noLegalBestMove = false
            var firstInfoLogged = false
            var depthTargetLogged = forcedDepth <= 0
            val timeoutAt = if (continuous) Long.MAX_VALUE else System.currentTimeMillis() + clampedMovetime + 2800L

            var lastEngineActivityAt = System.currentTimeMillis()
            while (continuous || System.currentTimeMillis() < timeoutAt) {
                if (!sentStop && !isCurrentRequest(reqGen)) {
                    wasmEngine.sendCommand("stop")
                    sentStop = true
                    stopRequestedAtMs = System.currentTimeMillis()
                }
                val ev = wasmEngine.pollEvent(100L)
                if (sentStop && !gotBestMove && stopRequestedAtMs > 0L &&
                    System.currentTimeMillis() - stopRequestedAtMs > WasmEngineStopPolicy.ACK_TIMEOUT_MS
                ) {
                    throw WasmEngineFatalException("WASM Stockfish did not acknowledge stop within ${WasmEngineStopPolicy.ACK_TIMEOUT_MS}ms")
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
                            val reportedDepth = RustChessCore.uciInfoDepth(line)
                            if (forcedDepth > 0 && !depthTargetLogged &&
                                reportedDepth != null && reportedDepth >= forcedDepth
                            ) {
                                depthTargetLogged = true
                                Log.i(
                                    "DuckChessEngine",
                                    "wasm_depth_target_reached generation=$reqGen target=$forcedDepth actual=$reportedDepth"
                                )
                            }
                            val payload = RustChessCore.accumulateWasmUciInfo(
                                nativeRecoverySessionId, reqGen, line, onUpdate != null
                            )
                            if (payload != null && isCurrentRequest(reqGen)) {
                                runCatching {
                                    val snapshot = decodeNativeAnalysisSnapshot(pos, payload)
                                    if (!firstInfoLogged && snapshot.depth > 0) {
                                        firstInfoLogged = true
                                        Log.i(
                                            "DuckChessEngine",
                                            "wasm_first_info generation=${reqGen} firstInfoMs=${SystemClock.elapsedRealtime() - searchStartedAtMs} depth=${snapshot.depth}"
                                        )
                                    }
                                    onUpdate?.invoke(snapshot)
                                }.onFailure { error ->
                                    Log.w("DuckChessEngine", "wasm_analysis_snapshot_decode_failed generation=${reqGen}", error)
                                }
                            }
                        } else if (line.startsWith("bestmove ")) {
                            pendingWasmBestMoves = (pendingWasmBestMoves - 1).coerceAtLeast(0)
                            gotBestMove = true
                            val parts = line.split(Regex("\\s+"))
                            noLegalBestMove = parts.getOrNull(1) == "(none)"
                            if (parts.size >= 2 && parts[1] != "(none)") {
                                bestMove = parts[1].takeIf { it.length in 4..5 }
                            }
                            break
                        }
                    }
                }
            }

            val snapshotPayload = RustChessCore.finishWasmUciAccumulator(
                nativeRecoverySessionId, reqGen, bestMove, noLegalBestMove
            ) ?: throw IOException("Rust WASM UCI accumulator did not return a final snapshot")
            wasmAccumulatorStarted = false
            val snapshot = decodeNativeAnalysisSnapshot(pos, snapshotPayload)
            if (!gotBestMove && (snapshot.bestMove == null || continuous)) {
                throw IOException("WASM Stockfish ended search before a clean bestmove")
            }
            if (!sentStop && gotBestMove && isCurrentRequest(reqGen) && snapshot.bestMove != null) {
                putCachedAnalysis(cacheKey, snapshotPayload)
            }
            return snapshot
        } finally {
            if (wasmAccumulatorStarted) {
                RustChessCore.clearWasmUciAccumulator(nativeRecoverySessionId, reqGen)
            }
            wasmSearchActive = false
        }
    }

    private fun decodeNativeAnalysisSnapshot(
        position: ChessPosition,
        payload: String
    ): AnalysisSnapshot {
        require(payload.isNotBlank() && payload.length <= 65_536) {
            "Rust Stockfish analysis snapshot is empty or oversized"
        }
        val json = JSONObject(payload)
        val expectedFen = position.toFen()
        val fen = json.optString("fen")
        require(fen == expectedFen) { "Rust Stockfish snapshot FEN does not match the searched position" }

        val evaluationJson = json.optJSONObject("evaluation")
        val evaluation = evaluationJson?.let { value ->
            val type = when (value.optString("type")) {
                "CP" -> EvalType.CP
                "MATE" -> EvalType.MATE
                else -> null
            }
            val score = if (type == null || !value.has("value") || value.isNull("value")) null
                else value.optInt("value")
            if (type != null && score != null) {
                val expected = value.optDouble("whiteExpectedScore", Double.NaN)
                    .takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f)
                EvalScore(type, score, expected)
            } else null
        }

        val suggestionsJson = json.optJSONArray("suggestions")
        val suggestions = ArrayList<MoveSuggestion>(suggestionsJson?.length() ?: 0)
        if (suggestionsJson != null) {
            require(suggestionsJson.length() <= MAX_MULTIPV) {
                "Rust Stockfish returned too many candidate suggestions"
            }
            for (index in 0 until suggestionsJson.length()) {
                val item = suggestionsJson.optJSONObject(index) ?: continue
                val move = item.optString("move")
                val san = item.optString("san")
                if (move.length !in 4..5 || san.isBlank()) continue
                val scoreType = when (item.optString("evaluation_type")) {
                    "CP" -> EvalType.CP
                    "MATE" -> EvalType.MATE
                    else -> null
                }
                val scoreValue = if (scoreType == null || !item.has("evaluation_value") ||
                    item.isNull("evaluation_value")) null else item.optInt("evaluation_value")
                val suggestionEvaluation = if (scoreType != null && scoreValue != null) {
                    EvalScore(scoreType, scoreValue)
                } else null
                suggestions.add(
                    MoveSuggestion(
                        move = move,
                        san = san,
                        category = com.duckchess.live.model.MoveCategory.fromWireName(
                            item.optString("category")
                        ),
                        evaluation = suggestionEvaluation,
                        depth = item.optInt("depth").coerceAtLeast(0),
                        lossCp = item.optInt("loss_cp"),
                        reason = item.optString("reason").takeIf {
                            it.isNotBlank() && it != "null"
                        }
                    )
                )
            }
        }

        val telemetryJson = json.optJSONObject("telemetry")
        val telemetry = telemetryJson?.let { value ->
            com.duckchess.live.model.EngineTelemetry(
                selDepth = value.optInt("selDepth").coerceAtLeast(0),
                nodes = value.optLong("nodes").coerceAtLeast(0L),
                nodesPerSecond = value.optLong("nodesPerSecond").coerceAtLeast(0L),
                hashFullPermille = value.optInt("hashFullPermille").coerceIn(0, 1_000),
                tablebaseHits = value.optLong("tablebaseHits").coerceAtLeast(0L),
                elapsedMs = value.optLong("elapsedMs").coerceAtLeast(0L)
            )
        }

        // Rust has already validated this UCI move against the exact searched FEN.
        // Kotlin validates only the wire shape; it must not regenerate legal moves here.
        val bestMove = json.optString("bestMove").takeIf { it.length in 4..5 }
        val bestSan = json.optString("bestSan").takeIf {
            bestMove != null && it.isNotBlank() && it != "null"
        }
        return AnalysisSnapshot(
            fen = fen,
            bestMove = bestMove,
            bestSan = bestSan,
            evaluation = evaluation,
            depth = json.optInt("depth").coerceAtLeast(0),
            suggestions = suggestions,
            isCheckmate = json.optBoolean("isCheckmate"),
            telemetry = telemetry
        )
    }

    fun destroyProcess(expectedHandle: Long? = null) {
        val handle = synchronized(processLock) {
            val current = nativeProcessHandle
            if (expectedHandle != null && current != expectedHandle) return
            nativeProcessHandle = null
            current
        }
        handle?.let(NativeStockfishTransport::destroy)
    }

    fun shutdown() {
        stopCurrentSearch()
        destroyProcess()
        wasmEngine.destroy()
        RustChessCore.resetNativeEngineRecovery(nativeRecoverySessionId)
        RustChessCore.clearEngineRequest(nativeRecoverySessionId)
        RustChessCore.clearEngineSelection(nativeRecoverySessionId)
        RustChessCore.clearEngineAnalysisCache(nativeRecoverySessionId)
        executor.shutdownNow()
        watchdog.shutdownNow()
    }

    companion object {
        private val NEXT_NATIVE_RECOVERY_SESSION_ID = AtomicLong(1L)
        private const val ENGINE_WORKER_THREAD_NAME = "duckchess-stockfish"
        private const val CONTINUOUS_IDLE_TIMEOUT_MS = 120_000L
        private const val MAX_UCI_CMD_LEN = 8_192
        private const val MAX_MULTIPV = 6
    }
}
