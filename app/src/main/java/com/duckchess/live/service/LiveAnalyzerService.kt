package com.duckchess.live.service

import android.app.Activity
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.duckchess.live.R
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.GameStateTracker
import com.duckchess.live.chess.RustChessCore
import com.duckchess.live.chess.RustLiveObservationDecision
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.config.SettingsListener
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.MoveQualityClassifier
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import com.duckchess.live.overlay.BoardOverlayView
import com.duckchess.live.overlay.FloatingHudView
import com.duckchess.live.ui.InAppChessActivity
import com.duckchess.live.ui.LiveMainActivity
import com.duckchess.live.vision.BoardDetector
import com.duckchess.live.vision.BoardPresenceSentinel
import com.duckchess.live.vision.DuckVisionEngine
import com.duckchess.live.vision.GeometricArrowMask
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class LiveAnalyzerService : Service(), SettingsListener {
    private data class BackgroundBoardVerificationRequest(
        val requestId: Long,
        val epoch: Long,
        val pixels: IntArray,
        val width: Int,
        val height: Int,
        val region: BoardDetector.DetectedRegion,
        val frameSequence: Long,
        val forceFullScan: Boolean,
        val boardFen: String,
        val whiteToMove: Boolean
    )

    private data class ChangedSquareShadowRequest(
        val requestId: Long,
        val previousPixels: IntArray,
        val currentPixels: IntArray,
        val previousArrowMask: BooleanArray?,
        val currentArrowMask: BooleanArray?,
        val orientation: String,
        val trustedPosition: ChessPosition,
        val observedBoard: CharArray,
        val frameSequence: Long
    )

    // Immutable input for the secondary observer. It never owns or mutates live state.
    private data class SecondaryChessTalVerificationRequest(
        val requestId: Long,
        val epoch: Long,
        val canonicalPixels: IntArray,
        val primaryBoard: CharArray,
        val trustedBoard: CharArray,
        val squareConfidences: FloatArray,
        val overallConfidence: Float,
        val orientation: String,
        val arrowMask: BooleanArray?,
        val frameSequence: Long
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var settingsStore: SettingsStore
    private lateinit var stockfish: StockfishUciEngine
    private lateinit var vision: DuckVisionEngine
    private val gameTracker = GameStateTracker()
    @Volatile private var lastCaptureErrorLogAtMs = 0L
    @Volatile private var lastFusionDiagnosticAtMs = 0L
    @Volatile private var latestCaptureDiagnostics: String = ""

    private var windowManager: WindowManager? = null
    private var displayManager: DisplayManager? = null
    private var boardOverlayView: BoardOverlayView? = null
    private var arrowParams: WindowManager.LayoutParams? = null
    private var floatingHudView: FloatingHudView? = null
    private var hudParams: WindowManager.LayoutParams? = null

    @Volatile
    private var mediaProjection: MediaProjection? = null

    @Volatile
    private var projectionCallback: MediaProjection.Callback? = null

    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null

    // Independent board-boundary verifier; it never touches DuckVisionEngine state.
    @Volatile private var verificationThread: HandlerThread? = null
    @Volatile private var verificationHandler: Handler? = null
    private val verificationRequestSequence = AtomicLong(0L)
    private val verificationEpoch = AtomicLong(0L)
    private val verificationInFlight = AtomicBoolean(false)
    private val pendingBoardVerification = AtomicReference<BackgroundBoardVerificationRequest?>(null)
    private val changedSquareShadowSequence = AtomicLong(0L)
    private val changedSquareShadowInFlight = AtomicBoolean(false)
    private val pendingChangedSquareShadow = AtomicReference<ChangedSquareShadowRequest?>(null)
    private var lastAppliedVerificationFrameSequence = 0L

    // ChessTal's Rust recognizer is mutex-protected. Its live-service caller is isolated
    // on a low-priority worker so capture never waits for that mutex or inference.
    @Volatile private var chessTalVerificationThread: HandlerThread? = null
    @Volatile private var chessTalVerificationHandler: Handler? = null
    private val chessTalVerificationSequence = AtomicLong(0L)
    private val pendingChessTalVerification =
        AtomicReference<SecondaryChessTalVerificationRequest?>(null)
    private val chessTalVerificationInFlight = AtomicBoolean(false)
    private var lastScheduledChessTalSignature: String? = null
    private var lastChessTalVerificationAttemptSignature: String? = null
    private var lastChessTalVerificationAttemptAtMs = 0L

    @Volatile
    private var captureHandler: Handler? = null

    // Wake the capture loop as soon as ImageReader has a new buffer. The atomic flag
    // coalesces bursts of callbacks while vision is processing a prior frame.
    private val frameSignalPending = AtomicBoolean(false)
    private val processFrameRunnable = Runnable { processFrame() }
    private val releaseIdleStockfishRunnable = Runnable {
        val trulyIdle = !hasValidBoardSync || !isScreenUnlockedAndInteractive() ||
            LiveStateRepository.isMainActivityVisible
        if (trulyIdle && !pendingSync && boardOcclusionSinceMs <= 0L && this::stockfish.isInitialized) {
            // Releasing the native process frees its configured hash allocation. The next
            // board starts the same engine again and reapplies the unchanged resource profile.
            stockfish.destroyProcess()
        }
    }

    // ImageReader invokes this listener on captureHandler. Process the newest image immediately
    // instead of adding a second post plus a 20-28 ms timer delay after the frame already arrived.
    // processFrame remains serialized on the same HandlerThread; its delayed callback is only a
    // watchdog for periods when Android has not produced another buffer.
    private val imageAvailableListener = ImageReader.OnImageAvailableListener { reader ->
        val handler = captureHandler
        if (handler != null && reader === imageReader &&
            frameSignalPending.compareAndSet(false, true)
        ) {
            try {
                if (serviceAlive && captureHandler === handler && reader === imageReader) {
                    val forceSyncFrame = pendingSync
                    val now = System.currentTimeMillis()
                    val draggingHud = hudDragActive || now < hudDragQuietUntilMs
                    val windowChangePending =
                        AccessibilityWindowSignals.revision != lastAccessibilityWindowRevision
                    val deepIdle = !hasValidBoardSync && !pendingSync &&
                        !windowChangePending && lastIdleProbeAtMs > 0L &&
                        now - lastIdleProbeAtMs < LiveFramePacing.IDLE_PROBE_INTERVAL_MS
                    val occlusionProbePending = boardOcclusionSinceMs > 0L &&
                        LiveFramePacing.shouldSkipBoardOcclusionCallback(now, lastBoardOcclusionProbeAtMs)
                    if (LiveFramePacing.shouldSkipCaptureCallback(
                            forceSyncPending = forceSyncFrame,
                            hudDragging = draggingHud,
                            deepIdle = deepIdle,
                            boardOcclusionProbePending = occlusionProbePending
                        )
                    ) {
                        // Drain the newest ImageReader buffer without waking bitmap decoding,
                        // board vision, or overlay reconciliation for frames we intentionally skip.
                        try { reader.acquireLatestImage()?.close() } catch (_: Throwable) { }
                        return@OnImageAvailableListener
                    }
                    handler.removeCallbacks(processFrameRunnable)
                    processFrame()
                }
            } finally {
                frameSignalPending.set(false)
            }
        }
    }

    private var lastAppliedSettings: LiveSettings? = null
    private val engineReqGen = AtomicLong(0L)
    private val overlayRevisionSequence = AtomicLong(0L)
    // Main-thread watermark for the last arrow snapshot actually applied to the floating view.
    private var lastRenderedOverlayRevision = 0L

    @Volatile
    private var serviceAlive = false

    @Volatile
    private var isDeviceScreenInteractive = true

    private var screenReceiverRegistered = false

    @Volatile
    private var pendingSync = false

    @Volatile
    private var pendingManualSync = false

    // Live bootstrap publishes the first fully validated screen read immediately.
    // A newer capture is forced through live recognition for background verification.
    private val forceSyncConsensus = ForceSyncConsensus(requiredFrames = 1)
    private var forceSyncStartedAtMs = 0L

    @Volatile
    private var hasValidBoardSync = false

    // A board is eligible for unclear verification only after a recent positive presence check.
    @Volatile
    private var boardPresenceConfirmedAtMs = 0L

    // Keep a recently confirmed board trusted briefly while Android system UI occludes it.
    @Volatile
    private var boardOcclusionSinceMs = 0L

    private var lastBoardOcclusionProbeAtMs = 0L

    @Volatile
    private var hudDragActive = false

    @Volatile
    private var hudDragQuietUntilMs = 0L

    private var lastIdleProbeAtMs = 0L
    // Force an occasional full-resolution board search even when the tiny sentinel misses.
    private var lastDeepIdleFullScanAtMs = 0L
    // Last accessibility window revision consumed by a real Deep Idle image probe.
    private var lastAccessibilityWindowRevision = 0L

    @Volatile
    private var modalOccludedActive = false


    @Volatile
    private var detectedNormRect: NormalizedRect? = null

    private var cachedDetectedRegion: BoardDetector.DetectedRegion? = null
    private var trustedCanonicalPixels: IntArray? = null
    private var trustedCanonicalArrowMask: BooleanArray? = null
    private var trustedCanonicalOrientation: String? = null
    private var trustedCanonicalPosition: ChessPosition? = null
    private var lastRejectedCanonicalPixels: IntArray? = null
    private var lastRejectedCanonicalMask: BooleanArray? = null
    private var lastRejectedCanonicalOrientation: String? = null
    private var lastRejectedTrustedBoardFen: String? = null
    private val provisionalFrameGuard = ProvisionalFrameGuard()
    private val doubtfulFrameConsensus = ForceSyncConsensus(requiredFrames = 3)
    private var provisionalBasePosition: ChessPosition? = null
    private var provisionalBaseLastMoveUci: String? = null
    private var provisionalFrameToken: ProvisionalFrameGuard.Token? = null
    private var framePixelsBuffer: IntArray = IntArray(0)

    @Volatile
    private var currentSuggestions: List<MoveSuggestion> = emptyList()
    private var autoPlayRunnable: Runnable? = null
    @Volatile private var pendingAutoPlaySignature: String? = null
    @Volatile private var dispatchedAutoPlaySignature: String? = null
    @Volatile private var pendingAutoPlayExpectedFen: String? = null
    @Volatile private var autoPlayVerificationRunnable: Runnable? = null

    @Volatile
    private var staleBoardAnalysisInvalidated = false

    @Volatile
    private var currentArrowMask: BooleanArray? = null

    // A compositor frame can briefly contain the previous overlay after a redraw. Keep
    // the union of old and new masks for three fresh captures, then narrow to the new mask.
    private var pendingStableArrowMask: BooleanArray? = null
    @Volatile
    private var arrowMaskTransitionFramesRemaining = 0

    @Synchronized
    private fun stageArrowCaptureMask(nextMask: BooleanArray?) {
        val previous = if (arrowMaskTransitionFramesRemaining > 0) {
            pendingStableArrowMask
        } else {
            currentArrowMask
        }
        val sameMask = when {
            previous == null -> nextMask == null
            nextMask == null -> false
            previous.size != nextMask.size -> false
            else -> previous.contentEquals(nextMask)
        }
        if (sameMask) return

        if (currentArrowMask == null && nextMask == null) {
            pendingStableArrowMask = null
            arrowMaskTransitionFramesRemaining = 0
            return
        }
        val active = currentArrowMask
        currentArrowMask = when {
            active == null -> nextMask?.copyOf()
            nextMask == null -> active.copyOf()
            active.size != nextMask.size -> nextMask.copyOf()
            else -> BooleanArray(active.size) { active[it] || nextMask[it] }
        }
        pendingStableArrowMask = nextMask?.copyOf()
        arrowMaskTransitionFramesRemaining = 3
        if (overlayBaselineRefreshAtMs <= 0L) {
            overlayBaselineRefreshSawMotion = false
        }
        overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
    }

    @Synchronized
    private fun clearArrowCaptureMaskForHiddenOverlay() {
        currentArrowMask = null
        pendingStableArrowMask = null
        arrowMaskTransitionFramesRemaining = 0
    }

    @Synchronized
    private fun advanceArrowCaptureMaskAfterFreshFrame() {
        if (arrowMaskTransitionFramesRemaining <= 0) return
        arrowMaskTransitionFramesRemaining--
        if (arrowMaskTransitionFramesRemaining == 0) {
            currentArrowMask = pendingStableArrowMask
            pendingStableArrowMask = null
        }
    }

    private fun setLastEvaluatedThumb(thumb: IntArray?) {
        lastEvaluatedThumb = thumb
        lastEvaluatedArrowMask = currentArrowMask?.copyOf()
    }

    @Volatile
    private var overlayViewportW = 0

    @Volatile
    private var overlayViewportH = 0

    private var realScreenW = 1080
    private var realScreenH = 2400
    private var screenDpi = 420
    private var capW = 540
    private var capH = 1200

    private var latestFrameBitmap: Bitmap? = null
    // Reusable ImageReader decode surfaces. The padded surface receives the Image plane
    // directly; the crop surface is reused when rowStride includes padding.
    private var captureScratchBitmap: Bitmap? = null
    private var captureTargetBitmap: Bitmap? = null
    private var captureCopyCanvas: Canvas? = null
    private val captureSourceRect = Rect()
    private val captureDestinationRect = Rect()
    @Volatile private var latestFrameCopyElapsedMs = 0L
    private var latestFrameTimestampMs = 0L
    // ImageReader frame identity is independent of the wall-clock time used by UI status.
    @Volatile
    private var latestFrameSequence = 0L
    @Volatile
    private var latestFrameTimestampNs = 0L
    private var captureFrameSequence = 0L
    @Volatile
    private var syncRequestedFrameSequence = 0L
    @Volatile
    private var syncRequestedTimestampNs = 0L
    private var syncRequestedAtMs = 0L
    private var prevFrameThumb: IntArray? = null
    private var lastEvaluatedThumb: IntArray? = null
    @Volatile
    private var lastEvaluatedArrowMask: BooleanArray? = null
    private var lastFailedProbeThumb: IntArray? = null
    private var staticSinceMs = 0L
    private var lastAutoProbeMs = 0L
    private var lastHeartbeatMs = 0L
    private var holdingPieceSinceMs = 0L
    private var premoveQueuedSinceMs = 0L
    private var liveFrameVerifyCounter = 0
    private var lastLiveRecognitionMs = 0L
    private var adaptiveRecognitionUntilMs = 0L
    private var lastFollowUpNudgeMs = 0L
    private var lastCaptureSurfaceReattachMs = 0L
    private var captureSurfaceRecoveryScheduled = false
    private var lastProcessedLiveFrameSequence = 0L
    private var needsFollowUpCheck = false
    @Volatile private var unclearProtectionActive = false
    private var arrowsTemporarilySuppressed = false
    private var arrowSuppressedOnceForCurrentMove = false
    private var rejectedWithArrowsCount = 0
    private var consecutiveRejectedLiveFrames = 0
    private var consecutiveBlackProbes = 0
    private var pendingConfirmFen: String? = null

    @Volatile
    private var overlayBaselineRefreshAtMs = 0L
    @Volatile
    private var overlayBaselineRefreshSawMotion = false
    private val liveReconciliationWatchdog = LiveReconciliationWatchdog()
    private var missedVisualChangeLatched = false

    private val themeClearListener: () -> Unit = {
        val h = captureHandler
        if (h != null) {
            h.post {
                vision.clearThemeBank()
                LiveStateRepository.update { it.copy(learnedThemeCount = 0) }
            }
        } else {
            vision.clearThemeBank()
            LiveStateRepository.update { it.copy(learnedThemeCount = 0) }
        }
    }

    private val failsafeUnsuppressArrowsRunnable = Runnable {
        // Never reveal the previous arrows merely because the 650 ms timer expired.
        // An unresolved observation stays hidden until a trusted position is confirmed
        // or the bounded watchdog starts a clean sync.
        captureHandler?.post {
            if (!arrowsTemporarilySuppressed || pendingSync || boardOcclusionSinceMs > 0L) return@post
            if (needsFollowUpCheck || missedVisualChangeLatched || liveReconciliationWatchdog.isActive) {
                noteUnresolvedLiveObservation(System.currentTimeMillis(), "arrow-suppression watchdog")
            } else {
                restoreSuppressedArrowsIfUnchanged()
            }
        }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                captureHandler?.post { ensureDisplayMetricsMatch() }
            }
        }
    }

    private val failsafeRestoreRunnable = Runnable {
        restoreOverlaysAfterSync()
    }

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isDeviceScreenInteractive = false
                    val h = captureHandler
                    if (h != null) {
                        h.post {
                            try {
                                imageReader?.acquireLatestImage()?.close()
                            } catch (_: Throwable) {
                            }
                            scrubCaptureMemory(releaseArrays = false)
                        }
                    } else {
                        scrubCaptureMemory(releaseArrays = false)
                    }
                    mainHandler.post {
                        updateOverlayVisibilityForHostApp(LiveStateRepository.isMainActivityVisible)
                    }
                }
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> {
                    val pm = getSystemService(PowerManager::class.java)
                    val km = getSystemService(KeyguardManager::class.java)
                    val interactive = pm?.isInteractive == true
                    val unlocked = interactive && km?.isKeyguardLocked == false
                    isDeviceScreenInteractive = interactive
                    if (!unlocked) {
                        val h = captureHandler
                        if (h != null) {
                            h.post {
                                try {
                                    imageReader?.acquireLatestImage()?.close()
                                } catch (_: Throwable) {
                                }
                                scrubCaptureMemory(releaseArrays = false)
                            }
                        }
                    }
                    mainHandler.post {
                        updateOverlayVisibilityForHostApp(LiveStateRepository.isMainActivityVisible)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        serviceAlive = true
        AccessibilityWindowSignals.onWindowChange = {
            if (serviceAlive && isDeviceScreenInteractive &&
                !LiveStateRepository.isMainActivityVisible && !hasValidBoardSync && !pendingSync
            ) {
                // Force a fresh compositor buffer; the revision causes its callback to bypass
                // the one-second idle throttle and run only the lightweight board sentinel.
                requestCompositorNudge()
            }
        }
        RustChessCore.resetLiveOperatingState()
        val pm = getSystemService(PowerManager::class.java)
        isDeviceScreenInteractive = pm?.isInteractive != false
        settingsStore = SettingsStore.get(this)
        lastAppliedSettings = settingsStore.settings
        unclearProtectionActive = false
        RustChessCore.updateBoardPresence(false)
        RustChessCore.resetUnclearProtection()
        RustChessCore.resetOverlayRevision()
        lastRenderedOverlayRevision = 0L
        stockfish = StockfishUciEngine(this)
        vision = DuckVisionEngine(File(filesDir, SettingsStore.THEME_BANK_FILENAME))
        LiveStateRepository.addThemeClearListener(themeClearListener)
        displayManager = getSystemService(DISPLAY_SERVICE) as? DisplayManager
        displayManager?.registerDisplayListener(displayListener, mainHandler)

        createOverlayWindows()
        if (!serviceAlive) {
            return
        }
        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        screenReceiverRegistered = true
        updateOverlayVisibilityForHostApp(LiveStateRepository.isMainActivityVisible)
        LiveStateRepository.onMainActivityVisibilityChanged = { inHostApp ->
            mainHandler.post {
                updateOverlayVisibilityForHostApp(inHostApp)
            }
            if (!inHostApp &&
                isScreenUnlockedAndInteractive() &&
                mediaProjection != null &&
                LiveStateRepository.current.hasProjection
            ) {
                triggerCleanSync(180L)
            }
        }
        settingsStore.addListener(this)
        LiveStateRepository.update {
            it.copy(
                serviceRunning = true,
                isModalOccluded = false,
                learnedThemeCount = vision.learnedThemeCount,
                statusMessage = "Waiting for screen-capture permission…"
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captureHandler?.post { ensureDisplayMetricsMatch() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopFullService()
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOW -> {
                if (mediaProjection == null || !LiveStateRepository.current.hasProjection) {
                    ProjectionRequestActivity.launch(this)
                } else {
                    triggerCleanSync(manualUserRequest = true)
                }
                return START_NOT_STICKY
            }
            ACTION_CLEAR_THEMES -> {
                SettingsStore.clearLearnedThemesOnDisk(this)
                return START_NOT_STICKY
            }
            ACTION_START_PROJECTION -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = IntentCompat.getParcelableExtra(
                    intent,
                    EXTRA_RESULT_DATA,
                    Intent::class.java
                )
                if (code == Activity.RESULT_OK && data != null) {
                    startAsForeground()
                    startScreenCapture(code, data)
                }
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onSettingsChanged(settings: LiveSettings) {
        val prev = lastAppliedSettings
        lastAppliedSettings = settings
        val needReanalysis = settings.requiresEngineReanalysis(prev)
        if (prev?.unclearProtectionEnabled != settings.unclearProtectionEnabled &&
            !settings.unclearProtectionEnabled
        ) {
            // Publish OFF synchronously so even the frame currently being processed
            // cannot enter another deep-verification pass.
            unclearProtectionActive = false
            mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
            mainHandler.post { boardOverlayView?.setArrowsSuppressed(false) }
            // Reset Rust-owned session/cooldown state on the serialized capture worker.
            captureHandler?.post {
                needsFollowUpCheck = false
                RustChessCore.resetUnclearProtection()
                liveReconciliationWatchdog.reset()
            }
        }

        if (!settings.autoPlayEnabled) {
            cancelAutoPlay(true)
            clearAutoPlayVisualVerification()
        }
        if (!needReanalysis && prev?.showOverlayArrows != settings.showOverlayArrows) {
            captureHandler?.post {
                stageArrowCaptureMask(GeometricArrowMask.buildMask(
                    DuckVisionEngine.BOARD_SIZE,
                    vision.orientation,
                    currentSuggestions,
                    settings.showOverlayArrows
                ))
                overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
                    overlayBaselineRefreshSawMotion = false
            }
        }

        mainHandler.post {
            val snap = LiveStateRepository.current
            boardOverlayView?.updateDisplay(
                suggestions = currentSuggestions,
                evaluation = snap.analysis?.evaluation,
                orientation = snap.orientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent
            )
            floatingHudView?.render(snap)
        }

        // Only re-run Stockfish on worker handler when engine parameters actually changed
        if (needReanalysis) {
            captureHandler?.post {
                if (serviceAlive &&
                    mediaProjection != null &&
                    hasValidBoardSync &&
                    !modalOccludedActive &&
                    !gameTracker.position.isGameOver()
                ) {
                    runEngineForCurrentPosition()
                }
            }
        }
    }

    private fun startAsForeground() {
        val channelId = "duckchess_live_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "DuckChess+ Live", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, LiveMainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("DuckChess+ is monitoring live")
            .setContentText("Tap ↻ on the floating overlay to sync the chessboard")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openApp)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(101, notif)
        }
    }

    private fun createOverlayWindows() {
        if (!Settings.canDrawOverlays(this)) {
            serviceAlive = false
            stopSelf()
            return
        }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm
        refreshScreenMetrics()

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val arrowView = BoardOverlayView(this).apply {
            // Board bounds are measured in full-screen capture coordinates. Map them into
            // this overlay's Canvas using its actual on-screen origin, not assumed view bounds.
            useLocalContainerBounds = false
            setScreenMetrics(realScreenW, realScreenH)
            onViewportChanged = { vw, vh ->
                overlayViewportW = vw
                overlayViewportH = vh
                captureHandler?.post { ensureDisplayMetricsMatch() }
            }
        }
        val aParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // Fix Bug #9: Android 12–15 (API 31+) blocks 100% of pass-through touches under
            // TYPE_APPLICATION_OVERLAY windows unless window alpha <= maximumObscuringOpacityForTouch (0.8f)!
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val maxOp = (getSystemService(Context.INPUT_SERVICE) as? InputManager)
                    ?.maximumObscuringOpacityForTouch ?: 0.8f
                alpha = (maxOp * 0.95f).coerceIn(0.35f, 0.78f)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(arrowView, aParams)
        boardOverlayView = arrowView
        arrowParams = aParams

        val hParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 140
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val hud = FloatingHudView(
            this,
            wm,
            hParams,
            settingsStore,
            object : FloatingHudView.Callbacks {
                override fun onSyncClicked() {
                    if (mediaProjection == null || !LiveStateRepository.current.hasProjection) {
                        ProjectionRequestActivity.launch(this@LiveAnalyzerService)
                    } else {
                        triggerCleanSync(manualUserRequest = true)
                    }
                }

                override fun onStopClicked() {
                    stopFullService()
                }

                override fun onOpenInAppWebClicked() {
                    InAppChessActivity.launch(this@LiveAnalyzerService, fromService = true)
                    mainHandler.postDelayed({ stopFullService() }, 150L)
                }

                override fun onHudDragStateChanged(dragging: Boolean) {
                    hudDragActive = dragging
                    if (!dragging) hudDragQuietUntilMs = System.currentTimeMillis() + 450L
                }
            }
        )
        wm.addView(hud, hParams)
        floatingHudView = hud
        hudParams = hParams
    }

    private fun queryPhysicalDisplayMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        val disp = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (disp != null) {
            @Suppress("DEPRECATION")
            disp.getRealMetrics(dm)
        } else {
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.getRealMetrics(dm)
        }
        // Cross-check orientation with fullscreen overlay window when BlueStacks rotates
        val vw = overlayViewportW
        val vh = overlayViewportH
        if (vw >= 360 && vh >= 360 && dm.widthPixels > 0 && dm.heightPixels > 0) {
            val dmLandscape = dm.widthPixels > dm.heightPixels
            val viewLandscape = vw > vh
            if (dmLandscape != viewLandscape) {
                val tmp = dm.widthPixels
                dm.widthPixels = dm.heightPixels
                dm.heightPixels = tmp
            }
        }
        return dm
    }

    private fun refreshScreenMetrics() {
        val dm = queryPhysicalDisplayMetrics()
        realScreenW = max(360, dm.widthPixels)
        realScreenH = max(360, dm.heightPixels)
        screenDpi = max(160, dm.densityDpi)
        boardOverlayView?.setScreenMetrics(realScreenW, realScreenH)
    }

    private fun startScreenCapture(resultCode: Int, resultData: Intent) {
        stopCaptureOnly()
        refreshScreenMetrics()
        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return
        val proj = try {
            mgr.getMediaProjection(resultCode, resultData)
        } catch (_: SecurityException) {
            LiveStateRepository.update {
                it.copy(
                    hasProjection = false,
                    statusMessage = "Screen-capture permission expired — tap ↻ to grant it again"
                )
            }
            mainHandler.post { floatingHudView?.render(LiveStateRepository.current) }
            null
        } ?: return
        mediaProjection = proj

        val thread = HandlerThread("duckchess-capture").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        val verifier = HandlerThread("duckchess-verification").apply { start() }
        verificationThread = verifier
        verificationHandler = Handler(verifier.looper)
        val chessTalVerifier = HandlerThread(
            "duckchess-chesstal-verification",
            android.os.Process.THREAD_PRIORITY_BACKGROUND
        ).apply { start() }
        chessTalVerificationThread = chessTalVerifier
        chessTalVerificationHandler = Handler(chessTalVerifier.looper)
        lastScheduledChessTalSignature = null
        lastAppliedVerificationFrameSequence = 0L

        // Android 14+ (API 34+) REQUIRES registerCallback BEFORE createVirtualDisplay
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                if (projectionCallback !== this || mediaProjection !== proj) {
                    return
                }
                projectionCallback = null
                mediaProjection = null
                try {
                    proj.unregisterCallback(this)
                } catch (_: Exception) {
                }
                try {
                    virtualDisplay?.release()
                } catch (_: Exception) {
                }
                virtualDisplay = null
                try {
                    imageReader?.acquireLatestImage()?.close()
                } catch (_: Throwable) {
                }
                try {
                    imageReader?.close()
                } catch (_: Exception) {
                }
                imageReader = null
                scrubCaptureMemory(releaseArrays = true)
                hasValidBoardSync = false
                modalOccludedActive = false
                pendingSync = false
                pendingManualSync = false
                engineReqGen.incrementAndGet()
                stockfish.stopCurrentSearch()
                if (serviceAlive) {
                    mainHandler.post {
                        stopFullService("Screen-capture session ended · restart monitoring to continue")
                    }
                }
            }
        }
        projectionCallback = cb
        proj.registerCallback(cb, handler)

        capW = min(900, max(640, (realScreenW * 2) / 3))
        capH = ((capW.toFloat() * realScreenH) / realScreenW).roundToInt().coerceAtLeast(360)
        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener(imageAvailableListener, handler)

        virtualDisplay = proj.createVirtualDisplay(
            "duckchess_live_display",
            capW,
            capH,
            max(160, (screenDpi * capW) / realScreenW),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        LiveStateRepository.update {
            it.copy(
                hasProjection = true,
                isModalOccluded = false,
                statusMessage = if (LiveStateRepository.isMainActivityVisible) {
                    "Monitoring started — open a chess app to begin"
                } else {
                    "Finding and syncing the chessboard…"
                }
            )
        }
        if (!LiveStateRepository.isMainActivityVisible) {
            triggerCleanSync()
        }
        scheduleNextFrame(16L)
    }

    private fun scheduleBackgroundBoardVerification(
        pixels: IntArray,
        width: Int,
        height: Int,
        region: BoardDetector.DetectedRegion,
        frameSequence: Long,
        forceFullScan: Boolean
    ) {
        if (frameSequence <= 0L || !serviceAlive) return
        val requestId = verificationRequestSequence.incrementAndGet()
        val request = BackgroundBoardVerificationRequest(
            requestId = requestId,
            epoch = verificationEpoch.get(),
            pixels = pixels.copyOf(),
            width = width,
            height = height,
            region = BoardDetector.DetectedRegion(
                region.left, region.top, region.size, region.confidence
            ),
            frameSequence = frameSequence,
            forceFullScan = forceFullScan,
            boardFen = gameTracker.position.boardFen(),
            whiteToMove = gameTracker.position.whiteToMove
        )
        // Replace an older queued snapshot instead of silently dropping the newest frame.
        pendingBoardVerification.getAndSet(request)?.pixels?.fill(0)
        val worker = verificationHandler ?: run {
            pendingBoardVerification.getAndSet(null)?.pixels?.fill(0)
            return
        }
        scheduleBackgroundBoardVerificationDrain(worker)
    }

    private fun scheduleBackgroundBoardVerificationDrain(worker: Handler) {
        if (!verificationInFlight.compareAndSet(false, true)) return
        val posted = worker.post {
            try {
                while (serviceAlive) {
                    val request = pendingBoardVerification.getAndSet(null) ?: break
                    if (request.requestId != verificationRequestSequence.get() ||
                        request.epoch != verificationEpoch.get()
                    ) {
                        request.pixels.fill(0)
                        continue
                    }

                    val cachedValid = BoardDetector.verifyCachedRegion(
                        request.pixels, request.width, request.height, request.region
                    )
                    val detected = if (!cachedValid || request.forceFullScan) {
                        BoardDetector.locateBoard(request.pixels, request.width, request.height)
                    } else {
                        request.region
                    }
                    request.pixels.fill(0)

                    val target = captureHandler ?: continue
                    target.post {
                        if (!serviceAlive ||
                            request.epoch != verificationEpoch.get() ||
                            request.requestId != verificationRequestSequence.get() ||
                            request.frameSequence <= lastAppliedVerificationFrameSequence ||
                            pendingSync ||
                            gameTracker.position.boardFen() != request.boardFen ||
                            gameTracker.position.whiteToMove != request.whiteToMove
                        ) return@post

                        val currentRegion = cachedDetectedRegion ?: return@post
                        if (currentRegion.left != request.region.left ||
                            currentRegion.top != request.region.top ||
                            currentRegion.size != request.region.size
                        ) return@post

                        lastAppliedVerificationFrameSequence = request.frameSequence
                        if (detected == null || detected.size < 80) {
                            if (!cachedValid) {
                                pauseForTemporaryBoardOcclusion(
                                    System.currentTimeMillis(),
                                    "background board verification could not confirm the cached region"
                                )
                            }
                            return@post
                        }

                        val tolerance = max(4, request.region.size / 40)
                        val geometryChanged = LiveFramePacing.hasBoardGeometryChanged(
                            request.region.left, request.region.top, request.region.size,
                            detected.left, detected.top, detected.size, tolerance
                        )
                        if (geometryChanged) {
                            cachedDetectedRegion = detected
                            detectedNormRect = NormalizedRect(
                                detected.left.toFloat() / request.width,
                                detected.top.toFloat() / request.height,
                                (detected.left + detected.size).toFloat() / request.width,
                                (detected.top + detected.size).toFloat() / request.height
                            )
                            Log.i(
                                "DuckChessLive",
                                "Background verifier found changed board geometry at frame ${request.frameSequence}"
                            )
                            invalidateStaleBoardAnalysis()
                            triggerCleanSync(130L)
                        } else if (cachedValid) {
                            markBoardPresenceConfirmed()
                        } else if (lastAppliedSettings?.unclearProtectionEnabled == true) {
                            noteUnresolvedLiveObservation(
                                System.currentTimeMillis(),
                                "background board-boundary verification failed"
                            )
                        } else {
                            triggerCleanSync(130L)
                        }
                    }
                }
            } finally {
                verificationInFlight.set(false)
                // Close the race where a newer request arrived as the worker was draining.
                if (pendingBoardVerification.get() != null && serviceAlive) {
                    verificationHandler?.let { scheduleBackgroundBoardVerificationDrain(it) }
                }
            }
        }
        if (!posted) {
            verificationInFlight.set(false)
            pendingBoardVerification.getAndSet(null)?.pixels?.fill(0)
        }
    }

    private fun clearChangedSquareShadowRequest(request: ChangedSquareShadowRequest) {
        request.previousPixels.fill(0)
        request.currentPixels.fill(0)
        request.previousArrowMask?.fill(false)
        request.currentArrowMask?.fill(false)
    }

    private fun scheduleChangedSquareShadow(
        previousPixels: IntArray,
        currentPixels: IntArray,
        previousArrowMask: BooleanArray?,
        currentArrowMask: BooleanArray?,
        orientation: String,
        trustedPosition: ChessPosition,
        observedBoard: CharArray,
        frameSequence: Long
    ) {
        val worker = verificationHandler ?: return
        if (!serviceAlive || frameSequence <= 0L) return
        val request = ChangedSquareShadowRequest(
            requestId = changedSquareShadowSequence.incrementAndGet(),
            previousPixels = previousPixels.copyOf(),
            currentPixels = currentPixels.copyOf(),
            previousArrowMask = previousArrowMask?.copyOf(),
            currentArrowMask = currentArrowMask?.copyOf(),
            orientation = orientation,
            trustedPosition = trustedPosition,
            observedBoard = observedBoard.copyOf(),
            frameSequence = frameSequence
        )
        pendingChangedSquareShadow.getAndSet(request)?.let(::clearChangedSquareShadowRequest)
        scheduleChangedSquareShadowDrain(worker)
    }

    private fun scheduleChangedSquareShadowDrain(worker: Handler) {
        if (!changedSquareShadowInFlight.compareAndSet(false, true)) return
        val posted = worker.post {
            try {
                while (serviceAlive) {
                    val request = pendingChangedSquareShadow.getAndSet(null) ?: break
                    if (request.requestId != changedSquareShadowSequence.get()) {
                        clearChangedSquareShadowRequest(request)
                        continue
                    }
                    val startedNs = System.nanoTime()
                    val changedSquares = ChangedSquareMoveMatcher.detectChangedSquares(
                        previousPixels = request.previousPixels,
                        currentPixels = request.currentPixels,
                        previousArrowMask = request.previousArrowMask,
                        currentArrowMask = request.currentArrowMask,
                        orientation = request.orientation
                    )
                    val proposal = ChangedSquareMoveMatcher.propose(
                        trustedPosition = request.trustedPosition,
                        observedBoard = request.observedBoard,
                        pixelChangedSquares = changedSquares,
                        maxPlies = 2
                    )
                    val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                    clearChangedSquareShadowRequest(request)
                    if (request.requestId == changedSquareShadowSequence.get()) {
                        Log.d(
                            "DuckChessLive",
                            "Changed-square shadow: frame=${request.frameSequence} changedPixels=${changedSquares.size} pieceSquares=${proposal.observedChangedSquares.size} candidates=${proposal.candidatePaths.size} proposal=${proposal.proposedMoves} elapsedMs=$elapsedMs"
                        )
                    }
                }
            } finally {
                changedSquareShadowInFlight.set(false)
                if (pendingChangedSquareShadow.get() != null && serviceAlive) {
                    verificationHandler?.let { scheduleChangedSquareShadowDrain(it) }
                }
            }
        }
        if (!posted) {
            changedSquareShadowInFlight.set(false)
            pendingChangedSquareShadow.getAndSet(null)?.let(::clearChangedSquareShadowRequest)
        }
    }

    private fun stopBackgroundVerificationThread() {
        verificationEpoch.incrementAndGet()
        verificationRequestSequence.incrementAndGet()
        val handler = verificationHandler
        val thread = verificationThread
        verificationHandler = null
        verificationThread = null
        handler?.removeCallbacksAndMessages(null)
        verificationInFlight.set(false)
        pendingBoardVerification.getAndSet(null)?.pixels?.fill(0)
        changedSquareShadowSequence.incrementAndGet()
        pendingChangedSquareShadow.getAndSet(null)?.let(::clearChangedSquareShadowRequest)
        changedSquareShadowInFlight.set(false)
        thread?.quitSafely()

        chessTalVerificationSequence.incrementAndGet()
        chessTalVerificationHandler?.removeCallbacksAndMessages(null)
        chessTalVerificationHandler = null
        chessTalVerificationThread?.quitSafely()
        chessTalVerificationThread = null
        chessTalVerificationInFlight.set(false)
        pendingChessTalVerification.getAndSet(null)?.let(::clearSecondaryChessTalRequest)
        lastScheduledChessTalSignature = null
        lastChessTalVerificationAttemptSignature = null
        lastChessTalVerificationAttemptAtMs = 0L
    }

    private fun markBoardPresenceConfirmed(nowMs: Long = System.currentTimeMillis()) {
        boardPresenceConfirmedAtMs = nowMs.coerceAtLeast(1L)
        boardOcclusionSinceMs = 0L
        lastBoardOcclusionProbeAtMs = 0L
        if (hasValidBoardSync) captureHandler?.removeCallbacks(releaseIdleStockfishRunnable)
        RustChessCore.updateBoardPresence(true)
    }

    private fun clearBoardPresenceGate() {
        boardPresenceConfirmedAtMs = 0L
        boardOcclusionSinceMs = 0L
        lastBoardOcclusionProbeAtMs = 0L
        unclearProtectionActive = false
        needsFollowUpCheck = false
        missedVisualChangeLatched = false
        liveReconciliationWatchdog.reset()
        RustChessCore.updateBoardPresence(false)
        RustChessCore.resetUnclearProtection()
    }

    private fun enterDeepIdleBecauseBoardAbsent(bmp: Bitmap) {
        lastFailedProbeThumb = extractFullFrameThumb48(bmp)
        clearBoardPresenceGate()
        liveReconciliationWatchdog.reset()
        needsFollowUpCheck = false
        arrowsTemporarilySuppressed = false
        mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
        if (!hasValidBoardSync) return
        hasValidBoardSync = false
        modalOccludedActive = false
        detectedNormRect = null
        cachedDetectedRegion = null
        engineReqGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        scheduleIdleStockfishRelease()
        currentSuggestions = emptyList()
        clearArrowCaptureMaskForHiddenOverlay()
        mainHandler.post {
            boardOverlayView?.setArrowsSuppressed(false)
            boardOverlayView?.setBoardNormRect(null)
            boardOverlayView?.updateDisplay(
                suggestions = emptyList(),
                evaluation = null,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = false,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            LiveStateRepository.update {
                it.copy(
                    boardNormRect = null,
                    isModalOccluded = false,
                    analysis = null,
                    statusMessage = "Chessboard not detected · deep idle"
                )
            }
            floatingHudView?.render(LiveStateRepository.current)
        }
    }

    private fun pauseForTemporaryBoardOcclusion(nowMs: Long, reason: String) {
        cancelAutoPlay(false)
        if (boardOcclusionSinceMs > 0L) return
        boardOcclusionSinceMs = nowMs.coerceAtLeast(1L)
        lastBoardOcclusionProbeAtMs = 0L
        if (currentSuggestions.isNotEmpty() && !arrowsTemporarilySuppressed) {
            suppressOverlayArrowsForCleanRead()
        }
        Log.i("DuckChessLive", "Temporarily pausing board recognition: $reason")
        requestCompositorNudge()
        mainHandler.post {
            LiveStateRepository.update {
                it.copy(statusMessage = "Board temporarily occluded · keeping last trusted position")
            }
            floatingHudView?.render(LiveStateRepository.current)
        }
    }

    private fun isBoardPresenceFresh(nowMs: Long): Boolean {
        val confirmedAt = boardPresenceConfirmedAtMs
        return hasValidBoardSync && detectedNormRect != null && cachedDetectedRegion != null &&
            confirmedAt > 0L && nowMs >= confirmedAt && nowMs - confirmedAt <= 1_200L
    }

    private fun isScreenUnlockedAndInteractive(): Boolean {
        if (!isDeviceScreenInteractive) return false
        val pm = getSystemService(PowerManager::class.java)
        val km = getSystemService(KeyguardManager::class.java)
        return (pm?.isInteractive == true) && (km?.isKeyguardLocked == false)
    }

    private fun updateOverlayVisibilityForHostApp(inHostApp: Boolean) {
        if (!serviceAlive) return
        val vis = if (!inHostApp && isScreenUnlockedAndInteractive()) View.VISIBLE else View.GONE
        boardOverlayView?.visibility = vis
        floatingHudView?.visibility = vis
        if (vis == View.VISIBLE) refreshFloatingOverlayFromLatestState()
    }

    /**
     * Rehydrate the floating renderer from the shared latest snapshot whenever its window
     * becomes visible again. This is independent of the in-app renderer instance.
     */
    private fun refreshFloatingOverlayFromLatestState() {
        val snapshot = LiveStateRepository.current
        val cfg = settingsStore.settings
        boardOverlayView?.setBoardNormRect(snapshot.boardNormRect)
        boardOverlayView?.updateDisplay(
            suggestions = snapshot.analysis?.suggestions ?: currentSuggestions,
            evaluation = snapshot.analysis?.evaluation,
            orientation = snapshot.orientation,
            showArrows = cfg.showOverlayArrows,
            showEvalBar = cfg.showOverlayEvalBar,
            arrowOpacityPercent = cfg.arrowOpacityPercent
        )
        boardOverlayView?.postInvalidateOnAnimation()
    }

    private fun requestCompositorNudge() {
        mainHandler.post {
            boardOverlayView?.nudgeCompositorFlush()
        }
    }

    private fun releaseLatestFrameBitmap() {
        latestFrameBitmap = null
        val scratch = captureScratchBitmap
        val target = captureTargetBitmap
        captureScratchBitmap = null
        captureTargetBitmap = null
        captureCopyCanvas = null
        if (target != null && target !== scratch && !target.isRecycled) {
            try { target.eraseColor(0) } catch (_: Throwable) { }
            target.recycle()
        }
        if (scratch != null && !scratch.isRecycled) {
            try { scratch.eraseColor(0) } catch (_: Throwable) { }
            scratch.recycle()
        }
    }

    private fun scrubCaptureMemory(releaseArrays: Boolean = false) {
        clearTrustedBoardPixelCache()
        releaseLatestFrameBitmap()
        latestFrameTimestampMs = 0L
        latestFrameSequence = 0L
        latestFrameTimestampNs = 0L
        lastProcessedLiveFrameSequence = captureFrameSequence
        RustChessCore.resetLiveObservationGate()
        liveReconciliationWatchdog.reset()
        missedVisualChangeLatched = false
        overlayBaselineRefreshSawMotion = false
        val buf = framePixelsBuffer
        if (buf.isNotEmpty()) {
            buf.fill(0)
        }
        if (releaseArrays) {
            framePixelsBuffer = IntArray(0)
        }
        prevFrameThumb?.fill(0)
        prevFrameThumb = null
        lastEvaluatedThumb?.fill(0)
        lastEvaluatedThumb = null
        lastEvaluatedArrowMask?.fill(false)
        lastEvaluatedArrowMask = null
        lastFailedProbeThumb?.fill(0)
        lastFailedProbeThumb = null
    }

    private fun setHudTouchable(touchable: Boolean) {
        val wm = windowManager ?: return
        val hud = floatingHudView ?: return
        val hp = hudParams ?: return
        val desiredFlags = if (touchable) {
            hp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            hp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (hp.flags != desiredFlags) {
            hp.flags = desiredFlags
            if (hud.isAttachedToWindow) {
                try {
                    wm.updateViewLayout(hud, hp)
                } catch (_: Exception) {
                }
            }
        }
    }

    fun triggerCleanSync(delayMs: Long = 160L, manualUserRequest: Boolean = false) {
        val now = System.currentTimeMillis()
        // Coalesce automatic recovery requests. Repeated uncertain frames must not
        // restart the sync baseline or enqueue repeated overlay hide/show transitions.
        if (!LiveStabilityPolicy.shouldStartSync(pendingSync, manualUserRequest)) return

        val alreadyPending = pendingSync
        pendingSync = true
        floatingHudView?.setSyncing(true)
        syncRequestedAtMs = now
        syncRequestedFrameSequence = latestFrameSequence
        syncRequestedTimestampNs = latestFrameTimestampNs

        if (manualUserRequest) {
            forceSyncConsensus.reset()
            forceSyncStartedAtMs = now
            pendingManualSync = true
            // Stop stale-position search, but retain the last trusted arrows and HUD.
            // The sync recognizer masks their known geometry instead of hiding windows.
            engineReqGen.incrementAndGet()
            stockfish.stopCurrentSearch()
            LiveStateRepository.update {
                it.copy(statusMessage = "Force sync: scanning the full chessboard…")
            }
        } else if (!alreadyPending) {
            pendingManualSync = false
        }

        mainHandler.post {
            // Keep both windows mounted, visible, and touch-stable during reconciliation.
            boardOverlayView?.nudgeCompositorFlush()
            if (!alreadyPending || manualUserRequest) {
                syncRequestedAtMs = System.currentTimeMillis()
                syncRequestedFrameSequence = latestFrameSequence
                syncRequestedTimestampNs = latestFrameTimestampNs
            }
            mainHandler.removeCallbacks(failsafeRestoreRunnable)
            mainHandler.postDelayed(failsafeRestoreRunnable, max(1100L, delayMs))
        }
    }

    private fun restoreOverlaysAfterSync() {
        floatingHudView?.setSyncing(false)
        mainHandler.removeCallbacks(failsafeRestoreRunnable)
        mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
        arrowsTemporarilySuppressed = false
        boardOverlayView?.setArrowsSuppressed(false)
        boardOverlayView?.alpha = 1f
        floatingHudView?.alpha = 1f
        setHudTouchable(true)
        boardOverlayView?.nudgeCompositorFlush()
    }

    private fun scheduleIdleStockfishRelease() {
        val handler = captureHandler ?: return
        handler.removeCallbacks(releaseIdleStockfishRunnable)
        handler.postDelayed(releaseIdleStockfishRunnable, 3_000L)
    }

    private fun scheduleNextFrame(delayMs: Long) {
        if (!serviceAlive) return
        val handler = captureHandler ?: return
        handler.removeCallbacks(processFrameRunnable)
        handler.postDelayed(processFrameRunnable, delayMs.coerceAtLeast(0L))
    }

    private fun processFrame() {
        if (!serviceAlive) return
        var nextDelay = 35L
        var img: Image? = null
        var consumedFreshImageFrame = false
        var deepIdleBoardCandidate = false
        try {
            val pm = getSystemService(PowerManager::class.java)
            val km = getSystemService(KeyguardManager::class.java)
            if (!isDeviceScreenInteractive || pm?.isInteractive == false || km?.isKeyguardLocked == true) {
                clearBoardPresenceGate()
                stockfish.stopCurrentSearch()
                scheduleIdleStockfishRelease()
                RustChessCore.resetLiveOperatingState()
                try {
                    imageReader?.acquireLatestImage()?.close()
                } catch (_: Throwable) {
                }
                scrubCaptureMemory(releaseArrays = false)
                nextDelay = 500L
                return
            }
            if (LiveStateRepository.isMainActivityVisible) {
                clearBoardPresenceGate()
                stockfish.stopCurrentSearch()
                scheduleIdleStockfishRelease()
                RustChessCore.resetLiveOperatingState()
                // Pause screen scanning and scrub previous screen pixels while user is inside duckchess main UI
                try {
                    imageReader?.acquireLatestImage()?.close()
                } catch (_: Throwable) {
                }
                scrubCaptureMemory(releaseArrays = false)
                nextDelay = 220L
                return
            }
            if (ensureDisplayMetricsMatch()) {
                nextDelay = 120L
                return
            }
            val reader = imageReader ?: return
            val now = System.currentTimeMillis()
            val accessibilityRevision = AccessibilityWindowSignals.revision
            val accessibilityWakePending = accessibilityRevision != lastAccessibilityWindowRevision

            // Ignore compositor frames changed only by dragging the floating HUD.
            if (LiveFramePacing.shouldPauseForHudDrag(
                    hudDragActive, now, hudDragQuietUntilMs, forceSyncPending = pendingSync
                )
            ) {
                try { reader.acquireLatestImage()?.close() } catch (_: Throwable) { }
                nextDelay = 28L
                return
            }

            // Rust owns the idle/active transition and one-second probe cadence. Kotlin's
            // deterministic policy remains the compatibility fallback if the native library is absent.
            val rustIdleDelay = RustChessCore.idleProbeDelayMs(hasValidBoardSync, pendingSync)
            val idleDelay = if (accessibilityWakePending) 0L else rustIdleDelay ?: if (
                LiveFramePacing.shouldDecodeFrame(hasValidBoardSync, pendingSync, now, lastIdleProbeAtMs)
            ) 0L else LiveFramePacing.idleProbeDelayMs(now, lastIdleProbeAtMs)
            if (!hasValidBoardSync && !pendingSync && idleDelay > 0L) {
                try { reader.acquireLatestImage()?.close() } catch (_: Throwable) { }
                nextDelay = idleDelay.coerceIn(80L, LiveFramePacing.IDLE_PROBE_INTERVAL_MS)
                return
            }
            if (liveReconciliationWatchdog.isActive && hasValidBoardSync && !pendingSync &&
                !modalOccludedActive && boardOcclusionSinceMs <= 0L
            ) {
                if (noteUnresolvedLiveObservation(now, "fresh-frame watchdog")) {
                    nextDelay = 40L
                    return
                }
            }
            img = reader.acquireLatestImage()
            var gotFreshImage = false

            // In true Deep Idle, inspect the ImageReader plane directly. A negative
            // 64x64 sentinel result drops the frame before Bitmap conversion, full-screen
            // IntArray allocation, Rust board location, or piece recognition.
            if (!hasValidBoardSync && !pendingSync && boardOcclusionSinceMs <= 0L) {
                val idleImage = img
                if (idleImage == null) {
                    if (now - lastAutoProbeMs >= 1_400L) {
                        lastAutoProbeMs = now
                        requestCompositorNudge()
                    }
                    releaseLatestFrameBitmap()
                    nextDelay = LiveFramePacing.IDLE_PROBE_INTERVAL_MS
                    return
                }
                val sentinelCandidate = BoardPresenceSentinel.mightContainBoard(idleImage)
                // The 64x64 sentinel is only a fast-path hint, never an authority. Some
                // board themes, scaling, and capture layouts can defeat coarse sampling.
                // Periodically run the full detector anyway so a false negative cannot
                // leave a newly opened game asleep indefinitely.
                val fullScanDue = lastDeepIdleFullScanAtMs <= 0L ||
                    now - lastDeepIdleFullScanAtMs >= 3_000L
                deepIdleBoardCandidate = sentinelCandidate || fullScanDue
                if (fullScanDue) {
                    lastDeepIdleFullScanAtMs = now
                    if (!sentinelCandidate) {
                        Log.i("DuckChessCapture", "Deep-idle sentinel missed; running periodic full-resolution board scan")
                    }
                }
                // Advance the one-second deadline only after a real capture frame was sampled.
                // If ImageReader is empty, leave the probe due so its next callback can wake us.
                lastIdleProbeAtMs = now
                lastAccessibilityWindowRevision = accessibilityRevision
                RustChessCore.markIdleProbeCompleted()
                if (!deepIdleBoardCandidate) {
                    try { idleImage.close() } catch (_: Throwable) { }
                    img = null
                    releaseLatestFrameBitmap()
                    if (now - lastAutoProbeMs >= 1_400L) {
                        lastAutoProbeMs = now
                        requestCompositorNudge()
                    }
                    nextDelay = LiveFramePacing.IDLE_PROBE_INTERVAL_MS
                    return
                }
            }

            if (img != null) {
                val captureTimestampNs = img.timestamp.takeIf { it > 0L } ?: System.nanoTime()
                val decoded = imageToBitmap(img)
                img.close()
                img = null
                if (decoded != null) {
                    val oldBmp = latestFrameBitmap
                    latestFrameBitmap = decoded
                    latestFrameTimestampMs = System.currentTimeMillis()
                    latestFrameSequence = ++captureFrameSequence
                    latestFrameTimestampNs = captureTimestampNs
                    if (oldBmp != null && oldBmp !== decoded && !oldBmp.isRecycled) {
                        try {
                            oldBmp.eraseColor(0)
                        } catch (_: Throwable) {
                        }
                        oldBmp.recycle()
                    }
                    gotFreshImage = true
                    consumedFreshImageFrame = true
                }
            }

            val bmp = latestFrameBitmap
            if (bmp == null || bmp.isRecycled) {
                if (pendingSync || hasValidBoardSync) {
                    requestCompositorNudge()
                    nextDelay = 50L
                } else {
                    if (now - lastAutoProbeMs >= 700L) {
                        lastAutoProbeMs = now
                        requestCompositorNudge()
                    }
                    nextDelay = 350L
                }
                return
            }

            if (!pendingSync && boardOcclusionSinceMs > 0L) {
                val probeDue = LiveFramePacing.isBoardOcclusionProbeDue(now, lastBoardOcclusionProbeAtMs)
                if (gotFreshImage && probeDue) {
                    lastBoardOcclusionProbeAtMs = now
                    val pixels = getFramePixels(bmp)
                    val candidate = BoardDetector.locateBoard(pixels, bmp.width, bmp.height)
                    if (candidate != null && candidate.size >= 80 &&
                        BoardDetector.verifyCachedRegion(pixels, bmp.width, bmp.height, candidate)
                    ) {
                        cachedDetectedRegion = candidate
                        detectedNormRect = NormalizedRect(
                            candidate.left.toFloat() / bmp.width,
                            candidate.top.toFloat() / bmp.height,
                            (candidate.left + candidate.size).toFloat() / bmp.width,
                            (candidate.top + candidate.size).toFloat() / bmp.height
                        )
                        liveReconciliationWatchdog.reset()
                        needsFollowUpCheck = false
                        markBoardPresenceConfirmed(now)
                        triggerCleanSync(100L)
                        nextDelay = 80L
                        return
                    }
                } else if (probeDue) {
                    requestCompositorNudge()
                }
                if (LiveFramePacing.shouldEnterDeepIdleAfterOcclusion(now, boardOcclusionSinceMs)) {
                    enterDeepIdleBecauseBoardAbsent(bmp)
                }
                nextDelay = 250L
                return
            }

            if (pendingSync) {
                // Ensure we have a post-hide frame if overlays were just hidden; nudge once if needed
                // A clean sync must use a frame captured after the overlays were hidden.
                // Never fall back to the cached bitmap after a timeout: that can silently restore
                // the previous position even though the external board has already moved.
                if (!gotFreshImage || latestFrameSequence <= syncRequestedFrameSequence ||
                    latestFrameTimestampNs <= syncRequestedTimestampNs ||
                    latestFrameTimestampMs < syncRequestedAtMs
                ) {
                    requestCompositorNudge()
                    nextDelay = 20L
                    return
                }
                val isManual = pendingManualSync
                if (!collectForceSyncSample(bmp, latestFrameSequence)) {
                    // The first fully validated capture publishes immediately. Follow-up verification
                    // is requested after sync and runs through the live path on a newer frame.
                    pendingSync = true
                    pendingManualSync = isManual
                    syncRequestedFrameSequence = latestFrameSequence
                    syncRequestedTimestampNs = latestFrameTimestampNs
                    syncRequestedAtMs = latestFrameTimestampMs
                    nextDelay = 14L
                    return
                }
                pendingSync = false
                pendingManualSync = false
                handleSyncFrame(bmp, isManualUserSync = isManual)
                lastProcessedLiveFrameSequence = latestFrameSequence
                if (!hasValidBoardSync) {
                    if (framePixelsBuffer.isNotEmpty()) {
                        framePixelsBuffer.fill(0)
                        // The full-display pixel array is several megabytes on common devices.
                        // Deep idle releases it rather than retaining it between one-second probes.
                        framePixelsBuffer = IntArray(0)
                    }
                    prevFrameThumb?.fill(0)
                    prevFrameThumb = null
                    lastEvaluatedThumb?.fill(0)
                    lastEvaluatedThumb = null
                    lastEvaluatedArrowMask?.fill(false)
                    lastEvaluatedArrowMask = null
                    releaseLatestFrameBitmap()
                }
                staticSinceMs = now
                nextDelay = if (modalOccludedActive) 750L else if (!hasValidBoardSync) 380L else 20L
            } else if (!hasValidBoardSync) {
                val curFullThumb = extractFullFrameThumb48(bmp)
                val prevFailed = lastFailedProbeThumb
                val staticFailedUnchanged = prevFailed != null &&
                    curFullThumb != null &&
                    maxSquareDiff48(prevFailed, curFullThumb) <= 2.5f
                // This sentinel is the one always-on Deep Idle job. It samples a tiny
                // 64x64 grid even when the screen thumbnail is unchanged; only a candidate
                // wakes full-resolution extraction and authoritative board recognition.
                val sentinelCandidate = deepIdleBoardCandidate
                if (staticFailedUnchanged && !sentinelCandidate) {
                    releaseLatestFrameBitmap()
                    if (!gotFreshImage && (now - lastAutoProbeMs) >= 1400L) {
                        lastAutoProbeMs = now
                        requestCompositorNudge()
                    }
                    nextDelay = 380L
                } else if (sentinelCandidate || now - lastAutoProbeMs >= 700L) {
                    lastAutoProbeMs = now
                    requestCompositorNudge()
                    if (isFrameBlackedOut(bmp)) {
                        recordBlackFrameObservation(isBlack = true)
                        releaseLatestFrameBitmap()
                        lastFailedProbeThumb = curFullThumb
                        nextDelay = 380L
                    } else {
                        recordBlackFrameObservation(isBlack = false)
                        if (!sentinelCandidate) {
                            // A changed screen without a board-like pattern is not worth
                            // a full-resolution pixel-array allocation or Rust board search.
                            releaseLatestFrameBitmap()
                            lastFailedProbeThumb = curFullThumb
                            nextDelay = 380L
                        } else {
                            val pixels = getFramePixels(bmp)
                            val probe = BoardDetector.locateBoard(pixels, bmp.width, bmp.height)
                            if (probe != null && probe.size >= 80) {
                                val probeNorm = NormalizedRect(
                                    probe.left.toFloat() / bmp.width,
                                    probe.top.toFloat() / bmp.height,
                                    (probe.left + probe.size).toFloat() / bmp.width,
                                    (probe.top + probe.size).toFloat() / bmp.height
                                )
                                val curThumb = extractBoardThumb48(bmp, probeNorm)
                                val prevEval = lastEvaluatedThumb
                                val moved = curThumb == null || prevEval == null ||
                                    maxSquareDiff48(prevEval, curThumb, currentArrowMask, lastEvaluatedArrowMask) > 2.5f
                                if (detectedNormRect == null || moved) {
                                    lastFailedProbeThumb = null
                                    cachedDetectedRegion = probe
                                    triggerCleanSync(150L)
                                    nextDelay = 80L
                                } else {
                                    releaseLatestFrameBitmap()
                                    lastFailedProbeThumb = curFullThumb
                                    nextDelay = 380L
                                }
                            } else {
                                if (framePixelsBuffer.isNotEmpty()) framePixelsBuffer.fill(0)
                                releaseLatestFrameBitmap()
                                lastFailedProbeThumb = curFullThumb
                                nextDelay = 380L
                            }
                        }
                    }
                } else {
                    releaseLatestFrameBitmap()
                    nextDelay = 160L
                }
            } else if (modalOccludedActive) {
                val curThumb = extractBoardThumb48(bmp)
                if (curThumb != null) {
                    val prevEval = lastEvaluatedThumb
                    val diff = if (prevEval != null) maxSquareDiff48(prevEval, curThumb, currentArrowMask, lastEvaluatedArrowMask) else 999f
                    if (diff > 2.4f) {
                        val pixels = getFramePixels(bmp)
                        val reg = currentRegionForFrame(bmp.width, bmp.height)
                        if (reg != null && BoardDetector.isCenterModalOccluded(pixels, bmp.width, bmp.height, reg)) {
                            setLastEvaluatedThumb(curThumb)
                        } else {
                            modalOccludedActive = false
                            LiveStateRepository.update { it.copy(isModalOccluded = false) }
                            triggerCleanSync(130L)
                            nextDelay = 60L
                            return
                        }
                    }
                }
                if (!gotFreshImage) requestCompositorNudge()
                nextDelay = 750L
            } else {
                val curThumb = extractBoardThumb48(bmp)
                if (curThumb != null) {
                    val arrowMaskForDiff = currentArrowMask
                    val frameMotion: Float
                    if (gotFreshImage) {
                        val prevFrame = prevFrameThumb
                        frameMotion = if (prevFrame != null) {
                            maxSquareDiff48(prevFrame, curThumb, arrowMaskForDiff, lastEvaluatedArrowMask)
                        } else 0f
                        prevFrameThumb = curThumb
                    } else {
                        // Cached pixels can pace the loop, but never count as a fresh confirmation.
                        frameMotion = 0f
                        prevFrameThumb = curThumb
                    }

                    val refreshBaselineAt = overlayBaselineRefreshAtMs
                    if (refreshBaselineAt > 0L) {
                        // Arrow changes are excluded from the comparison. A real board change
                        // during the redraw window must be recognized, not absorbed as a new baseline.
                        val trustedDelta = lastEvaluatedThumb?.let {
                            maxSquareDiff48(it, curThumb, arrowMaskForDiff, lastEvaluatedArrowMask)
                        } ?: 0f
                        val externalBoardMotion = frameMotion > 2.8f ||
                            trustedDelta > LiveReconciliationPolicy.VISUAL_MISMATCH_THRESHOLD
                        if (externalBoardMotion) overlayBaselineRefreshSawMotion = true

                        if (!gotFreshImage) {
                            requestCompositorNudge()
                            nextDelay = 20L
                        } else if (
                            now < refreshBaselineAt ||
                            overlayBaselineRefreshSawMotion ||
                            arrowMaskTransitionFramesRemaining > 0
                        ) {
                            if (overlayBaselineRefreshSawMotion) {
                                staticSinceMs = now
                                val waitMs = recognizeLatestFrame(bmp, curThumb, now)
                                val urgent = LiveFramePacing.shouldUseFollowUpGap(
                                    needsFollowUpCheck, adaptiveRecognitionUntilMs, now
                                )
                                nextDelay = if (waitMs > 0L) waitMs else if (urgent) 12L else 20L
                            } else {
                                nextDelay = 20L
                            }
                        } else {
                            // Only adopt a new arrow-render baseline after a fresh frame and
                            // after proving no external board motion occurred during redraw.
                            setLastEvaluatedThumb(curThumb)
                            overlayBaselineRefreshAtMs = 0L
                            overlayBaselineRefreshSawMotion = false
                            arrowSuppressedOnceForCurrentMove = false
                            rejectedWithArrowsCount = 0
                        }
                    } else if (frameMotion > 2.8f) {
                        // Keep recognizing during motion at a bounded cadence. GameStateTracker's
                        // lifted-piece/premove guards prevent transient animation frames from committing.
                        staticSinceMs = now
                        val waitMs = recognizeLatestFrame(bmp, curThumb, now)
                        val urgent = LiveFramePacing.shouldUseFollowUpGap(
                            needsFollowUpCheck, adaptiveRecognitionUntilMs, now
                        )
                        nextDelay = if (waitMs > 0L) waitMs else if (urgent) 12L else 20L
                    } else {
                        // Board is stationary; compare against the trusted baseline without counting
                        // DuckChess+ arrow paint as an external board change.
                        val prevEval = lastEvaluatedThumb
                        val deltaFromEvaluated = if (prevEval != null) {
                            maxSquareDiff48(prevEval, curThumb, arrowMaskForDiff, lastEvaluatedArrowMask)
                        } else 999f
                        val isGameOver = gameTracker.position.isGameOver()
                        val heartbeatDue = currentSuggestions.isEmpty() && !isGameOver && (now - lastHeartbeatMs) >= 600L
                        val adaptiveUrgent = LiveFramePacing.shouldUseFollowUpGap(
                            needsFollowUpCheck, adaptiveRecognitionUntilMs, now
                        )

                        if (deltaFromEvaluated > 1.25f || adaptiveUrgent || heartbeatDue) {
                            if (deltaFromEvaluated > 4.0f && !arrowsTemporarilySuppressed) {
                                arrowSuppressedOnceForCurrentMove = false
                            }
                            val waitMs = recognizeLatestFrame(bmp, curThumb, now)
                            val urgentAfterFrame = LiveFramePacing.shouldUseFollowUpGap(
                                needsFollowUpCheck, adaptiveRecognitionUntilMs, now
                            )
                            nextDelay = when {
                                modalOccludedActive -> 750L
                                waitMs > 0L -> waitMs
                                urgentAfterFrame -> 12L
                                gameTracker.position.isGameOver() -> 380L
                                else -> 20L
                            }
                        } else if (isGameOver) {
                            if (!gotFreshImage && (now - lastAutoProbeMs) >= 1100L) {
                                lastAutoProbeMs = now
                                requestCompositorNudge()
                            }
                            nextDelay = 380L
                        } else if (now - staticSinceMs > 2000L) {
                            nextDelay = 100L
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // A bad frame must never replace the last trusted board, but silently swallowing
            // every failure made capture stalls impossible to diagnose. Throttle logs so a
            // broken ImageReader cannot flood logcat while the loop keeps its watchdog cadence.
            val now = System.currentTimeMillis()
            if (now - lastCaptureErrorLogAtMs >= 3_000L) {
                lastCaptureErrorLogAtMs = now
                Log.e("DuckChessCapture", "Live frame processing failed; retaining trusted position", e)
            }
            if (consumedFreshImageFrame && hasValidBoardSync && !pendingSync && !modalOccludedActive) {
                if (currentSuggestions.isNotEmpty() && !arrowsTemporarilySuppressed) {
                    suppressOverlayArrowsForCleanRead()
                }
                noteUnresolvedLiveObservation(now, "frame-processing exception")
            }
        } finally {
            try {
                img?.close()
            } catch (_: Exception) {
            }
            if (!hasValidBoardSync && !pendingSync) {
                if (framePixelsBuffer.isNotEmpty()) {
                    framePixelsBuffer.fill(0)
                    framePixelsBuffer = IntArray(0)
                }
                prevFrameThumb?.fill(0)
                prevFrameThumb = null
                lastEvaluatedThumb?.fill(0)
                lastEvaluatedThumb = null
                lastEvaluatedArrowMask?.fill(false)
                lastEvaluatedArrowMask = null
                releaseLatestFrameBitmap()
            }
            if (consumedFreshImageFrame) advanceArrowCaptureMaskAfterFreshFrame()
            scheduleNextFrame(nextDelay)
        }
    }

    private fun ensureDisplayMetricsMatch(): Boolean {
        val dm = queryPhysicalDisplayMetrics()
        val curW = max(360, dm.widthPixels)
        val curH = max(360, dm.heightPixels)
        if (curW == realScreenW && curH == realScreenH) return false

        val orientationFlipped = (curW > curH) != (realScreenW > realScreenH)
        realScreenW = curW
        realScreenH = curH
        screenDpi = max(160, dm.densityDpi)
        capW = min(900, max(640, (realScreenW * 2) / 3))
        capH = ((capW.toFloat() * realScreenH) / realScreenW).roundToInt().coerceAtLeast(360)

        releaseLatestFrameBitmap()
        if (orientationFlipped) {
            detectedNormRect = null
            cachedDetectedRegion = null
            hasValidBoardSync = false
            modalOccludedActive = false
            resetLiveTrackingCache(clearEvaluatedThumb = true)
        }

        val oldReader = imageReader
        if (virtualDisplay != null) {
            val newReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
            imageReader = newReader
            captureHandler?.let { newReader.setOnImageAvailableListener(imageAvailableListener, it) }
            virtualDisplay?.resize(capW, capH, max(160, (screenDpi * capW) / realScreenW))
            virtualDisplay?.setSurface(newReader.surface)
            oldReader?.setOnImageAvailableListener(null, null)
            oldReader?.close()
        }

        mainHandler.post {
            boardOverlayView?.setScreenMetrics(realScreenW, realScreenH)
            if (orientationFlipped) {
                boardOverlayView?.setBoardNormRect(null)
            }
        }
        triggerCleanSync(220L)
        return true
    }

    private fun resetLiveTrackingCache(clearEvaluatedThumb: Boolean = true) {
        clearTrustedBoardPixelCache()
        // prevFrameThumb and lastEvaluatedThumb frequently alias the SAME IntArray (both assigned from curThumb).
        // Only zero an array when no surviving reference still needs it as the change-detection baseline.
        val prevThumb = prevFrameThumb
        val evalThumb = lastEvaluatedThumb
        prevFrameThumb = null
        if (clearEvaluatedThumb) {
            lastEvaluatedThumb = null
            lastEvaluatedArrowMask?.fill(false)
            lastEvaluatedArrowMask = null
            prevThumb?.fill(0)
            if (evalThumb !== prevThumb) evalThumb?.fill(0)
        } else if (prevThumb != null && prevThumb !== evalThumb) {
            prevThumb.fill(0)
        }
        holdingPieceSinceMs = 0L
        premoveQueuedSinceMs = 0L
        needsFollowUpCheck = false
        adaptiveRecognitionUntilMs = 0L
        arrowsTemporarilySuppressed = false
        arrowSuppressedOnceForCurrentMove = false
        rejectedWithArrowsCount = 0
        consecutiveRejectedLiveFrames = 0
        overlayBaselineRefreshAtMs = 0L
        overlayBaselineRefreshSawMotion = false
        liveReconciliationWatchdog.reset()
        missedVisualChangeLatched = false
        pendingConfirmFen = null
        lastProcessedLiveFrameSequence = latestFrameSequence
        lastLiveRecognitionMs = 0L
        RustChessCore.resetLiveObservationGate()
        mainHandler.post {
            mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
            boardOverlayView?.setArrowsSuppressed(false)
        }
    }



    private fun clearRejectedCanonicalFrame() {
        lastRejectedCanonicalPixels?.fill(0)
        lastRejectedCanonicalMask?.fill(false)
        lastRejectedCanonicalPixels = null
        lastRejectedCanonicalMask = null
        lastRejectedCanonicalOrientation = null
        lastRejectedTrustedBoardFen = null
    }

    private fun rememberRejectedCanonicalFrame(canonical: IntArray, mask: BooleanArray?) {
        clearRejectedCanonicalFrame()
        lastRejectedCanonicalPixels = canonical.copyOf()
        lastRejectedCanonicalMask = mask?.copyOf()
        lastRejectedCanonicalOrientation = vision.orientation
        lastRejectedTrustedBoardFen = trustedCanonicalPosition?.boardFen()
    }

    private fun isSameRejectedCanonicalFrame(canonical: IntArray, mask: BooleanArray?): Boolean {
        if (lastRejectedCanonicalOrientation != vision.orientation ||
            lastRejectedTrustedBoardFen != trustedCanonicalPosition?.boardFen()
        ) return false
        val priorPixels = lastRejectedCanonicalPixels ?: return false
        if (!priorPixels.contentEquals(canonical)) return false
        val priorMask = lastRejectedCanonicalMask
        return when {
            priorMask == null -> mask == null
            mask == null -> false
            else -> priorMask.contentEquals(mask)
        }
    }

    private fun clearTrustedBoardPixelCache() {
        val provisionalBase = provisionalBasePosition
        if (provisionalBase != null &&
            gameTracker.position.toFen() != provisionalBase.toFen()
        ) {
            gameTracker.reset(provisionalBase, provisionalBaseLastMoveUci)
            invalidateStaleBoardAnalysis()
        }
        doubtfulFrameConsensus.reset()
        clearRejectedCanonicalFrame()
        trustedCanonicalPixels?.fill(0)
        trustedCanonicalArrowMask?.fill(false)
        trustedCanonicalPixels = null
        trustedCanonicalArrowMask = null
        trustedCanonicalOrientation = null
        trustedCanonicalPosition = null
        provisionalFrameGuard.invalidate()
        provisionalBasePosition = null
        provisionalBaseLastMoveUci = null
        provisionalFrameToken = null
    }

    private fun confirmAutoPlayFromTrustedBoard(position: ChessPosition) {
        val expected = pendingAutoPlayExpectedFen ?: return
        val expectedPosition = ChessPosition.fromFen(expected) ?: return
        val moveWasObserved = position.toFen() == expected ||
            expectedPosition.legalMoves().any { expectedPosition.applyMove(it).toFen() == position.toFen() }
        if (!moveWasObserved) return
        autoPlayVerificationRunnable?.let { captureHandler?.removeCallbacks(it) }
        autoPlayVerificationRunnable = null
        pendingAutoPlayExpectedFen = null
        dispatchedAutoPlaySignature = null
        mainHandler.post {
            LiveStateRepository.update { it.copy(statusMessage = "Auto Play · move visually verified") }
            floatingHudView?.render(LiveStateRepository.current)
        }
    }

    private fun clearAutoPlayVisualVerification() {
        autoPlayVerificationRunnable?.let { captureHandler?.removeCallbacks(it) }
        autoPlayVerificationRunnable = null
        pendingAutoPlayExpectedFen = null
    }

    private fun armAutoPlayVisualVerification(expectedFen: String) {
        autoPlayVerificationRunnable?.let { captureHandler?.removeCallbacks(it) }
        pendingAutoPlayExpectedFen = expectedFen
        val task = Runnable {
            if (pendingAutoPlayExpectedFen != expectedFen) return@Runnable
            pendingAutoPlayExpectedFen = null
            autoPlayVerificationRunnable = null
            dispatchedAutoPlaySignature = null
            mainHandler.post {
                LiveStateRepository.update {
                    it.copy(statusMessage = "Auto Play · move was not visually confirmed")
                }
                floatingHudView?.render(LiveStateRepository.current)
            }
        }
        autoPlayVerificationRunnable = task
        captureHandler?.postDelayed(task, 2_500L)
    }

    private fun rememberTrustedBoardPixels(
        canonical: IntArray,
        arrowMask: BooleanArray?,
        position: ChessPosition
    ) {
        trustedCanonicalPixels?.fill(0)
        trustedCanonicalArrowMask?.fill(false)
        trustedCanonicalPixels = canonical.copyOf()
        trustedCanonicalArrowMask = arrowMask?.copyOf()
        trustedCanonicalOrientation = vision.orientation
        trustedCanonicalPosition = position.copy()
        doubtfulFrameConsensus.reset()
        clearRejectedCanonicalFrame()
        confirmAutoPlayFromTrustedBoard(position)
        provisionalFrameGuard.invalidate()
        provisionalBasePosition = null
        provisionalBaseLastMoveUci = null
        provisionalFrameToken = null
    }

    private fun boardPlacementFen(board: CharArray): String {
        val out = StringBuilder(72)
        for (rank in 7 downTo 0) {
            var empty = 0
            for (file in 0 until 8) {
                val piece = board[rank * 8 + file]
                if (piece == '.') {
                    empty++
                } else {
                    if (empty > 0) {
                        out.append(empty)
                        empty = 0
                    }
                    out.append(piece)
                }
            }
            if (empty > 0) out.append(empty)
            if (rank > 0) out.append('/')
        }
        return out.toString()
    }

    /**
     * Pixels that still match the last visually confirmed board retain their trusted piece,
     * even if the current classifier disputes that square. Changed squares remain fully
     * subject to normal recognition and DuckFusion confidence checks.
     */
    private fun preserveTrustedUnchangedSquares(
        canonical: IntArray,
        reading: DuckVisionEngine.RecognitionOutput,
        currentMask: BooleanArray?
    ): DuckVisionEngine.RecognitionOutput {
        val baseline = trustedCanonicalPixels ?: return reading
        val trusted = trustedCanonicalPosition ?: return reading
        if (trustedCanonicalOrientation != vision.orientation) {
            clearTrustedBoardPixelCache()
            return reading
        }
        if (baseline.size != canonical.size ||
            canonical.size != DuckVisionEngine.BOARD_SIZE * DuckVisionEngine.BOARD_SIZE
        ) return reading

        val priorMask = trustedCanonicalArrowMask
        val step = DuckVisionEngine.BOARD_SIZE / 8
        val margin = 2
        val mergedBoard = ChessPosition.fromFen("${reading.boardFen} w - - 0 1")?.board ?: return reading
        val labels = reading.labels.copyOf()
        val confidences = reading.squareConfidences.copyOf()
        val hypotheses = if (reading.squareHypotheses.size == 64) {
            reading.squareHypotheses.copyOf()
        } else {
            Array(64) { emptyList<DuckVisionEngine.PieceHypothesis>() }
        }
        val classDistances = reading.classDistances.copyOf()
        val classOrder = ".PNBRQKpnbrqk"
        var reusedSquares = 0

        for (visualIndex in 0 until 64) {
            val row = visualIndex / 8
            val col = visualIndex % 8
            var changed = false
            var compared = 0
            loop@ for (y in row * step + margin until (row + 1) * step - margin) {
                for (x in col * step + margin until (col + 1) * step - margin) {
                    val index = y * DuckVisionEngine.BOARD_SIZE + x
                    if (currentMask?.getOrNull(index) == true || priorMask?.getOrNull(index) == true) continue
                    compared++
                    if (canonical[index] != baseline[index]) {
                        changed = true
                        break@loop
                    }
                }
            }
            // Fully masked/occluded squares provide no evidence of pixel identity.
            if (changed || compared == 0) continue

            val square = ChessPosition.visualIndexToSquare(visualIndex, vision.orientation)
            val trustedPiece = trusted.pieceAt(square)
            mergedBoard[square] = trustedPiece
            labels[visualIndex] = trustedPiece
            confidences[visualIndex] = 1f
            hypotheses[visualIndex] = listOf(
                DuckVisionEngine.PieceHypothesis(trustedPiece, 0f, 1f)
            )
            if (classDistances.size == 64 * classOrder.length) {
                val offset = square * classOrder.length
                classDistances.fill(Float.MAX_VALUE, offset, offset + classOrder.length)
                val classIndex = classOrder.indexOf(trustedPiece)
                if (classIndex >= 0) classDistances[offset + classIndex] = 0f
            }
            reusedSquares++
        }

        if (reusedSquares == 0) return reading
        val merged = ChessPosition.fromFen("${boardPlacementFen(mergedBoard)} w - - 0 1") ?: return reading
        Log.d("DuckChessLive", "Trusted square cache reused $reusedSquares unchanged squares")
        return reading.copy(
            boardFen = merged.boardFen(),
            labels = labels,
            whiteBitboard = merged.whiteBitboard,
            blackBitboard = merged.blackBitboard,
            occupiedBitboard = merged.occupiedBitboard,
            confidence = confidences.average().toFloat(),
            squareConfidences = confidences,
            squareHypotheses = hypotheses,
            classDistances = classDistances
        )
    }

    private fun getFramePixels(bmp: Bitmap): IntArray {
        val needed = bmp.width * bmp.height
        var buf = framePixelsBuffer
        if (buf.size < needed) {
            buf = IntArray(needed)
            framePixelsBuffer = buf
        }
        bmp.getPixels(buf, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return buf
    }

    private fun currentRegionForFrame(w: Int, h: Int): BoardDetector.DetectedRegion? {
        val norm = detectedNormRect ?: return null
        val left = (norm.left * w).roundToInt().coerceIn(0, max(0, w - 1))
        val top = (norm.top * h).roundToInt().coerceIn(0, max(0, h - 1))
        val size = min((norm.width() * w).roundToInt(), (norm.height() * h).roundToInt()).coerceAtLeast(1)
        val cached = cachedDetectedRegion
        if (cached != null &&
            abs(cached.left - left) <= 2 &&
            abs(cached.top - top) <= 2 &&
            abs(cached.size - size) <= 2
        ) {
            return cached
        }
        return BoardDetector.DetectedRegion(left, top, size, 1f).also { cachedDetectedRegion = it }
    }

    private fun enterModalOccludedState(curThumb: IntArray?) {
        cancelAutoPlay(false)
        modalOccludedActive = true
        liveReconciliationWatchdog.reset()
        missedVisualChangeLatched = false
        overlayBaselineRefreshSawMotion = false
        engineReqGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        currentSuggestions = emptyList()
        stageArrowCaptureMask(null)
        pendingConfirmFen = null
        needsFollowUpCheck = false
        holdingPieceSinceMs = 0L
        premoveQueuedSinceMs = 0L
        rejectedWithArrowsCount = 0
        consecutiveRejectedLiveFrames = 0
        overlayBaselineRefreshAtMs = 0L
        if (curThumb != null) {
            setLastEvaluatedThumb(curThumb)
        }
        mainHandler.post {
            restoreSuppressedArrowsIfUnchanged()
            boardOverlayView?.updateDisplay(
                suggestions = emptyList(),
                evaluation = LiveStateRepository.current.analysis?.evaluation,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            LiveStateRepository.update {
                it.copy(
                    isModalOccluded = true,
                    analysis = it.analysis?.copy(suggestions = emptyList()),
                    statusMessage = "Game ended or board obscured — waiting for a new game…"
                )
            }
            floatingHudView?.render(LiveStateRepository.current)
        }
    }

    private fun suppressOverlayArrowsForCleanRead() {
        // A transient frame is not a trusted position. Keep the last accepted arrow
        // snapshot painted continuously; currentArrowMask protects recognition from it.
        if (arrowsTemporarilySuppressed) {
            arrowsTemporarilySuppressed = false
            mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
            mainHandler.post { boardOverlayView?.setArrowsSuppressed(false) }
        }
    }

    /**
     * A changed but untrusted board must never keep arrows or an engine search from the
     * previous position on screen. This is idempotent until the board is trusted again.
     */
    private fun invalidateEngineForNewBoardGeneration() {
        // Invalidate callbacks before stopping the old search so no result from the
        // previous board can publish during the provisional-to-engine handoff.
        cancelAutoPlay(false)
        engineReqGen.incrementAndGet()
        if (this::stockfish.isInitialized) stockfish.stopCurrentSearch()
    }

    private fun invalidateStaleBoardAnalysis() {
        cancelAutoPlay(false)
        if (staleBoardAnalysisInvalidated) return
        staleBoardAnalysisInvalidated = true
        currentSuggestions = emptyList()
        engineReqGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        clearArrowCaptureMaskForHiddenOverlay()
        lastEvaluatedArrowMask?.fill(false)
        lastEvaluatedArrowMask = null
        overlayBaselineRefreshAtMs = 0L
        overlayBaselineRefreshSawMotion = false
        arrowsTemporarilySuppressed = false
        arrowSuppressedOnceForCurrentMove = false
        rejectedWithArrowsCount = 0
        mainHandler.post {
            boardOverlayView?.updateDisplay(
                suggestions = emptyList(),
                evaluation = null,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            // Do not publish a generic status from this delayed main-thread callback.
            // The capture worker immediately publishes the precise locator/recognition/fusion
            // stage; overwriting it here can leave the HUD stuck on "verifying recognition".
            LiveStateRepository.update { it.copy(analysis = null) }
            floatingHudView?.render(LiveStateRepository.current)
        }
    }

    private fun restoreSuppressedArrowsIfUnchanged() {
        mainHandler.removeCallbacks(failsafeUnsuppressArrowsRunnable)
        if (!arrowsTemporarilySuppressed) {
            mainHandler.post { boardOverlayView?.setArrowsSuppressed(false) }
            return
        }
        arrowsTemporarilySuppressed = false
        mainHandler.post {
            boardOverlayView?.setArrowsSuppressed(false)
            boardOverlayView?.nudgeCompositorFlush()
        }
    }

    /**
     * Unclear Protection uses Rust-owned state and an eight-second hard verification window.
     * A timeout pauses re-arming until a clear trusted frame is observed; the user setting stays on.
     */

    private fun scheduleFreshCaptureRecovery() {
        val handler = captureHandler ?: return
        if (captureSurfaceRecoveryScheduled) return
        captureSurfaceRecoveryScheduled = handler.postDelayed(captureSurfaceRecoveryRunnable, 120L)
    }

    private val captureSurfaceRecoveryRunnable = Runnable {
        captureSurfaceRecoveryScheduled = false
        val now = System.currentTimeMillis()
        val latestAge = now - latestFrameTimestampMs
        if (!LiveFramePacing.shouldReattachCaptureSurface(
                serviceAlive = serviceAlive,
                hasValidBoardSync = hasValidBoardSync,
                pendingSync = pendingSync,
                screenInteractive = isScreenUnlockedAndInteractive(),
                mainActivityVisible = LiveStateRepository.isMainActivityVisible,
                latestFrameSequence = latestFrameSequence,
                latestFrameAgeMs = latestAge,
                nowMs = now,
                lastReattachMs = lastCaptureSurfaceReattachMs
            )
        ) return@Runnable

        val display = virtualDisplay ?: return@Runnable
        val reader = imageReader ?: return@Runnable
        val surface = reader.surface
        if (!surface.isValid || reader !== imageReader) return@Runnable

        // Briefly detach and reattach only the existing valid ImageReader surface.
        // The MediaProjection, VirtualDisplay, and ImageReader themselves stay alive.
        lastCaptureSurfaceReattachMs = now
        try {
            display.setSurface(null)
            display.setSurface(surface)
            Log.i(
                "DuckChessLive",
                "Capture recovery: reattached existing surface after ${latestAge}ms without a fresh frame"
            )
        } catch (error: Throwable) {
            // Best-effort restoration if the detach succeeded but reattachment failed.
            try {
                if (surface.isValid) display.setSurface(surface)
            } catch (restoreError: Throwable) {
                Log.e("DuckChessLive", "Capture surface restoration failed", restoreError)
            }
            Log.w("DuckChessLive", "Capture surface reattach failed", error)
        }
    }

    private fun noteUnresolvedLiveObservation(nowMs: Long, reason: String): Boolean {
        // Unclear Protection is a board-recovery mode, never a generic screen-recovery mode.
        if (boardOcclusionSinceMs > 0L) return false
        if (!isBoardPresenceFresh(nowMs)) {
            clearBoardPresenceGate()
            liveReconciliationWatchdog.reset()
            return false
        }
        needsFollowUpCheck = true
        if (lastAppliedSettings?.unclearProtectionEnabled == true) {
            val wasActive = unclearProtectionActive
            val protection = RustChessCore.startUnclearProtection(System.nanoTime() / 1_000_000L)
            when (protection) {
                RustChessCore.UNCLEAR_ACTIVE -> {
                    unclearProtectionActive = true
                    liveReconciliationWatchdog.reset()
                    if (!wasActive) {
                        Log.i("DuckChessLive", "Unclear Protection activated: full-frame board scan and dual-orientation verification")
                        mainHandler.post {
                            LiveStateRepository.update { it.copy(statusMessage = "Unclear Protection · verifying complete board") }
                            floatingHudView?.render(LiveStateRepository.current)
                        }
                        // One wake-up per verification session, never one per frame.
                        requestCompositorNudge()
                    }
                    return false
                }
                RustChessCore.UNCLEAR_WAITING_FOR_CLEAR -> {
                    // Timed-out protection stays dormant until a normal fresh frame matches
                    // the last trusted board. Do not keep forcing captures during this pause.
                    unclearProtectionActive = false
                    needsFollowUpCheck = false
                    liveReconciliationWatchdog.reset()
                    return false
                }
                RustChessCore.UNCLEAR_TIMED_OUT -> {
                    unclearProtectionActive = false
                    liveReconciliationWatchdog.reset()
                    needsFollowUpCheck = false
                    Log.w("DuckChessLive", "Unclear Protection reached its 8-second limit ($reason); retaining trusted board until a clear frame returns")
                    mainHandler.post {
                        LiveStateRepository.update {
                            it.copy(statusMessage = "Unclear Protection timed out · keeping last trusted board")
                        }
                        floatingHudView?.render(LiveStateRepository.current)
                    }
                    return true
                }
            }
        }
        if (liveReconciliationWatchdog.noteUnresolved(nowMs)) {
            requestCompositorNudge()
            scheduleFreshCaptureRecovery()
        }
        if (!liveReconciliationWatchdog.shouldEscalate(nowMs)) return false
        val ageMs = liveReconciliationWatchdog.unresolvedAgeMs(nowMs)
        liveReconciliationWatchdog.reset()
        Log.w("DuckChessLive", "Unresolved board observation for ${ageMs}ms ($reason); escalating to clean sync")
        triggerCleanSync(130L)
        return true
    }

    /**
     * Detects when an external app (e.g. native Chess.com Android APK) enforces FLAG_SECURE
     * or Android 14 single-app projection goes blank, causing SurfaceFlinger to deliver
     * an all-black (#000000) VirtualDisplay frame outside our own FloatingHudView region.
     */
    /**
     * Temporarily disabled per user direction ("temporarily disabled for later research") to eliminate
     * false-positive black-screen / modal-occlusion pauses during Bot & Dark-Mode games.
     */
    private val enableBlackFrameDetector = false
    private val enableModalOcclusionPause = false

    private fun isFrameBlackedOut(bmp: Bitmap): Boolean {
        if (!enableBlackFrameDetector) return false
        val bw = bmp.width
        val bh = bmp.height
        if (bw < 64 || bh < 64) return false

        val hud = floatingHudView
        val hp = hudParams
        var hudL = -1
        var hudT = -1
        var hudR = -1
        var hudB = -1
        if (hud != null && hp != null && hud.visibility == View.VISIBLE && hud.alpha > 0.05f &&
            realScreenW > 0 && realScreenH > 0
        ) {
            val hw = if (hud.width > 0) hud.width else 480
            val hh = if (hud.height > 0) hud.height else 160
            hudL = ((hp.x - 16).toFloat() / realScreenW * bw).toInt()
            hudT = ((hp.y - 16).toFloat() / realScreenH * bh).toInt()
            hudR = ((hp.x + hw + 16).toFloat() / realScreenW * bw).toInt()
            hudB = ((hp.y + hh + 16).toFloat() / realScreenH * bh).toInt()
        }

        var validSamples = 0
        var blackSamples = 0
        val cols = 10
        val rows = 14
        for (ry in 0 until rows) {
            val py = ((0.10f + 0.80f * (ry / (rows - 1f))) * bh).toInt().coerceIn(0, bh - 1)
            for (cx in 0 until cols) {
                val px = ((0.08f + 0.84f * (cx / (cols - 1f))) * bw).toInt().coerceIn(0, bw - 1)
                if (px in hudL..hudR && py in hudT..hudB) continue
                validSamples++
                val c = bmp.getPixel(px, py)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r <= 8 && g <= 8 && b <= 8) {
                    blackSamples++
                }
            }
        }
        return validSamples >= 35 && blackSamples >= (validSamples * 0.96f).toInt()
    }

    private fun recordBlackFrameObservation(isBlack: Boolean) {
        if (isBlack) {
            consecutiveBlackProbes++
            if (consecutiveBlackProbes >= 2 && !LiveStateRepository.current.isProtectedBlackFrame) {
                mainHandler.post {
                    LiveStateRepository.update {
                        it.copy(
                            isProtectedBlackFrame = true,
                            statusMessage = "Chess app blocks screen capture — open the chess website in DuckChess+"
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
            }
        } else {
            val wasProtected = LiveStateRepository.current.isProtectedBlackFrame
            consecutiveBlackProbes = 0
            if (wasProtected) {
                mainHandler.post {
                    LiveStateRepository.update {
                        it.copy(
                            isProtectedBlackFrame = false,
                            statusMessage = if (hasValidBoardSync) it.statusMessage else "Automatically finding the chessboard — open a game…"
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
            }
        }
    }

    /**
     * Collect three independent, consecutive visual readings before a user-requested
     * force sync is allowed to reconcile or replace the tracked game position.
     * The same board placement and orientation must be seen on all three fresh frames.
     */
    /**
     * The Android service supplies the fresh canonical pixels; Rust owns the evidence
     * comparison and decides whether the board is trusted. A null result is UNKNOWN.
     */
    private fun arrowMaskToSquareMask(arrowMask: BooleanArray?): BooleanArray {
        val result = BooleanArray(64)
        val boardSize = DuckVisionEngine.BOARD_SIZE
        if (arrowMask == null || arrowMask.size != boardSize * boardSize) return result
        val cell = boardSize / 8
        val threshold = max(8, (cell * cell) / 256)
        for (row in 0 until 8) {
            for (col in 0 until 8) {
                var masked = 0
                val yStart = row * cell
                val xStart = col * cell
                for (y in yStart until yStart + cell) {
                    val offset = y * boardSize + xStart
                    for (x in 0 until cell) if (arrowMask[offset + x]) masked++
                }
                result[row * 8 + col] = masked >= threshold
            }
        }
        return result
    }

    private fun fuseRecognitionBoard(
        canonical: IntArray,
        primaryBoard: CharArray,
        squareConfidences: FloatArray,
        overallConfidence: Float,
        trustedBoard: CharArray,
        orientation: String = vision.orientation,
        arrowMask: BooleanArray? = currentArrowMask
    ): CharArray? {
        if (canonical.size != DuckVisionEngine.BOARD_SIZE * DuckVisionEngine.BOARD_SIZE ||
            primaryBoard.size != 64 || squareConfidences.size != 64
        ) return null

        // The live gate is primary-only and cheap. Without the secondary model, Rust
        // retains its strict >=0.93 confidence requirement on every changed square.
        // ChessTal is scheduled below as an independent observer; publication never waits.
        val fused = RustChessCore.fuseBoardEvidence(
            trustedBoard = trustedBoard,
            primaryBoard = primaryBoard,
            secondaryBoard = null,
            secondarySquareConfidences = null,
            secondarySquareMargins = null,
            secondaryMaskedSquares = null,
            squareConfidences = squareConfidences,
            overallConfidence = overallConfidence,
            secondaryScore = 0f,
            blackOrientation = orientation == "black"
        )?.takeIf { it.contentEquals(primaryBoard) }

        if (fused == null) {
            val now = System.currentTimeMillis()
            if (now - lastFusionDiagnosticAtMs >= 2_000L) {
                lastFusionDiagnosticAtMs = now
                var lowPrimary = 0
                var minPrimary = 1f
                for (confidence in squareConfidences) {
                    if (!confidence.isFinite() || confidence < 0.93f) lowPrimary++
                    if (confidence.isFinite()) minPrimary = min(minPrimary, confidence)
                }
                Log.w(
                    "DuckChessLive",
                    "Primary live evidence rejected: overall=$overallConfidence minPrimary=$minPrimary lowPrimarySquares=$lowPrimary orientation=$orientation"
                )
            }
            return null
        }

        scheduleSecondaryChessTalVerification(
            canonical = canonical,
            primaryBoard = primaryBoard,
            trustedBoard = trustedBoard,
            squareConfidences = squareConfidences,
            overallConfidence = overallConfidence,
            orientation = orientation,
            arrowMask = arrowMask,
            frameSequence = latestFrameSequence
        )
        return fused
    }

    private fun clearSecondaryChessTalRequest(request: SecondaryChessTalVerificationRequest) {
        request.canonicalPixels.fill(0)
        request.primaryBoard.fill('.')
        request.trustedBoard.fill('.')
        request.squareConfidences.fill(0f)
        request.arrowMask?.fill(false)
    }

    private fun scheduleSecondaryChessTalVerification(
        canonical: IntArray,
        primaryBoard: CharArray,
        trustedBoard: CharArray,
        squareConfidences: FloatArray,
        overallConfidence: Float,
        orientation: String,
        arrowMask: BooleanArray?,
        frameSequence: Long
    ) {
        val worker = chessTalVerificationHandler ?: return
        if (!serviceAlive || pendingSync || frameSequence <= 0L) return
        val signature = "$orientation:${primaryBoard.concatToString()}"
        if (lastScheduledChessTalSignature == signature) return
        val nowMs = System.currentTimeMillis()
        if (lastChessTalVerificationAttemptSignature == signature &&
            nowMs - lastChessTalVerificationAttemptAtMs < 750L
        ) return
        lastScheduledChessTalSignature = signature
        lastChessTalVerificationAttemptSignature = signature
        lastChessTalVerificationAttemptAtMs = nowMs

        val requestId = chessTalVerificationSequence.incrementAndGet()
        val request = SecondaryChessTalVerificationRequest(
            requestId = requestId,
            epoch = verificationEpoch.get(),
            canonicalPixels = canonical.copyOf(),
            primaryBoard = primaryBoard.copyOf(),
            trustedBoard = trustedBoard.copyOf(),
            squareConfidences = squareConfidences.copyOf(),
            overallConfidence = overallConfidence,
            orientation = orientation,
            arrowMask = arrowMask?.copyOf(),
            frameSequence = frameSequence
        )
        pendingChessTalVerification.getAndSet(request)?.let(::clearSecondaryChessTalRequest)
        scheduleSecondaryChessTalVerificationDrain(worker)
    }

    private fun scheduleSecondaryChessTalVerificationDrain(worker: Handler) {
        if (chessTalVerificationHandler !== worker) return
        if (!chessTalVerificationInFlight.compareAndSet(false, true)) return
        val drainEpoch = verificationEpoch.get()
        val posted = worker.post {
            try {
                while (serviceAlive &&
                    chessTalVerificationHandler === worker &&
                    drainEpoch == verificationEpoch.get()
                ) {
                    val request = pendingChessTalVerification.getAndSet(null) ?: break
                    if (request.requestId != chessTalVerificationSequence.get() ||
                        request.epoch != verificationEpoch.get()
                    ) {
                        clearSecondaryChessTalRequest(request)
                        continue
                    }

                    val startedNs = System.nanoTime()
                    val scan = RustChessCore.chessTalScan(
                        request.canonicalPixels,
                        DuckVisionEngine.BOARD_SIZE,
                        DuckVisionEngine.BOARD_SIZE,
                        request.orientation == "black"
                    )
                    val secondaryPosition = scan?.takeIf { it.score >= 1.0f }?.let {
                        ChessPosition.fromFen("${it.fen} w - - 0 1")
                    }
                    val secondaryDisagrees = secondaryPosition != null &&
                        !secondaryPosition.board.contentEquals(request.primaryBoard)
                    val fused = if (secondaryPosition != null) {
                        RustChessCore.fuseBoardEvidence(
                            trustedBoard = request.trustedBoard,
                            primaryBoard = request.primaryBoard,
                            secondaryBoard = secondaryPosition.board,
                            secondarySquareConfidences = scan?.squareConfidences,
                            secondarySquareMargins = scan?.squareMargins,
                            secondaryMaskedSquares = arrowMaskToSquareMask(request.arrowMask),
                            squareConfidences = request.squareConfidences,
                            overallConfidence = request.overallConfidence,
                            secondaryScore = scan?.score ?: 0f,
                            blackOrientation = request.orientation == "black"
                        )?.takeIf { it.contentEquals(request.primaryBoard) }
                    } else null
                    val confirmed = fused != null
                    val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
                    val expectedBoard = request.primaryBoard.copyOf()
                    val requestId = request.requestId
                    val requestEpoch = request.epoch
                    val requestFrame = request.frameSequence
                    val signature = "${request.orientation}:${request.primaryBoard.concatToString()}"
                    clearSecondaryChessTalRequest(request)

                    val target = captureHandler
                    if (target == null) {
                        expectedBoard.fill('.')
                    } else {
                        val callbackPosted = target.post callback@{
                            try {
                                if (!serviceAlive ||
                                    requestEpoch != verificationEpoch.get() ||
                                    requestId != chessTalVerificationSequence.get()
                                ) return@callback
                                if (pendingSync ||
                                    !gameTracker.position.board.contentEquals(expectedBoard)
                                ) {
                                    // The proposal may not have been committed yet, or a newer
                                    // board may already own state. Never apply this stale result.
                                    if (lastScheduledChessTalSignature == signature) {
                                        lastScheduledChessTalSignature = null
                                    }
                                    return@callback
                                }

                                when {
                                    confirmed -> Log.d(
                                        "DuckChessLive",
                                        "Background ChessTal verification confirmed frame=$requestFrame elapsedMs=$elapsedMs"
                                    )
                                    secondaryDisagrees -> {
                                        Log.w(
                                            "DuckChessLive",
                                            "Background ChessTal disagreement at frame=$requestFrame; invalidating analysis and requesting fresh recognition"
                                        )
                                        lastScheduledChessTalSignature = null
                                        invalidateStaleBoardAnalysis()
                                        noteUnresolvedLiveObservation(
                                            System.currentTimeMillis(),
                                            "background ChessTal verification disagreed with the published board"
                                        )
                                        triggerCleanSync(130L)
                                    }
                                    else -> {
                                        Log.i(
                                            "DuckChessLive",
                                            "Background ChessTal verification inconclusive at frame=$requestFrame elapsedMs=$elapsedMs"
                                        )
                                        if (lastScheduledChessTalSignature == signature) {
                                            lastScheduledChessTalSignature = null
                                        }
                                    }
                                }
                            } finally {
                                expectedBoard.fill('.')
                            }
                        }
                        if (!callbackPosted) expectedBoard.fill('.')
                    }
                }
            } finally {
                // An old worker must not release a slot owned by a newer service session.
                if (chessTalVerificationHandler === worker &&
                    drainEpoch == verificationEpoch.get()
                ) {
                    chessTalVerificationInFlight.set(false)
                    if (pendingChessTalVerification.get() != null && serviceAlive) {
                        scheduleSecondaryChessTalVerificationDrain(worker)
                    }
                }
            }
        }
        if (!posted && chessTalVerificationHandler === worker) {
            chessTalVerificationInFlight.set(false)
            pendingChessTalVerification.getAndSet(null)?.let(::clearSecondaryChessTalRequest)
            lastScheduledChessTalSignature = null
        }
    }

    private fun collectForceSyncSample(bmp: Bitmap, frameSequence: Long): Boolean {
        if (frameSequence <= 0L) {
            LiveStateRepository.update {
                it.copy(statusMessage = "Force sync: waiting for a fresh capture frame")
            }
            return false
        }

        val now = System.currentTimeMillis()
        if (forceSyncStartedAtMs <= 0L || now - forceSyncStartedAtMs > 5_000L) {
            forceSyncStartedAtMs = now
            forceSyncConsensus.reset()
        }

        if (isFrameBlackedOut(bmp)) {
            forceSyncConsensus.reset()
            latestCaptureDiagnostics = "Sync frame $frameSequence · Capture blocked"
            LiveStateRepository.update {
                it.copy(
                    statusMessage = "Force sync: screen capture is blocked",
                    captureDiagnostics = latestCaptureDiagnostics
                )
            }
            return false
        }

        val pixels = getFramePixels(bmp)
        val region = BoardDetector.locateBoard(pixels, bmp.width, bmp.height)
        if (region == null || region.size < 80) {
            forceSyncConsensus.reset()
            latestCaptureDiagnostics = "Sync frame $frameSequence · Board locator found no region"
            LiveStateRepository.update {
                it.copy(
                    statusMessage = "Force sync: locating the complete chessboard · frame $frameSequence",
                    captureDiagnostics = latestCaptureDiagnostics
                )
            }
            return false
        }

        val canonical = vision.cropAndCanonicalize(
            pixels, bmp.width, bmp.height, region.left, region.top, region.size
        )
        var reading = vision.recognizeBestOrientation(canonical, arrowMask = currentArrowMask, preferredOrientation = null)
        var parsed = ChessPosition.fromFen("${reading.boardFen} w - - 0 1")
        val fusionTrusted = if (hasValidBoardSync) gameTracker.position.board else CharArray(64) { '.' }
        var fused = parsed?.let {
            fuseRecognitionBoard(canonical, it.board, reading.squareConfidences, reading.confidence, fusionTrusted)
        }

        // An unfamiliar piece skin can make the generic classifier fail before the normal
        // sync handler gets a chance to run its opening bootstrap. Only use the exact initial
        // position as a calibration label; do not infer or calibrate from a mid-game guess.
        if (parsed == null || !parsed.isPlausibleForLiveBootstrap() || fused == null) {
            val opening = vision.inferOpeningPosition(
                canonical, maxPlies = 0, arrowMask = currentArrowMask
            )
            val isConfidentStartingPosition = opening != null &&
                opening.movesUci.isEmpty() &&
                opening.boardFen == ChessPosition.STARTING_BOARD_FEN &&
                opening.confidence >= 0.85f
            if (isConfidentStartingPosition && opening != null &&
                vision.calibrate(canonical, opening.boardFen, opening.orientation, arrowMask = currentArrowMask)
            ) {
                val calibratedReading = vision.recognizeBestOrientation(
                    canonical, arrowMask = currentArrowMask, preferredOrientation = opening.orientation
                )
                val calibratedPosition = ChessPosition.fromFen("${calibratedReading.boardFen} w - - 0 1")
                val calibratedFusion = calibratedPosition?.let {
                    fuseRecognitionBoard(
                        canonical, it.board, calibratedReading.squareConfidences,
                        calibratedReading.confidence, fusionTrusted, orientation = opening.orientation
                    )
                }
                if (calibratedPosition != null &&
                    calibratedPosition.isPlausibleForLiveBootstrap() &&
                    calibratedFusion != null &&
                    calibratedFusion.contentEquals(calibratedPosition.board)
                ) {
                    reading = calibratedReading
                    parsed = calibratedPosition
                    fused = calibratedFusion
                    Log.i(
                        "DuckChessLive",
                        "Force sync calibrated an unfamiliar piece theme from a verified starting position"
                    )
                }
            }
        }

        if (parsed == null || !parsed.isPlausibleForLiveBootstrap() || fused == null) {
            if (parsed != null && !parsed.board.contentEquals(fusionTrusted)) {
                invalidateStaleBoardAnalysis()
            }
            forceSyncConsensus.reset()
            val stage = when {
                parsed == null -> "piece recognizer returned an invalid board"
                !parsed.isPlausibleForLiveBootstrap() -> "piece counts failed plausibility checks"
                else -> "DuckFusion rejected uncertain or disagreeing squares"
            }
            latestCaptureDiagnostics =
                "Sync frame $frameSequence · Board ${region.left},${region.top} ${region.size}px · Vision ${(reading.confidence * 100f).toInt()}% · ${stage}"
            LiveStateRepository.update {
                it.copy(
                    statusMessage = "Force sync: $stage · retrying fresh frames",
                    captureDiagnostics = latestCaptureDiagnostics
                )
            }
            return false
        }

        val ready = forceSyncConsensus.observe(frameSequence, reading.boardFen, vision.orientation)
        latestCaptureDiagnostics =
            "Sync frame $frameSequence · Board ${region.left},${region.top} ${region.size}px · Vision ${(reading.confidence * 100f).toInt()}% · Initial read accepted"
        LiveStateRepository.update {
            it.copy(
                statusMessage = "Force sync: initial board read accepted · preparing live analysis…",
                captureDiagnostics = latestCaptureDiagnostics
            )
        }
        return ready
    }

    private fun retainTrustedPositionAfterForceSyncFailure(
        wasSynced: Boolean,
        status: String,
        norm: NormalizedRect? = detectedNormRect
    ) {
        if (!wasSynced) return
        invalidateStaleBoardAnalysis()
        hasValidBoardSync = true
        captureHandler?.removeCallbacks(releaseIdleStockfishRunnable)
        mainHandler.post {
            restoreOverlaysAfterSync()
            if (norm != null) boardOverlayView?.setBoardNormRect(norm)
            LiveStateRepository.update {
                it.copy(
                    boardNormRect = norm ?: it.boardNormRect,
                    isModalOccluded = false,
                    statusMessage = status
                )
            }
            floatingHudView?.render(LiveStateRepository.current)
        }
        // The old search was cancelled at force-sync start. Recalculate the last trusted
        // position rather than leaving the user with a blank engine panel after a failed scan.
        runEngineForCurrentPosition()
    }

    private fun handleSyncFrame(bmp: Bitmap, isManualUserSync: Boolean = false) {
        try {
            val prevBoardFen = gameTracker.position.boardFen()
            val prevWhiteToMove = gameTracker.position.whiteToMove
            val wasSynced = hasValidBoardSync

            // Do NOT clear lastEvaluatedThumb before sync succeeds!
            resetLiveTrackingCache(clearEvaluatedThumb = false)
            val frameBlack = isFrameBlackedOut(bmp)
            recordBlackFrameObservation(frameBlack)
            val pixels = if (frameBlack) null else getFramePixels(bmp)
            val detected = if (pixels != null) BoardDetector.locateBoard(pixels, bmp.width, bmp.height) else null
            if (detected == null || detected.size < 80 || pixels == null) {
                clearBoardPresenceGate()
                if (isManualUserSync && wasSynced) {
                    retainTrustedPositionAfterForceSyncFailure(
                        true,
                        if (frameBlack) "Force sync blocked — keeping the last trusted position"
                        else "Force sync couldn't locate the board — keeping the last trusted position"
                    )
                    return
                }
                if (framePixelsBuffer.isNotEmpty()) {
                    framePixelsBuffer.fill(0)
                }
                hasValidBoardSync = false
                modalOccludedActive = false
                detectedNormRect = null
                cachedDetectedRegion = null
                engineReqGen.incrementAndGet()
                stockfish.stopCurrentSearch()
                scheduleIdleStockfishRelease()
                currentSuggestions = emptyList()
                clearArrowCaptureMaskForHiddenOverlay()
                lastEvaluatedArrowMask?.fill(false)
                lastEvaluatedArrowMask = null
                lastFailedProbeThumb = extractFullFrameThumb48(bmp)
                val blocked = frameBlack || LiveStateRepository.current.isProtectedBlackFrame
                mainHandler.post {
                    restoreOverlaysAfterSync()
                    boardOverlayView?.setBoardNormRect(null)
                    boardOverlayView?.updateDisplay(
                        suggestions = emptyList(),
                        evaluation = null,
                        orientation = vision.orientation,
                        showArrows = settingsStore.settings.showOverlayArrows,
                        showEvalBar = false,
                        arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
                    )
                    LiveStateRepository.update {
                        it.copy(
                            boardNormRect = null,
                            isModalOccluded = false,
                            isProtectedBlackFrame = blocked,
                            analysis = null,
                            statusMessage = if (blocked) {
                                "Chess app blocks screen capture — open the chess website in DuckChess+"
                            } else {
                                "Automatically finding the chessboard — open a game…"
                            }
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
                return
            }

            lastFailedProbeThumb = null
            cachedDetectedRegion = detected
            val norm = NormalizedRect(
                detected.left.toFloat() / bmp.width,
                detected.top.toFloat() / bmp.height,
                (detected.left + detected.size).toFloat() / bmp.width,
                (detected.top + detected.size).toFloat() / bmp.height
            )
            detectedNormRect = norm
            markBoardPresenceConfirmed()

            if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, bmp.width, bmp.height, detected)) {
                hasValidBoardSync = true
                captureHandler?.removeCallbacks(releaseIdleStockfishRunnable)
                mainHandler.post { boardOverlayView?.setBoardNormRect(norm) }
                enterModalOccludedState(extractBoardThumb48(bmp, norm))
                return
            }
            modalOccludedActive = false

            val canonical = vision.cropAndCanonicalize(
                pixels,
                bmp.width,
                bmp.height,
                detected.left,
                detected.top,
                detected.size
            )
            val opening = vision.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = currentArrowMask)

            if (opening != null) {
                val pos = ChessPosition.fromFen(opening.fen)
                // Opening inference is a candidate, not square-level visual evidence.
                // Vision 4.0 must independently classify this same capture and agree.
                val openingVision = vision.recognizeBestOrientation(
                    canonical, currentArrowMask, opening.orientation
                )
                val visionPosition = ChessPosition.fromFen("${openingVision.boardFen} w - - 0 1")
                val openingAgrees = pos != null && visionPosition != null &&
                    pos.board.contentEquals(visionPosition.board)
                val fusionTrusted = if (wasSynced) gameTracker.position.board else CharArray(64) { '.' }
                val fused = if (openingAgrees && visionPosition != null) {
                    fuseRecognitionBoard(
                        canonical, visionPosition.board, openingVision.squareConfidences,
                        minOf(opening.confidence, openingVision.confidence), fusionTrusted,
                        orientation = opening.orientation
                    )
                } else null
                if (pos != null && fused != null && fused.contentEquals(pos.board)) {
                    vision.calibrate(canonical, pos.boardFen(), opening.orientation, arrowMask = currentArrowMask)
                    gameTracker.reset(pos, opening.movesUci.lastOrNull())
                    rememberTrustedBoardPixels(canonical, currentArrowMask, gameTracker.position)
                    hasValidBoardSync = true
                    captureHandler?.removeCallbacks(releaseIdleStockfishRunnable)
                    setLastEvaluatedThumb(extractBoardThumb48(bmp, norm))
                    val statusMsg = if (opening.movesUci.isEmpty()) {
                        "Initial board synced · Learning board theme"
                    } else {
                        "Synced (${opening.movesUci.size} opening moves) · Learning board theme"
                    }
                    publishPositionUpdate(norm, statusMsg)
                    runEngineForCurrentPosition()
                    return
                }
            }

            // Mid-game 100% auto sync: preserve current Black/White side when auto-resyncing mid-game
            val preferredOri = if (wasSynced && !isManualUserSync) vision.orientation else null
            var rec = vision.recognizeBestOrientation(canonical, currentArrowMask, preferredOri)
            // Never let a structurally impossible visual read mutate the tracked game. Keep the
            // last trusted position and wait for a clearer frame instead of feeding bad FEN to
            // reconciliation (especially important after captures, promotions and sparse endgames).
            val recognizedPosition = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
            val fusionTrusted = if (wasSynced) gameTracker.position.board else CharArray(64) { '.' }
            val fusedBoard = recognizedPosition?.let {
                fuseRecognitionBoard(canonical, it.board, rec.squareConfidences, rec.confidence, fusionTrusted)
            }
            if (recognizedPosition == null || !recognizedPosition.isPlausibleForLiveBootstrap() || fusedBoard == null) {
                if (recognizedPosition != null && !recognizedPosition.board.contentEquals(fusionTrusted)) {
                    invalidateStaleBoardAnalysis()
                }
                if (isManualUserSync && wasSynced) {
                    retainTrustedPositionAfterForceSyncFailure(
                        true,
                        "Force sync recognition uncertain — keeping the last trusted position",
                        norm
                    )
                } else if (isManualUserSync) {
                    mainHandler.post {
                        LiveStateRepository.update {
                            it.copy(statusMessage = "Recognition uncertain — hold board steady and sync again")
                        }
                        floatingHudView?.render(LiveStateRepository.current)
                    }
                } else {
                    // An automatic clean-sync attempt can fail while the previous trusted
                    // board is still present. Keep capture/recognition active and explicitly
                    // re-arm the watchdog instead of leaving the old "verifying" status behind.
                    needsFollowUpCheck = true
                    mainHandler.post {
                        LiveStateRepository.update {
                            it.copy(statusMessage = "Recognition uncertain · capturing fresh frames and retrying")
                        }
                        floatingHudView?.render(LiveStateRepository.current)
                    }
                    noteUnresolvedLiveObservation(System.currentTimeMillis(), "automatic clean-sync recognition rejected")
                    requestCompositorNudge()
                }
                return
            }
            val reconciled = gameTracker.reconcilePiecePlacement(
                observedBoardFen = rec.boardFen,
                highlightedSquares = rec.highlightedPair,
                singleHighlightSquare = rec.singleHighlightSquare,
                observedWhiteMask = rec.whiteBitboard,
                observedBlackMask = rec.blackBitboard,
                maxSquareMismatches = if (isManualUserSync) 0 else 1,
                maxPlies = 4,
                allowFuzzyOrMultiPlyCommit = true
            )

            val needFullResync = if (isManualUserSync) {
                // On an explicit user tap of ↻, NEVER skip resync when UNCHANGED (fixes stuck "Waiting for opponent"!)
                reconciled.outcome != GameStateTracker.Outcome.ADVANCED
            } else {
                if (reconciled.outcome == GameStateTracker.Outcome.UNCHANGED) {
                    gameTracker.correctTurnFromHighlight(rec.highlightedPair, rec.singleHighlightSquare)
                    false
                } else {
                    reconciled.outcome != GameStateTracker.Outcome.ADVANCED
                }
            }

            if (!needFullResync) {
                gameTracker.correctTurnFromHighlight(rec.highlightedPair, rec.singleHighlightSquare)
            } else {
                var obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                var geoHl = if (obsPos != null) inferGeometricHighlightMove(obsPos, rec.highlightedPair) else null
                var inferredTurn = resolveSyncTurn(
                    boardFen = rec.boardFen,
                    hl = rec.highlightedPair,
                    isManualUserSync = isManualUserSync,
                    prevBoardFen = prevBoardFen,
                    prevWhiteToMove = prevWhiteToMove,
                    wasSynced = wasSynced
                )
                var synced = gameTracker.resyncPiecePlacement(
                    rec.boardFen,
                    inferredTurn,
                    geoHl?.first,
                    geoHl == null
                )

                // Automatic opposite-orientation fallback for sparse endgames
                if (!synced) {
                    val altOri = if (vision.orientation == "white") "black" else "white"
                    vision.orientation = altOri
                    rec = vision.recognize(canonical, arrowMask = currentArrowMask)
                    obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                    val altFused = obsPos?.let {
                        fuseRecognitionBoard(canonical, it.board, rec.squareConfidences, rec.confidence, fusionTrusted)
                    }
                    if (obsPos != null && altFused != null) {
                        geoHl = inferGeometricHighlightMove(obsPos, rec.highlightedPair)
                        inferredTurn = resolveSyncTurn(
                            boardFen = rec.boardFen,
                            hl = rec.highlightedPair,
                            isManualUserSync = isManualUserSync,
                            prevBoardFen = prevBoardFen,
                            prevWhiteToMove = prevWhiteToMove,
                            wasSynced = wasSynced
                        )
                        synced = gameTracker.resyncPiecePlacement(
                            rec.boardFen,
                            inferredTurn,
                            geoHl?.first,
                            geoHl == null
                        )
                    } else {
                        synced = false
                    }
                }

                if (!synced) {
                    if (isManualUserSync && wasSynced) {
                        retainTrustedPositionAfterForceSyncFailure(
                            true,
                            "Force sync couldn't reconcile this position — keeping the last trusted position",
                            norm
                        )
                        return
                    }
                    hasValidBoardSync = false
                    engineReqGen.incrementAndGet()
                    stockfish.stopCurrentSearch()
                    currentSuggestions = emptyList()
                    stageArrowCaptureMask(null)
                    lastFailedProbeThumb = extractFullFrameThumb48(bmp)
                    mainHandler.post {
                        restoreOverlaysAfterSync()
                        boardOverlayView?.setBoardNormRect(norm)
                        boardOverlayView?.updateDisplay(
                            suggestions = emptyList(),
                            evaluation = null,
                            orientation = vision.orientation,
                            showArrows = settingsStore.settings.showOverlayArrows,
                            showEvalBar = false,
                            arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
                        )
                        LiveStateRepository.update {
                            it.copy(
                                boardNormRect = norm,
                                isModalOccluded = false,
                                analysis = null,
                                learnedThemeCount = vision.learnedThemeCount,
                                statusMessage = "Position not confirmed · continuing full-screen board search…"
                            )
                        }
                        floatingHudView?.render(LiveStateRepository.current)
                    }
                    return
                }
            }
            rememberTrustedBoardPixels(canonical, currentArrowMask, gameTracker.position)
            hasValidBoardSync = true
            captureHandler?.removeCallbacks(releaseIdleStockfishRunnable)
            setLastEvaluatedThumb(extractBoardThumb48(bmp, norm))
            val syncLabel = if (isManualUserSync) {
                "Board resynced · verifying in background"
            } else {
                "Board synced · verifying in background"
            }
            publishPositionUpdate(norm, syncLabel)
            // Start analysis from the first validated screen read. Then force the next
            // distinct capture through live recognition to verify or correct it in background.
            needsFollowUpCheck = true
            Log.i("DuckChessLive", "Initial board published; background verification armed at frame=${latestFrameSequence}")
            runEngineForCurrentPosition()
            requestCompositorNudge()
        } finally {
            forceSyncConsensus.reset()
            mainHandler.post { restoreOverlaysAfterSync() }
        }
    }

    private fun recognizeLatestFrame(bmp: Bitmap, curThumb: IntArray, nowMs: Long): Long {
        if (LiveFramePacing.hasUnprocessedFrame(latestFrameSequence, lastProcessedLiveFrameSequence)) {
            val urgent = LiveFramePacing.shouldUseFollowUpGap(
                needsFollowUpCheck, adaptiveRecognitionUntilMs, nowMs
            )
            val waitMs = LiveFramePacing.remainingGapMs(nowMs, lastLiveRecognitionMs, urgent)
            if (waitMs == 0L) {
                lastLiveRecognitionMs = nowMs
                handleLiveFrame(bmp, curThumb, nowMs, latestFrameSequence, latestFrameTimestampNs)
            }
            return waitMs
        }
        val urgent = LiveFramePacing.shouldUseFollowUpGap(
            needsFollowUpCheck, adaptiveRecognitionUntilMs, nowMs
        )
        if (urgent && LiveFramePacing.isRedrawDue(nowMs, lastLiveRecognitionMs, lastFollowUpNudgeMs)) {
            lastFollowUpNudgeMs = nowMs
            requestCompositorNudge()
        }
        return 0L
    }

    private fun handleLiveFrame(
        bmp: Bitmap,
        curThumb: IntArray,
        nowMs: Long,
        frameSequence: Long,
        frameTimestampNs: Long
    ) {
        if (frameSequence <= 0L || frameSequence <= lastProcessedLiveFrameSequence) return
        val skippedFramesBeforeRecognition = LiveFramePacing.skippedFrames(
            frameSequence, lastProcessedLiveFrameSequence
        )
        val processingStartedNs = System.nanoTime()
        val pixels = getFramePixels(bmp)
        val norm = detectedNormRect ?: run {
            noteUnresolvedLiveObservation(nowMs, "missing trusted board rectangle")
            return
        }
        val region = currentRegionForFrame(bmp.width, bmp.height) ?: run {
            noteUnresolvedLiveObservation(nowMs, "missing current board region")
            return
        }
        if (region.size < 64) {
            pauseForTemporaryBoardOcclusion(nowMs, "cached board region became invalid")
            return
        }
        lastProcessedLiveFrameSequence = frameSequence
        lastHeartbeatMs = nowMs

        if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, bmp.width, bmp.height, region)) {
            enterModalOccludedState(curThumb)
            return
        }

        liveFrameVerifyCounter++
        val periodicFullBoardScan = liveFrameVerifyCounter % 90 == 0
        // Verification is dispatched separately so live piece recognition and Stockfish updates
        // never wait for the board-boundary check.
        if (unclearProtectionActive || liveFrameVerifyCounter % 8 == 0 || periodicFullBoardScan) {
            scheduleBackgroundBoardVerification(
                pixels = pixels,
                width = bmp.width,
                height = bmp.height,
                region = region,
                frameSequence = frameSequence,
                forceFullScan = unclearProtectionActive || periodicFullBoardScan
            )
        }

        val canonical = vision.cropAndCanonicalize(
            pixels,
            bmp.width,
            bmp.height,
            region.left,
            region.top,
            region.size
        )
        val activeMask = if (arrowsTemporarilySuppressed) null else currentArrowMask
        if (isSameRejectedCanonicalFrame(canonical, activeMask)) {
            mainHandler.post {
                LiveStateRepository.update {
                    it.copy(statusMessage = "Unchanged disputed square · waiting for fresh pixels")
                }
                floatingHudView?.render(LiveStateRepository.current)
            }
            noteUnresolvedLiveObservation(nowMs, "identical disputed board pixels")
            return
        }
        // The last trusted arrows remain visible during verification. Exclude their stable
        // geometry from both ordinary and deep recognition.
        val directRecognition = if (unclearProtectionActive) {
            vision.recognizeBestOrientation(canonical, arrowMask = activeMask, preferredOrientation = null)
        } else {
            vision.recognize(canonical, activeMask)
        }
        val rawRecognition = preserveTrustedUnchangedSquares(canonical, directRecognition, activeMask)
        val recognitionElapsedMs = (System.nanoTime() - processingStartedNs) / 1_000_000L
        var trackedPosition = gameTracker.position
        val currentBoardForConfidence = trackedPosition.board
        val uncertainChangedSquares = (0 until 64).count { visualIndex ->
            val square = ChessPosition.visualIndexToSquare(visualIndex, vision.orientation)
            val changed = currentBoardForConfidence[square] != rawRecognition.labels[visualIndex]
            val candidates = rawRecognition.squareHypotheses.getOrNull(visualIndex).orEmpty()
            changed && candidates.any { candidate ->
                candidate.piece != rawRecognition.labels[visualIndex] && candidate.relativeGap <= 0.85f
            }
        }
        // Avoid running legal-path search on every animation/transient frame. It is reserved for
        // changed squares where the visual classifier actually retained a plausible alternative.
        val rec = if (unclearProtectionActive || uncertainChangedSquares > 0) {
            vision.selectLegalContinuation(rawRecognition, trackedPosition, maxPlies = 2)
        } else {
            rawRecognition
        }
        if (rec.motionTracks.any { it.confidence >= 0.35f } || uncertainChangedSquares > 0) {
            adaptiveRecognitionUntilMs = max(adaptiveRecognitionUntilMs, nowMs + 420L)
        }
        // A legal-path correction is diagnostic inference, not camera evidence.
        // It may not manufacture a trusted piece identity or reach Stockfish.
        if (rec.legalCorrectionApplied) {
            RustChessCore.rejectLiveObservationCandidate()
            pendingConfirmFen = null
            consecutiveRejectedLiveFrames++
            val correctedPosition = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
            if (correctedPosition == null || !correctedPosition.board.contentEquals(trackedPosition.board)) {
                invalidateStaleBoardAnalysis()
            }
            noteUnresolvedLiveObservation(nowMs, "legal continuation disagrees with direct visual classification")
            return
        }

        // Rust-backed structural gate for EVERY live observation, not only initial sync.
        // Never let an impossible/noisy recognition advance the authoritative game state
        // or leave arrows from the previous position looking current.
        val observedPosition = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
        val rustValidatedObservation = observedPosition != null &&
            observedPosition.isPlausiblePieceCounts() &&
            (rec.occupiedBitboard == 0L || rec.occupiedBitboard == observedPosition.occupiedBitboard)
        if (!rustValidatedObservation) {
            RustChessCore.rejectLiveObservationCandidate()
            pendingConfirmFen = null
            consecutiveRejectedLiveFrames++
            if (currentSuggestions.isNotEmpty() && !arrowsTemporarilySuppressed) {
                suppressOverlayArrowsForCleanRead()
            }
            noteUnresolvedLiveObservation(nowMs, "structurally invalid board read")
            return
        }

        // Unclear Protection performs a Rust-owned full-board consensus over distinct
        // fresh frames. The recognizer above has classified all 64 squares for this frame.
        val stableObservedPosition = observedPosition ?: return

        // Shadow matching runs on the verification worker so diagnostic search never
        // adds legal-move enumeration or pixel comparison to the live publication path.
        val trustedPixelSnapshot = trustedCanonicalPixels
        val trustedPositionSnapshot = trustedCanonicalPosition
        if (trustedPixelSnapshot != null && trustedPositionSnapshot != null &&
            !trustedPositionSnapshot.board.contentEquals(stableObservedPosition.board)
        ) {
            scheduleChangedSquareShadow(
                previousPixels = trustedPixelSnapshot,
                currentPixels = canonical,
                previousArrowMask = trustedCanonicalArrowMask,
                currentArrowMask = activeMask,
                orientation = vision.orientation,
                trustedPosition = trustedPositionSnapshot,
                observedBoard = stableObservedPosition.board,
                frameSequence = frameSequence
            )
        }

        // DuckFusion compares Vision 4.0 and the embedded ChessTal-RS scan from this
        // same captured board. A disagreement or unconfirmed changed square is UNKNOWN:
        // retain the prior trusted board and do not send this observation to Stockfish.
        val fusedBoard = fuseRecognitionBoard(
            canonical,
            stableObservedPosition.board,
            rec.squareConfidences,
            rec.confidence,
            trustedCanonicalPosition?.board ?: trackedPosition.board,
            arrowMask = activeMask
        )
        if (fusedBoard == null || !fusedBoard.contentEquals(stableObservedPosition.board)) {
            rememberRejectedCanonicalFrame(canonical, activeMask)
            RustChessCore.rejectLiveObservationCandidate()
            pendingConfirmFen = null
            consecutiveRejectedLiveFrames++
            if (!stableObservedPosition.board.contentEquals(trackedPosition.board)) {
                invalidateStaleBoardAnalysis()
            }
            noteUnresolvedLiveObservation(nowMs, "DuckFusion rejected recognizer disagreement or an uncertain square")
            return
        }


        // Clean one-ply screen reads may update immediately. The prior confirmed position
        // remains separately retained until a newer capture confirms this provisional chain.
        var fastPathResult: GameStateTracker.ReconciliationResult? = null
        fun isCleanOnePlyCandidate(from: ChessPosition): Boolean {
            val changed = (0 until 64).filter { square ->
                from.pieceAt(square) != stableObservedPosition.pieceAt(square)
            }
            val minimumChangedConfidence = changed.minOfOrNull { square ->
                val visual = (0 until 64).firstOrNull {
                    ChessPosition.visualIndexToSquare(it, vision.orientation) == square
                } ?: return@minOfOrNull 0f
                rec.squareConfidences.getOrNull(visual) ?: 0f
            } ?: 0f
            return LiveFramePacing.isCleanOnePlyScreenRead(
                overallConfidence = rec.confidence,
                changedSquareCount = changed.size,
                minimumChangedSquareConfidence = minimumChangedConfidence,
                uncertainChangedSquares = uncertainChangedSquares,
                unclearProtectionEnabled = unclearProtectionActive,
                legalCorrectionApplied = rec.legalCorrectionApplied
            )
        }

        val pendingProvisionalBase = provisionalBasePosition
        val pendingProvisionalToken = provisionalFrameToken
        if (pendingProvisionalBase != null && pendingProvisionalToken != null) {
            if (stableObservedPosition.board.contentEquals(trackedPosition.board)) {
                if (provisionalFrameGuard.confirm(pendingProvisionalToken, frameSequence)) {
                    Log.i(
                        "DuckChessLive",
                        "Provisional board confirmed: generation=${pendingProvisionalToken.generation} sourceFrame=${pendingProvisionalToken.sourceFrameSequence} verificationFrame=$frameSequence"
                    )
                    rememberTrustedBoardPixels(canonical, activeMask, trackedPosition)
                    needsFollowUpCheck = false
                    liveReconciliationWatchdog.reset()
                    RustChessCore.rejectLiveObservationCandidate()
                }
            } else if (isCleanOnePlyCandidate(trackedPosition)) {
                val chained = gameTracker.reconcilePiecePlacement(
                    observedBoardFen = rec.boardFen,
                    highlightedSquares = rec.highlightedPair,
                    singleHighlightSquare = rec.singleHighlightSquare,
                    observedWhiteMask = rec.whiteBitboard,
                    observedBlackMask = rec.blackBitboard,
                    maxSquareMismatches = 0,
                    maxPlies = 1,
                    allowFuzzyOrMultiPlyCommit = false
                )
                if (chained.outcome == GameStateTracker.Outcome.ADVANCED) {
                    fastPathResult = chained
                    RustChessCore.rejectLiveObservationCandidate()
                    invalidateEngineForNewBoardGeneration()
                    provisionalFrameToken = provisionalFrameGuard.begin(frameSequence)
                    Log.i(
                        "DuckChessLive",
                        "Provisional move chained: generation=${provisionalFrameToken?.generation} frame=$frameSequence"
                    )
                } else {
                    invalidateStaleBoardAnalysis()
                    gameTracker.reset(pendingProvisionalBase, provisionalBaseLastMoveUci)
                    trackedPosition = gameTracker.position
                    provisionalFrameGuard.invalidate()
                    provisionalBasePosition = null
                    provisionalBaseLastMoveUci = null
                    provisionalFrameToken = null
                    needsFollowUpCheck = true
                    RustChessCore.rejectLiveObservationCandidate()
                }
            } else {
                // A doubtful or non-legal continuation cannot inherit provisional state.
                // Roll back to the last visually confirmed position before the 3-frame path.
                invalidateStaleBoardAnalysis()
                gameTracker.reset(pendingProvisionalBase, provisionalBaseLastMoveUci)
                trackedPosition = gameTracker.position
                provisionalFrameGuard.invalidate()
                provisionalBasePosition = null
                provisionalBaseLastMoveUci = null
                provisionalFrameToken = null
                needsFollowUpCheck = true
                RustChessCore.rejectLiveObservationCandidate()
            }
        } else if (isCleanOnePlyCandidate(trackedPosition)) {
            val confirmedBase = trackedPosition.copy()
            val confirmedLastMove = gameTracker.lastMoveUci
            val immediate = gameTracker.reconcilePiecePlacement(
                observedBoardFen = rec.boardFen,
                highlightedSquares = rec.highlightedPair,
                singleHighlightSquare = rec.singleHighlightSquare,
                observedWhiteMask = rec.whiteBitboard,
                observedBlackMask = rec.blackBitboard,
                maxSquareMismatches = 0,
                maxPlies = 1,
                allowFuzzyOrMultiPlyCommit = false
            )
            if (immediate.outcome == GameStateTracker.Outcome.ADVANCED) {
                provisionalBasePosition = confirmedBase
                provisionalBaseLastMoveUci = confirmedLastMove
                provisionalFrameToken = provisionalFrameGuard.begin(frameSequence)
                fastPathResult = immediate
                RustChessCore.rejectLiveObservationCandidate()
                invalidateEngineForNewBoardGeneration()
                Log.i(
                    "DuckChessLive",
                    "Immediate provisional screen-read commit: generation=${provisionalFrameToken?.generation} frame=$frameSequence confidence=${rec.confidence}"
                )
            }
        }

        clearRejectedCanonicalFrame()
        val unclearStatus = if (fastPathResult != null) {
            RustChessCore.UNCLEAR_IDLE
        } else if (lastAppliedSettings?.unclearProtectionEnabled == true) {
            RustChessCore.observeUnclearProtection(
                frameSequence = frameSequence,
                nowElapsedMs = System.nanoTime() / 1_000_000L,
                trustedBoard = trackedPosition.board,
                observedBoard = stableObservedPosition.board,
                blackOrientation = vision.orientation == "black",
                confidence = rec.confidence,
                squareConfidences = rec.squareConfidences
            )
        } else {
            RustChessCore.UNCLEAR_IDLE
        }
        if (unclearStatus == RustChessCore.UNCLEAR_WAITING_FOR_CLEAR) {
            // The timeout cooldown only exits after three fresh, consistent, high-confidence
            // complete-board readings. Do not feed uncertain frames into normal reconciliation.
            unclearProtectionActive = false
            needsFollowUpCheck = false
            return
        }
        if (unclearStatus == RustChessCore.UNCLEAR_ACTIVE) {
            val newlyActive = !unclearProtectionActive
            unclearProtectionActive = true
            needsFollowUpCheck = true
            if (LiveStabilityPolicy.shouldWakeVerification(newlyActive)) requestCompositorNudge()
            return
        }
        if (unclearStatus == RustChessCore.UNCLEAR_TIMED_OUT) {
            unclearProtectionActive = false
            needsFollowUpCheck = false
            liveReconciliationWatchdog.reset()
            Log.w("DuckChessLive", "Unclear Protection timed out after 8 seconds; waiting for a clear trusted frame")
            mainHandler.post {
                LiveStateRepository.update {
                    it.copy(statusMessage = "Unclear Protection timed out · keeping last trusted board")
                }
                floatingHudView?.render(LiveStateRepository.current)
            }
            return
        }

        // Normal observation confirmation remains unchanged when protection is idle.
        // After Rust's three-frame deep verification, the same confirmed complete board
        // can proceed directly to reconciliation without spending a second confirmation window.
        if (unclearStatus == RustChessCore.UNCLEAR_CONFIRMED) {
            unclearProtectionActive = false
            Log.i("DuckChessLive", "Unclear Protection verified the complete board across three fresh frames")
            mainHandler.post {
                LiveStateRepository.update { it.copy(statusMessage = "Board verified · resuming live tracking") }
                floatingHudView?.render(LiveStateRepository.current)
            }
        }
        val observation = when {
            fastPathResult != null -> RustLiveObservationDecision(
                RustChessCore.OBSERVATION_CONFIRMED, 0, rec.confidence, 1
            )
            unclearStatus == RustChessCore.UNCLEAR_CONFIRMED -> RustLiveObservationDecision(
                RustChessCore.OBSERVATION_CONFIRMED, 0, rec.confidence, 3
            )
            else -> RustChessCore.evaluateLiveObservation(
                frameSequence = frameSequence,
                captureTimestampNs = frameTimestampNs,
                currentBoard = trackedPosition.board,
                observedBoard = stableObservedPosition.board,
                squareConfidences = rec.squareConfidences,
                overallConfidence = rec.confidence,
                blackOrientation = vision.orientation == "black"
            )
        }
        if (fastPathResult != null) {
            doubtfulFrameConsensus.reset()
        } else if (!stableObservedPosition.board.contentEquals(trackedPosition.board)) {
            val threeFrameReady = doubtfulFrameConsensus.observe(
                frameSequence = frameSequence,
                boardFen = stableObservedPosition.boardFen(),
                orientation = vision.orientation
            )
            if (!threeFrameReady) {
                needsFollowUpCheck = true
                noteUnresolvedLiveObservation(nowMs, "doubtful board read awaiting three distinct frames")
                return
            }
        } else {
            doubtfulFrameConsensus.reset()
        }
        val changedSquareCount = observation.changedSquares
        val minChangedSquareConfidence = observation.minimumChangedSquareConfidence
        val requiredConfirmations = observation.requiredFrames
        val observationDecision = observation.status

        when (observationDecision) {
            RustChessCore.OBSERVATION_PENDING -> {
                if (changedSquareCount > 0 &&
                    !stableObservedPosition.board.contentEquals(trackedPosition.board)) {
                    invalidateStaleBoardAnalysis()
                }
                Log.d(
                    "DuckChessLive",
                    "Board observation pending: frame=$frameSequence confidence=${rec.confidence} changedMin=$minChangedSquareConfidence changedSquares=$changedSquareCount required=$requiredConfirmations"
                )
                // A static board may not produce another ImageReader buffer on its own.
                // The watchdog keeps requesting fresh frames and escalates if confirmation stalls.
                noteUnresolvedLiveObservation(nowMs, "board observation pending")
                return
            }
            RustChessCore.OBSERVATION_STALE -> {
                // A stale frame cannot add confirmation weight; restart the candidate sequence.
                RustChessCore.rejectLiveObservationCandidate()
                // If it depicts a changed position, discard arrows from the previous trusted board immediately.
                if (!stableObservedPosition.board.contentEquals(trackedPosition.board)) {
                    invalidateStaleBoardAnalysis()
                }
                noteUnresolvedLiveObservation(nowMs, "stale observation frame=$frameSequence")
                return
            }
            RustChessCore.OBSERVATION_CONFIRMED -> {
                Log.i(
                    "DuckChessLive",
                    "Stable board observation confirmed: frame=$frameSequence confidence=${rec.confidence} changedMin=$minChangedSquareConfidence changedSquares=$changedSquareCount"
                )
            }
            RustChessCore.OBSERVATION_UNCHANGED -> Unit
            else -> {
                Log.w("DuckChessLive", "Invalid live observation metadata: frame=$frameSequence")
                noteUnresolvedLiveObservation(nowMs, "invalid observation metadata")
                return
            }
        }

        // Instant detection of New Game / Board Reset (32 pieces restored after captures)
        val obsCount = java.lang.Long.bitCount(rec.occupiedBitboard)
        val curCount = java.lang.Long.bitCount(gameTracker.position.occupiedBitboard)
        if (obsCount == 32 && curCount <= 29) {
            invalidateStaleBoardAnalysis()
            triggerCleanSync(130L)
            return
        }

        // Normal moves cannot increase either side's piece count; captures only reduce it.
        // New-game resets are handled above. Reject phantom material before reconciliation.
        if (!RustChessCore.canAcceptLiveTransition(trackedPosition.board, stableObservedPosition.board)) {
            RustChessCore.rejectLiveObservationCandidate()
            pendingConfirmFen = null
            consecutiveRejectedLiveFrames++
            invalidateStaleBoardAnalysis()
            Log.w("DuckChessLive", "Rejected live board: observed material increased")
            noteUnresolvedLiveObservation(nowMs, "material-increasing transition")
            return
        }

        val secondConfirmReady = (pendingConfirmFen != null && pendingConfirmFen == rec.boardFen)
        var res = fastPathResult ?: gameTracker.reconcilePiecePlacement(
            observedBoardFen = rec.boardFen,
            highlightedSquares = rec.highlightedPair,
            singleHighlightSquare = rec.singleHighlightSquare,
            observedWhiteMask = rec.whiteBitboard,
            observedBlackMask = rec.blackBitboard,
            maxSquareMismatches = 0,
            maxPlies = 2,
            allowFuzzyOrMultiPlyCommit = secondConfirmReady
        )

        if (res.outcome == GameStateTracker.Outcome.HOLDING_PIECE) {
            premoveQueuedSinceMs = 0L
            if (holdingPieceSinceMs == 0L) {
                holdingPieceSinceMs = nowMs
            }
            if (nowMs - holdingPieceSinceMs <= 850L) {
                // NEVER advance the trusted visual baseline while a piece is still being held.
                pendingConfirmFen = null
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                needsFollowUpCheck = true
                noteUnresolvedLiveObservation(nowMs, "piece-hold observation")
                return
            } else {
                // Persistent > 850ms HOLDING_PIECE (e.g. post-capture misread 26...Qxd5): escalate!
                res = GameStateTracker.ReconciliationResult(
                    GameStateTracker.Outcome.REJECTED,
                    gameTracker.position,
                    detail = "Piece-hold timeout (>850ms)"
                )
            }
        } else {
            holdingPieceSinceMs = 0L
        }

        if (res.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED) {
            if (premoveQueuedSinceMs == 0L) {
                premoveQueuedSinceMs = nowMs
            }
            pendingConfirmFen = null
            rejectedWithArrowsCount = 0
            consecutiveRejectedLiveFrames = 0
            if (currentSuggestions.isNotEmpty() && !arrowsTemporarilySuppressed && !arrowSuppressedOnceForCurrentMove) {
                arrowSuppressedOnceForCurrentMove = true
                needsFollowUpCheck = true
                suppressOverlayArrowsForCleanRead()
                return
            }
            if (nowMs - premoveQueuedSinceMs < 350L) {
                needsFollowUpCheck = true
                noteUnresolvedLiveObservation(nowMs, "premove preview settling")
            } else {
                needsFollowUpCheck = false
                if (!missedVisualChangeLatched) {
                    liveReconciliationWatchdog.reset()
                    if (arrowsTemporarilySuppressed) {
                        restoreSuppressedArrowsIfUnchanged()
                        overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
                        overlayBaselineRefreshSawMotion = false
                    }
                    setLastEvaluatedThumb(curThumb)
                }
            }
            mainHandler.post {
                LiveStateRepository.update {
                    it.copy(statusMessage = "Premove set · Waiting for opponent")
                }
                floatingHudView?.render(LiveStateRepository.current)
            }
            return
        }

        if (res.outcome == GameStateTracker.Outcome.REJECTED && rec.occupiedBitboard != 0L) {
            val occRes = gameTracker.reconcileOccupancyAndColors(
                whiteMask = rec.whiteBitboard,
                blackMask = rec.blackBitboard,
                highlightedSquares = rec.highlightedPair,
                singleHighlightSquare = rec.singleHighlightSquare,
                maxPlies = 2,
                maxMismatches = 0,
                allowFuzzyOrMultiPlyCommit = secondConfirmReady
            )
            if (occRes.outcome == GameStateTracker.Outcome.HOLDING_PIECE) {
                if (holdingPieceSinceMs == 0L) {
                    holdingPieceSinceMs = nowMs
                }
                if (nowMs - holdingPieceSinceMs <= 850L) {
                    pendingConfirmFen = null
                    rejectedWithArrowsCount = 0
                    consecutiveRejectedLiveFrames = 0
                    needsFollowUpCheck = true
                    noteUnresolvedLiveObservation(nowMs, "occupancy piece-hold observation")
                    return
                }
            } else if (occRes.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED) {
                if (premoveQueuedSinceMs == 0L) {
                    premoveQueuedSinceMs = nowMs
                }
                pendingConfirmFen = null
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                if (nowMs - premoveQueuedSinceMs < 350L) {
                    needsFollowUpCheck = true
                    noteUnresolvedLiveObservation(nowMs, "occupancy premove preview settling")
                } else {
                    needsFollowUpCheck = false
                    if (!missedVisualChangeLatched) {
                        liveReconciliationWatchdog.reset()
                        if (arrowsTemporarilySuppressed) {
                            restoreSuppressedArrowsIfUnchanged()
                            overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
                            overlayBaselineRefreshSawMotion = false
                        }
                        setLastEvaluatedThumb(curThumb)
                    }
                }
                return
            } else {
                res = occRes
            }
        }
        premoveQueuedSinceMs = 0L

        // Fast auto-switch when starting a new game or flipping colors early (even 32->32 pieces!)
        if (res.outcome == GameStateTracker.Outcome.REJECTED && obsCount >= 28) {
            val possibleNewGame = vision.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = activeMask)
            if (possibleNewGame != null &&
                (possibleNewGame.orientation != vision.orientation || possibleNewGame.boardFen != gameTracker.position.boardFen())
            ) {
                val newPos = ChessPosition.fromFen(possibleNewGame.fen)
                val openingVision = vision.recognizeBestOrientation(
                    canonical, activeMask, possibleNewGame.orientation
                )
                val openingPosition = ChessPosition.fromFen("${openingVision.boardFen} w - - 0 1")
                val openingAgrees = newPos != null && openingPosition != null &&
                    newPos.board.contentEquals(openingPosition.board) &&
                    newPos.board.contentEquals(stableObservedPosition.board)
                val fusedOpening = if (openingAgrees && openingPosition != null) {
                    fuseRecognitionBoard(
                        canonical, openingPosition.board, openingVision.squareConfidences,
                        minOf(possibleNewGame.confidence, openingVision.confidence),
                        trackedPosition.board, orientation = possibleNewGame.orientation, arrowMask = activeMask
                    )
                } else null
                if (newPos != null && fusedOpening != null && fusedOpening.contentEquals(newPos.board)) {
                    vision.calibrate(canonical, newPos.boardFen(), possibleNewGame.orientation, arrowMask = activeMask)
                    gameTracker.reset(newPos, possibleNewGame.movesUci.lastOrNull())
                    rememberTrustedBoardPixels(canonical, activeMask, gameTracker.position)
                    pendingConfirmFen = null
                    holdingPieceSinceMs = 0L
                    premoveQueuedSinceMs = 0L
                    needsFollowUpCheck = false
                    liveReconciliationWatchdog.reset()
                    missedVisualChangeLatched = false
                    overlayBaselineRefreshAtMs = 0L
                    overlayBaselineRefreshSawMotion = false
                    arrowsTemporarilySuppressed = false
                    arrowSuppressedOnceForCurrentMove = false
                    rejectedWithArrowsCount = 0
                    consecutiveRejectedLiveFrames = 0
                    setLastEvaluatedThumb(curThumb)
                    staticSinceMs = nowMs
                    publishPositionUpdate(norm, "Automatically detected a new game (${if (possibleNewGame.orientation == "white") "White pieces" else "Black pieces"})")
                    runEngineForCurrentPosition()
                    return
                }
            }
        }

        when {
            res.needsSecondConfirmation -> {
                if (!stableObservedPosition.board.contentEquals(trackedPosition.board)) {
                    invalidateStaleBoardAnalysis()
                }
                pendingConfirmFen = rec.boardFen
                noteUnresolvedLiveObservation(nowMs, "game-state second confirmation")
            }
            res.outcome == GameStateTracker.Outcome.UNCHANGED -> {
                val restoreInvalidatedAnalysis = staleBoardAnalysisInvalidated
                val trustedThumb = lastEvaluatedThumb
                val visualDelta = trustedThumb?.let {
                    maxSquareDiff48(it, curThumb, currentArrowMask, lastEvaluatedArrowMask)
                } ?: 0f
                if (overlayBaselineRefreshSawMotion ||
                    (trustedThumb != null &&
                        !LiveReconciliationPolicy.shouldAcceptUnchangedVisualBaseline(visualDelta))
                ) {
                    missedVisualChangeLatched = true
                }
                if (missedVisualChangeLatched) {
                    pendingConfirmFen = null
                    needsFollowUpCheck = true
                    if (currentSuggestions.isNotEmpty() && !arrowsTemporarilySuppressed) {
                        suppressOverlayArrowsForCleanRead()
                    }
                    Log.w(
                        "DuckChessLive",
                        "Vision reported unchanged board despite visual delta=$visualDelta; keeping trusted baseline"
                    )
                    noteUnresolvedLiveObservation(nowMs, "unchanged position with visual mismatch")
                    return
                }

                liveReconciliationWatchdog.reset()
                pendingConfirmFen = null
                holdingPieceSinceMs = 0L
                premoveQueuedSinceMs = 0L
                needsFollowUpCheck = false
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                recordBlackFrameObservation(false)
                setLastEvaluatedThumb(curThumb)
                // Keep any in-progress mask redraw refresh alive; it must finish only
                // after the three fresh compositor frames have settled.
                if (arrowsTemporarilySuppressed) {
                    restoreSuppressedArrowsIfUnchanged()
                    overlayBaselineRefreshAtMs = System.currentTimeMillis() + 115L
                    overlayBaselineRefreshSawMotion = false
                }
                // If the candidate returned to the last trusted position, restore its analysis.
                if (restoreInvalidatedAnalysis) {
                    staleBoardAnalysisInvalidated = false
                    runEngineForCurrentPosition()
                } else if (gameTracker.correctTurnFromHighlight(rec.highlightedPair, rec.singleHighlightSquare)) {
                    publishPositionUpdate(norm, "Automatically normalized the turn")
                    runEngineForCurrentPosition()
                }
            }
            res.outcome == GameStateTracker.Outcome.ADVANCED -> {
                liveReconciliationWatchdog.reset()
                missedVisualChangeLatched = false
                pendingConfirmFen = null
                holdingPieceSinceMs = 0L
                premoveQueuedSinceMs = 0L
                needsFollowUpCheck = provisionalFrameToken != null
                if (provisionalFrameToken != null) {
                    requestCompositorNudge()
                    scheduleFreshCaptureRecovery()
                }
                overlayBaselineRefreshAtMs = 0L
                overlayBaselineRefreshSawMotion = false
                arrowsTemporarilySuppressed = false
                arrowSuppressedOnceForCurrentMove = false
                rejectedWithArrowsCount = 0
                consecutiveRejectedLiveFrames = 0
                recordBlackFrameObservation(false)
                setLastEvaluatedThumb(curThumb)
                staticSinceMs = nowMs
                if (provisionalFrameToken == null && rec.boardFen == gameTracker.position.boardFen()) {
                    vision.learnFromConfirmed(canonical, rec.boardFen, rec.squareConfidences, activeMask)
                }
                if (provisionalFrameToken == null) {
                    rememberTrustedBoardPixels(canonical, activeMask, gameTracker.position)
                }
                val frameAgeMs = if (frameTimestampNs > 0L) {
                    ((System.nanoTime() - frameTimestampNs).coerceAtLeast(0L) / 1_000_000L)
                } else -1L
                val maskedPixels = activeMask?.count { it } ?: 0
                val maskPercent = if (activeMask == null || activeMask.isEmpty()) 0 else
                    (maskedPixels * 100 / activeMask.size).coerceIn(0, 100)
                val captureToPublishMs = if (frameTimestampNs > 0L) {
                    ((System.nanoTime() - frameTimestampNs).coerceAtLeast(0L) / 1_000_000L)
                } else -1L
                latestCaptureDiagnostics =
                    "Capture ${frameAgeMs}ms · Copy ${latestFrameCopyElapsedMs}ms · Vision ${recognitionElapsedMs}ms · Publish ${captureToPublishMs}ms · Mask ${maskPercent}% · Skipped $skippedFramesBeforeRecognition"
                Log.i(
                    "DuckChessLive",
                    "Committed board update: frame=$frameSequence skipped=$skippedFramesBeforeRecognition frameAgeMs=$frameAgeMs copyMs=$latestFrameCopyElapsedMs recognitionMs=$recognitionElapsedMs captureToPublishMs=$captureToPublishMs motionTracks=${rec.motionTracks.size} legalCorrection=${rec.legalCorrectionApplied}"
                )
                publishPositionUpdate(norm, "Detected ${res.lastMoveSan ?: res.lastMoveUci ?: ""}")
                runEngineForCurrentPosition()
            }
            else -> {
                // REJECTED or AMBIGUOUS: discard this candidate's confirmation history while
                // retaining the monotonic frame sequence/timestamp watermark.
                if (!stableObservedPosition.board.contentEquals(trackedPosition.board)) {
                    invalidateStaleBoardAnalysis()
                }
                RustChessCore.rejectLiveObservationCandidate()
                pendingConfirmFen = null
                consecutiveRejectedLiveFrames++
                val canEvaluateAutoResync = currentSuggestions.isEmpty() ||
                    arrowsTemporarilySuppressed || arrowSuppressedOnceForCurrentMove

                if (isFrameBlackedOut(bmp)) {
                    invalidateStaleBoardAnalysis()
                    recordBlackFrameObservation(true)
                    hasValidBoardSync = false
                    detectedNormRect = null
                    cachedDetectedRegion = null
                    currentSuggestions = emptyList()
                    stageArrowCaptureMask(null)
                    mainHandler.post {
                        boardOverlayView?.setBoardNormRect(null)
                    }
                    return
                }

                if (!BoardDetector.verifyCachedRegion(pixels, bmp.width, bmp.height, region)) {
                    if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, bmp.width, bmp.height, region)) {
                        enterModalOccludedState(curThumb)
                    } else {
                        cachedDetectedRegion = null
                        triggerCleanSync(130L)
                    }
                    return
                }

                val obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                val isPlausible = obsPos != null &&
                    obsPos.isPlausiblePieceCounts() &&
                    (rec.occupiedBitboard == 0L || rec.occupiedBitboard == obsPos.occupiedBitboard)

                if (currentSuggestions.isNotEmpty() && !arrowsTemporarilySuppressed && !arrowSuppressedOnceForCurrentMove) {
                    rejectedWithArrowsCount++
                    if (rejectedWithArrowsCount >= 2) {
                        arrowSuppressedOnceForCurrentMove = true
                        rejectedWithArrowsCount = 0
                        suppressOverlayArrowsForCleanRead()
                    }
                }
                if (noteUnresolvedLiveObservation(nowMs, "rejected or ambiguous board")) return
                if (canEvaluateAutoResync && gameTracker.shouldAutoResync(rec.boardFen, isPlausible, nowMs)) {
                    consecutiveRejectedLiveFrames = 0
                    triggerCleanSync(130L)
                }
            }
        }
    }

    private fun inferGeometricHighlightMove(pos: ChessPosition, hl: Pair<Int, Int>?): Pair<String, Boolean>? {
        if (hl == null) return null
        val p1 = pos.pieceAt(hl.first)
        val p2 = pos.pieceAt(hl.second)
        // A valid completed move highlight must have 1 empty origin square and 1 occupied destination square
        if ((p1 == '.') == (p2 == '.')) return null
        val src = if (p1 == '.') hl.first else hl.second
        val dst = if (p1 == '.') hl.second else hl.first
        val movedPiece = pos.pieceAt(dst)
        if (!ChessPosition.matchesMoveGeometry(movedPiece, src, dst)) return null
        val uci = "${ChessPosition.squareName(src)}${ChessPosition.squareName(dst)}"
        val nextWhiteToMove = !movedPiece.isUpperCase()
        return uci to nextWhiteToMove
    }

    private fun resolveSyncTurn(
        boardFen: String,
        hl: Pair<Int, Int>?,
        isManualUserSync: Boolean,
        prevBoardFen: String,
        prevWhiteToMove: Boolean,
        wasSynced: Boolean
    ): Boolean {
        val pos = ChessPosition.fromFen("$boardFen w - - 0 1") ?: return true
        // 1. If either King is currently in check, the checked side MUST be the side to move!
        if (pos.isInCheck(true)) return true
        if (pos.isInCheck(false)) return false

        val playerSide = settingsStore.settings.playerSide
        val playerIsWhite = when (playerSide) {
            "white" -> true
            "black" -> false
            else -> vision.orientation == "white"
        }
        val geoHl = inferGeometricHighlightMove(pos, hl)
        if (geoHl != null) {
            val hlNextTurn = geoHl.second
            // If user explicitly pressed ↻ while already stuck on "Waiting for opponent" on the exact same board,
            // allow manual ↻ to act as a debug/recovery override to the player's turn!
            if (isManualUserSync && wasSynced && boardFen == prevBoardFen &&
                prevWhiteToMove == hlNextTurn && prevWhiteToMove != playerIsWhite
            ) {
                return playerIsWhite
            }
            return hlNextTurn
        }

        // 2. Single-square highlight (e.g. CHECKMATE! capture 15...c5xb4) or no highlight:
        // Default to player's turn so syncing mid-game immediately analyzes & draws arrows for the player!
        return playerIsWhite
    }

    private fun publishPositionUpdate(norm: NormalizedRect, statusMsg: String) {
        cancelAutoPlay(true)
        modalOccludedActive = false
        RustChessCore.rejectLiveObservationCandidate()
        staleBoardAnalysisInvalidated = false
        currentSuggestions = emptyList()
        clearArrowCaptureMaskForHiddenOverlay()
        lastEvaluatedArrowMask?.fill(false)
        lastEvaluatedArrowMask = null
        val pos = gameTracker.position
        val checkSq = if (pos.isInCheck(pos.whiteToMove)) {
            val k = pos.kingSquare(pos.whiteToMove)
            if (k >= 0) ChessPosition.squareName(k) else null
        } else null

        mainHandler.post {
            boardOverlayView?.setBoardNormRect(norm)
            boardOverlayView?.updateDisplay(
                suggestions = emptyList(),
                evaluation = null,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            floatingHudView?.avoidBoardOverlap(norm, realScreenH)
            LiveStateRepository.update {
                it.copy(
                    isModalOccluded = false,
                    fen = pos.toFen(),
                    boardFen = pos.boardFen(),
                    orientation = vision.orientation,
                    whiteToMove = pos.whiteToMove,
                    fullmoveNumber = pos.fullmoveNumber,
                    lastMoveUci = gameTracker.lastMoveUci,
                    checkSquare = checkSq,
                    analysis = null,
                    statusMessage = statusMsg,
                    captureDiagnostics = latestCaptureDiagnostics,
                    learnedThemeCount = vision.learnedThemeCount,
                    boardNormRect = norm
                )
            }
            floatingHudView?.render(LiveStateRepository.current)
        }
    }

    private data class SmartPremove(
        val uci: String,
        val san: String,
        val reason: String
    )

    private fun runEngineForCurrentPosition() {
        // Settings changes and delayed callbacks must not restart analysis for a board
        // that is currently known to differ from the last trusted snapshot.
        if (staleBoardAnalysisInvalidated) return
        val pos = gameTracker.position
        val expectedFen = pos.toFen()
        val cfg = settingsStore.settings

        if (pos.isGameOver()) {
            engineReqGen.incrementAndGet()
            stockfish.stopCurrentSearch()
            val termEval = if (pos.isInCheck()) {
                EvalScore(EvalType.MATE, if (pos.whiteToMove) -1 else 1)
            } else {
                EvalScore(EvalType.CP, 0)
            }
            val snap = AnalysisSnapshot(
                fen = expectedFen,
                bestMove = null,
                bestSan = null,
                evaluation = termEval,
                depth = 0,
                suggestions = emptyList()
            )
            currentSuggestions = emptyList()
            stageArrowCaptureMask(null)
            mainHandler.post {
                if (gameTracker.position.toFen() != expectedFen) return@post
                boardOverlayView?.updateDisplay(
                    suggestions = emptyList(),
                    evaluation = termEval,
                    orientation = vision.orientation,
                    showArrows = cfg.showOverlayArrows,
                    showEvalBar = cfg.showOverlayEvalBar,
                    arrowOpacityPercent = cfg.arrowOpacityPercent
                )
                LiveStateRepository.update {
                    it.copy(
                        analysis = snap,
                        statusMessage = if (pos.isCheckmate()) {
                            "Checkmate · Waiting for a new game…"
                        } else {
                            "Draw · Waiting for a new game…"
                        }
                    )
                }
                floatingHudView?.render(LiveStateRepository.current)
            }
            return
        }

        val myGen = engineReqGen.incrementAndGet()
        val engineStartedNs = System.nanoTime()
        var firstEngineUpdateLogged = false
        val playerIsWhite = when (cfg.playerSide) {
            "white" -> true
            "black" -> false
            else -> vision.orientation == "white"
        }
        val isPlayerTurn = pos.whiteToMove == playerIsWhite

        val openingKey = if (pos.whiteToMove) cfg.whiteOpeningKey else cfg.blackOpeningKey
        val movetime = when (cfg.thinkingLevel) {
            "fast" -> if (isPlayerTurn) 200 else 100
            "maximum" -> 30_000
            "ultra" -> 120_000
            else -> if (isPlayerTurn) cfg.movetimeMs else min(cfg.movetimeMs, 140)
        }
        val multipv = when {
            cfg.thinkingLevel == "maximum" || cfg.thinkingLevel == "ultra" -> 1
            !isPlayerTurn -> 1
            cfg.thinkingLevel == "fast" -> 1
            else -> cfg.moveCount
        }
        // Maximum deliberately bypasses the teaching-strength cap; Fast uses a lower resource profile.
        val targetElo = if (cfg.thinkingLevel == "maximum" || cfg.thinkingLevel == "ultra") null else cfg.elo

        // Maximum and Ultra run an unbounded live search for either side to move. On the
        // opponent's turn, live updates refresh evaluation/depth while retaining only a
        // separately validated premove (never painting the opponent's move as ours).
        val continuousSearch = cfg.thinkingLevel == "maximum" || cfg.thinkingLevel == "ultra"
        val waitingPremove = if (continuousSearch && !isPlayerTurn) {
            computeSmartPremove(pos, myGen, expectedFen)
        } else null

        fun publishAnalysis(rawSnap: AnalysisSnapshot, finalResult: Boolean) {
            if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) return
            val engineElapsedMs = (System.nanoTime() - engineStartedNs) / 1_000_000L
            if (!firstEngineUpdateLogged) {
                firstEngineUpdateLogged = true
                Log.i("DuckChessLive", "Stockfish first update: generation=$myGen elapsedMs=$engineElapsedMs depth=${rawSnap.depth}")
            }
            if (finalResult) {
                Log.i("DuckChessLive", "Stockfish result: generation=$myGen elapsedMs=$engineElapsedMs depth=${rawSnap.depth}")
            }

            if (!isPlayerTurn && !finalResult) {
                val predictedOpponentMove = rawSnap.bestSan ?: rawSnap.bestMove
                val premoveList = waitingPremove?.let {
                    listOf(MoveSuggestion(
                        move = it.uci,
                        san = it.san,
                        category = MoveCategory.PREMOVE,
                        reason = it.reason
                    ))
                } ?: emptyList()
                val liveSnap = rawSnap.copy(
                    bestMove = waitingPremove?.uci ?: "Waiting for opponent",
                    bestSan = waitingPremove?.san ?: "Waiting for opponent",
                    suggestions = premoveList,
                    isPremove = waitingPremove != null
                )
                currentSuggestions = liveSnap.suggestions
                stageArrowCaptureMask(GeometricArrowMask.buildMask(
                    DuckVisionEngine.BOARD_SIZE,
                    vision.orientation,
                    liveSnap.suggestions,
                    cfg.showOverlayArrows
                ))
                val overlayQueuedAtNs = System.nanoTime()
                val overlayRevision = overlayRevisionSequence.incrementAndGet()
                mainHandler.post {
                    if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) return@post
                    if (overlayRevision <= lastRenderedOverlayRevision) return@post
                    val rustAccepted = RustChessCore.acceptOverlayRevision(
                        myGen, overlayRevision, expectedFen, vision.orientation == "black"
                    )
                    if (!rustAccepted) {
                        // Native ledger rejection is diagnostic only after the Kotlin generation/FEN guards pass.
                        Log.w("DuckChessOverlay", "Rust revision ledger rejected guarded UI revision=$overlayRevision gen=$myGen; applying latest snapshot")
                    }
                    lastRenderedOverlayRevision = overlayRevision
                    boardOverlayView?.updateDisplay(
                        suggestions = liveSnap.suggestions,
                        evaluation = liveSnap.evaluation,
                        orientation = vision.orientation,
                        showArrows = cfg.showOverlayArrows,
                        showEvalBar = cfg.showOverlayEvalBar,
                        arrowOpacityPercent = cfg.arrowOpacityPercent
                    )
                    LiveStateRepository.update {
                        it.copy(
                            analysis = liveSnap,
                            engineStatus = stockfish.engineStatus,
                            statusMessage = buildString {
                                append("Opponent's turn · Live search · Depth ${liveSnap.depth}")
                                if (!predictedOpponentMove.isNullOrBlank()) {
                                    append(" · Prediction: ${predictedOpponentMove}")
                                }
                            }
                        )
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                    Log.d("DuckChessLive", "Arrow overlay applied: generation=$myGen elapsedMs=${(System.nanoTime() - overlayQueuedAtNs) / 1_000_000L}")
                }
                return
            }

            val finalSnap: AnalysisSnapshot = if (isPlayerTurn) {
                val withOpening = if (openingKey.isNotEmpty()) {
                    OpeningBook.applyOpeningPreference(pos, rawSnap.suggestions, openingKey)
                } else {
                    rawSnap.suggestions
                }
                val clipped = withOpening.take(cfg.moveCount)
                rawSnap.copy(
                    bestMove = clipped.firstOrNull()?.move ?: rawSnap.bestMove,
                    bestSan = clipped.firstOrNull()?.san ?: rawSnap.bestSan,
                    suggestions = clipped
                )
            } else {
                val premove = waitingPremove ?: computeSmartPremove(pos, myGen, expectedFen)
                if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) return
                val premoveList = if (premove != null) {
                    listOf(MoveSuggestion(
                        move = premove.uci,
                        san = premove.san,
                        category = MoveCategory.PREMOVE,
                        reason = premove.reason
                    ))
                } else emptyList()
                rawSnap.copy(
                    bestMove = premove?.uci ?: "Waiting for opponent",
                    bestSan = premove?.san ?: "Waiting for opponent",
                    suggestions = premoveList,
                    isPremove = premove != null
                )
            }

            currentSuggestions = finalSnap.suggestions
            if (isPlayerTurn) scheduleAutoPlay(expectedFen, finalSnap.suggestions.firstOrNull()?.move, vision.orientation)
            else cancelAutoPlay(false)
            stageArrowCaptureMask(GeometricArrowMask.buildMask(
                DuckVisionEngine.BOARD_SIZE,
                vision.orientation,
                finalSnap.suggestions,
                cfg.showOverlayArrows
            ))

            val overlayQueuedAtNs = System.nanoTime()
                val overlayRevision = overlayRevisionSequence.incrementAndGet()
            mainHandler.post {
                if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) return@post
                if (overlayRevision <= lastRenderedOverlayRevision) return@post
                val rustAccepted = RustChessCore.acceptOverlayRevision(
                    myGen, overlayRevision, expectedFen, vision.orientation == "black"
                )
                if (!rustAccepted) {
                    // Native ledger rejection is diagnostic only after the Kotlin generation/FEN guards pass.
                    Log.w("DuckChessOverlay", "Rust revision ledger rejected guarded UI revision=$overlayRevision gen=$myGen; applying latest snapshot")
                }
                lastRenderedOverlayRevision = overlayRevision
                boardOverlayView?.updateDisplay(
                    suggestions = finalSnap.suggestions,
                    evaluation = finalSnap.evaluation,
                    orientation = vision.orientation,
                    showArrows = cfg.showOverlayArrows,
                    showEvalBar = cfg.showOverlayEvalBar,
                    arrowOpacityPercent = cfg.arrowOpacityPercent
                )
                LiveStateRepository.update {
                    val topSuggestion = finalSnap.suggestions.firstOrNull()
                    val topReason = topSuggestion?.reason.orEmpty()
                    val promoVi = topSuggestion?.promotionVietnameseLabel()
                    val baseMoveTxt = finalSnap.bestSan ?: finalSnap.bestMove ?: "-"
                    val moveTxt = if (promoVi != null) "$baseMoveTxt ($promoVi)" else baseMoveTxt
                    it.copy(
                        analysis = finalSnap,
                        engineStatus = stockfish.engineStatus,
                        statusMessage = if (isPlayerTurn) {
                            when {
                                topReason.contains("Alien Gambit") -> "$topReason: $moveTxt"
                                topReason == "In opening book" -> "Opening book: $moveTxt"
                                continuousSearch -> "Live search · Depth ${finalSnap.depth} · $moveTxt"
                                else -> "Suggestion: $moveTxt"
                            }
                        } else if (continuousSearch) {
                            val predicted = rawSnap.bestSan ?: rawSnap.bestMove
                            "Opponent's turn · Live search · Depth ${finalSnap.depth}" +
                                (if (!predicted.isNullOrBlank()) " · Prediction: ${predicted}" else "") +
                                (if (finalSnap.isPremove) " · Premove ${finalSnap.bestSan}" else "")
                        } else if (finalSnap.isPremove) {
                            topReason.ifEmpty { "Premove ready" }
                        } else {
                            "Opponent's turn · Monitoring"
                        }
                    )
                }
                floatingHudView?.render(LiveStateRepository.current)
                    Log.d("DuckChessLive", "Arrow overlay applied: generation=$myGen elapsedMs=${(System.nanoTime() - overlayQueuedAtNs) / 1_000_000L}")
            }
        }

        stockfish.analyzeAsync(
            pos = pos,
            movetimeMs = movetime,
            multipv = multipv,
            elo = targetElo,
            continuous = continuousSearch,
            onUpdate = { liveSnap -> publishAnalysis(liveSnap, finalResult = false) },
            onResult = { finalSnap -> publishAnalysis(finalSnap, finalResult = true) }
        )
    }

    private fun cancelAutoPlay(clearDispatched: Boolean) {
        autoPlayRunnable?.let { captureHandler?.removeCallbacks(it) }
        autoPlayRunnable = null
        pendingAutoPlaySignature = null
        if (clearDispatched) dispatchedAutoPlaySignature = null
    }

    private fun scheduleAutoPlay(expectedFen: String, move: String?, orientation: String) {
        val sourcePosition = gameTracker.position
        val moveObject = move?.let { sourcePosition.parseUciMove(it) }
        val expectedAfterFen = moveObject?.let { sourcePosition.applyMove(it).toFen() }
        if (!settingsStore.settings.autoPlayEnabled || move.isNullOrBlank() || move.length != 4 ||
            !DuckChessAccessibilityService.isConnected()) {
            cancelAutoPlay(false); return
        }
        val signature = "$expectedFen|$move"
        if (pendingAutoPlaySignature == signature ||
            dispatchedAutoPlaySignature?.startsWith("$expectedFen|") == true) return
        cancelAutoPlay(false)
        pendingAutoPlaySignature = signature
        val expectedGeneration = engineReqGen.get()
        val task = Runnable {
            if (pendingAutoPlaySignature != signature || engineReqGen.get() != expectedGeneration) return@Runnable
            pendingAutoPlaySignature = null
            val norm = detectedNormRect
            val trusted = serviceAlive && settingsStore.settings.autoPlayEnabled &&
                hasValidBoardSync && !pendingSync && !modalOccludedActive &&
                !needsFollowUpCheck && !missedVisualChangeLatched && !unclearProtectionActive &&
                !arrowsTemporarilySuppressed && gameTracker.position.toFen() == expectedFen &&
                currentSuggestions.firstOrNull()?.move == move && norm != null && vision.orientation == orientation
            if (!trusted || norm == null || expectedAfterFen == null) return@Runnable
            dispatchedAutoPlaySignature = signature
            val accepted = DuckChessAccessibilityService.dispatchMove(
                move, norm, orientation, realScreenW, realScreenH,
                expectedGeneration, { engineReqGen.get() }
            ) { ok, detail ->
                if (ok) {
                    armAutoPlayVisualVerification(expectedAfterFen)
                } else if (dispatchedAutoPlaySignature == signature) {
                    dispatchedAutoPlaySignature = null
                }
                LiveStateRepository.update { it.copy(statusMessage = if (ok) "Auto Play · $move tapped · Vision verifying" else "Auto Play stopped · $detail") }
                mainHandler.post { floatingHudView?.render(LiveStateRepository.current) }
            }
            if (!accepted) {
                dispatchedAutoPlaySignature = null
                LiveStateRepository.update { it.copy(statusMessage = "Auto Play unavailable · enable DuckChess+ Accessibility") }
                mainHandler.post { floatingHudView?.render(LiveStateRepository.current) }
            }
        }
        autoPlayRunnable = task
        val handler = captureHandler
        if (handler == null || !handler.postDelayed(task, 5_000L)) {
            autoPlayRunnable = null; pendingAutoPlaySignature = null
        }
    }

    private fun computeSmartPremove(
        pos: ChessPosition,
        reqGen: Long,
        expectedFen: String
    ): SmartPremove? {
        if (reqGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
            return null
        }
        val replies = pos.legalMoves()
        if (replies.isEmpty()) return null
        if (replies.size == 1) {
            // Do not launch an out-of-band Stockfish search for an optional premove.
            // The live analysis worker owns UCI I/O; keep this path non-blocking.
            return null
        }
        val mating = MoveQualityClassifier.findMatingPremove(pos) ?: return null
        if (reqGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
            return null
        }
        val sampleAfter = pos.applyMove(replies[0])
        val mv = sampleAfter.parseUciMove(mating.first)
        val san = if (mv != null) sampleAfter.toSan(mv) else mating.first
        return SmartPremove(
            uci = mating.first,
            san = san,
            reason = mating.second
        )
    }

    private fun extractFullFrameThumb48(bmp: Bitmap): IntArray? {
        if (bmp.width < 32 || bmp.height < 32) return null
        val thumbSize = 48
        val small = IntArray(thumbSize * thumbSize)
        val stepX = bmp.width.toFloat() / thumbSize
        val stepY = bmp.height.toFloat() / thumbSize
        for (y in 0 until thumbSize) {
            val py = ((y + 0.5f) * stepY).toInt().coerceIn(0, bmp.height - 1)
            for (x in 0 until thumbSize) {
                val px = ((x + 0.5f) * stepX).toInt().coerceIn(0, bmp.width - 1)
                small[y * thumbSize + x] = bmp.getPixel(px, py)
            }
        }
        return small
    }

    private fun extractBoardThumb48(bmp: Bitmap, overrideNorm: NormalizedRect? = null): IntArray? {
        val norm = overrideNorm ?: detectedNormRect ?: return null
        val thumbSize = 48
        val rect = Rect(
            (norm.left * bmp.width).roundToInt().coerceIn(0, bmp.width - 1),
            (norm.top * bmp.height).roundToInt().coerceIn(0, bmp.height - 1),
            (norm.right * bmp.width).roundToInt().coerceIn(1, bmp.width),
            (norm.bottom * bmp.height).roundToInt().coerceIn(1, bmp.height)
        )
        if (rect.width() < 32 || rect.height() < 32) return null
        val small = IntArray(thumbSize * thumbSize)
        val stepX = rect.width().toFloat() / thumbSize
        val stepY = rect.height().toFloat() / thumbSize
        for (y in 0 until thumbSize) {
            val py = (rect.top + (y + 0.5f) * stepY).toInt().coerceIn(0, bmp.height - 1)
            for (x in 0 until thumbSize) {
                val px = (rect.left + (x + 0.5f) * stepX).toInt().coerceIn(0, bmp.width - 1)
                small[y * thumbSize + x] = bmp.getPixel(px, py)
            }
        }
        return small
    }

    /**
     * Maximum per-square mean channel difference (0..255) across all 64 squares of two 48x48 thumbnails.
     * Detects even a single small pawn move immediately while remaining immune to global averaging dilution.
     */
    private fun maxSquareDiff48(
        a: IntArray,
        b: IntArray,
        overlayExclusionMask: BooleanArray? = null,
        baselineOverlayExclusionMask: BooleanArray? = null
    ): Float {
        var maxSq = 0f
        val boardSize = DuckVisionEngine.BOARD_SIZE
        val mask = overlayExclusionMask?.takeIf { it.size == boardSize * boardSize }
        val baselineMask = baselineOverlayExclusionMask?.takeIf { it.size == boardSize * boardSize }
        for (sr in 0 until 8) {
            val yBase = sr * 6
            for (sc in 0 until 8) {
                val xBase = sc * 6
                var sqSum = 0
                var sampleCount = 0
                for (dy in 1..4) {
                    val thumbY = yBase + dy
                    val rowOff = thumbY * 48 + xBase
                    for (dx in 1..4) {
                        val thumbX = xBase + dx
                        if (mask != null || baselineMask != null) {
                            val maskX = (((thumbX + 0.5f) * boardSize) / 48f).toInt()
                                .coerceIn(0, boardSize - 1)
                            val maskY = (((thumbY + 0.5f) * boardSize) / 48f).toInt()
                                .coerceIn(0, boardSize - 1)
                            val maskIndex = maskY * boardSize + maskX
                            if (LiveOverlayMaskPolicy.excludesPixel(maskIndex, mask, baselineMask)) continue
                        }
                        val c1 = a[rowOff + dx]
                        val c2 = b[rowOff + dx]
                        sqSum += abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF)) +
                            abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF)) +
                            abs((c1 and 0xFF) - (c2 and 0xFF))
                        sampleCount++
                    }
                }
                if (sampleCount == 0) continue
                val sqMean = sqSum / (sampleCount * 3f)
                if (sqMean > maxSq) maxSq = sqMean
            }
        }
        return maxSq
    }

    private fun imageToBitmap(image: Image): Bitmap? {
        val startedNs = System.nanoTime()
        val planes = image.planes
        if (planes.isEmpty()) return null
        val plane = planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        val layout = CapturePlaneLayoutResolver.resolve(width, height, pixelStride, rowStride) ?: return null
        val paddedWidth = layout.paddedWidth
        if (buffer.limit() < layout.requiredBytes) return null

        var scratch = captureScratchBitmap
        var target = captureTargetBitmap
        val dimensionsChanged = scratch == null || scratch.isRecycled ||
            scratch.width != paddedWidth || scratch.height != height ||
            target == null || target.isRecycled || target.width != width || target.height != height
        if (dimensionsChanged) {
            releaseLatestFrameBitmap()
            scratch = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            target = if (paddedWidth == width) {
                scratch
            } else {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            }
            captureScratchBitmap = scratch
            captureTargetBitmap = target
            captureCopyCanvas = if (target === scratch) null else Canvas(target)
        }

        val reusableScratch = scratch ?: return null
        val reusableTarget = target ?: return null
        buffer.rewind()
        reusableScratch.copyPixelsFromBuffer(buffer)
        if (reusableTarget !== reusableScratch) {
            captureSourceRect.set(0, 0, width, height)
            captureDestinationRect.set(0, 0, width, height)
            captureCopyCanvas?.drawBitmap(
                reusableScratch,
                captureSourceRect,
                captureDestinationRect,
                null
            ) ?: return null
        }
        latestFrameCopyElapsedMs = (System.nanoTime() - startedNs) / 1_000_000L
        return reusableTarget
    }

    private fun stopCaptureOnly() {
        stopBackgroundVerificationThread()
        val proj = mediaProjection
        mediaProjection = null
        val cb = projectionCallback
        projectionCallback = null
        val vd = virtualDisplay
        virtualDisplay = null
        val reader = imageReader
        imageReader = null
        val thread = captureThread
        captureThread = null
        val handler = captureHandler
        captureHandler = null
        frameSignalPending.set(false)
        try {
            reader?.setOnImageAvailableListener(null, null)
        } catch (_: Exception) {
        }

        if (proj != null && cb != null) {
            try {
                proj.unregisterCallback(cb)
            } catch (_: Exception) {
            }
        }
        handler?.removeCallbacksAndMessages(null)
        try {
            vd?.release()
        } catch (_: Exception) {
        }
        try {
            proj?.stop()
        } catch (_: Exception) {
        }

        // Close ImageReader and scrub/recycle capture memory on captureHandler BEFORE quitSafely()
        // so JNI surfaces/bitmaps are never torn down concurrently across threads.
        if (thread != null && thread.isAlive && handler != null) {
            if (Looper.myLooper() == thread.looper) {
                handler.removeCallbacksAndMessages(null)
                try {
                    reader?.acquireLatestImage()?.close()
                } catch (_: Throwable) {
                }
                try {
                    reader?.close()
                } catch (_: Exception) {
                }
                scrubCaptureMemory(releaseArrays = true)
                thread.quitSafely()
            } else {
                handler.removeCallbacksAndMessages(null)
                val latch = CountDownLatch(1)
                val posted = handler.post {
                    try {
                        reader?.acquireLatestImage()?.close()
                    } catch (_: Throwable) {
                    }
                    try {
                        reader?.close()
                    } catch (_: Exception) {
                    }
                    scrubCaptureMemory(releaseArrays = true)
                    thread.quitSafely()
                    latch.countDown()
                }
                if (posted) {
                    try {
                        if (!latch.await(200L, TimeUnit.MILLISECONDS)) {
                            scrubCaptureMemory(releaseArrays = true)
                        }
                    } catch (_: InterruptedException) {
                        scrubCaptureMemory(releaseArrays = true)
                    }
                } else {
                    try {
                        reader?.acquireLatestImage()?.close()
                    } catch (_: Throwable) {
                    }
                    try {
                        reader?.close()
                    } catch (_: Exception) {
                    }
                    scrubCaptureMemory(releaseArrays = true)
                    thread.quitSafely()
                }
            }
        } else {
            try {
                reader?.acquireLatestImage()?.close()
            } catch (_: Throwable) {
            }
            try {
                reader?.close()
            } catch (_: Exception) {
            }
            scrubCaptureMemory(releaseArrays = true)
            thread?.quitSafely()
        }
    }

    private fun stopFullService(statusMessage: String = "Live monitoring stopped") {
        serviceAlive = false
        engineReqGen.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        stopCaptureOnly()
        scrubCaptureMemory(releaseArrays = true)
        val wm = windowManager
        if (wm != null) {
            boardOverlayView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            floatingHudView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        }
        boardOverlayView = null
        floatingHudView = null
        LiveStateRepository.update {
            it.copy(
                serviceRunning = false,
                hasProjection = false,
                isProtectedBlackFrame = false,
                isModalOccluded = false,
                statusMessage = statusMessage
            )
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        captureHandler?.removeCallbacks(captureSurfaceRecoveryRunnable)
        captureSurfaceRecoveryScheduled = false
        cancelAutoPlay(true)
        clearAutoPlayVisualVerification()
        serviceAlive = false
        stopBackgroundVerificationThread()
        AccessibilityWindowSignals.onWindowChange = null
        captureHandler?.removeCallbacks(releaseIdleStockfishRunnable)
        clearBoardPresenceGate()
        instance = null
        engineReqGen.incrementAndGet()
        LiveStateRepository.onMainActivityVisibilityChanged = null
        LiveStateRepository.removeThemeClearListener(themeClearListener)
        if (screenReceiverRegistered) {
            screenReceiverRegistered = false
            try {
                unregisterReceiver(screenStateReceiver)
            } catch (_: Exception) {
            }
        }
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        mainHandler.removeCallbacksAndMessages(null)
        settingsStore.removeListener(this)
        stopCaptureOnly()
        scrubCaptureMemory(releaseArrays = true)
        stockfish.shutdown()
        if (::vision.isInitialized) vision.releaseMotionTracking()
        val wm = windowManager
        if (wm != null) {
            boardOverlayView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
            floatingHudView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        }
        boardOverlayView = null
        floatingHudView = null
        LiveStateRepository.update {
            it.copy(
                serviceRunning = false,
                hasProjection = false,
                isProtectedBlackFrame = false,
                isModalOccluded = false,
                statusMessage = "Live monitoring stopped"
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START_PROJECTION = "com.duckchess.live.START_PROJECTION"
        const val ACTION_SYNC_NOW = "com.duckchess.live.SYNC_NOW"
        const val ACTION_CLEAR_THEMES = "com.duckchess.live.CLEAR_THEMES"
        const val ACTION_STOP = "com.duckchess.live.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        @Volatile
        private var instance: LiveAnalyzerService? = null

        fun isRunning(): Boolean = instance != null
    }
}
