package com.duckchess.live.service

import android.app.Activity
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
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.duckchess.live.R
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.RustChessCore
import com.duckchess.live.config.SettingsListener
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveQualityFeedback
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import com.duckchess.live.overlay.BoardOverlayView
import com.duckchess.live.overlay.FloatingHudView
import com.duckchess.live.ui.InAppChessActivity
import com.duckchess.live.ui.LiveMainActivity
import com.duckchess.live.storage.ChessPlusStorage
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Android adapter only. Rust owns recognition, board state, transitions, recovery,
 * verification ordering, arrow state, engine generations and Auto Play validation.
 * This class owns Android lifecycle, MediaProjection, ImageReader, windows, UI and JNI IO.
 */
class LiveCaptureService : Service(), SettingsListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionId = System.nanoTime().coerceAtLeast(1L)
    private val frameSequence = AtomicLong(0L)
    private val processingFrame = AtomicBoolean(false)
    private val pipelineTeardownScheduled = AtomicBoolean(false)
    private val pendingCaptureLock = Any()
    private var pendingCapturePixels = IntArray(0)
    private var captureFillPixels = IntArray(0)
    private var workerCapturePixels = IntArray(0)
    private var pendingCaptureAvailable = false
    private var pendingCaptureWidth = 0
    private var pendingCaptureHeight = 0
    private var pendingCaptureSequence = 0L
    private var pendingCaptureTimestampMs = 0L
    private var pendingCaptureConvertUs = 0L
    private var pendingCaptureForceSync = false

    private lateinit var settingsStore: SettingsStore
    private lateinit var stockfish: StockfishUciEngine
    private var previousSettings: LiveSettings? = null
    @Volatile private var lastTelemetryGeneration = -1L
    @Volatile private var lastTelemetryElapsedMs = 0L

    @Volatile private var alive = false
    @Volatile private var syncPending = false
    @Volatile private var manualSyncPending = false
    @Volatile private var currentBoardGeneration = 0L
    @Volatile private var currentFen = ""
    @Volatile private var currentOrientation = "white"
    @Volatile private var currentBoardRect: NormalizedRect? = null
    @Volatile private var duckIdlerIdle = false
    @Volatile private var duckIdlerProbeIdle = false
    @Volatile private var lastDuckIdlerProbeAtMs = 0L
    @Volatile private var lastVisionCaptureConvertUs = 0L
    @Volatile private var lastVisionNativeRoundTripUs = 0L
    @Volatile private var lastVisionFrameGap = 0L
    @Volatile private var lastVisionFrameSequence = 0L
    @Volatile private var lastVisionDiagnostics = "not-yet-available"

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var analysisThread: HandlerThread? = null
    private var analysisHandler: Handler? = null
    private var engineDispatchThread: HandlerThread? = null
    private var engineDispatchHandler: Handler? = null
    private var windowManager: WindowManager? = null
    private var displayManager: DisplayManager? = null
    private var boardOverlayView: BoardOverlayView? = null
    private var floatingHudView: FloatingHudView? = null
    private var receiverRegistered = false

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDpi = 420
    private var captureWidth = 720
    private var captureHeight = 1280
    private var activeAutoPlaySignature: String? = null

    private data class PendingMoveQuality(
        val beforeFen: String,
        val move: String,
        val afterFen: String,
        val beforeEvaluation: com.duckchess.live.model.EvalScore,
        val brilliantHint: Boolean,
        val generation: Long,
        val createdAtElapsedMs: Long
    )

    @Volatile private var pendingMoveQuality: PendingMoveQuality? = null
    @Volatile private var submittedMoveQualityGeneration: Long = -1L
    private val moveQualityPollLock = Any()
    private var moveQualityPollRunnable: Runnable? = null

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> NativeLivePipeline.handleScreenOff(sessionId)
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    if (mediaProjection != null) triggerCleanSync(0L, false)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        alive = true
        NativeLivePipeline.reset(sessionId)
        settingsStore = SettingsStore.get(this)
        previousSettings = settingsStore.settings
        stockfish = StockfishUciEngine(this)
        stockfish.warmUpNativeAsync()
        analysisThread = HandlerThread("duckchess-rust-live-analysis").apply { start() }
        analysisHandler = Handler(analysisThread!!.looper)
        engineDispatchThread = HandlerThread("duckchess-engine-dispatch").apply { start() }
        engineDispatchHandler = Handler(engineDispatchThread!!.looper)
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager
        displayManager = getSystemService(DISPLAY_SERVICE) as? DisplayManager
        createOverlayWindows()

        ContextCompat.registerReceiver(
            this, screenStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
        settingsStore.addListener(this)
        LiveStateRepository.onMainActivityVisibilityChanged = { inApp ->
            mainHandler.post { updateOverlayVisibility(inApp) }
            if (!inApp && mediaProjection != null) triggerCleanSync(0L, false)
        }
        updateOverlayVisibility(LiveStateRepository.isMainActivityVisible)
        LiveStateRepository.update {
            it.copy(
                serviceRunning = true,
                hasProjection = false,
                isModalOccluded = false,
                statusMessage = "Waiting for screen-capture permission…",
                captureDiagnostics = NativeLivePipeline.diagnostics(sessionId),
                moveQualityFeedback = null
            )
        }
        mainHandler.post {
            boardOverlayView?.setMoveQualityFeedback(
                null, settingsStore.settings.showMoveQualityFeedback
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captureHandler?.post { resizeCaptureSurface() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The in-app workspace renders its own local HUD. Never allow the external
        // MediaProjection overlay service to start over DuckChess+'s own chessboard.
        if (LiveStateRepository.current.inAppModeActive &&
            intent?.action == ACTION_START_PROJECTION
        ) {
            if (alive) stopFullService("In-app chessboard active · external overlay blocked")
            else stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopFullService("Live monitoring stopped")
                return START_NOT_STICKY
            }
            ACTION_SYNC_NOW -> {
                if (mediaProjection == null) ProjectionRequestActivity.launch(this)
                else triggerCleanSync(0L, true)
                return START_NOT_STICKY
            }
            ACTION_CLEAR_THEMES -> {
                SettingsStore.clearLearnedThemesOnDisk(this)
                return START_NOT_STICKY
            }
            ACTION_START_PROJECTION -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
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
        val old = previousSettings
        previousSettings = settings
        if (!settings.autoPlayEnabled) {
            activeAutoPlaySignature = null
            NativeLivePipeline.cancelAutoPlay(sessionId)
        }
        mainHandler.post {
            val snapshot = LiveStateRepository.current
            val analysis = snapshot.analysis
            val suggestions = analysis?.suggestions.orEmpty()
            val moves = suggestions.map { it.move }.toTypedArray()
            val categories = arrowMaskCategories(suggestions)
            val maskOnlyMove = snapshot.moveQualityFeedback?.move
                ?.takeIf { settings.showMoveQualityFeedback }
            val coordinates = if (currentBoardGeneration > 0L && snapshot.fen.isNotBlank()) {
                NativeLivePipeline.arrowCoordinates(
                    sessionId, currentBoardGeneration, snapshot.fen, currentOrientation == "black",
                    moves, categories, maskOnlyMove,
                    replaceEmpty = moves.isEmpty() && maskOnlyMove == null
                )
            } else null
            boardOverlayView?.updateDisplay(
                suggestions = suggestions,
                evaluation = analysis?.evaluation,
                orientation = currentOrientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent,
                nativeCoordinates = coordinates
            )
            boardOverlayView?.setMoveQualityFeedback(
                snapshot.moveQualityFeedback, settings.showMoveQualityFeedback
            )
            floatingHudView?.render(snapshot)
        }
        if (settings.requiresEngineReanalysis(old)) {
            captureHandler?.post {
                if (!duckIdlerIdle && currentFen.isNotBlank() && currentBoardGeneration > 0L) {
                    NativeLivePipeline.invalidateEngine(sessionId)
                    stockfish.stopCurrentSearch()
                    runEngineForCurrentPosition(currentFen, currentBoardGeneration)
                }
            }
        }
    }

    private fun startAsForeground() {
        val channelId = "duckchess_live_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(channelId, "DuckChess+ Live", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pending = PendingIntent.getActivity(
            this, 0, Intent(this, LiveMainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("DuckChess+ is monitoring live")
            .setContentText("Tap ↻ on the floating overlay to sync the chessboard")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pending)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(101, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(101, notification)
        }
    }

    private fun createOverlayWindows() {
        if (!Settings.canDrawOverlays(this)) {
            alive = false
            stopSelf()
            return
        }
        val wm = windowManager ?: return
        refreshScreenMetrics()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val arrows = BoardOverlayView(this).apply {
            useLocalContainerBounds = false
            setScreenMetrics(screenWidth, screenHeight)
            onViewportChanged = { _, _ -> captureHandler?.post { resizeCaptureSurface() } }
        }
        val arrowsParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val input = getSystemService(Context.INPUT_SERVICE) as? android.hardware.input.InputManager
                alpha = ((input?.maximumObscuringOpacityForTouch ?: 0.8f) * 0.95f).coerceIn(0.35f, 0.78f)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(arrows, arrowsParams)
        boardOverlayView = arrows

        val hudParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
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
            this, wm, hudParams, settingsStore,
            object : FloatingHudView.Callbacks {
                override fun onSyncClicked() {
                    if (mediaProjection == null) ProjectionRequestActivity.launch(this@LiveCaptureService)
                    else triggerCleanSync(0L, true)
                }
                override fun onStopClicked() = stopFullService("Live monitoring stopped")
                override fun onOpenInAppWebClicked() {
                    InAppChessActivity.launch(this@LiveCaptureService, fromService = true)
                    mainHandler.postDelayed({ stopFullService("Opened in-app chess") }, 150L)
                }
                override fun onHudDragStateChanged(dragging: Boolean) = Unit
            }
        )
        wm.addView(hud, hudParams)
        floatingHudView = hud
    }

    private fun updateOverlayVisibility(inApp: Boolean) {
        // DuckChess+'s native board has its own Rust/Stockfish pipeline. The external
        // MediaProjection service must not capture or analyze that board in parallel.
        if (LiveStateRepository.current.inAppModeActive) {
            stopFullService("DuckChess+ in-app board active · external overlay analysis disabled")
            return
        }
        boardOverlayView?.visibility = if (inApp) android.view.View.GONE else android.view.View.VISIBLE
        floatingHudView?.visibility = android.view.View.VISIBLE
        if (!inApp) {
            boardOverlayView?.postInvalidateOnAnimation()
            floatingHudView?.render(LiveStateRepository.current)
        }
    }

    private fun refreshScreenMetrics() {
        val metrics = DisplayMetrics()
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        if (display != null) {
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
        } else {
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.getRealMetrics(metrics)
        }
        screenWidth = max(360, metrics.widthPixels.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels)
        screenHeight = max(360, metrics.heightPixels.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels)
        screenDpi = max(160, metrics.densityDpi)
        boardOverlayView?.setScreenMetrics(screenWidth, screenHeight)
    }

    private fun configureCaptureSurface(projection: MediaProjection) {
        refreshScreenMetrics()
        captureWidth = min(900, max(640, (screenWidth * 2) / 3))
        captureHeight = ((captureWidth.toFloat() * screenHeight) / screenWidth).roundToInt().coerceAtLeast(360)
        val oldReader = imageReader
        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 3)
        imageReader = reader
        reader.setOnImageAvailableListener({ source ->
            processLatestImage(source)
        }, captureHandler)

        val density = max(160, (screenDpi * captureWidth) / screenWidth)
        if (virtualDisplay == null) {
            virtualDisplay = projection.createVirtualDisplay(
                "duckchess_live_display", captureWidth, captureHeight, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, captureHandler
            )
        } else {
            try {
                virtualDisplay?.resize(captureWidth, captureHeight, density)
                virtualDisplay?.setSurface(reader.surface)
            } catch (error: Throwable) {
                Log.e(TAG, "Virtual display resize failed", error)
            }
        }
        try { oldReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) { }
        try { oldReader?.close() } catch (_: Throwable) { }
    }

    private fun startScreenCapture(resultCode: Int, resultData: Intent) {
        stopCaptureOnly()
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager ?: return
        val projection = try {
            manager.getMediaProjection(resultCode, resultData)
        } catch (_: SecurityException) {
            publishStatus("Screen-capture permission expired — tap ↻ to grant it again")
            null
        } ?: return
        mediaProjection = projection

        val thread = HandlerThread("duckchess-rust-live-capture").apply { start() }
        captureThread = thread
        captureHandler = Handler(thread.looper)
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (mediaProjection !== projection) return
                mediaProjection = null
                projectionCallback = null
                releaseProjectionResources()
                if (alive) mainHandler.post {
                    stopFullService("Screen-capture session ended · restart monitoring to continue")
                }
            }
        }
        projectionCallback = callback
        projection.registerCallback(callback, captureHandler)
        configureCaptureSurface(projection)

        syncPending = true
        manualSyncPending = false
        NativeLivePipeline.forceSync(sessionId, false)
        LiveStateRepository.update {
            it.copy(
                hasProjection = true,
                isModalOccluded = false,
                statusMessage = if (LiveStateRepository.isMainActivityVisible) {
                    "Monitoring started — open a chess app to begin"
                } else "Finding and syncing the chessboard…"
            )
        }
        mainHandler.post { floatingHudView?.render(LiveStateRepository.current) }
    }

    private fun resizeCaptureSurface() {
        val projection = mediaProjection ?: return
        configureCaptureSurface(projection)
        triggerCleanSync(0L, false)
    }

    private fun handleDuckIdlerMode(mode: String, boardDetected: Boolean = true) {
        val transition = NativeLivePipeline.duckIdlerTransition(duckIdlerIdle, mode, boardDetected) ?: return
        val idle = transition[0] == 1
        val enteringIdle = transition[1] == 1
        val checkmateIdle = transition[2] == 1
        duckIdlerProbeIdle = idle
        if (idle) {
            duckIdlerIdle = true
            if (enteringIdle || !boardDetected) {
                syncPending = false
                manualSyncPending = false
            }
            if (!enteringIdle) {
                if (!boardDetected) {
                    currentBoardRect = null
                    LiveStateRepository.update { it.copy(boardNormRect = null) }
                    mainHandler.post { boardOverlayView?.setBoardNormRect(null) }
                } else if (checkmateIdle) {
                    LiveStateRepository.update { it.copy(statusMessage = "DuckIdler · checkmate · waiting for the next game") }
                }
                return
            }
            val status = if (checkmateIdle) {
                "DuckIdler · checkmate · waiting for the next game"
            } else {
                "DuckIdler · idle · board not detected"
            }
            if (!checkmateIdle) currentBoardRect = null
            activeAutoPlaySignature = null
            NativeLivePipeline.cancelAutoPlay(sessionId)
            NativeLivePipeline.invalidateEngine(sessionId)
            cancelMoveQualityPolling()
            pendingMoveQuality = null
            submittedMoveQualityGeneration = -1L
            if (::stockfish.isInitialized) stockfish.suspendForDuckIdler()
            if (currentFen.isNotBlank() && currentBoardGeneration > 0L) {
                NativeLivePipeline.arrowCoordinates(
                    sessionId, currentBoardGeneration, currentFen, currentOrientation == "black",
                    emptyArray(), IntArray(0), maskOnlyMove = null, replaceEmpty = true
                )
            }
            LiveStateRepository.update {
                it.copy(
                    analysis = null,
                    moveQualityFeedback = null,
                    engineStatus = if (::stockfish.isInitialized) stockfish.engineStatus else it.engineStatus,
                    statusMessage = status,
                    captureDiagnostics = status,
                    boardNormRect = if (checkmateIdle) it.boardNormRect else null
                )
            }
            mainHandler.post {
                if (!checkmateIdle) boardOverlayView?.setBoardNormRect(null)
                val settings = settingsStore.settings
                boardOverlayView?.updateDisplay(
                    suggestions = emptyList(),
                    evaluation = null,
                    orientation = currentOrientation,
                    showArrows = settings.showOverlayArrows,
                    showEvalBar = settings.showOverlayEvalBar,
                    arrowOpacityPercent = settings.arrowOpacityPercent,
                    nativeCoordinates = FloatArray(0)
                )
                boardOverlayView?.setMoveQualityFeedback(null, settings.showMoveQualityFeedback)
                floatingHudView?.render(LiveStateRepository.current)
            }
        } else {
            duckIdlerIdle = false
            lastDuckIdlerProbeAtMs = 0L
        }
    }

    private fun processLatestImage(reader: ImageReader) {
        try {
            if (!alive || reader !== imageReader) return
            // Recheck during an existing projection too: opening the in-app workspace
            // must stop external capture, not merely prevent a later start request.
            if (LiveStateRepository.current.inAppModeActive) {
                mainHandler.post {
                    if (alive && LiveStateRepository.current.inAppModeActive) {
                        stopFullService("In-app chessboard active · external overlay blocked")
                    }
                }
                return
            }
            if (duckIdlerProbeIdle && !syncPending && !manualSyncPending) {
                val now = SystemClock.elapsedRealtime()
                if (lastDuckIdlerProbeAtMs > 0L && now - lastDuckIdlerProbeAtMs < 120L) {
                    try { reader.acquireLatestImage()?.close() } catch (_: Throwable) { }
                    return
                }
                lastDuckIdlerProbeAtMs = now
            }
            val image = reader.acquireLatestImage() ?: return
            image.use {
                val captureStartedNs = SystemClock.elapsedRealtimeNanos()
                val pixels = imageToArgb(image) ?: return
                val captureConvertUs =
                    (SystemClock.elapsedRealtimeNanos() - captureStartedNs) / 1_000L
                val sequence = frameSequence.incrementAndGet()
                val timestampMs = System.nanoTime() / 1_000_000L
                val forceSync = syncPending || manualSyncPending
                val shouldStartWorker = synchronized(pendingCaptureLock) {
                    captureFillPixels = pendingCapturePixels
                    pendingCapturePixels = pixels
                    pendingCaptureWidth = image.width
                    pendingCaptureHeight = image.height
                    pendingCaptureSequence = sequence
                    pendingCaptureTimestampMs = timestampMs
                    pendingCaptureConvertUs = captureConvertUs
                    pendingCaptureForceSync = forceSync
                    pendingCaptureAvailable = true
                    processingFrame.compareAndSet(false, true)
                }
                if (shouldStartWorker) {
                    val posted = analysisHandler?.post { drainLatestCapturedFrames() } ?: false
                    if (!posted) processingFrame.set(false)
                }
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Live frame capture failed", error)
            publishCaptureDiagnostic("Capture error · " + error.javaClass.simpleName)
        }
    }

    /**
     * Single analysis consumer with a one-frame latest-value mailbox. Capture never waits
     * for JNI, Rust recognition, DuckFusion or engine work; obsolete pending frames are replaced.
     */
    private fun drainLatestCapturedFrames() {
        while (true) {
            val frame = synchronized(pendingCaptureLock) {
                if (!pendingCaptureAvailable) {
                    null
                } else {
                    val pixels = pendingCapturePixels
                    pendingCapturePixels = workerCapturePixels
                    workerCapturePixels = pixels
                    pendingCaptureAvailable = false
                    CapturedFrame(
                        pixels, pendingCaptureWidth, pendingCaptureHeight,
                        pendingCaptureSequence, pendingCaptureTimestampMs,
                        pendingCaptureConvertUs, pendingCaptureForceSync
                    )
                }
            }
            if (frame == null) {
                val restart = synchronized(pendingCaptureLock) {
                    processingFrame.set(false)
                    pendingCaptureAvailable && processingFrame.compareAndSet(false, true)
                }
                if (restart) continue
                return
            }
            try {
                if (alive) processCapturedFrame(frame)
            } catch (error: Throwable) {
                Log.e(TAG, "Live frame processing failed", error)
                publishCaptureDiagnostic("Capture error · " + error.javaClass.simpleName)
            } finally {
                frame.pixels.fill(0)
            }
        }
    }

    private data class CapturedFrame(
        val pixels: IntArray,
        val width: Int,
        val height: Int,
        val sequence: Long,
        val timestampMs: Long,
        val captureConvertUs: Long,
        val forceSync: Boolean
    )

    private fun processCapturedFrame(frame: CapturedFrame) {
        val previousSequence = lastVisionFrameSequence
        lastVisionFrameGap = if (previousSequence > 0L) {
            (frame.sequence - previousSequence - 1L).coerceAtLeast(0L)
        } else 0L
        lastVisionFrameSequence = frame.sequence
        lastVisionCaptureConvertUs = frame.captureConvertUs
        val nativeStartedNs = SystemClock.elapsedRealtimeNanos()
        val result = NativeLivePipeline.processFrame(
            sessionId, frame.pixels, frame.width, frame.height, frame.sequence,
            frame.timestampMs, frame.forceSync, settingsStore.settings.playerSide
        )
        val nativeRoundTripUs =
            (SystemClock.elapsedRealtimeNanos() - nativeStartedNs) / 1_000L
        lastVisionNativeRoundTripUs = nativeRoundTripUs
        lastVisionDiagnostics = result?.diagnostics?.take(600) ?: "native-result-unavailable"
        if (result == null) {
            publishCaptureDiagnostic("Native Rust frame processing failed")
        } else {
            handleDuckIdlerMode(
                result.duckIdlerMode,
                boardDetected = result.status != "DUCKIDLER_IDLE" && result.status != "NO_BOARD_TRANSIENT"
            )
            handleNativeFrameResult(
                result.copy(
                    diagnostics = "${result.diagnostics} captureConvertUs=${frame.captureConvertUs} nativeRoundTripUs=$nativeRoundTripUs"
                )
            )
            pollMoveQualityResult()
        }
    }

    /** Android owns Image/ByteBuffer access; Rust performs stride-aware ARGB packing. */
    private fun imageToArgb(image: Image): IntArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (width <= 0 || height <= 0 || pixelStride < 4 ||
            rowStride.toLong() < width.toLong() * pixelStride) return null
        val buffer = plane.buffer.duplicate()
        val byteCount = buffer.remaining()
        val rowBytesNeeded = (width - 1L) * pixelStride + 4L
        val required = (height - 1L) * rowStride + rowBytesNeeded
        val count = width.toLong() * height
        if (required > byteCount || count <= 0L || count > 16_000_000L) return null
        if (captureFillPixels.size != count.toInt()) captureFillPixels = IntArray(count.toInt())
        val output = captureFillPixels
        return output.takeIf {
            RustChessCore.packArgbInto(buffer, width, height, pixelStride, rowStride, it)
        }
    }

    private fun handleNativeFrameResult(result: NativeLiveFrameResult) {
        if (result.stale) return
        var boardAcceptedAtElapsedMs = 0L
        val rect = if (result.size > 0 && captureWidth > 0 && captureHeight > 0) {
            NormalizedRect(
                (result.left.toFloat() / captureWidth).coerceIn(0f, 1f),
                (result.top.toFloat() / captureHeight).coerceIn(0f, 1f),
                ((result.left + result.size).toFloat() / captureWidth).coerceIn(0f, 1f),
                ((result.top + result.size).toFloat() / captureHeight).coerceIn(0f, 1f)
            )
        } else currentBoardRect

        if (result.accepted && result.fen.isNotBlank()) {
            val previousSnapshot = LiveStateRepository.current
            val qualitySettings = settingsStore.settings
            val isDuckFusionCorrection = result.status == "ACCEPTED_DUCKFUSION_CORRECTION"
            val moveOwnership = NativeLivePipeline.classifyUserMoves(
                previousSnapshot.fen, result.moves, qualitySettings.playerSide,
                result.orientation, isDuckFusionCorrection
            )
            val playerIsWhite = moveOwnership?.playerIsWhite ?: when (qualitySettings.playerSide) {
                "white" -> true
                "black" -> false
                else -> result.orientation != "black"
            }
            // Rust is authoritative for move ownership; an unavailable classification
            // is treated as unknown rather than re-running chess-turn logic in Kotlin.
            val userMoveIndex = if (!result.boardChanged) -1 else moveOwnership?.userMoveIndex ?: -1
            val userMadeMove = userMoveIndex >= 0
            val analysisMatchesPosition = previousSnapshot.analysis?.fen == previousSnapshot.fen
            val hasEvaluation = previousSnapshot.analysis?.evaluation != null
            val pendingAfterMatches = pendingMoveQuality?.afterFen == previousSnapshot.fen
            val submittedGenerationMatches = submittedMoveQualityGeneration == pendingMoveQuality?.generation
            val qualityDecision = NativeLivePipeline.moveQualityTrackingDecision(
                userMoveIndex, result.moves.size, analysisMatchesPosition, hasEvaluation,
                result.boardChanged, isDuckFusionCorrection, result.status,
                pendingAfterMatches, submittedGenerationMatches
            )
            val shouldStartPendingQuality = qualityDecision?.shouldStart == true
            val newPendingQuality = if (shouldStartPendingQuality) {
                val playedMove = result.moves[0]
                val brilliant = previousSnapshot.analysis?.suggestions?.any {
                    it.move == playedMove && it.category == MoveCategory.BRILLIANT
                } == true
                PendingMoveQuality(
                    beforeFen = previousSnapshot.fen,
                    move = playedMove,
                    afterFen = result.fen,
                    beforeEvaluation = previousSnapshot.analysis!!.evaluation!!,
                    brilliantHint = brilliant,
                    generation = result.generation,
                    createdAtElapsedMs = SystemClock.elapsedRealtime()
                )
            } else null
            val preservesPendingGradeForOpponentReply = qualityDecision?.preservePending == true
            if (userMadeMove) {
                cancelMoveQualityPolling()
                pendingMoveQuality = newPendingQuality
                submittedMoveQualityGeneration = -1L
            } else if (!preservesPendingGradeForOpponentReply &&
                pendingMoveQuality?.afterFen != result.fen
            ) {
                // Only a single opponent reply preserves a pending grade; a new player
                // move, correction, or resync invalidates it.
                cancelMoveQualityPolling()
                pendingMoveQuality = null
                submittedMoveQualityGeneration = -1L
            }

            boardAcceptedAtElapsedMs = SystemClock.elapsedRealtime()
            ChessPlusStorage.recordEventDeferred(this, "position") {
                JSONObject()
                    .put("generation", result.generation)
                    .put("frame_sequence", result.frameSequence)
                    .put("status", result.status)
                    .put("board_changed", result.boardChanged)
                    .put("fen", result.fen)
                    .put("accepted_moves", JSONArray(result.moves))
                    .put("duckfusion_correction", isDuckFusionCorrection)
            }
            currentFen = result.fen
            currentBoardGeneration = result.generation
            currentOrientation = if (result.orientation == "black") "black" else "white"
            currentBoardRect = rect
            syncPending = false
            manualSyncPending = false
            if (result.engineInvalidated) {
                // The replacement analysis request stops the previous search itself.
                // Avoid sending a second stop before queuing the newest accepted position.
                activeAutoPlaySignature = null
            }
            val playerTurnAfterAccepted = result.whiteToMove == playerIsWhite

            // Queue Stockfish immediately after the accepted position and turn are
            // committed. Do this before arrow generation, HUD rendering and UI posts,
            // so a newly detected player turn is not delayed by presentation work.
            runEngineForCurrentPosition(
                result.fen, result.generation, boardAcceptedAtElapsedMs
            )

            val immediateStatus = NativeLivePipeline.acceptedPositionStatus(
                result.whiteToMove, playerIsWhite, qualitySettings.thinkingLevel
            ) ?: when {
                !playerTurnAfterAccepted &&
                    (qualitySettings.thinkingLevel == "maximum" || qualitySettings.thinkingLevel == "ultra") ->
                    "Opponent's turn · Live search"
                !playerTurnAfterAccepted -> "Opponent's turn · Monitoring"
                qualitySettings.thinkingLevel == "maximum" || qualitySettings.thinkingLevel == "ultra" ->
                    "Live search"
                else -> "Analyzing"
            }

            LiveStateRepository.update {
                it.copy(
                    hasProjection = true,
                    isProtectedBlackFrame = false,
                    isModalOccluded = false,
                    fen = result.fen,
                    boardFen = result.boardFen,
                    orientation = currentOrientation,
                    whiteToMove = result.whiteToMove,
                    fullmoveNumber = result.fullmoveNumber,
                    lastMoveUci = if (result.status == "ACCEPTED_DUCKFUSION_CORRECTION") {
                        null
                    } else {
                        result.moves.lastOrNull() ?: it.lastMoveUci
                    },
                    analysis = if (result.boardChanged) null else it.analysis,
                    moveQualityFeedback = if (userMadeMove) null else it.moveQualityFeedback,
                    statusMessage = if (result.boardChanged) immediateStatus else result.statusMessage,
                    captureDiagnostics = result.diagnostics,
                    boardNormRect = rect
                )
            }
            val retainedSuggestions = if (result.boardChanged) {
                emptyList()
            } else previousSnapshot.analysis?.suggestions.orEmpty()
            val retainedMoves = retainedSuggestions.map { it.move }.toTypedArray()
            val retainedCategories = arrowMaskCategories(retainedSuggestions)
            val feedbackForMask = if (userMadeMove) null else previousSnapshot.moveQualityFeedback?.move
                ?.takeIf { qualitySettings.showMoveQualityFeedback }
            NativeLivePipeline.arrowCoordinates(
                sessionId, result.generation, result.fen, currentOrientation == "black",
                retainedMoves, retainedCategories, feedbackForMask,
                replaceEmpty = retainedMoves.isEmpty() && feedbackForMask == null
            )

            mainHandler.post {
                boardOverlayView?.setBoardNormRect(rect)
                if (userMadeMove) {
                    boardOverlayView?.setMoveQualityFeedback(
                        null, settingsStore.settings.showMoveQualityFeedback
                    )
                } else {
                    boardOverlayView?.setMoveQualityFeedback(
                        previousSnapshot.moveQualityFeedback, settingsStore.settings.showMoveQualityFeedback
                    )
                }
                floatingHudView?.render(LiveStateRepository.current)
            }
            Log.i(
                TAG,
                "board_accepted generation=${result.generation} frame=${result.frameSequence} boardChanged=${result.boardChanged} playerTurn=${playerTurnAfterAccepted} diagnostics=${result.diagnostics}"
            )
        } else {
            if (rect != null) {
                currentBoardRect = rect
                mainHandler.post { boardOverlayView?.setBoardNormRect(rect) }
            }
            LiveStateRepository.update {
                it.copy(
                    statusMessage = result.statusMessage,
                    captureDiagnostics = result.diagnostics,
                    boardNormRect = rect ?: it.boardNormRect
                )
            }
        }

        if (result.requestNudge) mainHandler.post { boardOverlayView?.nudgeCompositorFlush() }
        // One sync at a time: another request would discard the scan that is already running.
        if (result.requestSync && !syncPending) {
            syncPending = true
            NativeLivePipeline.forceSync(sessionId, false)
        }
        mainHandler.post {
            if (boardAcceptedAtElapsedMs > 0L) {
                Log.i(
                    TAG,
                    "board_ui_render generation=${result.generation} acceptedToUiMs=${SystemClock.elapsedRealtime() - boardAcceptedAtElapsedMs}"
                )
            } else {
                floatingHudView?.render(LiveStateRepository.current)
            }
        }
    }

    private fun arrowMaskCategories(suggestions: List<MoveSuggestion>): IntArray =
        IntArray(suggestions.size) { index ->
            when (suggestions[index].category) {
                MoveCategory.BRILLIANT -> 0
                MoveCategory.PREMOVE -> 3
                else -> 1
            }
        }

    private fun scheduleMoveQualityPolling(delayMs: Long = 24L) {
        val poll = synchronized(moveQualityPollLock) {
            if (moveQualityPollRunnable != null) return
            Runnable {
                synchronized(moveQualityPollLock) { moveQualityPollRunnable = null }
                pollMoveQualityResult()
                val pending = pendingMoveQuality
                if (pending != null && submittedMoveQualityGeneration == pending.generation) {
                    scheduleMoveQualityPolling()
                }
            }.also { moveQualityPollRunnable = it }
        }
        mainHandler.postDelayed(poll, delayMs)
    }

    private fun cancelMoveQualityPolling() {
        val poll = synchronized(moveQualityPollLock) {
            moveQualityPollRunnable.also { moveQualityPollRunnable = null }
        }
        if (poll != null) mainHandler.removeCallbacks(poll)
    }

    private fun pollMoveQualityResult() {
        val pending = pendingMoveQuality ?: return
        // The grading key is the player's completed move, not necessarily the latest
        // board: one opponent reply is allowed while that result finishes in the worker.
        val feedback = NativeLivePipeline.pollPlayedMoveQuality(
            sessionId, pending.generation, pending.afterFen
        ) ?: return
        if (feedback.generation != pending.generation || feedback.move != pending.move ||
            pendingMoveQuality != pending) return

        Log.i(
            TAG,
            "move_quality_published generation=${pending.generation} totalMs=${SystemClock.elapsedRealtime() - pending.createdAtElapsedMs}"
        )
        cancelMoveQualityPolling()
        pendingMoveQuality = null
        submittedMoveQualityGeneration = -1L
        LiveStateRepository.update {
            it.copy(moveQualityFeedback = feedback)
        }

        val displayGeneration = currentBoardGeneration
        val displayFen = currentFen
        val latest = LiveStateRepository.current
        val suggestions = latest.analysis?.takeIf { it.fen == displayFen }?.suggestions.orEmpty()
        NativeLivePipeline.arrowCoordinates(
            sessionId,
            displayGeneration,
            displayFen,
            currentOrientation == "black",
            suggestions.map { it.move }.toTypedArray(),
            arrowMaskCategories(suggestions),
            feedback.move.takeIf { settingsStore.settings.showMoveQualityFeedback },
            replaceEmpty = suggestions.isEmpty() && !settingsStore.settings.showMoveQualityFeedback
        )
        mainHandler.post {
            if (currentBoardGeneration != displayGeneration || currentFen != displayFen ||
                LiveStateRepository.current.moveQualityFeedback != feedback) return@post
            val enabled = settingsStore.settings.showMoveQualityFeedback
            boardOverlayView?.setMoveQualityFeedback(feedback, enabled)
            floatingHudView?.render(LiveStateRepository.current)
        }
    }

    private fun runEngineForCurrentPosition(
        fen: String,
        boardGeneration: Long,
        boardAcceptedAtElapsedMs: Long = 0L
    ) {
        val handler = engineDispatchHandler ?: return
        if (!alive || duckIdlerIdle || currentBoardGeneration != boardGeneration ||
            currentFen != fen || fen.isBlank() || boardGeneration <= 0L) return
        handler.removeCallbacksAndMessages(null)
        // Prioritize the newest accepted board while keeping Rust scheduling/history
        // preparation off the vision consumer thread.
        handler.postAtFrontOfQueue {
            if (alive && !duckIdlerIdle && currentBoardGeneration == boardGeneration &&
                currentFen == fen) {
                dispatchEngineForCurrentPosition(fen, boardGeneration, boardAcceptedAtElapsedMs)
            }
        }
    }

    private fun dispatchEngineForCurrentPosition(
        fen: String,
        boardGeneration: Long,
        boardAcceptedAtElapsedMs: Long
    ) {
        if (!alive || duckIdlerIdle || fen.isBlank() || boardGeneration <= 0L) return
        val position = ChessPosition.fromFen(fen) ?: run {
            if (::stockfish.isInitialized) stockfish.stopCurrentSearch()
            Log.w(TAG, "engine_dispatch_rejected generation=${boardGeneration} reason=invalid_fen")
            return
        }
        val settings = settingsStore.settings
        val nativeScheduleStartedAtNs = SystemClock.elapsedRealtimeNanos()
        val dispatch = NativeLivePipeline.scheduleEngine(
            sessionId, boardGeneration, fen, settings.thinkingLevel, settings.playerSide,
            currentOrientation, settings.movetimeMs.toLong(), settings.moveCount, settings.elo ?: -1
        ) ?: run {
            if (::stockfish.isInitialized) stockfish.stopCurrentSearch()
            Log.w(TAG, "engine_dispatch_rejected generation=${boardGeneration} reason=native_schedule_unavailable")
            return
        }
        val nativeScheduleElapsedUs =
            (SystemClock.elapsedRealtimeNanos() - nativeScheduleStartedAtNs) / 1_000L
        Log.i(
            TAG,
            "engine_dispatch generation=${boardGeneration} acceptedToDispatchMs=${if (boardAcceptedAtElapsedMs > 0L) SystemClock.elapsedRealtime() - boardAcceptedAtElapsedMs else -1L} nativeScheduleUs=${nativeScheduleElapsedUs} sessionLockWaitUs=${dispatch.sessionLockWaitUs} historyPreparationUs=${dispatch.historyPreparationUs} playerTurn=${dispatch.isPlayerTurn} continuous=${dispatch.continuous}"
        )
        ChessPlusStorage.recordEventDeferred(this, "resource") {
            JSONObject()
                .put("request_generation", dispatch.requestGeneration)
                .put("board_generation", boardGeneration)
                .put("thinking_level", settings.thinkingLevel)
                .put("selected_engine_mode", settings.engineMode)
                .put("native_engine_version", settings.nativeEngineVersion)
                .put("requested_hash_cap_mb", dispatch.hashMb)
                .put("continuous", dispatch.continuous)
                .put("multipv", dispatch.multipv)
                .put("backend_selection", if (settings.engineMode == "full") "full" else "lite")
                .put("phase", "pre_dispatch")
                .put("device_and_applied_profile", stockfish.resourceTrackingSnapshot())
        }
        stockfish.analyzeAsync(
            pos = position,
            movetimeMs = dispatch.movetimeMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt(),
            multipv = dispatch.multipv,
            elo = dispatch.elo,
            hashMb = dispatch.hashMb,
            continuous = dispatch.continuous,
            positionCommand = dispatch.positionCommand,
            onUpdate = { snapshot ->
                publishEngineSnapshot(snapshot, dispatch.requestGeneration, dispatch.boardGeneration, dispatch.fen, false)
            },
            onResult = { snapshot ->
                try {
                    publishEngineSnapshot(snapshot, dispatch.requestGeneration, dispatch.boardGeneration, dispatch.fen, true)
                } finally {
                    NativeLivePipeline.completeEngineRequest(
                        sessionId, dispatch.requestGeneration, dispatch.boardGeneration, dispatch.fen
                    )
                }
            }
        )
        Log.i(TAG, "engine_request_queued generation=${dispatch.requestGeneration} boardGeneration=${boardGeneration}")
    }

    private fun publishEngineSnapshot(
        snapshot: AnalysisSnapshot,
        request: Long,
        generation: Long,
        fen: String,
        finalResult: Boolean
    ) {
        if (snapshot.fen != fen ||
            !NativeLivePipeline.acceptsEngineResult(sessionId, request, generation, fen)
        ) return
        val telemetryNow = SystemClock.elapsedRealtime()
        if (generation != lastTelemetryGeneration || finalResult ||
            telemetryNow - lastTelemetryElapsedMs >= 1_500L
        ) {
            lastTelemetryGeneration = generation
            lastTelemetryElapsedMs = telemetryNow
            val metrics = snapshot.telemetry
            val boardField = fen.substringBefore(' ')
            val pieceCount = boardField.count { it in 'A'..'Z' || it in 'a'..'z' }
            val pawnCount = boardField.count { it == 'P' || it == 'p' }
            ChessPlusStorage.recordEventDeferred(this, "search") {
                JSONObject()
                    .put("request_generation", request)
                    .put("board_generation", generation)
                    .put("fen", fen)
                    .put("final_result", finalResult)
                    .put("engine_status", stockfish.engineStatus)
                    .put("depth", snapshot.depth)
                    .put("seldepth", metrics?.selDepth ?: 0)
                    .put("nodes", metrics?.nodes ?: 0L)
                    .put("nodes_per_second", metrics?.nodesPerSecond ?: 0L)
                    .put("hashfull_permille", metrics?.hashFullPermille ?: 0)
                    .put("tablebase_hits", metrics?.tablebaseHits ?: 0L)
                    .put("elapsed_ms", metrics?.elapsedMs ?: 0L)
                    .put("piece_count", pieceCount)
                    .put("pawn_count", pawnCount)
                    .put("non_pawn_piece_count", pieceCount - pawnCount)
                    .put("capture_convert_us", lastVisionCaptureConvertUs)
                    .put("vision_native_round_trip_us", lastVisionNativeRoundTripUs)
                    .put("vision_frame_gap", lastVisionFrameGap)
                    .put("vision_diagnostics", lastVisionDiagnostics)
                    .put("phase", "search_sample")
                    .put("device_and_applied_profile", stockfish.resourceTrackingSnapshot())
            }
        }
        if (finalResult && snapshot.isCheckmate) {
            if (NativeLivePipeline.enterDuckIdlerCheckmate(sessionId, request, generation, fen)) {
                Log.i(TAG, "duck_idler_checkmate generation=$generation request=$request")
                handleDuckIdlerMode("CHECKMATE_IDLE")
            }
            return
        }
        if (duckIdlerIdle) return
        val settings = settingsStore.settings
        val repositorySnapshot = LiveStateRepository.current
        val previousSuggestions = repositorySnapshot.analysis
            ?.takeIf { it.fen == fen }?.suggestions.orEmpty()
        val pendingQuality = pendingMoveQuality?.takeIf {
            it.generation == generation && it.afterFen == fen
        }
        val publication = NativeLivePipeline.prepareEnginePublication(
            sessionId, request, generation, fen, settings.playerSide, currentOrientation,
            settings.thinkingLevel, settings.moveCount, snapshot.depth, finalResult,
            snapshot.suggestions.map { it.move }.toTypedArray(),
            previousSuggestions.map { it.move }.toTypedArray()
        ) ?: return
        if (!publication.accepted) return
        if (
            pendingQuality != null && snapshot.evaluation != null &&
            submittedMoveQualityGeneration != pendingQuality.generation &&
            (snapshot.depth >= 4 || (finalResult && snapshot.depth >= 3))
        ) {
            val submitted = NativeLivePipeline.submitPlayedMoveQuality(
                sessionId,
                pendingQuality.beforeFen,
                pendingQuality.move,
                fen,
                pendingQuality.beforeEvaluation,
                snapshot.evaluation,
                pendingQuality.brilliantHint,
                generation
            )
            if (submitted) {
                submittedMoveQualityGeneration = pendingQuality.generation
                Log.i(
                    TAG,
                    "move_quality_submitted generation=${pendingQuality.generation} depth=${snapshot.depth} ageMs=${SystemClock.elapsedRealtime() - pendingQuality.createdAtElapsedMs}"
                )
                scheduleMoveQualityPolling()
            }
        }
        val availableSuggestions = (previousSuggestions + snapshot.suggestions).associateBy { it.move }
        val suggestions = publication.selectedMoves.mapNotNull { availableSuggestions[it] }
        val candidateMoves = suggestions.map { it.move }.toTypedArray()
        val candidateCategories = arrowMaskCategories(suggestions)
        val feedbackForMask = repositorySnapshot.moveQualityFeedback
            ?.move?.takeIf { settings.showMoveQualityFeedback }
        val nativeCoordinates = NativeLivePipeline.arrowCoordinates(
            sessionId, generation, fen, currentOrientation == "black",
            candidateMoves, candidateCategories, feedbackForMask,
            replaceEmpty = candidateMoves.isEmpty() && feedbackForMask == null
        ) ?: FloatArray(0)
        val visibleSnapshot = snapshot.copy(
            bestMove = if (publication.isPlayerTurn) suggestions.firstOrNull()?.move ?: snapshot.bestMove
                else "Waiting for your turn",
            bestSan = if (publication.isPlayerTurn) suggestions.firstOrNull()?.san ?: snapshot.bestSan
                else "Waiting for your turn",
            suggestions = suggestions
        )
        var publicationStillCurrent = false
        LiveStateRepository.update {
            if (!NativeLivePipeline.acceptsEngineResult(sessionId, request, generation, fen)) return@update it
            publicationStillCurrent = true
            it.copy(
                analysis = visibleSnapshot,
                moveQualityFeedback = it.moveQualityFeedback,
                engineStatus = stockfish.engineStatus,
                statusMessage = publication.statusMessage
            )
        }
        if (!publicationStillCurrent) return
        mainHandler.post {
            if (!NativeLivePipeline.acceptsEngineResult(sessionId, request, generation, fen)) return@post
            boardOverlayView?.updateDisplay(
                suggestions = suggestions,
                evaluation = snapshot.evaluation,
                orientation = currentOrientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent,
                nativeCoordinates = nativeCoordinates
            )
            val latestState = LiveStateRepository.current
            boardOverlayView?.setMoveQualityFeedback(
                latestState.moveQualityFeedback, settings.showMoveQualityFeedback
            )
            floatingHudView?.render(latestState)
        }
        if (finalResult && publication.isPlayerTurn && settings.autoPlayEnabled) {
            scheduleAutoPlay(suggestions.firstOrNull(), generation, fen)
        } else if (!settings.autoPlayEnabled || !publication.isPlayerTurn) {
            activeAutoPlaySignature = null
        }
    }

    private fun scheduleAutoPlay(suggestion: MoveSuggestion?, generation: Long, fen: String) {
        val move = suggestion?.move ?: return
        val signature = "$fen|$move"
        if (signature == activeAutoPlaySignature || !settingsStore.settings.autoPlayEnabled ||
            !DuckChessAccessibilityService.isConnected()) return
        val board = currentBoardRect ?: return
        val target = DuckChessAccessibilityService.activeWindowForAutoPlay() ?: return
        if (!NativeLivePipeline.validateAutoPlay(
                sessionId, generation, fen, move, target.first, target.second,
                SystemClock.elapsedRealtime(), 5_000L
            )) return
        activeAutoPlaySignature = signature

        mainHandler.postDelayed({
            val trusted = alive && settingsStore.settings.autoPlayEnabled &&
                currentFen == fen && currentBoardGeneration == generation &&
                currentBoardRect == board && activeAutoPlaySignature == signature
            if (!trusted) {
                activeAutoPlaySignature = null
                return@postDelayed
            }
            val queued = DuckChessAccessibilityService.dispatchMove(
                sessionId, move, board, currentOrientation, screenWidth, screenHeight,
                generation, fen, { currentBoardGeneration }
            ) { success, detail ->
                mainHandler.post {
                    if (!success) {
                        activeAutoPlaySignature = null
                        NativeLivePipeline.cancelAutoPlay(sessionId)
                    }
                    LiveStateRepository.update {
                        it.copy(statusMessage = if (success) {
                            "Auto Play · Move dispatched · Vision verifying"
                        } else "Auto Play stopped · $detail")
                    }
                    floatingHudView?.render(LiveStateRepository.current)
                }
            }
            if (!queued) {
                activeAutoPlaySignature = null
                NativeLivePipeline.cancelAutoPlay(sessionId)
                publishStatus("Auto Play unavailable · enable DuckChess+ Accessibility")
            }
        }, 5_000L)
    }

    fun triggerCleanSync(delayMs: Long = 0L, manualUserRequest: Boolean = false) {
        if (!alive || mediaProjection == null) return
        // Manual and automatic requests share one in-flight slot; duplicates must not invalidate the scan.
        if (syncPending) return
        syncPending = true
        manualSyncPending = manualUserRequest
        NativeLivePipeline.forceSync(sessionId, manualUserRequest)
        if (manualUserRequest) {
            activeAutoPlaySignature = null
            NativeLivePipeline.cancelAutoPlay(sessionId)
            NativeLivePipeline.invalidateEngine(sessionId)
            stockfish.stopCurrentSearch()
            LiveStateRepository.update { it.copy(statusMessage = "Force sync · scanning the full board in Rust") }
        } else {
            LiveStateRepository.update { it.copy(statusMessage = "Recovering board synchronization…") }
        }
        mainHandler.postDelayed({
            boardOverlayView?.nudgeCompositorFlush()
            floatingHudView?.render(LiveStateRepository.current)
        }, delayMs.coerceAtLeast(0L))
    }

    private fun publishCaptureDiagnostic(message: String) {
        LiveStateRepository.update { it.copy(captureDiagnostics = message) }
        mainHandler.post { floatingHudView?.render(LiveStateRepository.current) }
    }

    private fun publishStatus(message: String) {
        LiveStateRepository.update { it.copy(statusMessage = message) }
        mainHandler.post { floatingHudView?.render(LiveStateRepository.current) }
    }

    private fun releaseProjectionResources() {
        try { virtualDisplay?.release() } catch (_: Throwable) { }
        virtualDisplay = null
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) { }
        try { imageReader?.close() } catch (_: Throwable) { }
        imageReader = null
        try {
            projectionCallback?.let { mediaProjection?.unregisterCallback(it) }
        } catch (_: Throwable) { }
        projectionCallback = null
        try { mediaProjection?.stop() } catch (_: Throwable) { }
        mediaProjection = null
        captureHandler?.removeCallbacksAndMessages(null)
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        // Keep the single analysis consumer alive across projection restarts. If a
        // frame is currently in JNI/Rust, it finishes before any new pending frame runs.
        synchronized(pendingCaptureLock) {
            pendingCaptureAvailable = false
            pendingCapturePixels.fill(0)
            captureFillPixels.fill(0)
        }
    }

    private fun stopCaptureOnly() {
        NativeLivePipeline.cancelAutoPlay(sessionId)
        NativeLivePipeline.invalidateEngine(sessionId)
        if (::stockfish.isInitialized) stockfish.stopCurrentSearch()
        releaseProjectionResources()
        syncPending = false
        manualSyncPending = false
    }

    private fun scheduleAnalysisTeardown() {
        if (!pipelineTeardownScheduled.compareAndSet(false, true)) return
        val cleanup = Runnable {
            try {
                if (::stockfish.isInitialized) stockfish.shutdown()
            } catch (error: Throwable) {
                Log.w(TAG, "Stockfish shutdown failed during pipeline teardown", error)
            }
            NativeLivePipeline.destroy(sessionId)
            analysisThread?.quitSafely()
            analysisThread = null
            analysisHandler = null
        }
        val posted = analysisHandler?.post(cleanup) == true
        if (!posted) {
            cleanup.run()
        }
    }

    private fun stopEngineDispatchWorker() {
        engineDispatchHandler?.removeCallbacksAndMessages(null)
        engineDispatchHandler = null
        engineDispatchThread?.quitSafely()
        engineDispatchThread = null
    }

    private fun stopFullService(message: String) {
        if (!alive) return
        alive = false
        stopEngineDispatchWorker()
        stopCaptureOnly()
        scheduleAnalysisTeardown()
        if (receiverRegistered) {
            try { unregisterReceiver(screenStateReceiver) } catch (_: Throwable) { }
            receiverRegistered = false
        }
        if (::settingsStore.isInitialized) settingsStore.removeListener(this)
        LiveStateRepository.onMainActivityVisibilityChanged = null
        try { boardOverlayView?.let { windowManager?.removeView(it) } } catch (_: Throwable) { }
        try { floatingHudView?.let { windowManager?.removeView(it) } } catch (_: Throwable) { }
        boardOverlayView = null
        floatingHudView = null
        LiveStateRepository.update {
            it.copy(
                serviceRunning = false,
                hasProjection = false,
                isProtectedBlackFrame = false,
                isModalOccluded = false,
                statusMessage = message
            )
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        val wasAlive = alive
        alive = false
        cancelMoveQualityPolling()
        stopEngineDispatchWorker()
        // stopFullService may already have stopped capture and queued teardown.
        if (wasAlive) stopCaptureOnly()
        // Queue teardown behind the active frame consumer. Rust session destruction must
        // never race a JNI call already executing on the analysis thread.
        scheduleAnalysisTeardown()
        if (receiverRegistered) {
            try { unregisterReceiver(screenStateReceiver) } catch (_: Throwable) { }
            receiverRegistered = false
        }
        if (::settingsStore.isInitialized) settingsStore.removeListener(this)
        LiveStateRepository.onMainActivityVisibilityChanged = null
        try { boardOverlayView?.let { windowManager?.removeView(it) } } catch (_: Throwable) { }
        try { floatingHudView?.let { windowManager?.removeView(it) } } catch (_: Throwable) { }
        boardOverlayView = null
        floatingHudView = null
        if (instance === this) instance = null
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
        private const val TAG = "DuckChessLive"

        @Volatile private var instance: LiveCaptureService? = null
        fun isRunning(): Boolean = instance != null
    }
}
