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
import com.duckchess.live.chess.RustChessCore
import com.duckchess.live.config.SettingsListener
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.engine.StockfishUciEngine
import com.duckchess.live.model.AnalysisSnapshot
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.NormalizedRect
import com.duckchess.live.overlay.BoardOverlayView
import com.duckchess.live.overlay.FloatingHudView
import com.duckchess.live.security.UrlSecurityValidator
import com.duckchess.live.security.WebSessionCleaner
import com.duckchess.live.service.LiveAnalyzerService
import com.duckchess.live.service.NativeLivePipeline
import java.io.ByteArrayInputStream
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
    private val nativeSessionId = System.nanoTime().coerceAtLeast(1L)
    @Volatile private var currentPosition: ChessPosition = ChessPosition.start()
    @Volatile private var currentOrientation: String = "white"
    @Volatile private var currentBoardGeneration: Long = 0L
    @Volatile private var lastMoveUci: String? = null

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

    private var analysisThread: HandlerThread? = null
    private var analysisHandler: Handler? = null
    private val analysisBusy = AtomicBoolean(false)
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
        LiveStateRepository.update { it.copy(learnedThemeCount = 0) }
    }

    private val captureTickRunnable = object : Runnable {
        override fun run() {
            if (!activityResumed) return
            var nextDelay = 90L
            try {
                val now = System.currentTimeMillis()
                nextDelay = when {
                    modalOccludedActive && !pendingSync && !pendingScrollRelocate -> 750L
                    hasValidBoardSync && !pendingSync && !pendingScrollRelocate && currentPosition.isGameOver() -> 380L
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
        NativeLivePipeline.reset(nativeSessionId)
        val thread = HandlerThread("duckchess-inapp-rust-pipeline").apply { start() }
        analysisThread = thread
        analysisHandler = Handler(thread.looper)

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
                learnedThemeCount = LiveStateRepository.current.learnedThemeCount,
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
        analysisHandler?.removeCallbacksAndMessages(null)
        analysisThread?.quitSafely()
        analysisThread = null
        analysisHandler = null
        stockfish.shutdown()
        NativeLivePipeline.destroy(nativeSessionId)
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
            analysisHandler?.post {
                if (activityResumed &&
                    hasValidBoardSync &&
                    !modalOccludedActive &&
                    !currentPosition.isGameOver()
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
        pendingManualSync = true
        pendingSync = true
        pendingScrollRelocate = true
        engineReqGen.incrementAndGet()
        NativeLivePipeline.forceSync(nativeSessionId, true)
        NativeLivePipeline.invalidateEngine(nativeSessionId)
        stockfish.stopCurrentSearch()
        currentSuggestions = emptyList()
        LiveStateRepository.update { it.copy(analysis = null, statusMessage = "Force sync · scanning the complete board in Rust…") }
    }

    private fun resetLiveTrackingCache(clearEvaluatedThumb: Boolean = true) {
        prevFrameThumb = null
        if (clearEvaluatedThumb) {
            lastEvaluatedThumb = null
            settledBaseline = null
        }
        needsFollowUpCheck = false
        consecutiveRejectedFrames = 0
        pendingConfirmFen = null
        mainHandler.post { boardOverlayView.setArrowsSuppressed(false) }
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
                    orientation = currentOrientation,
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

            analysisHandler?.post {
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
        if (!activityResumed || webViewDestroyed || analysisBusy.get()) return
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
        val isGameOver = hasValidBoardSync && currentPosition.isGameOver()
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
        if (!analysisBusy.compareAndSet(false, true)) return

        analysisHandler?.post {
            try {
                if (dispatchScrubGen == captureScrubGen.get() && !isPasswordInputFocused) {
                    processCapturedPixels(workerBuf, frameW, frameH)
                }
            } catch (_: Throwable) {
            } finally {
                analysisBusy.set(false)
            }
        }
    }

    private fun processCapturedPixels(pixels: IntArray, w: Int, h: Int) {
        if (w <= 0 || h <= 0 || pixels.size.toLong() != w.toLong() * h) return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val sequence = ++inAppFrameSequence
        val force = pendingSync || pendingManualSync || pendingScrollRelocate
        val result = NativeLivePipeline.processFrame(
            nativeSessionId, pixels, w, h, sequence, nowMs, force, settingsStore.settings.playerSide
        )
        if (result == null) {
            LiveStateRepository.update { it.copy(captureDiagnostics = "Rust live pipeline did not return a frame result") }
            needsFollowUpCheck = true
            return
        }
        if (result.status == "STALE") return

        val norm = if (result.size > 0) {
            NormalizedRect(
                (result.left.toFloat() / w).coerceIn(0f, 1f),
                (result.top.toFloat() / h).coerceIn(0f, 1f),
                ((result.left + result.size).toFloat() / w).coerceIn(0f, 1f),
                ((result.top + result.size).toFloat() / h).coerceIn(0f, 1f)
            )
        } else detectedNormRect

        if (result.accepted && result.fen.isNotBlank()) {
            val parsed = ChessPosition.fromFen(result.fen)
            if (parsed == null) {
                needsFollowUpCheck = true
                return
            }
            val changed = currentPosition.toFen() != result.fen
            val generationChanged = currentBoardGeneration != result.generation
            if (changed || generationChanged) {
                engineReqGen.incrementAndGet()
                NativeLivePipeline.invalidateEngine(nativeSessionId)
                stockfish.stopCurrentSearch()
                currentSuggestions = emptyList()
                activeEngineRequestGeneration = 0L
                activeEngineBoardGeneration = 0L
                activeEngineFen = ""
                lastMoveUci = result.moves.lastOrNull() ?: lastMoveUci
            }
            currentPosition = parsed
            currentOrientation = if (result.orientation == "black") "black" else "white"
            currentBoardGeneration = result.generation
            detectedNormRect = norm
            hasValidBoardSync = true
            modalOccludedActive = false
            pendingSync = false
            pendingManualSync = false
            pendingScrollRelocate = false
            pendingConfirmFen = null
            needsFollowUpCheck = false
            consecutiveRejectedFrames = 0
            staticSinceMs = System.currentTimeMillis()
            lastHeartbeatMs = staticSinceMs
            val thumb = extractThumb48(pixels, w, h, norm)
            if (thumb != null) {
                lastEvaluatedThumb = thumb
                settledBaseline = SettledBaseline(thumb, norm)
            }
            val message = when {
                changed && result.moves.size == 1 -> "Đã nhận nước đi " + result.moves.first()
                changed && result.moves.size == 2 -> "Đã đồng bộ hai nước đi · " + result.moves.joinToString(" ")
                changed -> "Đã đồng bộ bàn cờ"
                else -> "Bàn cờ ổn định · Đang theo dõi"
            }
            publishPositionUpdate(norm ?: NormalizedRect(0f, 0f, 1f, 1f), message)
            if (changed || generationChanged || activeEngineBoardGeneration != result.generation) {
                runEngineForCurrentPosition()
            }
            return
        }

        if (norm != null) {
            detectedNormRect = norm
            mainHandler.post { boardOverlayView.setBoardNormRect(norm) }
        }
        if (result.requestNudge) mainHandler.post { boardOverlayView.nudgeCompositorFlush() }
        if (result.requestSync) {
            pendingSync = true
            pendingManualSync = false
            NativeLivePipeline.forceSync(nativeSessionId, false)
        }
        needsFollowUpCheck = result.status != "UNCHANGED"

        if (result.status == "NO_BOARD" && pendingScrollRelocate) {
            hasValidBoardSync = false
            detectedNormRect = null
            currentSuggestions = emptyList()
            mainHandler.post {
                boardOverlayView.setBoardNormRect(null)
                boardOverlayView.setArrowsSuppressed(false)
                boardOverlayView.updateDisplay(
                    suggestions = emptyList(), evaluation = null, orientation = currentOrientation,
                    showArrows = settingsStore.settings.showOverlayArrows,
                    showEvalBar = false,
                    arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent,
                    nativeCoordinates = FloatArray(0)
                )
            }
        }
        val message = when (result.status) {
            "NO_BOARD" -> "Đang tìm bàn cờ trong trang web…"
            "LOW_CONFIDENCE" -> "Độ tin cậy nhận dạng thấp · Đang lấy khung hình mới"
            "LOW_CHANGED_SQUARE_CONFIDENCE" -> "Ô cờ đang tranh chấp · Chờ điểm ảnh rõ hơn"
            "UNCHANGED_DISPUTED" -> "Ô cờ chưa rõ · Đang phục hồi đồng bộ"
            "AMBIGUOUS" -> "Nước đi chưa rõ · Giữ nguyên vị trí đã xác nhận"
            "DISPUTED" -> "Phát hiện bất đồng · Giữ vị trí đáng tin cậy"
            else -> "Nhận dạng · " + result.status.lowercase().replace('_', ' ')
        }
        LiveStateRepository.update {
            it.copy(
                statusMessage = message,
                captureDiagnostics = result.diagnostics,
                boardNormRect = norm ?: it.boardNormRect
            )
        }
    }

    private fun extractThumb48(pixels: IntArray, w: Int, h: Int, norm: NormalizedRect?): IntArray? {
        val result = IntArray(48 * 48)
        return if (extractThumb48Into(pixels, w, h, norm, result)) result else null
    }

    private fun extractThumb48Into(
        pixels: IntArray, w: Int, h: Int, norm: NormalizedRect?, output: IntArray
    ): Boolean {
        if (w <= 0 || h <= 0 || pixels.size.toLong() != w.toLong() * h || output.size < 48 * 48) return false
        val left = if (norm == null) 0 else (norm.left * w).toInt().coerceIn(0, w - 1)
        val top = if (norm == null) 0 else (norm.top * h).toInt().coerceIn(0, h - 1)
        val right = if (norm == null) w else (norm.right * w).toInt().coerceIn(left + 1, w)
        val bottom = if (norm == null) h else (norm.bottom * h).toInt().coerceIn(top + 1, h)
        val regionW = right - left
        val regionH = bottom - top
        for (y in 0 until 48) {
            val sy = (top + (y + 0.5f) * regionH / 48f).toInt().coerceIn(top, bottom - 1)
            for (x in 0 until 48) {
                val sx = (left + (x + 0.5f) * regionW / 48f).toInt().coerceIn(left, right - 1)
                output[y * 48 + x] = pixels[sy * w + sx]
            }
        }
        return true
    }

    private fun maxSquareDiff48(a: IntArray, b: IntArray): Float {
        if (a.size != 2304 || b.size != 2304) return Float.POSITIVE_INFINITY
        var maxMean = 0f
        for (blockY in 0 until 8) for (blockX in 0 until 8) {
            var sum = 0f
            for (y in 0 until 6) for (x in 0 until 6) {
                val index = (blockY * 6 + y) * 48 + blockX * 6 + x
                val ca = a[index]
                val cb = b[index]
                val dr = ((ca shr 16) and 255) - ((cb shr 16) and 255)
                val dg = ((ca shr 8) and 255) - ((cb shr 8) and 255)
                val db = (ca and 255) - (cb and 255)
                sum += (dr * dr + dg * dg + db * db) / 3f
            }
            maxMean = max(maxMean, sum / 36f)
        }
        return kotlin.math.sqrt(maxMean)
    }

    private fun publishPositionUpdate(norm: NormalizedRect, statusMsg: String) {
        staleBoardAnalysisInvalidated = false
        val position = currentPosition
        mainHandler.post {
            boardOverlayView.setBoardNormRect(norm)
            boardOverlayView.setArrowsSuppressed(false)
            val coordinates = NativeLivePipeline.arrowCoordinates(
                nativeSessionId, currentBoardGeneration, position.toFen(), currentOrientation == "black",
                currentSuggestions.map { it.move }.toTypedArray()
            )
            boardOverlayView.updateDisplay(
                suggestions = currentSuggestions,
                evaluation = LiveStateRepository.current.analysis?.evaluation,
                orientation = currentOrientation,
                showArrows = settingsStore.settings.showOverlayArrows,
                showEvalBar = settingsStore.settings.showOverlayEvalBar,
                arrowOpacityPercent = settingsStore.settings.arrowOpacityPercent,
                nativeCoordinates = coordinates
            )
            floatingHudView.avoidBoardOverlap(norm, workspaceContainer.height)
            LiveStateRepository.update {
                it.copy(
                    inAppModeActive = true,
                    isProtectedBlackFrame = false,
                    isModalOccluded = false,
                    fen = position.toFen(),
                    boardFen = position.boardFen(),
                    orientation = currentOrientation,
                    whiteToMove = position.whiteToMove,
                    fullmoveNumber = position.fullmoveNumber,
                    lastMoveUci = lastMoveUci,
                    checkSquare = null,
                    analysis = null,
                    statusMessage = statusMsg,
                    boardNormRect = norm
                )
            }
            floatingHudView.render(LiveStateRepository.current)
        }
    }

    private var activeEngineRequestGeneration = 0L
    private var activeEngineBoardGeneration = 0L
    private var activeEngineFen = ""

    private fun runEngineForCurrentPosition() {
        if (modalOccludedActive || !hasValidBoardSync) return
        val position = currentPosition
        val expectedFen = position.toFen()
        val boardGeneration = currentBoardGeneration
        if (boardGeneration <= 0L) return
        val cfg = settingsStore.settings
        val playerIsWhite = when (cfg.playerSide) {
            "white" -> true
            "black" -> false
            else -> currentOrientation == "white"
        }
        val playerTurn = position.whiteToMove == playerIsWhite
        val continuous = cfg.thinkingLevel == "maximum" || cfg.thinkingLevel == "ultra"
        val movetime = when (cfg.thinkingLevel) {
            "fast" -> if (playerTurn) 200 else 100
            "maximum" -> 30_000
            "ultra" -> 120_000
            else -> if (playerTurn) cfg.movetimeMs else min(cfg.movetimeMs, 140)
        }
        val multipv = if (continuous || !playerTurn || cfg.thinkingLevel == "fast") 1
            else cfg.moveCount.coerceIn(1, 6)
        val elo = if (continuous) null else cfg.elo
        val request = NativeLivePipeline.beginEngineSearch(nativeSessionId, boardGeneration, expectedFen)
        if (request <= 0L) return
        val localGeneration = engineReqGen.incrementAndGet()
        activeEngineRequestGeneration = request
        activeEngineBoardGeneration = boardGeneration
        activeEngineFen = expectedFen

        stockfish.analyzeAsync(
            pos = position,
            movetimeMs = movetime,
            multipv = multipv,
            elo = elo,
            continuous = continuous,
            onUpdate = { snap ->
                publishNativeEngineSnapshot(snap, request, localGeneration, boardGeneration, expectedFen, playerTurn, false)
            },
            onResult = { snap ->
                publishNativeEngineSnapshot(snap, request, localGeneration, boardGeneration, expectedFen, playerTurn, true)
            }
        )
    }

    private fun publishNativeEngineSnapshot(
        raw: AnalysisSnapshot,
        request: Long,
        localGeneration: Long,
        boardGeneration: Long,
        fen: String,
        playerTurn: Boolean,
        finalResult: Boolean
    ) {
        if (localGeneration != engineReqGen.get() || currentPosition.toFen() != fen ||
            currentBoardGeneration != boardGeneration ||
            !NativeLivePipeline.acceptsEngineResult(nativeSessionId, request, boardGeneration, fen)
        ) return
        val cfg = settingsStore.settings
        val fresh = if (playerTurn) raw.suggestions.take(cfg.moveCount.coerceIn(1, 6)) else emptyList()
        val previous = LiveStateRepository.current.analysis?.takeIf { it.fen == fen }?.suggestions.orEmpty()
        val suggestions = if (playerTurn && fresh.isEmpty() && previous.isNotEmpty()) previous else fresh
        currentSuggestions = suggestions
        val coordinates = NativeLivePipeline.arrowCoordinates(
            nativeSessionId, boardGeneration, fen, currentOrientation == "black",
            suggestions.map { it.move }.toTypedArray()
        )
        val snapshot = raw.copy(
            bestMove = if (playerTurn) suggestions.firstOrNull()?.move ?: raw.bestMove else "Waiting for opponent",
            bestSan = if (playerTurn) suggestions.firstOrNull()?.san ?: raw.bestSan else "Waiting for opponent",
            suggestions = suggestions
        )
        val status = when {
            !playerTurn && cfg.thinkingLevel in setOf("maximum", "ultra") -> "Đang phân tích liên tục · Depth " + raw.depth
            !playerTurn -> "Đến lượt đối thủ · Đang theo dõi"
            cfg.thinkingLevel in setOf("maximum", "ultra") -> "Đang phân tích liên tục · Depth " + raw.depth
            finalResult -> "Đã có gợi ý · Depth " + raw.depth
            else -> "Đang phân tích · Depth " + raw.depth
        }
        LiveStateRepository.update {
            it.copy(analysis = snapshot, statusMessage = status, engineStatus = stockfish.engineStatus)
        }
        mainHandler.post {
            if (localGeneration != engineReqGen.get() || currentPosition.toFen() != fen ||
                currentBoardGeneration != boardGeneration ||
                !NativeLivePipeline.acceptsEngineResult(nativeSessionId, request, boardGeneration, fen)
            ) return@post
            boardOverlayView.updateDisplay(
                suggestions = suggestions,
                evaluation = raw.evaluation,
                orientation = currentOrientation,
                showArrows = cfg.showOverlayArrows,
                showEvalBar = cfg.showOverlayEvalBar,
                arrowOpacityPercent = cfg.arrowOpacityPercent,
                nativeCoordinates = coordinates
            )
            floatingHudView.render(LiveStateRepository.current)
        }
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
