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
import com.duckchess.live.config.SettingsListener
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import com.duckchess.live.overlay.BoardOverlayView
import com.duckchess.live.overlay.FloatingHudView
import com.duckchess.live.ui.InAppChessActivity
import com.duckchess.live.ui.LiveMainActivity
import java.nio.ByteBuffer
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
class LiveAnalyzerService : Service(), SettingsListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionId = System.nanoTime().coerceAtLeast(1L)
    private val frameSequence = AtomicLong(0L)
    private val processingFrame = AtomicBoolean(false)

    private lateinit var settingsStore: SettingsStore
    private lateinit var stockfish: StockfishUciEngine
    private var previousSettings: LiveSettings? = null

    @Volatile private var alive = false
    @Volatile private var syncPending = false
    @Volatile private var manualSyncPending = false
    @Volatile private var currentBoardGeneration = 0L
    @Volatile private var currentFen = ""
    @Volatile private var currentOrientation = "white"
    @Volatile private var currentBoardRect: NormalizedRect? = null

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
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
    private var activeEngineBoardGeneration = 0L
    private var activeEngineRequest = 0L
    private var activeEngineFen = ""
    private var activeAutoPlaySignature: String? = null

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    NativeLivePipeline.invalidateEngine(sessionId)
                    if (::stockfish.isInitialized) stockfish.stopCurrentSearch()
                }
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
                captureDiagnostics = NativeLivePipeline.diagnostics(sessionId)
            )
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captureHandler?.post { resizeCaptureSurface() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        if (!settings.autoPlayEnabled) activeAutoPlaySignature = null
        mainHandler.post {
            val snapshot = LiveStateRepository.current
            val analysis = snapshot.analysis
            val coordinates = analysis?.let {
                NativeLivePipeline.arrowCoordinates(
                    sessionId, currentBoardGeneration, it.fen, currentOrientation == "black",
                    it.suggestions.map { move -> move.move }.toTypedArray()
                )
            }
            boardOverlayView?.updateDisplay(
                suggestions = analysis?.suggestions.orEmpty(),
                evaluation = analysis?.evaluation,
                orientation = currentOrientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent,
                nativeCoordinates = coordinates
            )
            floatingHudView?.render(snapshot)
        }
        if (settings.requiresEngineReanalysis(old)) {
            captureHandler?.post {
                if (currentFen.isNotBlank() && currentBoardGeneration > 0L) {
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
                    if (mediaProjection == null) ProjectionRequestActivity.launch(this@LiveAnalyzerService)
                    else triggerCleanSync(0L, true)
                }
                override fun onStopClicked() = stopFullService("Live monitoring stopped")
                override fun onOpenInAppWebClicked() {
                    InAppChessActivity.launch(this@LiveAnalyzerService, fromService = true)
                    mainHandler.postDelayed({ stopFullService("Opened in-app chess") }, 150L)
                }
                override fun onHudDragStateChanged(dragging: Boolean) = Unit
            }
        )
        wm.addView(hud, hudParams)
        floatingHudView = hud
    }

    private fun updateOverlayVisibility(inApp: Boolean) {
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
            if (!processingFrame.compareAndSet(false, true)) {
                try { source.acquireLatestImage()?.close() } catch (_: Throwable) { }
                return@setOnImageAvailableListener
            }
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

    private fun processLatestImage(reader: ImageReader) {
        try {
            if (!alive || reader !== imageReader) return
            val image = reader.acquireLatestImage() ?: return
            image.use {
                val pixels = imageToArgb(image) ?: return
                val sequence = frameSequence.incrementAndGet()
                val timestampMs = System.nanoTime() / 1_000_000L
                val result = NativeLivePipeline.processFrame(
                    sessionId, pixels, image.width, image.height, sequence, timestampMs,
                    syncPending || manualSyncPending, settingsStore.settings.playerSide
                )
                if (result == null) {
                    publishCaptureDiagnostic("Native Rust frame processing failed")
                } else {
                    handleNativeFrameResult(result)
                }
            }
        } catch (error: Throwable) {
            Log.e(TAG, "Live frame processing failed", error)
            publishCaptureDiagnostic("Capture error · " + error.javaClass.simpleName)
        } finally {
            processingFrame.set(false)
        }
    }

    /** Copies the Android-owned Image plane into a packed ARGB buffer for JNI. */
    private fun imageToArgb(image: Image): IntArray? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (width <= 0 || height <= 0 || pixelStride < 4 ||
            rowStride.toLong() < width.toLong() * pixelStride) return null
        val buffer: ByteBuffer = plane.buffer
        val base = buffer.position()
        val required = base.toLong() + (height - 1L) * rowStride +
            (width - 1L) * pixelStride + 4L
        val count = width.toLong() * height
        if (required > buffer.limit() || count <= 0L || count > 16_000_000L) return null
        val pixels = IntArray(count.toInt())
        for (y in 0 until height) {
            var offset = base + y * rowStride
            val row = y * width
            for (x in 0 until width) {
                val red = buffer.get(offset).toInt() and 0xff
                val green = buffer.get(offset + 1).toInt() and 0xff
                val blue = buffer.get(offset + 2).toInt() and 0xff
                val alpha = buffer.get(offset + 3).toInt() and 0xff
                pixels[row + x] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                offset += pixelStride
            }
        }
        return pixels
    }

    private fun handleNativeFrameResult(result: NativeLiveFrameResult) {
        if (result.status == "STALE") return
        val rect = if (result.size > 0 && captureWidth > 0 && captureHeight > 0) {
            NormalizedRect(
                (result.left.toFloat() / captureWidth).coerceIn(0f, 1f),
                (result.top.toFloat() / captureHeight).coerceIn(0f, 1f),
                ((result.left + result.size).toFloat() / captureWidth).coerceIn(0f, 1f),
                ((result.top + result.size).toFloat() / captureHeight).coerceIn(0f, 1f)
            )
        } else currentBoardRect

        if (result.accepted && result.fen.isNotBlank()) {
            val previousFen = currentFen
            val previousGeneration = currentBoardGeneration
            val changed = previousFen != result.fen
            currentFen = result.fen
            currentBoardGeneration = result.generation
            currentOrientation = if (result.orientation == "black") "black" else "white"
            currentBoardRect = rect
            syncPending = false
            manualSyncPending = false
            if (changed || previousGeneration != result.generation) {
                activeAutoPlaySignature = null
                activeEngineBoardGeneration = 0L
                activeEngineRequest = 0L
                activeEngineFen = ""
                NativeLivePipeline.invalidateEngine(sessionId)
                if (::stockfish.isInitialized) stockfish.stopCurrentSearch()
            }

            val position = ChessPosition.fromFen(result.fen)
            if (position != null) {
                val message = when {
                    changed && result.moves.size == 1 -> "Move confirmed · " + result.moves.first()
                    changed && result.moves.size == 2 -> "Two-ply update confirmed · " + result.moves.joinToString(" ")
                    changed -> "Board synchronized"
                    else -> "Board stable · monitoring"
                }
                LiveStateRepository.update {
                    it.copy(
                        hasProjection = true,
                        isProtectedBlackFrame = false,
                        isModalOccluded = false,
                        fen = result.fen,
                        boardFen = result.boardFen,
                        orientation = currentOrientation,
                        whiteToMove = position.whiteToMove,
                        fullmoveNumber = position.fullmoveNumber,
                        lastMoveUci = result.moves.lastOrNull() ?: it.lastMoveUci,
                        analysis = if (changed || previousGeneration != result.generation) null else it.analysis,
                        statusMessage = message,
                        captureDiagnostics = result.diagnostics,
                        boardNormRect = rect
                    )
                }
                mainHandler.post { boardOverlayView?.setBoardNormRect(rect) }
                if (activeEngineBoardGeneration != result.generation || activeEngineFen != result.fen) {
                    runEngineForCurrentPosition(result.fen, result.generation)
                }
            }
        } else {
            if (rect != null) {
                currentBoardRect = rect
                mainHandler.post { boardOverlayView?.setBoardNormRect(rect) }
            }
            val message = when (result.status) {
                "UNCHANGED" -> "Board stable · monitoring"
                "UNCHANGED_DISPUTED" -> "Unchanged disputed square · requesting fresh pixels"
                "LOW_CHANGED_SQUARE_CONFIDENCE" -> "Disputed square · waiting for clearer pixels"
                "AMBIGUOUS" -> "Ambiguous move · preserving last trusted board"
                "DISPUTED" -> "Board disagreement · preserving last trusted board"
                "NO_BOARD" -> "Searching for chessboard…"
                "LOW_CONFIDENCE" -> "Low vision confidence · requesting a fresh frame"
                else -> "Vision · " + result.status.lowercase().replace('_', ' ')
            }
            LiveStateRepository.update {
                it.copy(statusMessage = message, captureDiagnostics = result.diagnostics, boardNormRect = rect ?: it.boardNormRect)
            }
        }

        if (result.requestNudge) mainHandler.post { boardOverlayView?.nudgeCompositorFlush() }
        if (result.requestSync) {
            syncPending = true
            NativeLivePipeline.forceSync(sessionId, false)
            LiveStateRepository.update {
                it.copy(statusMessage = "Vision disagreement · recovering with a fresh full-board scan")
            }
        }
        mainHandler.post { floatingHudView?.render(LiveStateRepository.current) }
    }

    private fun runEngineForCurrentPosition(fen: String, boardGeneration: Long) {
        if (!alive || fen.isBlank() || boardGeneration <= 0L) return
        val position = ChessPosition.fromFen(fen) ?: return
        val settings = settingsStore.settings
        val playerWhite = when (settings.playerSide) {
            "white" -> true
            "black" -> false
            else -> currentOrientation == "white"
        }
        val playerTurn = position.whiteToMove == playerWhite
        val continuous = settings.thinkingLevel == "maximum" || settings.thinkingLevel == "ultra"
        val movetime = when (settings.thinkingLevel) {
            "fast" -> if (playerTurn) 200 else 100
            "maximum" -> 30_000
            "ultra" -> 120_000
            else -> if (playerTurn) settings.movetimeMs else min(settings.movetimeMs, 140)
        }
        val multiPv = if (continuous || !playerTurn || settings.thinkingLevel == "fast") 1
            else settings.moveCount.coerceIn(1, 6)
        val targetElo = if (continuous) null else settings.elo
        val request = NativeLivePipeline.beginEngineSearch(sessionId, boardGeneration, fen)
        if (request <= 0L) return
        activeEngineBoardGeneration = boardGeneration
        activeEngineFen = fen
        activeEngineRequest = request

        stockfish.analyzeAsync(
            pos = position,
            movetimeMs = movetime,
            multipv = multiPv,
            elo = targetElo,
            continuous = continuous,
            onUpdate = { snapshot ->
                publishEngineSnapshot(snapshot, request, boardGeneration, fen, false, playerTurn)
            },
            onResult = { snapshot ->
                publishEngineSnapshot(snapshot, request, boardGeneration, fen, true, playerTurn)
            }
        )
    }

    private fun publishEngineSnapshot(
        snapshot: AnalysisSnapshot,
        request: Long,
        generation: Long,
        fen: String,
        finalResult: Boolean,
        playerTurn: Boolean
    ) {
        if (snapshot.fen != fen || currentFen != fen || currentBoardGeneration != generation ||
            !NativeLivePipeline.acceptsEngineResult(sessionId, request, generation, fen)
        ) return
        val settings = settingsStore.settings
        val freshSuggestions = if (playerTurn) snapshot.suggestions.take(settings.moveCount.coerceIn(1, 6))
            else emptyList()
        val previousSuggestions = LiveStateRepository.current.analysis
            ?.takeIf { it.fen == fen }?.suggestions.orEmpty()
        val suggestions = if (playerTurn && freshSuggestions.isEmpty() && previousSuggestions.isNotEmpty()) {
            previousSuggestions
        } else freshSuggestions
        // Rust generates/deduplicates coordinates; the Android view only paints them.
        val nativeCoordinates = NativeLivePipeline.arrowCoordinates(
            sessionId, generation, fen, currentOrientation == "black", suggestions.map { it.move }.toTypedArray()
        ) ?: FloatArray(0)
        val visibleSnapshot = snapshot.copy(
            bestMove = if (playerTurn) suggestions.firstOrNull()?.move ?: snapshot.bestMove else "Waiting for your turn",
            bestSan = if (playerTurn) suggestions.firstOrNull()?.san ?: snapshot.bestSan else "Waiting for your turn",
            suggestions = suggestions
        )
        val status = when {
            !playerTurn && settings.thinkingLevel in setOf("maximum", "ultra") ->
                "Opponent's turn · Live search · Depth " + snapshot.depth
            !playerTurn -> "Opponent's turn · Monitoring"
            settings.thinkingLevel in setOf("maximum", "ultra") ->
                "Live search · Depth " + snapshot.depth
            finalResult -> "Suggestion ready · Depth " + snapshot.depth
            else -> "Analyzing · Depth " + snapshot.depth
        }
        LiveStateRepository.update {
            it.copy(analysis = visibleSnapshot, engineStatus = stockfish.engineStatus, statusMessage = status)
        }
        mainHandler.post {
            if (currentFen != fen || currentBoardGeneration != generation ||
                !NativeLivePipeline.acceptsEngineResult(sessionId, request, generation, fen)
            ) return@post
            boardOverlayView?.updateDisplay(
                suggestions = suggestions,
                evaluation = snapshot.evaluation,
                orientation = currentOrientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent,
                nativeCoordinates = nativeCoordinates
            )
            floatingHudView?.render(LiveStateRepository.current)
        }
        if (finalResult && playerTurn && settings.autoPlayEnabled) {
            scheduleAutoPlay(suggestions.firstOrNull(), generation, fen)
        } else if (!settings.autoPlayEnabled || !playerTurn) {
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
        if (!NativeLivePipeline.validateAutoPlay(sessionId, generation, fen, move, target.first, target.second)) return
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
                    if (!success) activeAutoPlaySignature = null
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
                publishStatus("Auto Play unavailable · enable DuckChess+ Accessibility")
            }
        }, 5_000L)
    }

    fun triggerCleanSync(delayMs: Long = 0L, manualUserRequest: Boolean = false) {
        if (!alive || mediaProjection == null) return
        if (syncPending && !manualUserRequest) return
        syncPending = true
        manualSyncPending = manualUserRequest
        NativeLivePipeline.forceSync(sessionId, manualUserRequest)
        if (manualUserRequest) {
            activeAutoPlaySignature = null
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
        processingFrame.set(false)
    }

    private fun stopCaptureOnly() {
        NativeLivePipeline.invalidateEngine(sessionId)
        if (::stockfish.isInitialized) stockfish.stopCurrentSearch()
        releaseProjectionResources()
        syncPending = false
        manualSyncPending = false
    }

    private fun stopFullService(message: String) {
        if (!alive) return
        alive = false
        stopCaptureOnly()
        if (::stockfish.isInitialized) stockfish.shutdown()
        NativeLivePipeline.destroy(sessionId)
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
        if (alive) {
            alive = false
            stopCaptureOnly()
            if (::stockfish.isInitialized) stockfish.shutdown()
            NativeLivePipeline.destroy(sessionId)
        }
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

        @Volatile private var instance: LiveAnalyzerService? = null
        fun isRunning(): Boolean = instance != null
    }
}
