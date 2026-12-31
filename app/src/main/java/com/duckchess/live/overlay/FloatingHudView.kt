package com.duckchess.live.overlay

import android.content.Context
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.duckchess.live.R
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.chess.OpeningEntry
import com.duckchess.live.config.SettingsStore
import androidx.core.content.ContextCompat
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.model.NormalizedRect
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Minimalist, 100% auto-detecting draggable floating HUD (supports BOTH system WindowManager overlay
 * over external apps AND in-process FrameLayout container inside InAppChessActivity):
 * - Expanded Pill: DuckChess badge, evaluation, sync, quick settings, collapse and stop controls
 * - Optional FLAG_SECURE rescue banner when external chess app blocks MediaProjection
 * - Collapsed Bubble: 48dp DuckChess badge logo, tap to expand
 */
class FloatingHudView(
    context: Context,
    private val windowManager: WindowManager?,
    private val windowLayoutParams: WindowManager.LayoutParams?,
    private val settingsStore: SettingsStore,
    private val callbacks: Callbacks
) : LinearLayout(context) {

    interface Callbacks {
        fun onSyncClicked()
        fun onStopClicked()
        fun onOpenInAppWebClicked() {}
        fun onHudDragStateChanged(dragging: Boolean) {}
    }

    private val pillRoot: LinearLayout
    private val blackScreenBanner: TextView
    private val bubbleRoot: LinearLayout
    private val quickPanel = LinearLayout(context)
    private val summaryText: TextView
    private val depthText: TextView
    private val statusText: TextView
    private val eloTitle: TextView
    private val eloLabel: TextView
    private val eloSeek: SeekBar
    private val arrowsCb: CheckBox
    private val evalBarCb: CheckBox
    private val autoPlayCb: CheckBox
    private val whiteOpeningBtn: TextView
    private val blackOpeningBtn: TextView
    private val sideAutoBtn: TextView
    private val sideWhiteBtn: TextView
    private val sideBlackBtn: TextView
    private val openingDropdownScroll: ScrollView
    private val openingDropdownList: LinearLayout
    private val syncButton: ImageButton
    private var syncRotationAnimator: ObjectAnimator? = null
    private var syncing = false

    private var isCollapsed = false
    private var isQuickOpen = false
    private var activeOpeningPickerSide: String? = null // "white", "black", or null
    private var isTrackingEloSeek = false
    private var lastLoggedActivityLabel: String? = null

    private val touchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val tmpScreenLoc = IntArray(2)
    private var dragInitX = 0
    private var dragInitY = 0
    private var dragDownRawX = 0f
    private var dragDownRawY = 0f
    private var isDraggingHud = false
    private var hasUserPositionedHud = false
    private var touchStartedOnSeekBar = false

    private fun setHudDragging(dragging: Boolean) {
        if (isDraggingHud == dragging) return
        isDraggingHud = dragging
        if (dragging) hasUserPositionedHud = true
        callbacks.onHudDragStateChanged(dragging)
    }

    private val expandedBg = GradientDrawable().apply {
        setColor(Color.argb(252, 20, 24, 18))
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), Color.parseColor("#778E37"))
    }

    init {
        orientation = VERTICAL
        background = expandedBg
        setPadding(dp(8), dp(6), dp(8), dp(6))

        // 1. Expanded Pill Row
        pillRoot = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val logo = ImageView(context).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        pillRoot.addView(logo, LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(7) })

        val infoCol = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        summaryText = TextView(context).apply {
            text = "… · -"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 12.5f
            paint.isFakeBoldText = true
        }
        depthText = TextView(context).apply {
            text = ""
            setTextColor(Color.parseColor("#8F9A83"))
            textSize = 8f
            visibility = View.GONE
            maxLines = 1
        }
        statusText = TextView(context).apply {
            text = "Tap Sync to refresh"
            setTextColor(Color.parseColor("#9DA893"))
            textSize = 9.5f
            maxLines = 4
            maxWidth = dp(260)
            ellipsize = TextUtils.TruncateAt.END
        }
        infoCol.addView(summaryText)
        infoCol.addView(depthText)
        infoCol.addView(statusText)
        pillRoot.addView(infoCol, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(8)
        })

        syncButton = makeActionBtn(R.drawable.ic_sync, "#D9FF61", "Force Sync") { callbacks.onSyncClicked() }
        val gearBtn = makeActionBtn(R.drawable.ic_settings, "#E8EBE2", "Quick settings") {
            isQuickOpen = !isQuickOpen
            if (!isQuickOpen) {
                activeOpeningPickerSide = null
                openingDropdownScroll.visibility = View.GONE
            }
            quickPanel.visibility = if (isQuickOpen) View.VISIBLE else View.GONE
            refreshLayoutSafe()
        }
        val minBtn = makeActionBtn(R.drawable.ic_minimize, "#E8EBE2", "Collapse") { setCollapsed(true) }
        val closeBtn = makeActionBtn(R.drawable.ic_close, "#FF7A70", "Stop") { callbacks.onStopClicked() }

        pillRoot.addView(syncButton)
        pillRoot.addView(gearBtn)
        pillRoot.addView(minBtn)
        pillRoot.addView(closeBtn)
        addView(pillRoot)

        // 1b. Rescue banner when external chess app blocks screen capture via FLAG_SECURE
        blackScreenBanner = TextView(context).apply {
            text = "Chess app blocks screen capture · Open chess website"
            setTextColor(Color.parseColor("#FFE082"))
            textSize = 10.5f
            paint.isFakeBoldText = true
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setCompoundDrawablesWithIntrinsicBounds(ContextCompat.getDrawable(context, R.drawable.ic_warning)?.apply {
                setTint(Color.parseColor("#FFE082"))
            }, null, null, null)
            compoundDrawablePadding = dp(6)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#2B1D12"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#FFB74D"))
            }
            setOnClickListener { callbacks.onOpenInAppWebClicked() }
        }
        addView(
            blackScreenBanner,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(5)
            }
        )

        // 2. Quick Settings Popover (Elo + Toggles — 100% auto orientation & board region)
        quickPanel.apply {
            orientation = VERTICAL
            visibility = View.GONE
            setPadding(dp(4), dp(6), dp(4), dp(2))
        }
        val eloRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        eloTitle = TextView(context).apply {
            text = "ELO: "
            setTextColor(Color.parseColor("#9DA893"))
            textSize = 11f
        }
        eloLabel = TextView(context).apply {
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 11f
            paint.isFakeBoldText = true
        }
        eloRow.addView(eloTitle)
        eloRow.addView(eloLabel)
        quickPanel.addView(eloRow)

        val initSettings = settingsStore.settings
        val initProgress = ((initSettings.elo ?: 3200) - 200) / 50
        eloLabel.text = if (initSettings.elo == null) "Maximum" else "${initSettings.elo}"
        eloSeek = SeekBar(context).apply {
            max = (3200 - 200) / 50
            progress = initProgress.coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = 200 + p * 50
                    eloLabel.text = if (v >= 3200) "Maximum" else "$v"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isTrackingEloSeek = true
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isTrackingEloSeek = false
                    val p = sb?.progress ?: return
                    val v = 200 + p * 50
                    val nextElo = if (v >= 3200) null else v.coerceIn(200, 3190)
                    eloLabel.text = if (nextElo == null) "Maximum" else "$nextElo"
                    if (settingsStore.settings.elo != nextElo) {
                        settingsStore.update { it.copy(elo = nextElo) }
                    }
                }
            })
        }
        quickPanel.addView(eloSeek, LayoutParams(dp(210), LayoutParams.WRAP_CONTENT))

        val togglesRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        arrowsCb = CheckBox(context).apply {
            text = "Arrows"
            isChecked = initSettings.showOverlayArrows
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 11f
            setOnCheckedChangeListener { _, checked ->
                settingsStore.update { it.copy(showOverlayArrows = checked) }
            }
        }
        evalBarCb = CheckBox(context).apply {
            text = "Eval Bar"
            isChecked = initSettings.showOverlayEvalBar
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 11f
            setOnCheckedChangeListener { _, checked ->
                settingsStore.update { it.copy(showOverlayEvalBar = checked) }
            }
        }
        togglesRow.addView(arrowsCb)
        togglesRow.addView(evalBarCb)
        quickPanel.addView(togglesRow)
        autoPlayCb = CheckBox(context).apply {
            text = "Auto Play (bot games only)"
            isChecked = initSettings.autoPlayEnabled
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 11f
            setOnCheckedChangeListener { _, checked ->
                settingsStore.update { it.copy(autoPlayEnabled = checked) }
            }
        }
        quickPanel.addView(autoPlayCb)
        quickPanel.addView(TextView(context).apply {
            text = "Accessibility taps the suggested source and destination squares. Vision remains active and verifies the resulting position."
            setTextColor(Color.parseColor("#9DA893"))
            textSize = 9f
            maxWidth = dp(260)
        })

        quickPanel.addView(TextView(context).apply {
            text = "YOUR PLAYING SIDE"
            setTextColor(Color.parseColor("#9DA893"))
            textSize = 10.5f
            paint.isFakeBoldText = true
            setPadding(dp(2), dp(7), 0, dp(2))
        })
        val sideRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sideAutoBtn = makeSideOptionButton("Auto", "auto")
        sideWhiteBtn = makeSideOptionButton("White", "white")
        sideBlackBtn = makeSideOptionButton("Black", "black")
        sideRow.addView(sideAutoBtn, LayoutParams(0, dp(30), 1f).apply { marginEnd = dp(4) })
        sideRow.addView(sideWhiteBtn, LayoutParams(0, dp(30), 1f).apply { marginEnd = dp(4) })
        sideRow.addView(sideBlackBtn, LayoutParams(0, dp(30), 1f))
        quickPanel.addView(sideRow)
        refreshPlayerSideSelector()

        // Compact White & Black Opening selectors (overlay-safe inline dropdown — no BadTokenException!)
        whiteOpeningBtn = makeOpeningSelectorButton()
        blackOpeningBtn = makeOpeningSelectorButton()

        quickPanel.addView(makeOpeningRow("White:", whiteOpeningBtn) {
            toggleOpeningDropdown("white")
        })
        quickPanel.addView(makeOpeningRow("Black:", blackOpeningBtn) {
            toggleOpeningDropdown("black")
        })

        openingDropdownList = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        openingDropdownScroll = ScrollView(context).apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = true
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#11150E"))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.parseColor("#475736"))
            }
            setOnTouchListener { v, _ ->
                v.parent?.requestDisallowInterceptTouchEvent(true)
                false
            }
            addView(openingDropdownList)
        }
        quickPanel.addView(
            openingDropdownScroll,
            LayoutParams(dp(232), dp(146)).apply { topMargin = dp(5) }
        )
        refreshOpeningSelectorLabels()

        if (windowManager != null) {
            val openInAppBtn = TextView(context).apply {
                text = "Open Chess.com / Lichess in DuckChess+"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#D9FF61"))
                textSize = 10.8f
                paint.isFakeBoldText = true
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setCompoundDrawablesWithIntrinsicBounds(ContextCompat.getDrawable(context, R.drawable.ic_globe)?.apply {
                    setTint(Color.parseColor("#D9FF61"))
                }, null, null, null)
                compoundDrawablePadding = dp(6)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1D2615"))
                    cornerRadius = dp(7).toFloat()
                    setStroke(dp(1), Color.parseColor("#637A2B"))
                }
                setOnClickListener { callbacks.onOpenInAppWebClicked() }
            }
            quickPanel.addView(
                openInAppBtn,
                LayoutParams(dp(232), LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
            )
        }

        addView(quickPanel)

        // 3. Collapsed Bubble -> Pure DuckChess Golden-Bordered Badge Logo (48dp)
        bubbleRoot = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val bubbleLogo = ImageView(context).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        bubbleRoot.addView(bubbleLogo, LayoutParams(dp(48), dp(48)))
        addView(bubbleRoot)
    }

    fun setSyncing(syncing: Boolean) {
        this.syncing = syncing
        post {
            if (syncing) {
                if (syncRotationAnimator?.isStarted == true) return@post
                syncButton.animate().cancel()
                syncButton.animate().scaleX(0.94f).scaleY(0.94f).setDuration(140L).start()
                syncRotationAnimator = ObjectAnimator.ofFloat(
                    syncButton, View.ROTATION, syncButton.rotation, syncButton.rotation + 360f
                ).apply {
                    duration = 850L
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    start()
                }
            } else {
                syncRotationAnimator?.cancel()
                syncRotationAnimator = null
                syncButton.animate().cancel()
                syncButton.animate().rotation(0f).scaleX(1f).scaleY(1f).setDuration(180L).start()
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (syncing) setSyncing(true)
    }

    override fun onDetachedFromWindow() {
        syncRotationAnimator?.cancel()
        syncRotationAnimator = null
        super.onDetachedFromWindow()
    }

    fun render(snapshot: LiveStatusSnapshot) {
        val evalTxt = snapshot.analysis?.evaluation?.formatText() ?: "…"
        val bestSuggestion = snapshot.analysis?.suggestions?.firstOrNull()
        val promoVi = bestSuggestion?.promotionVietnameseLabel()
        val rawBestTxt = snapshot.analysis?.bestSan ?: bestSuggestion?.san ?: snapshot.analysis?.bestMove ?: "-"
        val bestTxt = if (promoVi != null) {
            val cleanMove = if (!rawBestTxt.contains('=') && bestSuggestion.promotionBadgeLabel() != null) {
                "$rawBestTxt${bestSuggestion.promotionBadgeLabel()}"
            } else {
                rawBestTxt
            }
            "$cleanMove ($promoVi)"
        } else {
            rawBestTxt
        }
        val sideSettings = settingsStore.settings
        val playingWhite = when (sideSettings.playerSide) {
            "white" -> true
            "black" -> false
            else -> snapshot.orientation == "white"
        }
        val sideLabel = if (playingWhite) "White" else "Black"
        val sideMode = if (sideSettings.playerSide == "auto") "Auto" else "Manual"
        val statusSource = (snapshot.statusMessage + " " + snapshot.engineStatus).lowercase()
        // Keep engine implementation and thinking-level names out of the HUD.
        // The HUD reports operational state only.
        val engineActivityStatus = when {
            statusSource.contains("recovering") -> "Recovering"
            statusSource.contains("unavailable") || statusSource.contains("failed") -> "Unavailable"
            statusSource.contains("idle") -> "Idle"
            statusSource.contains("starting") -> "Starting"
            else -> "Running"
        }
        val activityLabel = when {
            snapshot.isProtectedBlackFrame && windowManager != null -> "Screen protected"
            statusSource.contains("checkmate") -> "Idling · Checkmate"
            statusSource.contains("duckidler") && statusSource.contains("idle") -> "Idling"
            statusSource.contains("board not detected") -> "Scanning for board"
            !snapshot.serviceRunning -> "Stopped"
            !snapshot.hasProjection && !snapshot.inAppModeActive -> "Starting"
            snapshot.boardNormRect == null && !snapshot.inAppModeActive -> "Scanning for board"
            snapshot.whiteToMove != playingWhite -> "Waiting for your turn"
            snapshot.analysis == null -> engineActivityStatus
            else -> "Playing"
        }
        // The prominent top line is the activity state, not the old "… · -" placeholder.
        summaryText.text = activityLabel
        val liveDepth = snapshot.analysis?.depth?.takeIf { it > 0 }
        depthText.text = liveDepth?.let { "Depth $it" }.orEmpty()
        depthText.visibility = if (liveDepth != null) View.VISIBLE else View.GONE
        val operation = when {
            snapshot.isProtectedBlackFrame && windowManager != null -> "Capture blocked by chess app"
            statusSource.contains("checkmate") -> "Board complete · analysis paused"
            statusSource.contains("duckidler") && statusSource.contains("idle") -> "DuckIdler paused recognition and analysis"
            snapshot.boardNormRect == null && !snapshot.inAppModeActive -> "Looking for a visible chessboard"
            snapshot.whiteToMove != playingWhite -> "Watching for your move"
            snapshot.analysis == null -> engineActivityStatus
            else -> "$evalTxt · $bestTxt"
        }
        statusText.text = buildString {
            append("Playing as ").append(sideLabel).append(" (").append(sideMode).append(")")
            append("\n").append(operation)
            if (snapshot.captureDiagnostics.startsWith("ERROR:") ||
                snapshot.captureDiagnostics.startsWith("WARN:")) {
                append("\n").append(snapshot.captureDiagnostics.take(160))
            }
        }
        if (lastLoggedActivityLabel != activityLabel) {
            lastLoggedActivityLabel = activityLabel
            Log.i(
                "DuckChessHUD",
                "state=$activityLabel side=$sideLabel/$sideMode " +
                    "service=${snapshot.serviceRunning} projection=${snapshot.hasProjection} " +
                    "inApp=${snapshot.inAppModeActive} turn=${if (snapshot.whiteToMove) "White" else "Black"} " +
                    "engine=${snapshot.engineStatus} status=${snapshot.statusMessage} " +
                    "diagnostics=${snapshot.captureDiagnostics.take(240)}"
            )
        }

        val shouldShowBanner = !isCollapsed && snapshot.isProtectedBlackFrame && windowManager != null
        val targetVis = if (shouldShowBanner) View.VISIBLE else View.GONE
        if (blackScreenBanner.visibility != targetVis) {
            blackScreenBanner.visibility = targetVis
            refreshLayoutSafe()
        }

        val cfg = settingsStore.settings
        val fullStrengthLevel = cfg.thinkingLevel == "maximum" || cfg.thinkingLevel == "ultra"
        eloSeek.isEnabled = !fullStrengthLevel
        eloSeek.alpha = if (fullStrengthLevel) 0.38f else 1f
        eloTitle.alpha = if (fullStrengthLevel) 0.38f else 1f
        if (!isTrackingEloSeek) {
            val eloVal = cfg.elo ?: 3200
            eloLabel.text = if (fullStrengthLevel) "Ignored" else if (cfg.elo == null) "Maximum" else "$eloVal"
            eloLabel.alpha = if (fullStrengthLevel) 0.38f else 1f
            val targetProg = ((eloVal - 200) / 50).coerceIn(0, eloSeek.max)
            if (eloSeek.progress != targetProg) eloSeek.progress = targetProg
        }
        if (arrowsCb.isChecked != cfg.showOverlayArrows) arrowsCb.isChecked = cfg.showOverlayArrows
        if (evalBarCb.isChecked != cfg.showOverlayEvalBar) evalBarCb.isChecked = cfg.showOverlayEvalBar
        refreshPlayerSideSelector()
        refreshOpeningSelectorLabels()
    }

    fun avoidBoardOverlap(boardNorm: NormalizedRect, screenH: Int) {
        // Automatic placement is only a startup convenience. Never fight a user's recent
        // manual placement by snapping the HUD away from the board during live updates.
        if (isCollapsed || screenH <= 0 || hasUserPositionedHud) return
        val boardTopPx = (boardNorm.top * screenH).toInt()
        val boardBotPx = (boardNorm.bottom * screenH).toInt()
        val hudY = getHudY()
        val hudH = if (height > 0) height else dp(56)
        val overlaps = !(hudY + hudH <= boardTopPx || hudY >= boardBotPx)
        if (!overlaps) return

        val minTop = if (windowManager != null) dp(24) else dp(6)
        val newY = if (boardTopPx >= hudH + minTop + dp(8)) {
            (boardTopPx - hudH - dp(12)).coerceAtLeast(minTop)
        } else {
            (boardBotPx + dp(10)).coerceAtMost((screenH - hudH - dp(12)).coerceAtLeast(0))
        }
        setHudPosition(getHudX(), newY)
    }

    private fun setCollapsed(collapsed: Boolean) {
        isCollapsed = collapsed
        if (collapsed) {
            isQuickOpen = false
            activeOpeningPickerSide = null
            openingDropdownScroll.visibility = View.GONE
            quickPanel.visibility = View.GONE
            blackScreenBanner.visibility = View.GONE
            pillRoot.visibility = View.GONE
            bubbleRoot.visibility = View.VISIBLE
            background = null
            setPadding(0, 0, 0, 0)
        } else {
            bubbleRoot.visibility = View.GONE
            pillRoot.visibility = View.VISIBLE
            background = expandedBg
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        refreshLayoutSafe()
    }

    private fun makeSideOptionButton(label: String, side: String): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 10.5f
            paint.isFakeBoldText = true
            setPadding(dp(4), dp(2), dp(4), dp(2))
            background = selectorBtnBg(settingsStore.settings.playerSide == side)
            setOnClickListener {
                if (settingsStore.settings.playerSide != side) {
                    settingsStore.update { it.copy(playerSide = side) }
                }
                refreshPlayerSideSelector()
            }
        }
    }

    private fun refreshPlayerSideSelector() {
        val selected = settingsStore.settings.playerSide
        val choices = listOf(
            sideAutoBtn to "auto",
            sideWhiteBtn to "white",
            sideBlackBtn to "black"
        )
        for ((button, value) in choices) {
            val active = selected == value
            button.background = selectorBtnBg(active)
            button.setTextColor(Color.parseColor(if (active) "#D9FF61" else "#E8EBE2"))
        }
    }

    private fun makeOpeningRow(prefix: String, valueBtn: TextView, onClick: () -> Unit): LinearLayout {
        return LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(dp(232), LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
            addView(TextView(context).apply {
                text = prefix
                setTextColor(Color.parseColor("#9DA893"))
                textSize = 10.5f
                paint.isFakeBoldText = true
            }, LayoutParams(dp(54), LayoutParams.WRAP_CONTENT))

            valueBtn.setOnClickListener { onClick() }
            addView(valueBtn, LayoutParams(0, dp(28), 1f))
        }
    }

    private fun makeOpeningSelectorButton(): TextView {
        return TextView(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            textSize = 10.8f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = selectorBtnBg(active = false)
        }
    }

    private fun selectorBtnBg(active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(if (active) "#242E1B" else "#1B2116"))
            cornerRadius = dp(7).toFloat()
            setStroke(dp(1), Color.parseColor(if (active) "#D9FF61" else "#38452D"))
        }
    }

    private fun compactOpeningName(entry: OpeningEntry): String {
        if (entry.key.isEmpty()) return "Default (Free play)"
        val idx = entry.label.indexOf(" (")
        return if (idx > 0) entry.label.substring(0, idx) else entry.label
    }

    private fun refreshOpeningSelectorLabels() {
        val cfg = settingsStore.settings
        val wEntry = OpeningBook.WHITE_OPENINGS.firstOrNull { it.key == cfg.whiteOpeningKey }
        val bEntry = OpeningBook.BLACK_OPENINGS.firstOrNull { it.key == cfg.blackOpeningKey }
        val wActive = activeOpeningPickerSide == "white"
        val bActive = activeOpeningPickerSide == "black"

        whiteOpeningBtn.text = "${wEntry?.let(::compactOpeningName) ?: "Opening unavailable"} ${if (wActive) "▴" else "▾"}"
        whiteOpeningBtn.setTextColor(Color.parseColor(when {
            wEntry?.warning == true -> "#FF6B6B"
            wEntry?.key?.isNotEmpty() == true -> "#D9FF61"
            else -> "#E8EBE2"
        }))
        whiteOpeningBtn.background = selectorBtnBg(wActive)

        blackOpeningBtn.text = "${bEntry?.let(::compactOpeningName) ?: "Opening unavailable"} ${if (bActive) "▴" else "▾"}"
        blackOpeningBtn.setTextColor(Color.parseColor(when {
            bEntry?.warning == true -> "#FF6B6B"
            bEntry?.key?.isNotEmpty() == true -> "#D9FF61"
            else -> "#E8EBE2"
        }))
        blackOpeningBtn.background = selectorBtnBg(bActive)
    }

    private fun toggleOpeningDropdown(side: String) {
        if (activeOpeningPickerSide == side) {
            activeOpeningPickerSide = null
            openingDropdownScroll.visibility = View.GONE
            refreshOpeningSelectorLabels()
            refreshLayoutSafe()
            return
        }

        activeOpeningPickerSide = side
        val entries = if (side == "white") OpeningBook.WHITE_OPENINGS else OpeningBook.BLACK_OPENINGS
        if (entries.isEmpty()) {
            openingDropdownList.removeAllViews()
            openingDropdownList.addView(TextView(context).apply {
                text = "Rust opening catalogue unavailable"
                textSize = 10.8f
                setTextColor(Color.parseColor("#E4E8DD"))
                setPadding(dp(8), dp(7), dp(8), dp(7))
            })
            openingDropdownScroll.visibility = View.VISIBLE
            refreshOpeningSelectorLabels()
            refreshLayoutSafe()
            return
        }
        val selectedKey = if (side == "white") {
            settingsStore.settings.whiteOpeningKey
        } else {
            settingsStore.settings.blackOpeningKey
        }

        openingDropdownList.removeAllViews()
        var selectedRowView: View? = null

        for (entry in entries) {
            val isSelected = entry.key == selectedKey
            val isWarn = entry.warning
            val row = TextView(context).apply {
                text = if (isSelected) "✓ ${entry.label}" else entry.label
                textSize = 10.8f
                setTypeface(null, if (isSelected || isWarn) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(
                    Color.parseColor(
                        when {
                            isWarn -> "#FF6B6B"
                            isSelected -> "#D9FF61"
                            else -> "#E4E8DD"
                        }
                    )
                )
                setPadding(dp(8), dp(7), dp(8), dp(7))
                if (isSelected) {
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#222C19"))
                        cornerRadius = dp(6).toFloat()
                    }
                }
                setOnClickListener {
                    if (side == "white") {
                        settingsStore.update { it.copy(whiteOpeningKey = entry.key) }
                    } else {
                        settingsStore.update { it.copy(blackOpeningKey = entry.key) }
                    }
                    activeOpeningPickerSide = null
                    openingDropdownScroll.visibility = View.GONE
                    refreshOpeningSelectorLabels()
                    refreshLayoutSafe()
                }
            }
            if (isSelected) selectedRowView = row
            openingDropdownList.addView(
                row,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            )
        }

        openingDropdownScroll.visibility = View.VISIBLE
        refreshOpeningSelectorLabels()
        refreshLayoutSafe()
        selectedRowView?.let { target ->
            openingDropdownScroll.post {
                openingDropdownScroll.scrollTo(0, (target.top - dp(24)).coerceAtLeast(0))
            }
        }
    }

    private fun getHudX(): Int {
        if (windowLayoutParams != null) return windowLayoutParams.x
        return (layoutParams as? MarginLayoutParams)?.leftMargin ?: 0
    }

    private fun getHudY(): Int {
        if (windowLayoutParams != null) return windowLayoutParams.y
        return (layoutParams as? MarginLayoutParams)?.topMargin ?: 0
    }

    private fun queryScreenBounds(wm: WindowManager): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val b = wm.currentWindowMetrics.bounds
                if (b.width() > 0 && b.height() > 0) {
                    return b.width() to b.height()
                }
            } catch (_: Throwable) {
            }
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay?.getRealMetrics(dm)
        val sw = if (dm.widthPixels > 0) dm.widthPixels else resources.displayMetrics.widthPixels
        val sh = if (dm.heightPixels > 0) dm.heightPixels else resources.displayMetrics.heightPixels
        return max(320, sw) to max(320, sh)
    }

    private fun setHudPosition(newX: Int, newY: Int) {
        val wm = windowManager
        val wlp = windowLayoutParams
        val effW = if (width > 0) width else dp(48)
        val effH = if (height > 0) height else dp(48)
        if (wm != null && wlp != null) {
            val (screenW, screenH) = queryScreenBounds(wm)
            val maxX = max(0, screenW - min(effW, screenW))
            val maxY = max(0, screenH - min(effH, screenH))
            wlp.x = newX.coerceIn(0, maxX)
            wlp.y = newY.coerceIn(0, maxY)
            try {
                wm.updateViewLayout(this, wlp)
            } catch (_: Exception) {
            }
        } else {
            val mlp = layoutParams as? MarginLayoutParams ?: return
            val pView = parent as? View
            val maxX = if (pView != null && pView.width > dp(48)) {
                (pView.width - min(effW, pView.width)).coerceAtLeast(0)
            } else Int.MAX_VALUE
            val maxY = if (pView != null && pView.height > dp(48)) {
                (pView.height - min(effH, pView.height)).coerceAtLeast(0)
            } else Int.MAX_VALUE
            mlp.leftMargin = newX.coerceIn(0, maxX)
            mlp.topMargin = newY.coerceIn(0, maxY)
            requestLayout()
        }
    }

    private fun refreshLayoutSafe() {
        val wm = windowManager
        val wlp = windowLayoutParams
        if (wm != null && wlp != null) {
            try {
                wm.updateViewLayout(this, wlp)
            } catch (_: Exception) {
            }
            if (!isDraggingHud) post {
                if (!isDraggingHud) setHudPosition(wlp.x, wlp.y)
            }
        } else {
            requestLayout()
            invalidate()
        }
    }

    private fun makeActionBtn(iconRes: Int, colorHex: String, description: String, onClick: () -> Unit): ImageButton {
        return ImageButton(context).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(Color.parseColor(colorHex))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = description
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = null
            setOnClickListener { onClick() }
        }
    }

    private fun isTouchOnView(rawX: Float, rawY: Float, target: View): Boolean {
        if (!target.isShown || target.width <= 0 || target.height <= 0) return false
        target.getLocationOnScreen(tmpScreenLoc)
        val pad = dp(6)
        return rawX >= tmpScreenLoc[0] - pad &&
            rawX <= tmpScreenLoc[0] + target.width + pad &&
            rawY >= tmpScreenLoc[1] - pad &&
            rawY <= tmpScreenLoc[1] + target.height + pad
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragInitX = getHudX()
                dragInitY = getHudY()
                dragDownRawX = ev.rawX
                dragDownRawY = ev.rawY
                isDraggingHud = false
                touchStartedOnSeekBar = isQuickOpen && isTouchOnView(ev.rawX, ev.rawY, eloSeek)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (touchStartedOnSeekBar) return false
                if (isDraggingHud) return true
                val dx = ev.rawX - dragDownRawX
                val dy = ev.rawY - dragDownRawY
                if (hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    setHudDragging(true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_UP -> {
                // The intercepted drag's ACTION_UP is finalized in onTouchEvent so its
                // wasDragging state remains available for collapsed-bubble tap handling.
                touchStartedOnSeekBar = false
                return false
            }
            MotionEvent.ACTION_CANCEL -> {
                setHudDragging(false)
                touchStartedOnSeekBar = false
                return false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragInitX = getHudX()
                dragInitY = getHudY()
                dragDownRawX = event.rawX
                dragDownRawY = event.rawY
                isDraggingHud = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - dragDownRawX
                val dy = event.rawY - dragDownRawY
                if (!isDraggingHud && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    setHudDragging(true)
                }
                if (isDraggingHud) {
                    setHudPosition(dragInitX + dx.toInt(), dragInitY + dy.toInt())
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val wasDragging = isDraggingHud
                setHudDragging(false)
                touchStartedOnSeekBar = false
                if (!wasDragging && isCollapsed) {
                    setCollapsed(false)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                setHudDragging(false)
                touchStartedOnSeekBar = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}