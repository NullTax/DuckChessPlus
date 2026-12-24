package com.duckchess.live.ui

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SafeBrowsingResponse
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.http.SslError
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import com.duckchess.live.R
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.chess.GameStateTracker
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.chess.RustChessCore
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
import com.duckchess.live.security.UrlSecurityValidator
import com.duckchess.live.security.WebSessionCleaner
import com.duckchess.live.service.LiveStabilityPolicy
import com.duckchess.live.service.ForceSyncConsensus
import com.duckchess.live.service.LiveAnalyzerService
import com.duckchess.live.vision.BoardDetector
import com.duckchess.live.vision.DuckVisionEngine
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * In-App Live Chess Workspace (Chess.com / Lichess / Custom URL):
 * - Captures chessWebView directly in-process with ZERO MediaProjection permission
 *   and ZERO FLAG_SECURE black-out on Android 7.0 – 15+.
 * - Renders BoardOverlayView (click-through arrows + Adaptive Eval Bar) & draggable
 *   FloatingHudView directly over the live web board without polluting vision frames.
 */
class InAppChessActivity : AppCompatActivity(), SettingsListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var settingsStore: SettingsStore
    private lateinit var stockfish: StockfishUciEngine
    private lateinit var vision: DuckVisionEngine
    private val gameTracker = GameStateTracker()

    private lateinit var workspaceContainer: FrameLayout
    private lateinit var chessWebView: WebView
    private lateinit var boardOverlayView: BoardOverlayView
    private lateinit var floatingHudView: FloatingHudView
    private lateinit var loadProgressBar: ProgressBar
    private lateinit var errorBanner: LinearLayout
    private lateinit var errorLabel: TextView
    private lateinit var chessComPill: TextView
    private lateinit var lichessPill: TextView
    private lateinit var customUrlPill: TextView

    private var visionThread: HandlerThread? = null
    private var visionHandler: Handler? = null
    private val visionBusy = AtomicBoolean(false)
    private val engineReqGen = AtomicLong(0L)
    private val captureScrubGen = AtomicLong(0L)
    private var lastAppliedSettings: LiveSettings? = null

    private var uiCaptureBitmap: Bitmap? = null
    private var uiCaptureCanvas: Canvas? = null
    private var transferPixels: IntArray = IntArray(0)
    private var workerPixels: IntArray = IntArray(0)
    private val uiThumbScratch48: IntArray = IntArray(48 * 48)
    private var capW = 0
    private var capH = 0

    @Volatile
    private var captureMemoryDirty = true

    @Volatile
    private var isPasswordInputFocused = false

    @Volatile
    private var passwordSessionLatched = false

    @Volatile
    private var passwordCooldownUntilElapsedMs = 0L

    @Volatile
    private var passwordLatchedOriginPath: String? = null

    @Volatile
    private var approvedCustomHost: String? = null

    @Volatile
    private var sawExternalOAuthInSession = false

    @Volatile
    private var pendingPersistSafeUrl: String? = null

    private var mainFrameLoadFailed = false
    private var webViewDestroyed = false

    private data class SettledBaseline(
        val thumb: IntArray,
        val norm: NormalizedRect?
    )

    @Volatile
    private var settledBaseline: SettledBaseline? = null

    @Volatile
    private var activityResumed = false

    @Volatile
    private var pendingSync = true

    @Volatile
    private var pendingManualSync = false
    private val forceSyncConsensus = ForceSyncConsensus(requiredFrames = 3)
    private var inAppFrameSequence = 0L

    @Volatile
    private var pendingScrollRelocate = false

    @Volatile
    private var hasValidBoardSync = false

    @Volatile
    private var modalOccludedActive = false
    private val enableModalOcclusionPause = false

    @Volatile
    private var detectedNormRect: NormalizedRect? = null

    private var cachedDetectedRegion: BoardDetector.DetectedRegion? = null

    @Volatile
    private var currentSuggestions: List<MoveSuggestion> = emptyList()

    @Volatile
    private var staleBoardAnalysisInvalidated = false

    @Volatile
    private var prevFrameThumb: IntArray? = null

    @Volatile
    private var lastEvaluatedThumb: IntArray? = null

    @Volatile
    private var lastFailedProbeThumb: IntArray? = null
    private var pendingConfirmFen: String? = null
    private var holdingPieceSinceMs = 0L
    private var premoveQueuedSinceMs = 0L
    private var liveFrameVerifyCounter = 0

    @Volatile
    private var needsFollowUpCheck = false

    private var consecutiveRejectedFrames = 0
    private var staticSinceMs = 0L
    private var lastAutoProbeMs = 0L
    private var lastHeartbeatMs = 0L

    private val themeClearListener: () -> Unit = {
        val h = visionHandler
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

    private val captureTickRunnable = object : Runnable {
        override fun run() {
            if (!activityResumed) return
            var nextDelay = 90L
            try {
                val now = System.currentTimeMillis()
                nextDelay = when {
                    modalOccludedActive && !pendingSync && !pendingScrollRelocate -> 750L
                    hasValidBoardSync && !pendingSync && !pendingScrollRelocate && gameTracker.position.isGameOver() -> 380L
                    !hasValidBoardSync && !pendingSync && settledBaseline != null -> 380L
                    hasValidBoardSync &&
                        !pendingSync &&
                        !pendingScrollRelocate &&
                        !needsFollowUpCheck &&
                        (now - staticSinceMs) > 2000L -> 165L
                    else -> 90L
                }
                captureAndDispatchFrame()
            } catch (_: Throwable) {
            } finally {
                if (activityResumed) {
                    mainHandler.postDelayed(this, nextDelay)
                }
            }
        }
    }

    private val scrollSettledRunnable = Runnable {
        pendingScrollRelocate = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Permanent FLAG_SECURE across InAppChessActivity's entire lifecycle:
        // blocks Recent Apps thumbnails & external screen recorders with zero IPC race,
        // while in-process chessWebView.draw(canvas) continues working normally.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        settingsStore = SettingsStore.get(this)

        // Stop external overlay service if active so two HUDs/engines never overlap
        if (LiveAnalyzerService.isRunning()) {
            startService(Intent(this, LiveAnalyzerService::class.java).apply {
                action = LiveAnalyzerService.ACTION_STOP
            })
        }
        RustChessCore.resetLiveOperatingState()

        stockfish = StockfishUciEngine(this)
        vision = DuckVisionEngine(File(filesDir, SettingsStore.THEME_BANK_FILENAME))

        val thread = HandlerThread("duckchess-inapp-vision").apply { start() }
        visionThread = thread
        visionHandler = Handler(thread.looper)

        LiveStateRepository.addThemeClearListener(themeClearListener)
        setContentView(buildRootLayout())
        applyWindowOverlayProtection(window)
        lastAppliedSettings = settingsStore.settings
        settingsStore.addListener(this)

        val initialUrl = intent?.getStringExtra(EXTRA_INITIAL_URL)
            ?.takeIf { it.isNotBlank() }
            ?: settingsStore.settings.inAppChessUrl
        loadChessUrl(initialUrl, isExplicitUserInput = true)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if ((ev.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0) {
            return false
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun applyWindowOverlayProtection(targetWindow: Window?) {
        if (targetWindow == null) return
        targetWindow.decorView.filterTouchesWhenObscured = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                targetWindow.setHideOverlayWindows(true)
            } catch (_: SecurityException) {
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextUrl = intent.getStringExtra(EXTRA_INITIAL_URL)?.takeIf { it.isNotBlank() }
        if (nextUrl != null) {
            loadChessUrl(nextUrl)
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (!webViewDestroyed) {
            chessWebView.onResume()
            if (isSensitiveAuthState()) {
                scrubInAppCaptureMemory(releaseBitmap = false)
            }
        }
        LiveStateRepository.update {
            it.copy(
                inAppModeActive = true,
                isProtectedBlackFrame = false,
                learnedThemeCount = vision.learnedThemeCount,
                statusMessage = if (hasValidBoardSync) it.statusMessage else "Đang tự tìm bàn cờ trên trang web…"
            )
        }
        floatingHudView.render(LiveStateRepository.current)
        mainHandler.removeCallbacks(captureTickRunnable)
        mainHandler.postDelayed(captureTickRunnable, 120L)
    }

    override fun onPause() {
        activityResumed = false
        mainHandler.removeCallbacks(captureTickRunnable)
        scrubInAppCaptureMemory(releaseBitmap = false)
        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {
        }
        if (!webViewDestroyed) {
            chessWebView.onPause()
        }
        super.onPause()
    }

    override fun onDestroy() {
        activityResumed = false
        engineReqGen.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        LiveStateRepository.removeThemeClearListener(themeClearListener)
        settingsStore.removeListener(this)
        scrubInAppCaptureMemory(releaseBitmap = true)
        val motionReleasePosted = visionHandler?.let { handler ->
            handler.removeCallbacksAndMessages(null)
            handler.post {
                if (::vision.isInitialized) vision.releaseMotionTracking()
            }
        } == true
        visionThread?.quitSafely()
        visionThread = null
        visionHandler = null
        stockfish.shutdown()
        if (!motionReleasePosted && ::vision.isInitialized) vision.releaseMotionTracking()
        if (!webViewDestroyed) {
            webViewDestroyed = true
            try {
                workspaceContainer.removeView(chessWebView)
                chessWebView.stopLoading()
                chessWebView.destroy()
            } catch (_: Throwable) {
            }
        }
        LiveStateRepository.update {
            it.copy(
                inAppModeActive = false,
                isModalOccluded = false,
                statusMessage = "Đã đóng chế độ Web Cờ trong app"
            )
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::chessWebView.isInitialized && chessWebView.canGoBack()) {
            chessWebView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onSettingsChanged(settings: LiveSettings) {
        val prev = lastAppliedSettings
        lastAppliedSettings = settings
        val needReanalysis = settings.requiresEngineReanalysis(prev)

        mainHandler.post {
            val snap = LiveStateRepository.current
            boardOverlayView.updateDisplay(
                suggestions = currentSuggestions,
                evaluation = snap.analysis?.evaluation,
                orientation = snap.orientation,
                showArrows = settings.showOverlayArrows,
                showEvalBar = settings.showOverlayEvalBar,
                arrowOpacityPercent = settings.arrowOpacityPercent
            )
            floatingHudView.render(snap)
            val activeUrl = if (this::chessWebView.isInitialized && !webViewDestroyed) {
                chessWebView.url?.takeIf { it.isNotBlank() && it != "about:blank" }
            } else {
                null
            }
            refreshTopSitePills(activeUrl ?: pendingPersistSafeUrl ?: settings.inAppChessUrl)
        }

        if (needReanalysis) {
            visionHandler?.post {
                if (activityResumed &&
                    hasValidBoardSync &&
                    !modalOccludedActive &&
                    !gameTracker.position.isGameOver()
                ) {
                    runEngineForCurrentPosition()
                }
            }
        }
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F120D"))
            filterTouchesWhenObscured = true
        }

        // 1. Compact Top Navigation Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#141911"))
            setPadding(dp(8), dp(5), dp(8), dp(5))
        }

        val backBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_arrow_back)
            imageTintList = ColorStateList.valueOf(Color.parseColor("#E8EBE2"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "Back"
            background = pillBg(active = false)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { finish() }
        }
        topBar.addView(backBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(30)
        ).apply { marginEnd = dp(6) })

        val logo = ImageView(this).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        topBar.addView(logo, LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(6) })

        val title = TextView(this).apply {
            text = "Web Chess"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
        }
        topBar.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        chessComPill = makeSitePill("Chess.com") {
            approvedCustomHost = null
            loadChessUrl(URL_CHESS_COM, isExplicitUserInput = false)
        }
        lichessPill = makeSitePill("Lichess") {
            approvedCustomHost = null
            loadChessUrl(URL_LICHESS, isExplicitUserInput = false)
        }
        customUrlPill = makeSitePill("URL") {
            openCustomUrlDialog()
        }.apply {
            val linkIcon = getDrawable(R.drawable.ic_link)?.mutate()
            linkIcon?.setTint(Color.parseColor("#E8EBE2"))
            setCompoundDrawablesWithIntrinsicBounds(linkIcon, null, null, null)
            compoundDrawablePadding = dp(3)
        }

        topBar.addView(chessComPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)
        ).apply { marginEnd = dp(5) })
        topBar.addView(lichessPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)
        ).apply { marginEnd = dp(5) })
        topBar.addView(customUrlPill, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)
        ))
        root.addView(topBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(42)
        ))

        // 2. Workspace Container: WebView + Click-Through BoardOverlayView + Draggable FloatingHudView + Top ProgressBar
        workspaceContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0F120D"))
        }

        chessWebView = createConfiguredWebView()
        workspaceContainer.addView(
            chessWebView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        boardOverlayView = BoardOverlayView(this).apply {
            useLocalContainerBounds = true
            isClickable = false
            isFocusable = false
            isLongClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        workspaceContainer.addView(
            boardOverlayView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Thin Loading Progress Bar overlaid inside workspaceContainer (Gravity.TOP)
        // so showing/hiding it NEVER resizes chessWebView by 3dp!
        loadProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        workspaceContainer.addView(
            loadProgressBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                dp(3),
                Gravity.TOP
            )
        )

        // Error State Banner (Recoverable Network Error UX)
        errorBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2A1717"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), Color.parseColor("#FF6B6B"))
            }
        }
        errorLabel = TextView(this).apply {
            text = "Không tải được trang cờ — kiểm tra kết nối mạng"
            val warningIcon = getDrawable(R.drawable.ic_warning)?.mutate()
            warningIcon?.setTint(Color.parseColor("#FFD2CE"))
            setCompoundDrawablesWithIntrinsicBounds(warningIcon, null, null, null)
            compoundDrawablePadding = dp(5)
            setTextColor(Color.parseColor("#FFD2CE"))
            textSize = 11.5f
        }
        val retryBtn = Button(this).apply {
            text = "Thử lại"
            textSize = 11f
            setTextColor(Color.parseColor("#0F120D"))
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D9FF61"))
                cornerRadius = dp(7).toFloat()
            }
            setPadding(dp(10), 0, dp(10), 0)
            setOnClickListener {
                errorBanner.visibility = View.GONE
                chessWebView.reload()
            }
        }
        errorBanner.addView(errorLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        errorBanner.addView(retryBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)))
        workspaceContainer.addView(
            errorBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                setMargins(dp(12), dp(12), dp(12), dp(14))
            }
        )

        floatingHudView = FloatingHudView(
            context = this,
            windowManager = null,
            windowLayoutParams = null,
            settingsStore = settingsStore,
            callbacks = object : FloatingHudView.Callbacks {
                override fun onSyncClicked() {
                    requestManualSync()
                }

                override fun onStopClicked() {
                    finish()
                }
            }
        )
        workspaceContainer.addView(
            floatingHudView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                leftMargin = dp(10)
                topMargin = dp(8)
            }
        )

        root.addView(workspaceContainer, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))
        return root
    }

    private class SecureChessWebView(
        context: Context,
        private val onPasswordInputActive: (Boolean) -> Unit
    ) : WebView(context) {
        @SuppressLint("InlinedApi")
        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val ic = super.onCreateInputConnection(outAttrs)
            outAttrs.imeOptions = outAttrs.imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            val inputType = outAttrs.inputType
            val inputClass = inputType and InputType.TYPE_MASK_CLASS
            val inputVariation = inputType and InputType.TYPE_MASK_VARIATION
            val isPasswordVariation = when (inputClass) {
                InputType.TYPE_CLASS_TEXT ->
                    inputVariation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                        inputVariation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                        inputVariation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                InputType.TYPE_CLASS_NUMBER ->
                    inputVariation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
                else -> false
            }
            val active = ic != null && isPasswordVariation
            if (Looper.myLooper() == Looper.getMainLooper()) {
                onPasswordInputActive(active)
            } else {
                post { onPasswordInputActive(active) }
            }
            return ic
        }

        override fun clearFocus() {
            super.clearFocus()
            if (Looper.myLooper() == Looper.getMainLooper()) {
                onPasswordInputActive(false)
            } else {
                post { onPasswordInputActive(false) }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(): WebView {
        WebView.setWebContentsDebuggingEnabled(false)
        val wv = SecureChessWebView(this) { active ->
            isPasswordInputFocused = active
            if (active) {
                passwordSessionLatched = true
                passwordCooldownUntilElapsedMs = SystemClock.elapsedRealtime() + PASSWORD_CAPTURE_COOLDOWN_MS
                passwordLatchedOriginPath = extractOriginAndPath(
                    if (this::chessWebView.isInitialized && !webViewDestroyed) chessWebView.url else null
                )
                scrubInAppCaptureMemory(releaseBitmap = false)
            }
        }
        wv.filterTouchesWhenObscured = true
        val cookieMgr = CookieManager.getInstance()
        cookieMgr.setAcceptCookie(true)
        cookieMgr.setAcceptThirdPartyCookies(wv, false)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = false
            @Suppress("DEPRECATION")
            setGeolocationEnabled(false)
            javaScriptCanOpenWindowsAutomatically = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            saveFormData = false
            @Suppress("DEPRECATION")
            savePassword = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            loadsImagesAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(true)
            // Strip "; wv" marker so Google / Apple OAuth completes inside InAppChessActivity
            // without jumping out to Chrome / external Chess.com APK; master SSO cookies on
            // accounts.google.com / appleid.apple.com are auto-purged right after login completes.
            val rawUa = userAgentString ?: ""
            if (rawUa.contains("; wv")) {
                userAgentString = rawUa.replace("; wv", "")
            }
        }

        wv.setOnScrollChangeListener { _, _, _, _, _ ->
            if (hasValidBoardSync && currentSuggestions.isNotEmpty()) {
                boardOverlayView.setArrowsSuppressed(true)
            }
            mainHandler.removeCallbacks(scrollSettledRunnable)
            mainHandler.postDelayed(scrollSettledRunnable, 110L)
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                loadProgressBar.progress = newProgress
                loadProgressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val msg = resultMsg ?: return false
                val transport = msg.obj as? WebView.WebViewTransport ?: return false
                val currentUrl = view?.url
                val allowPopup = UrlSecurityValidator.isExternalOAuthProviderUrl(currentUrl) ||
                    UrlSecurityValidator.isSensitiveAuthUrl(currentUrl) ||
                    (isUserGesture && (UrlSecurityValidator.classifySiteOrigin(currentUrl) !is UrlSecurityValidator.SiteOriginKind.Invalid))
                if (!allowPopup) return false

                // Route allowed popup/target=_blank navigations cleanly inside the same hardened WebView
                val tempWebView = WebView(this@InAppChessActivity).apply {
                    settings.javaScriptEnabled = false
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(popupView: WebView?, req: WebResourceRequest?): Boolean {
                            val targetUri = req?.url ?: return true
                            val targetUrl = targetUri.toString()
                            if (UrlSecurityValidator.isAllowedInAppMainFrameNavigation(targetUrl, approvedCustomHost)) {
                                if (UrlSecurityValidator.isExternalOAuthProviderUrl(targetUrl)) {
                                    setOAuthThirdPartyCookiesEnabled(true)
                                }
                                this@InAppChessActivity.chessWebView.loadUrl(targetUrl)
                            } else if (UrlSecurityValidator.sanitizeUserChessUrl(targetUrl) != null) {
                                openExternalUrlInCustomTab(targetUri)
                            }
                            popupView?.destroy()
                            return true
                        }
                    }
                }
                transport.webView = tempWebView
                msg.sendToTarget()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, false, false)
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (UrlSecurityValidator.classifySiteOrigin(view?.url) is UrlSecurityValidator.SiteOriginKind.Custom) {
                    result?.cancel()
                    return true
                }
                return super.onJsAlert(view, url, message, result)
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (UrlSecurityValidator.classifySiteOrigin(view?.url) is UrlSecurityValidator.SiteOriginKind.Custom) {
                    result?.cancel()
                    return true
                }
                return super.onJsConfirm(view, url, message, result)
            }

            override fun onJsBeforeUnload(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (UrlSecurityValidator.classifySiteOrigin(view?.url) is UrlSecurityValidator.SiteOriginKind.Custom) {
                    result?.cancel()
                    return true
                }
                return super.onJsBeforeUnload(view, url, message, result)
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val req = request ?: return true
                val uri = req.url ?: return true
                val scheme = uri.scheme?.lowercase(Locale.US) ?: return true
                if (scheme == "https") {
                    val targetUrl = uri.toString()
                    if (req.isForMainFrame) {
                        if (!UrlSecurityValidator.isAllowedInAppMainFrameNavigation(targetUrl, approvedCustomHost)) {
                            if (UrlSecurityValidator.sanitizeUserChessUrl(targetUrl) != null) {
                                openExternalUrlInCustomTab(uri)
                            }
                            return true
                        }
                        if (UrlSecurityValidator.isExternalOAuthProviderUrl(targetUrl)) {
                            setOAuthThirdPartyCookiesEnabled(true)
                        }
                        if (isSensitiveAuthState(targetUrl)) {
                            clearOverlayForAuthScreen()
                            scrubInAppCaptureMemory(releaseBitmap = false)
                        }
                        refreshTopSitePills(targetUrl)
                        return false
                    }
                    // Subframe navigation: allow only valid public HTTPS hosts (blocks .local, localhost, private IPs)
                    return !UrlSecurityValidator.isAllowedWebViewRequestUrl(targetUrl)
                }
                if (scheme == "http") {
                    if (req.isForMainFrame) {
                        val upgraded = UrlSecurityValidator.upgradeMainFrameHttpToHttps(uri.toString())
                        if (upgraded != null) {
                            if (UrlSecurityValidator.isAllowedInAppMainFrameNavigation(upgraded, approvedCustomHost)) {
                                if (UrlSecurityValidator.isExternalOAuthProviderUrl(upgraded)) {
                                    setOAuthThirdPartyCookiesEnabled(true)
                                }
                                view?.loadUrl(upgraded)
                            } else {
                                openExternalUrlInCustomTab(Uri.parse(upgraded))
                            }
                        }
                    }
                    return true
                }
                // Block javascript:, file:, content:, data:, market:, intent: deep links (also blocks intent:// jumping to Chess.com APK!)
                return true
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val rawReqUrl = request?.url?.toString()
                val allowed = if (request?.isForMainFrame == true) {
                    UrlSecurityValidator.isAllowedWebViewRequestUrl(rawReqUrl, allowAboutBlank = true)
                } else {
                    UrlSecurityValidator.isAllowedWebViewSubresourceUrl(rawReqUrl)
                }
                if (allowed) {
                    return super.shouldInterceptRequest(view, request)
                }
                return WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    403,
                    "Forbidden",
                    emptyMap(),
                    ByteArrayInputStream(ByteArray(0))
                )
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                mainFrameLoadFailed = false
                errorBanner.visibility = View.GONE
                if (UrlSecurityValidator.isExternalOAuthProviderUrl(url)) {
                    setOAuthThirdPartyCookiesEnabled(true)
                }
                if (!UrlSecurityValidator.isSensitiveAuthUrl(url)) {
                    isPasswordInputFocused = false
                }
                if (isSensitiveAuthState(url)) {
                    clearOverlayForAuthScreen()
                    scrubInAppCaptureMemory(releaseBitmap = false)
                }
                if (!url.isNullOrBlank() && !url.equals("about:blank", ignoreCase = true)) {
                    refreshTopSitePills(url)
                }
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?
            ) {
                handler?.cancel()
            }

            override fun onSafeBrowsingHit(
                view: WebView?,
                request: WebResourceRequest?,
                threatType: Int,
                callback: SafeBrowsingResponse?
            ) {
                mainFrameLoadFailed = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    callback?.backToSafety(true)
                } else {
                    view?.stopLoading()
                }
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // Never bypass invalid/MITM TLS certificates when users log into accounts
                handler?.cancel()
                mainFrameLoadFailed = true
                errorLabel.text = "Chứng chỉ HTTPS không hợp lệ — đã chặn kết nối để bảo vệ tài khoản"
                errorBanner.visibility = View.VISIBLE
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (UrlSecurityValidator.isExternalOAuthProviderUrl(url)) {
                    setOAuthThirdPartyCookiesEnabled(true)
                }
                releasePasswordLatchIfNavigatedToGameplay(url)
                if (isSensitiveAuthState(url)) {
                    clearOverlayForAuthScreen()
                    scrubInAppCaptureMemory(releaseBitmap = false)
                }
                if (!url.isNullOrBlank() && !url.equals("about:blank", ignoreCase = true)) {
                    refreshTopSitePills(url)
                }
                if (!isReload) {
                    settledBaseline = null
                    pendingSync = true
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                releasePasswordLatchIfNavigatedToGameplay(url)
                if (isSensitiveAuthState(url)) {
                    clearOverlayForAuthScreen()
                    scrubInAppCaptureMemory(releaseBitmap = false)
                }
                try {
                    CookieManager.getInstance().flush()
                } catch (_: Throwable) {
                }
                if (!mainFrameLoadFailed && !url.isNullOrBlank() && url.startsWith("https://", ignoreCase = true)) {
                    errorBanner.visibility = View.GONE
                    refreshTopSitePills(url)
                    val isNonAuthAllowedChessPage =
                        UrlSecurityValidator.isAllowedInAppMainFrameNavigation(url, approvedCustomHost) &&
                            !UrlSecurityValidator.isExternalOAuthProviderUrl(url) &&
                            !UrlSecurityValidator.isSensitiveAuthUrl(url)
                    if (isNonAuthAllowedChessPage) {
                        val safePersisted = UrlSecurityValidator.sanitizeUserChessUrl(url)?.persistedSafeUrl
                        if (safePersisted != null) {
                            pendingPersistSafeUrl = null
                            if (settingsStore.settings.inAppChessUrl != safePersisted) {
                                settingsStore.update { it.copy(inAppChessUrl = safePersisted) }
                            }
                        }
                        // Once OAuth returns cleanly to the logged-in chess site, disable 3P cookies again
                        // and purge master SSO cookies (accounts.google.com, appleid.apple.com, etc.)!
                        if (sawExternalOAuthInSession) {
                            setOAuthThirdPartyCookiesEnabled(false)
                            mainHandler.postDelayed({
                                WebSessionCleaner.purgeExternalOAuthProviderCookiesOnly()
                            }, 1200L)
                        }
                    }
                }
                settledBaseline = null
                pendingSync = true
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    mainFrameLoadFailed = true
                    errorLabel.text = "Không tải được trang cờ — kiểm tra kết nối mạng"
                    errorBanner.visibility = View.VISIBLE
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                isPasswordInputFocused = false
                scrubInAppCaptureMemory(releaseBitmap = false)
                webViewDestroyed = true
                try {
                    (view?.parent as? ViewGroup)?.removeView(view)
                    view?.destroy()
                } catch (_: Throwable) {
                }
                val nowElapsed = SystemClock.elapsedRealtime()
                val prevCrash = lastRendererCrashElapsedMs
                lastRendererCrashElapsedMs = nowElapsed
                val isRapidCrashLoop = prevCrash > 0L && (nowElapsed - prevCrash) < 15_000L
                if (!isFinishing && !isDestroyed) {
                    if (isRapidCrashLoop) {
                        settingsStore.update { it.copy(inAppChessUrl = URL_CHESS_COM) }
                        finish()
                    } else {
                        recreate()
                    }
                }
                return true
            }
        }
        return wv
    }

    private fun loadChessUrl(rawUrl: String, isExplicitUserInput: Boolean = false) {
        val sanitized = UrlSecurityValidator.sanitizeUserChessUrl(rawUrl)
        if (sanitized == null) {
            Toast.makeText(
                this,
                "URL không hợp lệ — chỉ hỗ trợ trang cờ HTTPS công khai",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val originKind = UrlSecurityValidator.classifySiteOrigin(sanitized.loadableUrl)
        if (UrlSecurityValidator.isExternalOAuthProviderUrl(sanitized.loadableUrl)) {
            setOAuthThirdPartyCookiesEnabled(true)
        } else if (originKind is UrlSecurityValidator.SiteOriginKind.Custom) {
            if (isExplicitUserInput) {
                approvedCustomHost = originKind.host
            } else if (!UrlSecurityValidator.isAllowedInAppMainFrameNavigation(sanitized.loadableUrl, approvedCustomHost)) {
                openExternalUrlInCustomTab(Uri.parse(sanitized.loadableUrl))
                return
            }
        }

        mainFrameLoadFailed = false
        errorBanner.visibility = View.GONE
        isPasswordInputFocused = false
        passwordSessionLatched = false
        passwordCooldownUntilElapsedMs = 0L
        passwordLatchedOriginPath = null
        pendingPersistSafeUrl = sanitized.persistedSafeUrl
        if (UrlSecurityValidator.isSensitiveAuthUrl(sanitized.loadableUrl)) {
            scrubInAppCaptureMemory(releaseBitmap = false)
        }
        refreshTopSitePills(sanitized.loadableUrl)

        hasValidBoardSync = false
        modalOccludedActive = false
        detectedNormRect = null
        cachedDetectedRegion = null
        currentSuggestions = emptyList()
        engineReqGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        resetLiveTrackingCache(clearEvaluatedThumb = true)
        pendingSync = true
        boardOverlayView.setBoardNormRect(null)
        chessWebView.loadUrl(sanitized.loadableUrl)
    }

    private fun openExternalUrlInCustomTab(uri: Uri) {
        try {
            CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
                .launchUrl(this, uri)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: Throwable) {
            }
        }
    }

    private fun openCustomUrlDialog() {
        val prefillUrl = if (this::chessWebView.isInitialized && !webViewDestroyed) {
            chessWebView.url?.takeIf { !it.isNullOrBlank() && it != "about:blank" }
                ?: settingsStore.settings.inAppChessUrl
        } else {
            settingsStore.settings.inAppChessUrl
        }
        val input = EditText(this).apply {
            setText(prefillUrl)
            setSelection(text.length)
            hint = "https://www.chess.com/play/online"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            @SuppressLint("InlinedApi")
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setTextColor(Color.parseColor("#F2F4EB"))
            setHintTextColor(Color.parseColor("#76826C"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val wrap = FrameLayout(this).apply {
            setPadding(dp(16), dp(10), dp(16), dp(4))
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Nhập địa chỉ trang cờ")
            .setView(wrap)
            .setPositiveButton("Mở") { _, _ ->
                loadChessUrl(input.text?.toString().orEmpty(), isExplicitUserInput = true)
            }
            .setNeutralButton("Xoá phiên đăng nhập") { _, _ ->
                clearWebSessionData()
            }
            .setNegativeButton("Huỷ", null)
            .create()

        input.setOnEditorActionListener { _, actionId, event ->
            val isEnter = actionId == EditorInfo.IME_ACTION_GO ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isEnter) {
                loadChessUrl(input.text?.toString().orEmpty(), isExplicitUserInput = true)
                dialog.dismiss()
                true
            } else {
                false
            }
        }
        dialog.show()
        applyWindowOverlayProtection(dialog.window)
    }

    private fun requestManualSync() {
        settledBaseline = null
        forceSyncConsensus.reset()
        pendingManualSync = true
        pendingSync = true
        engineReqGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        currentSuggestions = emptyList()
        LiveStateRepository.update {
            it.copy(analysis = null, statusMessage = "Force sync: scanning the full chessboard…")
        }
    }

    private fun resetLiveTrackingCache(clearEvaluatedThumb: Boolean = true) {
        prevFrameThumb = null
        if (clearEvaluatedThumb) {
            lastEvaluatedThumb = null
            settledBaseline = null
        }
        holdingPieceSinceMs = 0L
        premoveQueuedSinceMs = 0L
        pendingConfirmFen = null
        needsFollowUpCheck = false
        consecutiveRejectedFrames = 0
        mainHandler.post {
            if (this::boardOverlayView.isInitialized) {
                boardOverlayView.setArrowsSuppressed(false)
            }
        }
    }

    private fun currentRegionForFrame(w: Int, h: Int, norm: NormalizedRect): BoardDetector.DetectedRegion {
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

    private fun enterModalOccludedState(curThumb: IntArray?, norm: NormalizedRect?) {
        modalOccludedActive = true
        engineReqGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        currentSuggestions = emptyList()
        pendingConfirmFen = null
        needsFollowUpCheck = false
        holdingPieceSinceMs = 0L
        premoveQueuedSinceMs = 0L
        consecutiveRejectedFrames = 0
        if (curThumb != null) {
            lastEvaluatedThumb = curThumb
            settledBaseline = SettledBaseline(curThumb, norm)
        }
        mainHandler.post {
            boardOverlayView.setArrowsSuppressed(false)
            boardOverlayView.updateDisplay(
                suggestions = emptyList(),
                evaluation = LiveStateRepository.current.analysis?.evaluation,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            LiveStateRepository.update {
                it.copy(
                    inAppModeActive = true,
                    isModalOccluded = true,
                    analysis = it.analysis?.copy(suggestions = emptyList()),
                    statusMessage = "Ván cờ kết thúc / bị che — đang chờ ván mới…"
                )
            }
            floatingHudView.render(LiveStateRepository.current)
        }
    }

    private fun clearWebSessionData() {
        WebSessionCleaner.clearAllWebSessionData(
            context = this,
            settingsStore = settingsStore,
            activeWebView = if (this::chessWebView.isInitialized && !webViewDestroyed) chessWebView else null,
            onBeforeNavigateBlank = {
                isPasswordInputFocused = false
                passwordSessionLatched = false
                passwordCooldownUntilElapsedMs = 0L
                passwordLatchedOriginPath = null
                approvedCustomHost = null
                setOAuthThirdPartyCookiesEnabled(false)
                pendingPersistSafeUrl = null
                clearOverlayForAuthScreen()
                scrubInAppCaptureMemory(releaseBitmap = false)
            },
            onComplete = {
                if (!isFinishing && !isDestroyed && this::chessWebView.isInitialized && !webViewDestroyed) {
                    loadChessUrl(URL_CHESS_COM, isExplicitUserInput = false)
                    Toast.makeText(
                        this,
                        "Đã xoá sạch phiên đăng nhập & cookie Web",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    private fun setOAuthThirdPartyCookiesEnabled(enabled: Boolean) {
        sawExternalOAuthInSession = enabled
        if (!this::chessWebView.isInitialized || webViewDestroyed) return
        try {
            CookieManager.getInstance().setAcceptThirdPartyCookies(chessWebView, enabled)
        } catch (_: Throwable) {
        }
    }

    private fun clearOverlayForAuthScreen() {
        hasValidBoardSync = false
        detectedNormRect = null
        cachedDetectedRegion = null
        currentSuggestions = emptyList()
        engineReqGen.incrementAndGet()
        if (this::stockfish.isInitialized) {
            stockfish.stopCurrentSearch()
        }
        val clearUi = Runnable {
            if (this::boardOverlayView.isInitialized) {
                boardOverlayView.setBoardNormRect(null)
                boardOverlayView.updateDisplay(
                    suggestions = emptyList(),
                    evaluation = null,
                    orientation = vision.orientation,
                    showArrows = false,
                    showEvalBar = false,
                    arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
                )
            }
            LiveStateRepository.update {
                it.copy(
                    inAppModeActive = true,
                    analysis = null,
                    statusMessage = "Đang đăng nhập — tạm dừng quét bảo mật"
                )
            }
            if (this::floatingHudView.isInitialized) {
                floatingHudView.render(LiveStateRepository.current)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearUi.run()
        } else {
            mainHandler.post(clearUi)
        }
    }

    private fun extractOriginAndPath(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return UrlSecurityValidator.sanitizeUserChessUrl(rawUrl)?.persistedSafeUrl
    }

    private fun releasePasswordLatchIfNavigatedToGameplay(url: String?) {
        if (!passwordSessionLatched && passwordCooldownUntilElapsedMs == 0L) return
        if (isPasswordInputFocused || UrlSecurityValidator.isSensitiveAuthUrl(url)) return
        val currentOriginPath = extractOriginAndPath(url) ?: return
        val latchedOriginPath = passwordLatchedOriginPath
        if (latchedOriginPath != null && currentOriginPath != latchedOriginPath) {
            passwordSessionLatched = false
            passwordCooldownUntilElapsedMs = 0L
            passwordLatchedOriginPath = null
        }
    }

    private fun isSensitiveAuthState(
        url: String? = if (this::chessWebView.isInitialized && !webViewDestroyed) chessWebView.url else null
    ): Boolean {
        val cooldownActive = passwordCooldownUntilElapsedMs > 0L &&
            SystemClock.elapsedRealtime() < passwordCooldownUntilElapsedMs
        return isPasswordInputFocused ||
            passwordSessionLatched ||
            cooldownActive ||
            UrlSecurityValidator.isSensitiveAuthUrl(url)
    }

    private fun scrubInAppCaptureMemory(releaseBitmap: Boolean = false) {
        captureScrubGen.incrementAndGet()
        val bmp = uiCaptureBitmap
        if (captureMemoryDirty || releaseBitmap) {
            if (bmp != null && !bmp.isRecycled) {
                bmp.eraseColor(0)
            }
            if (transferPixels.isNotEmpty()) {
                transferPixels.fill(0)
            }
            if (workerPixels.isNotEmpty()) {
                workerPixels.fill(0)
            }
            uiThumbScratch48.fill(0)
            prevFrameThumb?.fill(0)
            prevFrameThumb = null
            lastEvaluatedThumb?.fill(0)
            lastEvaluatedThumb = null
            lastFailedProbeThumb?.fill(0)
            lastFailedProbeThumb = null
            settledBaseline?.thumb?.fill(0)
            settledBaseline = null
            captureMemoryDirty = false

            visionHandler?.post {
                if (workerPixels.isNotEmpty()) {
                    workerPixels.fill(0)
                }
                prevFrameThumb?.fill(0)
                prevFrameThumb = null
                lastEvaluatedThumb?.fill(0)
                lastEvaluatedThumb = null
                lastFailedProbeThumb?.fill(0)
                lastFailedProbeThumb = null
                settledBaseline?.thumb?.fill(0)
                settledBaseline = null
            }
        }
        if (releaseBitmap) {
            if (bmp != null && !bmp.isRecycled) {
                bmp.recycle()
            }
            uiCaptureBitmap = null
            uiCaptureCanvas = null
            transferPixels = IntArray(0)
            workerPixels = IntArray(0)
            capW = 0
            capH = 0
        }
    }

    private fun captureAndDispatchFrame() {
        if (!activityResumed || webViewDestroyed || visionBusy.get()) return
        // Privacy guard: permanent FLAG_SECURE is already active on Window; pause capture & scrub RAM on auth/password state
        if (isSensitiveAuthState(chessWebView.url)) {
            scrubInAppCaptureMemory(releaseBitmap = false)
            return
        }
        val vw = chessWebView.width
        val vh = chessWebView.height
        if (vw < 160 || vh < 160) return

        val targetW = min(512, max(384, vw / 2))
        val targetH = ((targetW.toFloat() * vh) / vw).roundToInt().coerceAtLeast(240)

        var bmp = uiCaptureBitmap
        var canvas = uiCaptureCanvas
        if (bmp == null || bmp.isRecycled || bmp.width != targetW || bmp.height != targetH || canvas == null) {
            bmp?.let {
                if (!it.isRecycled) {
                    try { it.eraseColor(0) } catch (_: Throwable) {}
                    it.recycle()
                }
            }
            bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            canvas = Canvas(bmp)
            uiCaptureBitmap = bmp
            uiCaptureCanvas = canvas
            transferPixels = IntArray(targetW * targetH)
            workerPixels = IntArray(targetW * targetH)
            settledBaseline = null
            capW = targetW
            capH = targetH
        }

        captureMemoryDirty = true
        canvas.drawColor(Color.BLACK)
        canvas.save()
        canvas.scale(targetW.toFloat() / vw.toFloat(), targetH.toFloat() / vh.toFloat())
        canvas.translate(-chessWebView.scrollX.toFloat(), -chessWebView.scrollY.toFloat())
        chessWebView.draw(canvas)
        canvas.restore()

        val frameW = capW
        val frameH = capH
        val frameLen = frameW * frameH
        val buf = transferPixels
        if (buf.size < frameLen) return
        bmp.getPixels(buf, 0, frameW, 0, 0, frameW, frameH)

        // Check 48x48 thumb diff BEFORE copying full pixels — eliminates 9–13 MB/s heap churn!
        val now = System.currentTimeMillis()
        val baseline = settledBaseline
        val isGameOver = hasValidBoardSync && gameTracker.position.isGameOver()
        val heartbeatDue = hasValidBoardSync &&
            currentSuggestions.isEmpty() &&
            !modalOccludedActive &&
            !isGameOver &&
            (now - lastHeartbeatMs) >= 650L

        if (baseline != null &&
            !pendingSync &&
            !pendingScrollRelocate &&
            !needsFollowUpCheck &&
            !heartbeatDue
        ) {
            val sampled = extractThumb48Into(buf, frameW, frameH, baseline.norm, uiThumbScratch48)
            if (sampled && maxSquareDiff48(baseline.thumb, uiThumbScratch48) <= 2.1f) {
                return
            }
        }

        var workerBuf = workerPixels
        if (workerBuf.size < frameLen) {
            workerBuf = IntArray(frameLen)
            workerPixels = workerBuf
        }
        val dispatchScrubGen = captureScrubGen.get()
        System.arraycopy(buf, 0, workerBuf, 0, frameLen)
        if (!visionBusy.compareAndSet(false, true)) return

        visionHandler?.post {
            try {
                if (dispatchScrubGen == captureScrubGen.get() && !isPasswordInputFocused) {
                    processCapturedPixels(workerBuf, frameW, frameH)
                }
            } catch (_: Throwable) {
            } finally {
                visionBusy.set(false)
            }
        }
    }

    private fun processCapturedPixels(pixels: IntArray, w: Int, h: Int) {
        val now = System.currentTimeMillis()
        val frameSequence = ++inAppFrameSequence

        if (pendingScrollRelocate && hasValidBoardSync && !pendingSync) {
            pendingScrollRelocate = false
            val relocated = BoardDetector.locateBoard(pixels, w, h)
            if (relocated != null && relocated.size >= 80) {
                cachedDetectedRegion = relocated
                val norm = NormalizedRect(
                    relocated.left.toFloat() / w,
                    relocated.top.toFloat() / h,
                    (relocated.left + relocated.size).toFloat() / w,
                    (relocated.top + relocated.size).toFloat() / h
                )
                detectedNormRect = norm
                val thumb = extractBoardThumb48(pixels, w, h, norm)
                lastEvaluatedThumb = thumb
                settledBaseline = if (thumb != null) SettledBaseline(thumb, norm) else null
                mainHandler.post {
                    boardOverlayView.setBoardNormRect(norm)
                    boardOverlayView.setArrowsSuppressed(false)
                    floatingHudView.avoidBoardOverlap(norm, workspaceContainer.height)
                }
                return
            } else {
                // Board scrolled completely out of viewport: clear stale overlay box & arrows cleanly
                hasValidBoardSync = false
                modalOccludedActive = false
                detectedNormRect = null
                cachedDetectedRegion = null
                currentSuggestions = emptyList()
                engineReqGen.incrementAndGet()
                stockfish.stopCurrentSearch()
                val fullThumb = extractFullFrameThumb48(pixels, w, h)
                lastFailedProbeThumb = fullThumb
                settledBaseline = if (fullThumb != null) SettledBaseline(fullThumb, null) else null
                mainHandler.post {
                    boardOverlayView.setArrowsSuppressed(false)
                    boardOverlayView.setBoardNormRect(null)
                    boardOverlayView.updateDisplay(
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
                            statusMessage = "Đang tự tìm bàn cờ — hãy cuộn về bàn cờ…"
                        )
                    }
                    floatingHudView.render(LiveStateRepository.current)
                }
                return
            }
        }

        if (pendingSync) {
            val isManual = pendingManualSync
            if (!collectForceSyncSample(pixels, w, h, frameSequence)) {
                pendingSync = true
                pendingManualSync = isManual
                return
            }
            pendingSync = false
            pendingManualSync = false
            handleSyncPixels(pixels, w, h, isManualUserSync = isManual)
            forceSyncConsensus.reset()
            staticSinceMs = now
            return
        }

        if (!hasValidBoardSync || detectedNormRect == null) {
            val fullThumb = extractFullFrameThumb48(pixels, w, h)
            val prevFailed = lastFailedProbeThumb
            val staticUnchanged = prevFailed != null &&
                fullThumb != null &&
                maxSquareDiff48(prevFailed, fullThumb) <= 2.5f
            if (staticUnchanged) {
                settledBaseline = SettledBaseline(prevFailed!!, null)
                return
            }
            if (now - lastAutoProbeMs >= 650L) {
                lastAutoProbeMs = now
                val probe = BoardDetector.locateBoard(pixels, w, h)
                if (probe != null && probe.size >= 80) {
                    lastFailedProbeThumb = null
                    cachedDetectedRegion = probe
                    pendingSync = true
                    pendingManualSync = false
                    forceSyncConsensus.reset()
                    staticSinceMs = now
                } else {
                    lastFailedProbeThumb = fullThumb
                    settledBaseline = if (fullThumb != null) SettledBaseline(fullThumb, null) else null
                }
            }
            return
        }

        val norm = detectedNormRect ?: return
        val curThumb = extractBoardThumb48(pixels, w, h, norm) ?: return

        if (modalOccludedActive) {
            val prevEval = lastEvaluatedThumb
            val diff = if (prevEval != null) maxSquareDiff48(prevEval, curThumb) else 999f
            if (diff > 2.2f) {
                val reg = currentRegionForFrame(w, h, norm)
                if (BoardDetector.isCenterModalOccluded(pixels, w, h, reg)) {
                    lastEvaluatedThumb = curThumb
                    settledBaseline = SettledBaseline(curThumb, norm)
                } else {
                    modalOccludedActive = false
                    settledBaseline = null
                    LiveStateRepository.update { it.copy(isModalOccluded = false) }
                    pendingSync = true
                    pendingManualSync = false
                    forceSyncConsensus.reset()
                    staticSinceMs = now
                }
            } else {
                settledBaseline = SettledBaseline(curThumb, norm)
            }
            return
        }

        val prevFrame = prevFrameThumb
        val frameMotion = if (prevFrame != null) maxSquareDiff48(prevFrame, curThumb) else 0f
        prevFrameThumb = curThumb

        if (frameMotion > 4.0f) {
            // Keep settledBaseline unchanged while animating so next frame is guaranteed to dispatch!
            staticSinceMs = now
            return
        }

        val prevEval = lastEvaluatedThumb
        val deltaFromEvaluated = if (prevEval != null) maxSquareDiff48(prevEval, curThumb) else 999f
        val isGameOver = gameTracker.position.isGameOver()
        val heartbeatDue = currentSuggestions.isEmpty() && !isGameOver && (now - lastHeartbeatMs) >= 650L

        if (deltaFromEvaluated > 2.2f || needsFollowUpCheck || heartbeatDue) {
            handleLivePixels(pixels, w, h, norm, curThumb, now, frameSequence)
        } else if (prevEval != null) {
            settledBaseline = SettledBaseline(prevEval, norm)
        }
    }

    private fun fuseRecognitionBoard(
        canonical: IntArray,
        primaryBoard: CharArray,
        squareConfidences: FloatArray,
        overallConfidence: Float,
        trustedBoard: CharArray,
        requireSecondary: Boolean = false,
        orientation: String = vision.orientation
    ): CharArray? {
        if (primaryBoard.size != 64 || squareConfidences.size != 64 || trustedBoard.size != 64) return null
        val secondaryScan = RustChessCore.chessTalScan(
            canonical, DuckVisionEngine.BOARD_SIZE, DuckVisionEngine.BOARD_SIZE,
            orientation == "black"
        )
        val secondaryPosition = secondaryScan?.takeIf { it.score >= 1.0f }?.let {
            ChessPosition.fromFen("${it.fen} w - - 0 1")
        }
        if (requireSecondary && secondaryPosition == null) return null
        return RustChessCore.fuseBoardEvidence(
            trustedBoard = trustedBoard,
            primaryBoard = primaryBoard,
            secondaryBoard = secondaryPosition?.board,
            secondarySquareConfidences = secondaryScan?.squareConfidences,
            secondarySquareMargins = secondaryScan?.squareMargins,
            squareConfidences = squareConfidences,
            overallConfidence = overallConfidence,
            secondaryScore = secondaryScan?.score ?: 0f,
            blackOrientation = orientation == "black"
        )?.takeIf { it.contentEquals(primaryBoard) }
    }

    private fun invalidateStaleBoardAnalysis() {
        if (staleBoardAnalysisInvalidated) return
        staleBoardAnalysisInvalidated = true
        currentSuggestions = emptyList()
        engineReqGen.incrementAndGet()
        stockfish.stopCurrentSearch()
        mainHandler.post {
            boardOverlayView.updateDisplay(
                suggestions = emptyList(),
                evaluation = null,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            LiveStateRepository.update {
                it.copy(analysis = null, statusMessage = "Board changed · verifying recognition")
            }
            floatingHudView.render(LiveStateRepository.current)
        }
    }

    private fun collectForceSyncSample(
        pixels: IntArray,
        w: Int,
        h: Int,
        frameSequence: Long
    ): Boolean {
        val detected = BoardDetector.locateBoard(pixels, w, h)
        if (detected == null || detected.size < 80) {
            forceSyncConsensus.reset()
            LiveStateRepository.update { it.copy(statusMessage = "Force sync: finding the complete chessboard…") }
            return false
        }
        val canonical = vision.cropAndCanonicalize(pixels, w, h, detected.left, detected.top, detected.size)
        val reading = vision.recognizeBestOrientation(canonical, arrowMask = null, preferredOrientation = null)
        val parsed = ChessPosition.fromFen("${reading.boardFen} w - - 0 1")
        if (parsed == null || !parsed.isPlausiblePieceCounts()) {
            forceSyncConsensus.reset()
            LiveStateRepository.update { it.copy(statusMessage = "Force sync: checking piece recognition…") }
            return false
        }
        val trustedBoard = if (hasValidBoardSync) gameTracker.position.board else CharArray(64) { '.' }
        val fused = fuseRecognitionBoard(
            canonical, parsed.board, reading.squareConfidences, reading.confidence,
            trustedBoard, orientation = vision.orientation
        )
        if (fused == null || !fused.contentEquals(parsed.board)) {
            if (!parsed.board.contentEquals(trustedBoard)) invalidateStaleBoardAnalysis()
            forceSyncConsensus.reset()
            LiveStateRepository.update { it.copy(statusMessage = "Force sync: recognizers disagree or a square is uncertain…") }
            return false
        }
        val ready = forceSyncConsensus.observe(frameSequence, reading.boardFen, vision.orientation)
        val count = forceSyncConsensus.consecutiveCount
        LiveStateRepository.update {
            it.copy(statusMessage = "Force sync: validating board and pieces ($count/3)…")
        }
        return ready
    }

    private fun retainTrustedPositionAfterForceSyncFailure(status: String, norm: NormalizedRect? = detectedNormRect) {
        invalidateStaleBoardAnalysis()
        hasValidBoardSync = true
        mainHandler.post {
            if (norm != null) boardOverlayView.setBoardNormRect(norm)
            LiveStateRepository.update {
                it.copy(
                    boardNormRect = norm ?: it.boardNormRect,
                    isModalOccluded = false,
                    statusMessage = status
                )
            }
            floatingHudView.render(LiveStateRepository.current)
        }
        runEngineForCurrentPosition()
    }

    private fun handleSyncPixels(pixels: IntArray, w: Int, h: Int, isManualUserSync: Boolean) {
        val prevBoardFen = gameTracker.position.boardFen()
        val prevWhiteToMove = gameTracker.position.whiteToMove
        val wasSynced = hasValidBoardSync

        // Do NOT clear lastEvaluatedThumb before sync succeeds!
        resetLiveTrackingCache(clearEvaluatedThumb = false)
        val detected = BoardDetector.locateBoard(pixels, w, h)
        if (detected == null || detected.size < 80) {
            if (isManualUserSync && wasSynced) {
                retainTrustedPositionAfterForceSyncFailure("Force sync couldn't locate the board — keeping the last trusted position")
                return
            }
            hasValidBoardSync = false
            modalOccludedActive = false
            detectedNormRect = null
            cachedDetectedRegion = null
            engineReqGen.incrementAndGet()
            stockfish.stopCurrentSearch()
            currentSuggestions = emptyList()
            val fullThumb = extractFullFrameThumb48(pixels, w, h)
            lastFailedProbeThumb = fullThumb
            settledBaseline = if (fullThumb != null) SettledBaseline(fullThumb, null) else null
            mainHandler.post {
                boardOverlayView.setBoardNormRect(null)
                boardOverlayView.updateDisplay(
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
                        statusMessage = "Đang tự tìm bàn cờ — hãy mở ván cờ trên trang web…"
                    )
                }
                floatingHudView.render(LiveStateRepository.current)
            }
            return
        }

        lastFailedProbeThumb = null
        cachedDetectedRegion = detected
        val norm = NormalizedRect(
            detected.left.toFloat() / w,
            detected.top.toFloat() / h,
            (detected.left + detected.size).toFloat() / w,
            (detected.top + detected.size).toFloat() / h
        )
        detectedNormRect = norm

        if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, w, h, detected)) {
            hasValidBoardSync = true
            mainHandler.post { boardOverlayView.setBoardNormRect(norm) }
            enterModalOccludedState(extractBoardThumb48(pixels, w, h, norm), norm)
            return
        }
        modalOccludedActive = false

        val canonical = vision.cropAndCanonicalize(pixels, w, h, detected.left, detected.top, detected.size)
        val opening = vision.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = null)

        if (opening != null) {
            val pos = ChessPosition.fromFen(opening.fen)
            // Opening inference is only a candidate. Require Vision 4.0 and ChessTal
            // to agree on this exact capture before resetting the trusted position.
            val openingVision = vision.recognizeBestOrientation(canonical, null, opening.orientation)
            val visionPosition = ChessPosition.fromFen("${openingVision.boardFen} w - - 0 1")
            val openingAgrees = pos != null && visionPosition != null &&
                pos.board.contentEquals(visionPosition.board)
            val trustedBoard = if (wasSynced) gameTracker.position.board else CharArray(64) { '.' }
            val fused = if (openingAgrees && visionPosition != null) {
                fuseRecognitionBoard(
                    canonical, visionPosition.board, openingVision.squareConfidences,
                    minOf(opening.confidence, openingVision.confidence), trustedBoard,
                    requireSecondary = true, orientation = opening.orientation
                )
            } else null
            if (pos != null && fused != null && fused.contentEquals(pos.board)) {
                vision.calibrate(canonical, pos.boardFen(), opening.orientation, arrowMask = null)
                gameTracker.reset(pos, opening.movesUci.lastOrNull())
                hasValidBoardSync = true
                val thumb = extractBoardThumb48(pixels, w, h, norm)
                lastEvaluatedThumb = thumb
                settledBaseline = if (thumb != null) SettledBaseline(thumb, norm) else null
                val statusMsg = if (opening.movesUci.isEmpty()) {
                    "Đã đồng bộ bàn đầu · Tự học bộ cờ"
                } else {
                    "Đã đồng bộ (${opening.movesUci.size} nước đầu) · Tự học bộ cờ"
                }
                publishPositionUpdate(norm, statusMsg)
                runEngineForCurrentPosition()
                return
            }
        }

        val preferredOri = if (wasSynced && !isManualUserSync) vision.orientation else null
        var rec = vision.recognizeBestOrientation(canonical, null, preferredOri)
        val recognizedPosition = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
        if (recognizedPosition == null || !recognizedPosition.isPlausiblePieceCounts()) {
            if (isManualUserSync && wasSynced) {
                retainTrustedPositionAfterForceSyncFailure("Force sync recognition uncertain — keeping the last trusted position", norm)
            } else {
                LiveStateRepository.update { it.copy(statusMessage = "Recognition uncertain — hold the board steady and sync again") }
            }
            return
        }
        val syncTrustedBoard = if (wasSynced) gameTracker.position.board else CharArray(64) { '.' }
        val syncFusion = fuseRecognitionBoard(
            canonical, recognizedPosition.board, rec.squareConfidences, rec.confidence,
            syncTrustedBoard, orientation = vision.orientation
        )
        if (syncFusion == null || !syncFusion.contentEquals(recognizedPosition.board)) {
            if (!recognizedPosition.board.contentEquals(syncTrustedBoard)) invalidateStaleBoardAnalysis()
            if (isManualUserSync && wasSynced) {
                retainTrustedPositionAfterForceSyncFailure("Force sync rejected: recognizers disagree or a square is uncertain — keeping the last trusted position", norm)
            } else {
                LiveStateRepository.update { it.copy(statusMessage = "Recognition uncertain — Vision and ChessTal must agree") }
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

            if (!synced) {
                val altOri = if (vision.orientation == "white") "black" else "white"
                vision.orientation = altOri
                rec = vision.recognize(canonical, arrowMask = null)
                obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                val altFusion = obsPos?.let {
                    fuseRecognitionBoard(
                        canonical, it.board, rec.squareConfidences, rec.confidence,
                        syncTrustedBoard, orientation = vision.orientation
                    )
                }
                geoHl = if (obsPos != null && altFusion?.contentEquals(obsPos.board) == true) {
                    inferGeometricHighlightMove(obsPos, rec.highlightedPair)
                } else null
                inferredTurn = resolveSyncTurn(
                    boardFen = rec.boardFen,
                    hl = rec.highlightedPair,
                    isManualUserSync = isManualUserSync,
                    prevBoardFen = prevBoardFen,
                    prevWhiteToMove = prevWhiteToMove,
                    wasSynced = wasSynced
                )
                synced = if (obsPos != null && altFusion?.contentEquals(obsPos.board) == true) {
                    gameTracker.resyncPiecePlacement(rec.boardFen, inferredTurn, geoHl?.first, geoHl == null)
                } else false
            }

            if (!synced) {
                if (wasSynced && obsPos != null && !obsPos.board.contentEquals(syncTrustedBoard)) {
                    invalidateStaleBoardAnalysis()
                }
                if (isManualUserSync && wasSynced) {
                    retainTrustedPositionAfterForceSyncFailure(
                        "Force sync couldn't reconcile this position — keeping the last trusted position",
                        norm
                    )
                    return
                }
                hasValidBoardSync = false
                engineReqGen.incrementAndGet()
                stockfish.stopCurrentSearch()
                currentSuggestions = emptyList()
                val fullThumb = extractFullFrameThumb48(pixels, w, h)
                lastFailedProbeThumb = fullThumb
                settledBaseline = if (fullThumb != null) SettledBaseline(fullThumb, null) else null
                mainHandler.post {
                    boardOverlayView.setBoardNormRect(norm)
                    boardOverlayView.updateDisplay(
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
                            statusMessage = "Chưa rõ thế cờ — hãy mở bàn cờ rõ nét và bấm ↻"
                        )
                    }
                    floatingHudView.render(LiveStateRepository.current)
                }
                return
            }
        }

        hasValidBoardSync = true
        val thumb = extractBoardThumb48(pixels, w, h, norm)
        lastEvaluatedThumb = thumb
        settledBaseline = if (thumb != null) SettledBaseline(thumb, norm) else null
        val syncLabel = if (isManualUserSync) {
            "Đã đồng bộ lại (${if (gameTracker.position.whiteToMove) "Lượt Trắng" else "Lượt Đen"})"
        } else {
            "Đã tự đồng bộ giữa ván"
        }
        publishPositionUpdate(norm, syncLabel)
        runEngineForCurrentPosition()
    }

    private fun handleLivePixels(
        pixels: IntArray,
        w: Int,
        h: Int,
        norm: NormalizedRect,
        curThumb: IntArray,
        nowMs: Long,
        frameSequence: Long
    ) {
        lastHeartbeatMs = nowMs
        val region = currentRegionForFrame(w, h, norm)
        if (region.size < 64) return

        if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, w, h, region)) {
            enterModalOccludedState(curThumb, norm)
            return
        }

        liveFrameVerifyCounter++
        if (liveFrameVerifyCounter % 8 == 0) {
            if (!BoardDetector.verifyCachedRegion(pixels, w, h, region)) {
                cachedDetectedRegion = null
                settledBaseline = null
                pendingScrollRelocate = true
                return
            }
        }

        val canonical = vision.cropAndCanonicalize(pixels, w, h, region.left, region.top, region.size)
        // Overlays are never drawn into chessWebView's Canvas, so arrowMask is always null!
        val rec = vision.recognize(canonical, arrowMask = null)
        val observedPosition = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
        if (observedPosition == null || !observedPosition.isPlausiblePieceCounts()) {
            RustChessCore.rejectLiveObservationCandidate()
            pendingConfirmFen = null
            needsFollowUpCheck = true
            settledBaseline = null
            invalidateStaleBoardAnalysis()
            return
        }
        val trustedPosition = gameTracker.position
        val fusedBoard = fuseRecognitionBoard(
            canonical, observedPosition.board, rec.squareConfidences, rec.confidence,
            trustedPosition.board, orientation = vision.orientation
        )
        if (fusedBoard == null || !fusedBoard.contentEquals(observedPosition.board)) {
            RustChessCore.rejectLiveObservationCandidate()
            pendingConfirmFen = null
            needsFollowUpCheck = true
            settledBaseline = null
            if (!observedPosition.board.contentEquals(trustedPosition.board)) {
                invalidateStaleBoardAnalysis()
            }
            return
        }
        val observation = RustChessCore.evaluateLiveObservation(
            frameSequence = frameSequence,
            captureTimestampNs = System.nanoTime(),
            currentBoard = trustedPosition.board,
            observedBoard = observedPosition.board,
            squareConfidences = rec.squareConfidences,
            overallConfidence = rec.confidence,
            blackOrientation = vision.orientation == "black"
        )
        when (observation.status) {
            RustChessCore.OBSERVATION_PENDING -> {
                pendingConfirmFen = rec.boardFen
                needsFollowUpCheck = true
                settledBaseline = null
                if (!observedPosition.board.contentEquals(trustedPosition.board)) {
                    invalidateStaleBoardAnalysis()
                }
                return
            }
            RustChessCore.OBSERVATION_STALE -> {
                RustChessCore.rejectLiveObservationCandidate()
                needsFollowUpCheck = true
                settledBaseline = null
                if (!observedPosition.board.contentEquals(trustedPosition.board)) {
                    invalidateStaleBoardAnalysis()
                }
                return
            }
            RustChessCore.OBSERVATION_INVALID -> {
                RustChessCore.rejectLiveObservationCandidate()
                pendingConfirmFen = null
                needsFollowUpCheck = true
                settledBaseline = null
                if (!observedPosition.board.contentEquals(trustedPosition.board)) {
                    invalidateStaleBoardAnalysis()
                }
                return
            }
            RustChessCore.OBSERVATION_CONFIRMED,
            RustChessCore.OBSERVATION_UNCHANGED -> Unit
            else -> {
                RustChessCore.rejectLiveObservationCandidate()
                pendingConfirmFen = null
                needsFollowUpCheck = true
                settledBaseline = null
                invalidateStaleBoardAnalysis()
                return
            }
        }

        val obsCount = java.lang.Long.bitCount(rec.occupiedBitboard)
        val curCount = java.lang.Long.bitCount(gameTracker.position.occupiedBitboard)
        if (obsCount == 32 && curCount <= 29) {
            RustChessCore.rejectLiveObservationCandidate()
            invalidateStaleBoardAnalysis()
            settledBaseline = null
            pendingSync = true
            return
        }

        if (!RustChessCore.canAcceptLiveTransition(trustedPosition.board, observedPosition.board)) {
            RustChessCore.rejectLiveObservationCandidate()
            pendingConfirmFen = null
            needsFollowUpCheck = true
            settledBaseline = null
            invalidateStaleBoardAnalysis()
            return
        }
        val secondConfirmReady = (pendingConfirmFen != null && pendingConfirmFen == rec.boardFen)
        var res = gameTracker.reconcilePiecePlacement(
            observedBoardFen = rec.boardFen,
            highlightedSquares = rec.highlightedPair,
            singleHighlightSquare = rec.singleHighlightSquare,
            observedWhiteMask = rec.whiteBitboard,
            observedBlackMask = rec.blackBitboard,
            maxSquareMismatches = 1,
            maxPlies = 4,
            allowFuzzyOrMultiPlyCommit = secondConfirmReady
        )

        if (res.outcome == GameStateTracker.Outcome.HOLDING_PIECE) {
            premoveQueuedSinceMs = 0L
            if (holdingPieceSinceMs == 0L) {
                holdingPieceSinceMs = nowMs
            }
            if (nowMs - holdingPieceSinceMs <= 850L) {
                // NEVER set lastEvaluatedThumb = curThumb or settledBaseline on HOLDING_PIECE!
                pendingConfirmFen = null
                consecutiveRejectedFrames = 0
                needsFollowUpCheck = true
                settledBaseline = null
                return
            } else {
                res = GameStateTracker.ReconciliationResult(
                    GameStateTracker.Outcome.REJECTED,
                    gameTracker.position,
                    detail = "Quá thời gian giữ quân (>850ms)"
                )
            }
        } else {
            holdingPieceSinceMs = 0L
        }

        if (res.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED) {
            if (!observedPosition.board.contentEquals(trustedPosition.board)) {
                invalidateStaleBoardAnalysis()
            }
            if (premoveQueuedSinceMs == 0L) {
                premoveQueuedSinceMs = nowMs
            }
            pendingConfirmFen = null
            consecutiveRejectedFrames = 0
            if (nowMs - premoveQueuedSinceMs < 350L) {
                needsFollowUpCheck = true
                settledBaseline = null
            } else {
                needsFollowUpCheck = false
                lastEvaluatedThumb = curThumb
                settledBaseline = SettledBaseline(curThumb, norm)
            }
            mainHandler.post {
                LiveStateRepository.update {
                    it.copy(statusMessage = "Đã đặt Premove · Chờ đối thủ đi")
                }
                floatingHudView.render(LiveStateRepository.current)
            }
            return
        }

        if (res.outcome == GameStateTracker.Outcome.REJECTED && rec.occupiedBitboard != 0L) {
            val occRes = gameTracker.reconcileOccupancyAndColors(
                whiteMask = rec.whiteBitboard,
                blackMask = rec.blackBitboard,
                highlightedSquares = rec.highlightedPair,
                singleHighlightSquare = rec.singleHighlightSquare,
                maxPlies = 4,
                maxMismatches = 1,
                allowFuzzyOrMultiPlyCommit = secondConfirmReady
            )
            if (occRes.outcome == GameStateTracker.Outcome.HOLDING_PIECE) {
                if (holdingPieceSinceMs == 0L) {
                    holdingPieceSinceMs = nowMs
                }
                if (nowMs - holdingPieceSinceMs <= 850L) {
                    pendingConfirmFen = null
                    consecutiveRejectedFrames = 0
                    needsFollowUpCheck = true
                    settledBaseline = null
                    return
                }
            } else if (occRes.outcome == GameStateTracker.Outcome.PREMOVE_QUEUED) {
                if (premoveQueuedSinceMs == 0L) {
                    premoveQueuedSinceMs = nowMs
                }
                pendingConfirmFen = null
                consecutiveRejectedFrames = 0
                if (nowMs - premoveQueuedSinceMs < 350L) {
                    needsFollowUpCheck = true
                    settledBaseline = null
                } else {
                    needsFollowUpCheck = false
                    lastEvaluatedThumb = curThumb
                    settledBaseline = SettledBaseline(curThumb, norm)
                }
                return
            } else {
                res = occRes
            }
        }
        premoveQueuedSinceMs = 0L

        if (res.outcome == GameStateTracker.Outcome.REJECTED && obsCount >= 28) {
            val possibleNewGame = vision.inferOpeningPosition(canonical, maxPlies = 5, arrowMask = null)
            if (possibleNewGame != null &&
                (possibleNewGame.orientation != vision.orientation || possibleNewGame.boardFen != gameTracker.position.boardFen())
            ) {
                val newPos = ChessPosition.fromFen(possibleNewGame.fen)
                val openingVision = vision.recognizeBestOrientation(canonical, null, possibleNewGame.orientation)
                val openingPosition = ChessPosition.fromFen("${openingVision.boardFen} w - - 0 1")
                val openingAgrees = newPos != null && openingPosition != null &&
                    newPos.board.contentEquals(openingPosition.board) &&
                    newPos.board.contentEquals(observedPosition.board)
                val fusedOpening = if (openingAgrees && openingPosition != null) {
                    fuseRecognitionBoard(
                        canonical, openingPosition.board, openingVision.squareConfidences,
                        minOf(possibleNewGame.confidence, openingVision.confidence),
                        trustedPosition.board, requireSecondary = true,
                        orientation = possibleNewGame.orientation
                    )
                } else null
                if (newPos != null && fusedOpening != null && fusedOpening.contentEquals(newPos.board)) {
                    vision.calibrate(canonical, newPos.boardFen(), possibleNewGame.orientation, arrowMask = null)
                    gameTracker.reset(newPos, possibleNewGame.movesUci.lastOrNull())
                    pendingConfirmFen = null
                    holdingPieceSinceMs = 0L
                    premoveQueuedSinceMs = 0L
                    needsFollowUpCheck = false
                    consecutiveRejectedFrames = 0
                    lastEvaluatedThumb = curThumb
                    settledBaseline = SettledBaseline(curThumb, norm)
                    staticSinceMs = nowMs
                    publishPositionUpdate(
                        norm,
                        "Tự nhận ván mới (${if (possibleNewGame.orientation == "white") "Quân Trắng" else "Quân Đen"})"
                    )
                    runEngineForCurrentPosition()
                    return
                }
            }
        }

        when {
            res.needsSecondConfirmation -> {
                if (!observedPosition.board.contentEquals(trustedPosition.board)) {
                    invalidateStaleBoardAnalysis()
                }
                pendingConfirmFen = rec.boardFen
                needsFollowUpCheck = true
                settledBaseline = null
            }
            res.outcome == GameStateTracker.Outcome.UNCHANGED -> {
                val restoreInvalidatedAnalysis = staleBoardAnalysisInvalidated
                pendingConfirmFen = null
                holdingPieceSinceMs = 0L
                premoveQueuedSinceMs = 0L
                needsFollowUpCheck = false
                consecutiveRejectedFrames = 0
                lastEvaluatedThumb = curThumb
                settledBaseline = SettledBaseline(curThumb, norm)
                if (restoreInvalidatedAnalysis) {
                    staleBoardAnalysisInvalidated = false
                    runEngineForCurrentPosition()
                } else if (gameTracker.correctTurnFromHighlight(rec.highlightedPair, rec.singleHighlightSquare)) {
                    publishPositionUpdate(norm, "Đã tự chuẩn hoá lượt đi")
                    runEngineForCurrentPosition()
                }
            }
            res.outcome == GameStateTracker.Outcome.ADVANCED -> {
                pendingConfirmFen = null
                holdingPieceSinceMs = 0L
                premoveQueuedSinceMs = 0L
                needsFollowUpCheck = false
                consecutiveRejectedFrames = 0
                lastEvaluatedThumb = curThumb
                settledBaseline = SettledBaseline(curThumb, norm)
                staticSinceMs = nowMs
                if (rec.boardFen == gameTracker.position.boardFen()) {
                    vision.learnFromConfirmed(canonical, rec.boardFen, rec.squareConfidences, null)
                }
                publishPositionUpdate(norm, "Đã nhận ${res.lastMoveSan ?: res.lastMoveUci ?: ""}")
                runEngineForCurrentPosition()
            }
            else -> {
                RustChessCore.rejectLiveObservationCandidate()
                if (!observedPosition.board.contentEquals(trustedPosition.board)) {
                    invalidateStaleBoardAnalysis()
                }
                pendingConfirmFen = null
                needsFollowUpCheck = true
                settledBaseline = null
                consecutiveRejectedFrames++

                if (!BoardDetector.verifyCachedRegion(pixels, w, h, region)) {
                    if (enableModalOcclusionPause && BoardDetector.isCenterModalOccluded(pixels, w, h, region)) {
                        enterModalOccludedState(curThumb, norm)
                    } else {
                        cachedDetectedRegion = null
                        pendingScrollRelocate = true
                    }
                    return
                }

                val obsPos = ChessPosition.fromFen("${rec.boardFen} w - - 0 1")
                val isPlausible = obsPos != null &&
                    obsPos.isPlausiblePieceCounts() &&
                    (rec.occupiedBitboard == 0L || rec.occupiedBitboard == obsPos.occupiedBitboard)

                if (gameTracker.shouldAutoResync(rec.boardFen, isPlausible, nowMs)) {
                    consecutiveRejectedFrames = 0
                    pendingSync = true
                }
            }
        }
    }

    private fun publishPositionUpdate(norm: NormalizedRect, statusMsg: String) {
        modalOccludedActive = false
        RustChessCore.rejectLiveObservationCandidate()
        staleBoardAnalysisInvalidated = false
        currentSuggestions = emptyList()
        val pos = gameTracker.position
        val checkSq = if (pos.isInCheck(pos.whiteToMove)) {
            val k = pos.kingSquare(pos.whiteToMove)
            if (k >= 0) ChessPosition.squareName(k) else null
        } else null

        mainHandler.post {
            boardOverlayView.setBoardNormRect(norm)
            boardOverlayView.setArrowsSuppressed(false)
            boardOverlayView.updateDisplay(
                suggestions = emptyList(),
                evaluation = null,
                orientation = vision.orientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent
            )
            floatingHudView.avoidBoardOverlap(norm, workspaceContainer.height)
            LiveStateRepository.update {
                it.copy(
                    inAppModeActive = true,
                    isProtectedBlackFrame = false,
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
                    learnedThemeCount = vision.learnedThemeCount,
                    boardNormRect = norm
                )
            }
            floatingHudView.render(LiveStateRepository.current)
        }
    }

    private data class SmartPremove(
        val uci: String,
        val san: String,
        val reason: String
    )

    private fun runEngineForCurrentPosition() {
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
            mainHandler.post {
                if (gameTracker.position.toFen() != expectedFen) return@post
                boardOverlayView.updateDisplay(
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
                            "Chiếu hết · Đang chờ ván mới…"
                        } else {
                            "Hoà cờ · Đang chờ ván mới…"
                        }
                    )
                }
                floatingHudView.render(LiveStateRepository.current)
            }
            return
        }

        val myGen = engineReqGen.incrementAndGet()
        val playerIsWhite = vision.orientation == "white"
        val isPlayerTurn = pos.whiteToMove == playerIsWhite

        val openingKey = if (pos.whiteToMove) cfg.whiteOpeningKey else cfg.blackOpeningKey
        val movetime = if (isPlayerTurn) cfg.movetimeMs else min(cfg.movetimeMs, 140)
        val multipv = if (isPlayerTurn) cfg.moveCount else 1

        stockfish.analyzeAsync(pos, movetime, multipv, cfg.elo) { rawSnap ->
            if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                return@analyzeAsync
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
                val premove = computeSmartPremove(pos, myGen, expectedFen)
                if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                    return@analyzeAsync
                }
                val premoveList = if (premove != null) {
                    listOf(
                        MoveSuggestion(
                            move = premove.uci,
                            san = premove.san,
                            category = MoveCategory.PREMOVE,
                            reason = premove.reason
                        )
                    )
                } else emptyList()
                rawSnap.copy(
                    bestMove = premove?.uci ?: "Chờ đối thủ",
                    bestSan = premove?.san ?: "Chờ đối thủ",
                    suggestions = premoveList,
                    isPremove = premove != null
                )
            }

            currentSuggestions = finalSnap.suggestions

            mainHandler.post {
                if (myGen != engineReqGen.get() || modalOccludedActive || gameTracker.position.toFen() != expectedFen) {
                    return@post
                }
                boardOverlayView.updateDisplay(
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
                        statusMessage = if (isPlayerTurn) {
                            when {
                                topReason.contains("Alien Gambit") -> "$topReason: $moveTxt"
                                topReason == "Trong sách khai cuộc" -> "Sách khai cuộc: $moveTxt"
                                else -> "Gợi ý: $moveTxt"
                            }
                        } else if (finalSnap.isPremove) {
                            topReason.ifEmpty { "Premove sẵn sàng" }
                        } else {
                            "Lượt đối thủ · Đang theo dõi"
                        }
                    )
                }
                floatingHudView.render(LiveStateRepository.current)
            }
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
            // Keep the in-app result callback non-blocking; do not run a nested
            // Stockfish search before publishing the current position's arrows.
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

    private fun inferGeometricHighlightMove(pos: ChessPosition, hl: Pair<Int, Int>?): Pair<String, Boolean>? {
        if (hl == null) return null
        val p1 = pos.pieceAt(hl.first)
        val p2 = pos.pieceAt(hl.second)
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
        if (pos.isInCheck(true)) return true
        if (pos.isInCheck(false)) return false

        val playerIsWhite = vision.orientation == "white"
        val geoHl = inferGeometricHighlightMove(pos, hl)
        if (geoHl != null) {
            val hlNextTurn = geoHl.second
            if (isManualUserSync && wasSynced && boardFen == prevBoardFen &&
                prevWhiteToMove == hlNextTurn && prevWhiteToMove != playerIsWhite
            ) {
                return playerIsWhite
            }
            return hlNextTurn
        }
        return playerIsWhite
    }

    private fun extractThumb48Into(
        pixels: IntArray,
        w: Int,
        h: Int,
        norm: NormalizedRect?,
        dest: IntArray
    ): Boolean {
        val thumbSize = 48
        if (dest.size < thumbSize * thumbSize || w < 32 || h < 32 || pixels.size < w * h) return false
        val left = if (norm != null) (norm.left * w).roundToInt().coerceIn(0, w - 1) else 0
        val top = if (norm != null) (norm.top * h).roundToInt().coerceIn(0, h - 1) else 0
        val right = if (norm != null) (norm.right * w).roundToInt().coerceIn(1, w) else w
        val bottom = if (norm != null) (norm.bottom * h).roundToInt().coerceIn(1, h) else h
        val rw = right - left
        val rh = bottom - top
        if (rw < 32 || rh < 32) return false

        val stepX = rw.toFloat() / thumbSize
        val stepY = rh.toFloat() / thumbSize
        for (y in 0 until thumbSize) {
            val py = (top + (y + 0.5f) * stepY).toInt().coerceIn(0, h - 1)
            val rowOff = py * w
            val dstOff = y * thumbSize
            for (x in 0 until thumbSize) {
                val px = (left + (x + 0.5f) * stepX).toInt().coerceIn(0, w - 1)
                dest[dstOff + x] = pixels[rowOff + px]
            }
        }
        return true
    }

    private fun extractFullFrameThumb48(pixels: IntArray, w: Int, h: Int): IntArray? {
        val small = IntArray(48 * 48)
        return if (extractThumb48Into(pixels, w, h, null, small)) small else null
    }

    private fun extractBoardThumb48(pixels: IntArray, w: Int, h: Int, norm: NormalizedRect): IntArray? {
        val small = IntArray(48 * 48)
        return if (extractThumb48Into(pixels, w, h, norm, small)) small else null
    }

    private fun maxSquareDiff48(a: IntArray, b: IntArray): Float {
        var maxSq = 0f
        for (sr in 0 until 8) {
            val yBase = sr * 6
            for (sc in 0 until 8) {
                val xBase = sc * 6
                var sqSum = 0
                for (dy in 1..4) {
                    val rowOff = (yBase + dy) * 48 + xBase
                    for (dx in 1..4) {
                        val c1 = a[rowOff + dx]
                        val c2 = b[rowOff + dx]
                        sqSum += abs(((c1 shr 16) and 0xFF) - ((c2 shr 16) and 0xFF)) +
                            abs(((c1 shr 8) and 0xFF) - ((c2 shr 8) and 0xFF)) +
                            abs((c1 and 0xFF) - (c2 and 0xFF))
                    }
                }
                val sqMean = sqSum / 48f
                if (sqMean > maxSq) maxSq = sqMean
            }
        }
        return maxSq
    }

    private fun makeSitePill(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E8EBE2"))
            background = pillBg(active = false)
            setPadding(dp(10), dp(3), dp(10), dp(3))
            setOnClickListener { onClick() }
        }
    }

    private fun refreshTopSitePills(url: String?) {
        if (!this::chessComPill.isInitialized) return
        val kind = UrlSecurityValidator.classifySiteOrigin(url)
        val isChessCom = kind is UrlSecurityValidator.SiteOriginKind.ChessCom
        val isLichess = kind is UrlSecurityValidator.SiteOriginKind.Lichess
        val isCustom = kind is UrlSecurityValidator.SiteOriginKind.Custom

        chessComPill.background = pillBg(isChessCom)
        chessComPill.setTextColor(Color.parseColor(if (isChessCom) "#D9FF61" else "#E8EBE2"))

        lichessPill.background = pillBg(isLichess)
        lichessPill.setTextColor(Color.parseColor(if (isLichess) "#D9FF61" else "#E8EBE2"))

        customUrlPill.background = pillBg(isCustom)
        customUrlPill.setTextColor(Color.parseColor(if (isCustom) "#D9FF61" else "#E8EBE2"))
        customUrlPill.text = if (kind is UrlSecurityValidator.SiteOriginKind.Custom) {
            UrlSecurityValidator.formatVisibleDomainLabel(kind.host, maxLen = 22)
        } else {
            "URL"
        }
    }

    private fun pillBg(active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(if (active) "#242F19" else "#1D2318"))
            cornerRadius = dp(8).toFloat()
            setStroke(dp(1), Color.parseColor(if (active) "#D9FF61" else "#34402B"))
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_INITIAL_URL = "extra_initial_url"
        const val URL_CHESS_COM = "https://www.chess.com/play/online"
        const val URL_LICHESS = "https://lichess.org/"
        private const val PASSWORD_CAPTURE_COOLDOWN_MS = 20_000L

        @Volatile
        private var lastRendererCrashElapsedMs = -1L

        fun launch(context: Context, initialUrl: String? = null, fromService: Boolean = false) {
            val intent = Intent(context, InAppChessActivity::class.java).apply {
                if (!initialUrl.isNullOrBlank()) {
                    putExtra(EXTRA_INITIAL_URL, initialUrl)
                }
                if (fromService) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            }
            context.startActivity(intent)
        }
    }
}
