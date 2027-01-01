package com.duckchess.live.ui

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.ComponentName
import android.content.res.ColorStateList
import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.duckchess.live.R
import com.duckchess.live.chess.OpeningBook
import com.duckchess.live.chess.OpeningEntry
import com.duckchess.live.config.SettingsStore
import com.duckchess.live.debug.WirelessDebuggingController
import com.duckchess.live.debug.DebuggingPhase
import com.duckchess.live.debug.WirelessDebuggingStatus
import com.duckchess.live.engine.StockfishEngineAssets
import com.duckchess.live.engine.StockfishPrEngineAssets
import com.duckchess.live.engine.SyzygyTablebaseAssets
import com.duckchess.live.model.LiveStateListener
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.model.LiveStatusSnapshot
import com.duckchess.live.security.UrlSecurityValidator
import com.duckchess.live.security.WebSessionCleaner
import com.duckchess.live.storage.ChessPlusStorage
import com.duckchess.live.service.LiveCaptureService
import com.duckchess.live.service.DuckChessAccessibilityService
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Single-screen Live-Only Control Center for Android.
 */
class LiveMainActivity : AppCompatActivity(), LiveStateListener {
    private lateinit var settingsStore: SettingsStore
    private lateinit var updateBanner: LinearLayout
    private lateinit var updateBannerText: TextView
    private lateinit var toggleBtn: Button
    private lateinit var syncBtn: Button
    private lateinit var statusLabel: TextView
    private lateinit var turnLabel: TextView
    private lateinit var previewBoard: ChessPreviewView
    private lateinit var eloLabel: TextView
    private lateinit var eloSeek: SeekBar
    private lateinit var whiteSpinner: Spinner
    private lateinit var blackSpinner: Spinner
    private var isTrackingEloSeek = false
    private var batteryOptimizationButton: Button? = null
    private var wirelessDebuggingListener: ((WirelessDebuggingStatus) -> Unit)? = null
    private var chessPlusStoragePromptShown = false
    private var chessPlusStorageInitialized = false
    private var accessibilityPromptShownThisActivity = false
    private var crashReportStartupChecks = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ChessPlusStorage.installCrashHandler(this)
        settingsStore = SettingsStore.get(this)
        initializeChessPlusStorageIfGranted()
        WirelessDebuggingController.initialize(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }

        setContentView(buildContentView())
        applyWindowOverlayProtection(window)
        // Historical native-exit reports are collected on the storage worker during
        // handler installation; defer the first scan so that recovery can finish.
        window.decorView.postDelayed({ showPendingCrashReport() }, 900L)
        LiveStateRepository.addListener(this)
        checkForGitHubUpdateOnce(currentAppVersionName())
    }

    private fun showPendingCrashReport() {
        if (isFinishing || isDestroyed) return
        val pending = ChessPlusStorage.pendingCrashReport(this)
        if (pending == null) {
            // Native exits are recovered asynchronously from Android's historical
            // process-exit records. Retry briefly rather than missing that report.
            if (crashReportStartupChecks < 10) {
                crashReportStartupChecks += 1
                window.decorView.postDelayed({ showPendingCrashReport() }, 500L)
            }
            return
        }
        val (reportPath, preview) = pending
        AlertDialog.Builder(this)
            .setTitle("DuckChess+ Crashed")
            .setPositiveButton("View") { _, _ ->
                ChessPlusStorage.acknowledgeCrashReport(this, reportPath)
                val previewDialog = AlertDialog.Builder(this)
                    .setMessage(preview)
                    .setPositiveButton("Close", null)
                    .create()
                previewDialog.setOnDismissListener {
                    window.decorView.post { showPendingCrashReport() }
                }
                previewDialog.show()
            }
            .setNegativeButton("Close") { _, _ ->
                ChessPlusStorage.acknowledgeCrashReport(this, reportPath)
                window.decorView.post { showPendingCrashReport() }
            }
            .setCancelable(false)
            .setOnCancelListener {
                ChessPlusStorage.acknowledgeCrashReport(this, reportPath)
            }
            .show()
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

    private fun currentAppVersionName(): String {
        return try {
            @Suppress("DEPRECATION")
            val raw = packageManager.getPackageInfo(packageName, 0).versionName
            raw?.trim()?.removePrefix("v")?.removePrefix("V")?.takeIf { it.isNotEmpty() } ?: "5.0"
        } catch (_: Throwable) {
            "5.0"
        }
    }

    override fun onResume() {
        super.onResume()
        LiveStateRepository.setMainActivityVisible(true)
        initializeChessPlusStorageIfGranted()
        syncControlsFromSettings()
        refreshBatteryOptimizationButton()
        maybePromptAccessibilityService {
            window.decorView.postDelayed({ maybePromptChessPlusStorage() }, 350L)
        }
        onStateChanged(LiveStateRepository.current)
    }

    private fun initializeChessPlusStorageIfGranted() {
        if (chessPlusStorageInitialized || !ChessPlusStorage.hasValidAccess(this)) return
        chessPlusStorageInitialized = true
        ChessPlusStorage.initialize(this) { connected, settingsJson ->
            if (isFinishing || isDestroyed) return@initialize
            if (connected) {
                val restored = settingsJson?.let(settingsStore::restoreFromExternalJson) == true
                if (settingsJson == null) {
                    ChessPlusStorage.exportSettings(settingsStore.exportSettingsJson())
                }
                if (restored) syncControlsFromSettings()
                ChessPlusStorage.beginSession(this)
                Toast.makeText(
                    this,
                    when {
                        restored -> "Chess+ storage ready · Settings restored"
                        settingsJson != null -> "Chess+ storage ready · Existing backup preserved"
                        else -> "Chess+ storage ready"
                    },
                    Toast.LENGTH_LONG
                ).show()
            } else {
                chessPlusStorageInitialized = false
                Toast.makeText(this, "Chess+ storage could not be initialized · Chess remains available", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun maybePromptChessPlusStorage() {
        if (chessPlusStoragePromptShown || isFinishing || isDestroyed) return
        if (ChessPlusStorage.hasValidAccess(this)) {
            initializeChessPlusStorageIfGranted()
            return
        }
        chessPlusStoragePromptShown = true
        val permissionMessage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "DuckChess+ stores its settings backup, tracking records, and crash reports in /storage/emulated/0/Chess+. Android requires you to grant the special All files access permission in Settings. Chess features continue working if you choose Not now."
        } else {
            "DuckChess+ stores its settings backup, tracking records, and crash reports in shared storage under Chess+. Allow storage access to enable these files. Chess features continue working if you choose Not now."
        }
        AlertDialog.Builder(this)
            .setTitle("Allow Chess+ storage")
            .setMessage(permissionMessage)
            .setPositiveButton("Open Settings") { _, _ ->
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val appIntent = Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            android.net.Uri.parse("package:$packageName")
                        )
                        try {
                            startActivity(appIntent)
                        } catch (_: Exception) {
                            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                        }
                    } else {
                        ActivityCompat.requestPermissions(
                            this,
                            arrayOf(
                                Manifest.permission.READ_EXTERNAL_STORAGE,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE
                            ),
                            REQ_CHESS_PLUS_LEGACY_STORAGE
                        )
                    }
                } catch (error: Exception) {
                    Toast.makeText(this, "Could not open storage permission settings: ${error.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expected = ComponentName(this, DuckChessAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun maybePromptAccessibilityService(afterPrompt: (() -> Unit)? = null) {
        val accessibilityPrefs = getSharedPreferences("accessibility_prompt", Context.MODE_PRIVATE)
        if (isAccessibilityServiceEnabled() ||
            accessibilityPromptShownThisActivity ||
            accessibilityPrefs.getBoolean("dont_ask_again", false)
        ) {
            afterPrompt?.invoke()
            return
        }
        accessibilityPromptShownThisActivity = true

        val promptContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
        }
        promptContent.addView(TextView(this).apply {
            text = "DuckChess+ uses Accessibility for optional window awareness and Wireless Debugging pairing. If you explicitly enable Auto Play in the floating HUD, it can send two taps for a suggested move on supported non-browser chess apps. MediaProjection and Vision remain responsible for board capture and verification."
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 14f
        })
        val dontAskAgain = CheckBox(this).apply {
            text = "Do not ask again"
            setTextColor(Color.parseColor("#E8EBE2"))
            buttonTintList = ColorStateList.valueOf(Color.parseColor("#D9FF61"))
            setPadding(0, dp(12), 0, 0)
        }
        promptContent.addView(dontAskAgain)

        AlertDialog.Builder(this)
            .setTitle("Enable Window Awareness?")
            .setView(promptContent)
            .setPositiveButton("Open Accessibility Settings") { _, _ ->
                if (dontAskAgain.isChecked) {
                    accessibilityPrefs.edit().putBoolean("dont_ask_again", true).apply()
                }
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(this, "Unable to open Accessibility Settings", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Not now") { _, _ ->
                if (dontAskAgain.isChecked) {
                    accessibilityPrefs.edit().putBoolean("dont_ask_again", true).apply()
                }
            }
            .setOnDismissListener { afterPrompt?.invoke() }
            .show()
    }

    private fun syncControlsFromSettings() {
        val cur = settingsStore.settings
        if (!isTrackingEloSeek) {
            val eloVal = cur.elo ?: 3200
            eloLabel.text = if (cur.elo == null) "Maximum" else "$eloVal"
            val targetProg = ((eloVal - 200) / 50).coerceIn(0, eloSeek.max)
            if (eloSeek.progress != targetProg) eloSeek.progress = targetProg
        }

        val wIdx = OpeningBook.WHITE_OPENINGS.indexOfFirst { it.key == cur.whiteOpeningKey }.coerceAtLeast(0)
        if (whiteSpinner.selectedItemPosition != wIdx) whiteSpinner.setSelection(wIdx, false)

        val bIdx = OpeningBook.BLACK_OPENINGS.indexOfFirst { it.key == cur.blackOpeningKey }.coerceAtLeast(0)
        if (blackSpinner.selectedItemPosition != bIdx) blackSpinner.setSelection(bIdx, false)
    }

    override fun onPause() {
        LiveStateRepository.setMainActivityVisible(false)
        super.onPause()
    }

    override fun onDestroy() {
        LiveStateRepository.removeListener(this)
        wirelessDebuggingListener?.let { WirelessDebuggingController.removeListener(it) }
        wirelessDebuggingListener = null
        super.onDestroy()
    }

    private fun buildContentView(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F120D"))
            filterTouchesWhenObscured = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(22))
            filterTouchesWhenObscured = true
        }
        scroll.addView(root)

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.duckchess_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        header.addView(logo, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "DuckChess+"
            setTextColor(Color.parseColor("#F2F4EB"))
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
        })
        val verName = currentAppVersionName()
        titleCol.addView(TextView(this).apply {
            text = "ANDROID LIVE ANALYZER · v$verName (AUTO)"
            setTextColor(Color.parseColor("#8FA17D"))
            textSize = 10.5f
            letterSpacing = 0.08f
        })
        header.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val gearBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_settings)
            imageTintList = ColorStateList.valueOf(Color.parseColor("#E8EBE2"))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            contentDescription = "Settings"
            background = cardBg("#1A2016", "#313C28", 10)
            setOnClickListener { openSettingsDialog() }
        }
        header.addView(gearBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        root.addView(header)

        // Main-screen tools. Rust Logs is a separate control beside Debugging;
        // it is deliberately not nested inside the Wireless Debugging dialog.
        val mainToolsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun mainToolButton(label: String, icon: Int? = null, action: () -> Unit) =
            Button(this).apply {
                text = label
                textSize = 10.5f
                isAllCaps = false
                setTextColor(Color.parseColor("#E8EBE2"))
                background = cardBg("#1A2016", "#313C28", 10)
                if (icon != null) applyStartIcon(this, icon, Color.parseColor("#D9FF61"))
                filterTouchesWhenObscured = true
                setOnClickListener { action() }
            }
        val engineBtn = mainToolButton("Engine", R.drawable.ic_engine) { openEngineManagerDialog() }
        val debuggingBtn = mainToolButton("Debugging", R.drawable.ic_debugging) {
            openWirelessDebuggingDialog()
        }.apply { contentDescription = "Wireless Debugging companion" }
        val rustLogsMainBtn = mainToolButton("Rust Logs") { openRustCoreLogsDialog() }
        mainToolsRow.addView(engineBtn, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(5) })
        mainToolsRow.addView(debuggingBtn, LinearLayout.LayoutParams(0, dp(42), 1.15f).apply { marginEnd = dp(5) })
        mainToolsRow.addView(rustLogsMainBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        root.addView(mainToolsRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
        ).apply { bottomMargin = dp(10) })

        // GitHub Release Update Notification Banner (default GONE, shown only when newer release exists)
        updateBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = cardBg("#1F2A14", "#A4CC42", 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        updateBannerText = TextView(this).apply {
            text = ""
            val bellIcon = ContextCompat.getDrawable(this@LiveMainActivity, R.drawable.ic_bell)?.mutate()
            bellIcon?.setTint(Color.parseColor("#D9FF61"))
            setCompoundDrawablesWithIntrinsicBounds(bellIcon, null, null, null)
            compoundDrawablePadding = dp(6)
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
        }
        updateBanner.addView(
            updateBannerText,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        root.addView(updateBanner)
        cachedUpdateInfo?.let { bindUpdateBanner(it) }

        // Action & Status Card
        val actionCard = makeCard()

        val inAppWebBtn = Button(this).apply {
            text = "Play Now in App"
            setTextColor(Color.parseColor("#0F120D"))
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            background = solidBg("#D9FF61", 10)
            applyStartIcon(this, R.drawable.ic_globe, Color.parseColor("#0F120D"))
            isAllCaps = false
            filterTouchesWhenObscured = true
            setOnClickListener {
                InAppChessActivity.launch(this@LiveMainActivity)
            }
        }
        val webActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        webActionRow.addView(inAppWebBtn, LinearLayout.LayoutParams(0, dp(46), 1f).apply {
            marginEnd = dp(6)
        })
        webActionRow.addView(makeInfoButton(
            "In-app chess",
            "Open Chess.com or Lichess inside DuckChess+. The in-app browser lets DuckChess+ analyze the visible board without Android screen-capture permission."
        ), LinearLayout.LayoutParams(dp(34), dp(34)))
        actionCard.addView(webActionRow, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
        ).apply { bottomMargin = dp(10) })

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        toggleBtn = Button(this).apply {
            text = "Enable Floating Overlay"
            setTextColor(Color.parseColor("#E8EBE2"))
            setTypeface(null, Typeface.BOLD)
            background = cardBg("#222B1B", "#5E7429", 10)
            applyStartIcon(this, R.drawable.ic_play, Color.parseColor("#E8EBE2"))
            isAllCaps = false
            filterTouchesWhenObscured = true
            setOnClickListener { onPrimaryActionClicked() }
        }
        syncBtn = Button(this).apply {
            text = "Force Sync"
            setTextColor(Color.parseColor("#E8EBE2"))
            background = cardBg("#22291D", "#3A4630", 10)
            applyStartIcon(this, R.drawable.ic_sync, Color.parseColor("#E8EBE2"))
            isAllCaps = false
            setOnClickListener {
                if (LiveCaptureService.isRunning()) {
                    startService(Intent(this@LiveMainActivity, LiveCaptureService::class.java).apply {
                        action = LiveCaptureService.ACTION_SYNC_NOW
                    })
                }
            }
        }
        btnRow.addView(toggleBtn, LinearLayout.LayoutParams(0, dp(42), 1.7f).apply { marginEnd = dp(8) })
        btnRow.addView(syncBtn, LinearLayout.LayoutParams(0, dp(42), 1f))
        actionCard.addView(btnRow)

        statusLabel = TextView(this).apply {
            text = "Ready"
            setTextColor(Color.parseColor("#A5B09B"))
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
        }
        actionCard.addView(statusLabel)
        root.addView(actionCard)

        // Preview Card
        val boardCard = makeCard()
        turnLabel = TextView(this).apply {
            text = "White to move · Move 1"
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        }
        boardCard.addView(turnLabel)
        previewBoard = ChessPreviewView(this)
        boardCard.addView(previewBoard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        root.addView(boardCard)

        // Teaching Elo & Opening Card
        val teachCard = makeCard()
        val eloHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        eloHeader.addView(makeLabel("TEACHING ELO"), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        eloHeader.addView(makeInfoButton(
            "Teaching Elo",
            "Sets the approximate playing strength used for teaching-style analysis. Maximum uses full strength. Maximum and Ultra thinking levels ignore the Elo handicap."
        ), LinearLayout.LayoutParams(dp(30), dp(30)))
        eloLabel = TextView(this).apply {
            setTextColor(Color.parseColor("#D9FF61"))
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
        }
        eloHeader.addView(eloLabel)
        teachCard.addView(eloHeader)

        val cur = settingsStore.settings
        val initElo = cur.elo ?: 3200
        eloLabel.text = if (cur.elo == null) "Maximum" else "$initElo"
        eloSeek = SeekBar(this).apply {
            max = (3200 - 200) / 50
            progress = ((initElo - 200) / 50).coerceIn(0, max)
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
                    val nextElo = if (v >= 3200) null else v.coerceIn(200, 3150)
                    eloLabel.text = if (nextElo == null) "Maximum" else "$nextElo"
                    if (settingsStore.settings.elo != nextElo) {
                        settingsStore.update { it.copy(elo = nextElo) }
                    }
                }
            })
        }
        teachCard.addView(eloSeek)

        teachCard.addView(makeInfoLabel(
            "WHITE OPENING",
            "Choose an opening setup for the White side when a new game begins."
        ))
        whiteSpinner = createOpeningSpinner(OpeningBook.WHITE_OPENINGS, cur.whiteOpeningKey) { key ->
            settingsStore.update { it.copy(whiteOpeningKey = key) }
        }
        teachCard.addView(whiteSpinner)

        teachCard.addView(makeInfoLabel(
            "BLACK OPENING",
            "Choose an opening setup for the Black side when a new game begins."
        ))
        blackSpinner = createOpeningSpinner(OpeningBook.BLACK_OPENINGS, cur.blackOpeningKey) { key ->
            settingsStore.update { it.copy(blackOpeningKey = key) }
        }
        teachCard.addView(blackSpinner)
        root.addView(teachCard)

        return scroll
    }

    private fun createOpeningSpinner(
        entries: List<OpeningEntry>,
        selectedKey: String,
        onSelected: (String) -> Unit
    ): Spinner {
        if (entries.isEmpty()) {
            return Spinner(this).apply {
                isEnabled = false
                background = cardBg("#20261C", "#313C28", 8)
            }
        }
        val adapter = object : ArrayAdapter<OpeningEntry>(this, android.R.layout.simple_spinner_item, entries) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                val item = entries[position]
                tv.text = item.label
                val warn = item.warning
                val warningIcon = if (warn) ContextCompat.getDrawable(this@LiveMainActivity, R.drawable.ic_warning)?.mutate()?.apply { setTint(Color.parseColor("#FF6B6B")) } else null
                tv.setCompoundDrawablesWithIntrinsicBounds(warningIcon, null, null, null)
                tv.compoundDrawablePadding = dp(5)
                tv.setTextColor(Color.parseColor(if (warn) "#FF6B6B" else "#E8EBE2"))
                tv.setTypeface(null, if (warn) Typeface.BOLD else Typeface.NORMAL)
                tv.textSize = 13f
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                val item = entries[position]
                tv.text = item.label
                tv.setBackgroundColor(Color.parseColor("#171B14"))
                val warn = item.key in OpeningBook.WARNING_OPENING_KEYS
                val warningIcon = if (warn) ContextCompat.getDrawable(this@LiveMainActivity, R.drawable.ic_warning)?.mutate()?.apply { setTint(Color.parseColor("#FF6B6B")) } else null
                tv.setCompoundDrawablesWithIntrinsicBounds(warningIcon, null, null, null)
                tv.compoundDrawablePadding = dp(5)
                tv.setTextColor(Color.parseColor(if (warn) "#FF6B6B" else "#E8EBE2"))
                tv.setTypeface(null, if (warn) Typeface.BOLD else Typeface.NORMAL)
                tv.setPadding(dp(12), dp(10), dp(12), dp(10))
                return tv
            }
        }
        return Spinner(this).apply {
            this.adapter = adapter
            background = cardBg("#20261C", "#313C28", 8)
            val idx = entries.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
            setSelection(idx, false)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    onSelected(entries[pos].key)
                }
                override fun onNothingSelected(p: AdapterView<*>?) {}
            }
        }
    }

    private fun onPrimaryActionClicked() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (LiveCaptureService.isRunning()) {
            startService(Intent(this, LiveCaptureService::class.java).apply {
                action = LiveCaptureService.ACTION_STOP
            })
            return
        }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Preserve Android 14+ single-app vs entire-screen user privacy choice
        val captureIntent = mgr.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(captureIntent, REQ_MEDIA_PROJECTION)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SYZYGY_IMPORT && resultCode == RESULT_OK && data?.data != null) {
            val treeUri = data.data!!
            try {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: SecurityException) {
                // Some document providers grant only transient access; import immediately regardless.
            }
            Toast.makeText(this, "Importing Syzygy files…", Toast.LENGTH_SHORT).show()
            Thread({
                val result = runCatching { SyzygyTablebaseAssets.importTree(this, treeUri) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    result.onSuccess { inventory ->
                        Toast.makeText(
                            this,
                            "Syzygy: ${inventory.wdl} WDL, ${inventory.dtz} DTZ; ${inventory.imported} imported, ${inventory.skipped} already present. Available next engine startup.",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { error ->
                        Toast.makeText(this, "Syzygy import failed: ${error.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }, "duckchess-syzygy-import").start()
            return
        }
        if (requestCode == REQ_MEDIA_PROJECTION && resultCode == RESULT_OK && data != null) {
            if (!Settings.canDrawOverlays(this)) return
            val svc = Intent(this, LiveCaptureService::class.java).apply {
                action = LiveCaptureService.ACTION_START_PROJECTION
                putExtra(LiveCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(LiveCaptureService.EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        }
    }

    private fun applyStartIcon(button: TextView, iconRes: Int, tint: Int) {
        val icon = ContextCompat.getDrawable(this, iconRes)?.mutate() ?: return
        icon.setTint(tint)
        button.setCompoundDrawablesWithIntrinsicBounds(icon, null, null, null)
        button.compoundDrawablePadding = dp(7)
    }

    private fun makeInfoButton(title: String, explanation: String): ImageButton {
        return ImageButton(this).apply {
            setImageResource(R.drawable.ic_help_circle)
            imageTintList = ColorStateList.valueOf(Color.parseColor("#9AB37E"))
            background = null
            contentDescription = "$title information"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setOnClickListener {
                val infoDialog = AlertDialog.Builder(this@LiveMainActivity)
                    .setTitle(title)
                    .setMessage(explanation)
                    .setPositiveButton("Close", null)
                    .create()
                infoDialog.show()
                applyWindowOverlayProtection(infoDialog.window)
            }
        }
    }

    private fun makeInfoLabel(title: String, explanation: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(makeLabel(title), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(makeInfoButton(title, explanation), LinearLayout.LayoutParams(dp(30), dp(30)))
        }
    }

    private fun openWirelessDebuggingDialog() {
        WirelessDebuggingController.initialize(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
        }
        val explanation = TextView(this).apply {
            text = "Optional same-device debugging helper. Pair once; DuckChess+ reuses that authorization whenever Wireless Debugging is enabled."
            setTextColor(Color.parseColor("#AEB7A4"))
            textSize = 12f
            setPadding(0, 0, 0, dp(10))
        }
        content.addView(explanation)

        val statusView = TextView(this).apply {
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 13f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = cardBg("#1A2016", "#313C28", 10)
        }
        content.addView(statusView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) })

        val actionButton = Button(this).apply {
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.parseColor("#0F120D"))
            background = solidBg("#D9FF61", 10)
            filterTouchesWhenObscured = true
        }
        content.addView(actionButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(46)
        ).apply { bottomMargin = dp(8) })

        val advancedToggle = TextView(this).apply {
            text = "Show advanced diagnostics  ▾"
            setTextColor(Color.parseColor("#AEB7A4"))
            textSize = 12f
            setPadding(0, dp(8), 0, dp(6))
            isClickable = true
            isFocusable = true
        }
        val advancedDetails = TextView(this).apply {
            setTextColor(Color.parseColor("#8FA17D"))
            textSize = 11f
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = cardBg("#171B14", "#2A3123", 9)
            visibility = View.GONE
            setTextIsSelectable(true)
        }
        advancedToggle.setOnClickListener {
            val expanded = advancedDetails.visibility != View.VISIBLE
            advancedDetails.visibility = if (expanded) View.VISIBLE else View.GONE
            advancedToggle.text = if (expanded) "Hide advanced diagnostics  ▴" else "Show advanced diagnostics  ▾"
        }
        content.addView(advancedToggle)
        content.addView(advancedDetails)

        var latest = WirelessDebuggingController.status()
        fun render(snapshot: WirelessDebuggingStatus) {
            latest = snapshot
            statusView.text = when {
                !snapshot.paired -> "Not paired yet\nPair this device once to enable automatic reconnection."
                snapshot.phase == DebuggingPhase.HELPER_RUNNING -> "Connected · helper running\n${snapshot.message}"
                snapshot.phase == DebuggingPhase.DISCOVERING_CONNECT ||
                    snapshot.phase == DebuggingPhase.STARTING_HELPER -> "Connecting…\n${snapshot.message}"
                (snapshot.message.contains("Wireless Debugging is unavailable", ignoreCase = true) ||
                    snapshot.message.contains("Wireless Debugging is off", ignoreCase = true)) ->
                    "Wireless Debugging is off or unavailable\nEnable it in Developer Options. DuckChess+ will reconnect automatically."
                else -> "${snapshot.phase}\n${snapshot.message}"
            }
            advancedDetails.text = buildString {
                append("Mode: ").append(snapshot.kind).append('\n')
                append("State: ").append(snapshot.phase).append('\n')
                append("ADB port: ").append(snapshot.connectPort ?: "not connected").append('\n')
                append("App PID: ").append(snapshot.appPid).append(" · OOM: ").append(snapshot.appOomAdj ?: "unavailable").append('\n')
                append("Helper PID: ").append(snapshot.helperPid ?: "not verified")
                if (snapshot.helperPid != null) {
                    append(" · UID: ").append(snapshot.helperUid ?: "?")
                    append(" · OOM: ").append(snapshot.helperOomAdj ?: "unavailable")
                }
                snapshot.helperAppAlive?.let { append('\n').append("App alive: ").append(it) }
            }
            actionButton.text = when {
                !snapshot.paired -> "Pair Device"
                snapshot.phase == DebuggingPhase.HELPER_RUNNING -> "Verify Connection"
                snapshot.phase == DebuggingPhase.DISCOVERING_CONNECT ||
                    snapshot.phase == DebuggingPhase.STARTING_HELPER -> "Connecting…"
                (snapshot.message.contains("Wireless Debugging is unavailable", ignoreCase = true) ||
                    snapshot.message.contains("Wireless Debugging is off", ignoreCase = true)) ->
                    "Open Developer Options"
                else -> "Retry Connection"
            }
            actionButton.isEnabled = snapshot.phase != DebuggingPhase.DISCOVERING_CONNECT &&
                snapshot.phase != DebuggingPhase.STARTING_HELPER
        }
        actionButton.setOnClickListener {
            when {
                !latest.paired -> WirelessDebuggingController.startPairingAssistant(this)
                latest.phase == DebuggingPhase.HELPER_RUNNING -> WirelessDebuggingController.verifyHelper()
                latest.message.contains("Wireless Debugging is unavailable", ignoreCase = true) ->
                    WirelessDebuggingController.openDeveloperOptions(this)
                else -> WirelessDebuggingController.retryConnection()
            }
        }

        val scroll = ScrollView(this).apply { addView(content) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Wireless Debugging")
            .setView(scroll)
            .setNegativeButton("Close", null)
            .create()
        val listener: (WirelessDebuggingStatus) -> Unit = { snapshot ->
            runOnUiThread { render(snapshot) }
        }
        wirelessDebuggingListener = listener
        WirelessDebuggingController.addListener(listener)
        dialog.setOnDismissListener {
            WirelessDebuggingController.removeListener(listener)
            if (wirelessDebuggingListener === listener) wirelessDebuggingListener = null
        }
        render(latest)
        dialog.show()
        applyWindowOverlayProtection(dialog.window)
    }

    private fun openEngineManagerDialog() {
        val hasNativeArm64 = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }
        val bundledNativeFullIncluded = hasNativeArm64 && StockfishEngineAssets.isNativeFullPackaged(this)
        val bundledNativeFullAvailable = hasNativeArm64 && StockfishEngineAssets.isNativeFullRunnable(this)
        val prInstalled = hasNativeArm64 && StockfishPrEngineAssets.isInstalled(this)
        val fullWasmInstalled = StockfishEngineAssets.isFullInstalled(this)
        val current = settingsStore.settings
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        var dialog: AlertDialog? = null

        fun addEngineRow(
            label: String,
            selected: Boolean,
            downloadAction: (() -> Unit)?,
            onChoose: () -> Unit
        ) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = if (selected) cardBg("#26321B", "#91AD3C", 9) else cardBg("#1A2016", "#313C28", 9)
                setPadding(dp(12), dp(4), dp(6), dp(4))
                isClickable = true
                isFocusable = true
                setOnClickListener { onChoose() }
            }
            val title = TextView(this).apply {
                text = label
                setTextColor(Color.parseColor("#E8EBE2"))
                textSize = 14f
                isSingleLine = true
            }
            row.addView(title, LinearLayout.LayoutParams(0, dp(46), 1f))
            if (downloadAction != null) {
                val downloadButton = ImageButton(this).apply {
                    setImageResource(R.drawable.ic_download)
                    imageTintList = ColorStateList.valueOf(Color.parseColor("#D9FF61"))
                    background = null
                    contentDescription = "Download $label"
                    setOnClickListener {
                        dialog?.dismiss()
                        downloadAction()
                    }
                }
                row.addView(downloadButton, LinearLayout.LayoutParams(dp(44), dp(44)))
            }
            box.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { bottomMargin = dp(7) })
        }

        addEngineRow("Lite - Built in", current.engineMode == "lite", null) {
            settingsStore.update { it.copy(engineMode = "lite", nativeEngineVersion = "stable") }
            dialog?.dismiss()
        }
        if (bundledNativeFullAvailable) {
            addEngineRow("Full - Built in", current.engineMode == "full" && current.nativeEngineVersion == "stable", null) {
                settingsStore.update { it.copy(engineMode = "full", nativeEngineVersion = "stable") }
                dialog?.dismiss()
            }
        } else if (bundledNativeFullIncluded) {
            addEngineRow("Full - Included (reinstall to enable)", current.engineMode == "full" && current.nativeEngineVersion == "stable", null) {
                settingsStore.update { it.copy(engineMode = "full", nativeEngineVersion = "stable") }
                dialog?.dismiss()
            }
        } else if (fullWasmInstalled) {
            addEngineRow("Full - Downloaded", current.engineMode == "full" && current.nativeEngineVersion == "stable", null) {
                settingsStore.update { it.copy(engineMode = "full", nativeEngineVersion = "stable") }
                dialog?.dismiss()
            }
        } else {
            addEngineRow("Full", false, { downloadFullWasmEngine() }) {
                dialog?.dismiss()
                downloadFullWasmEngine()
            }
        }
        if (hasNativeArm64) {
            if (prInstalled) {
                addEngineRow("Full PR - Downloaded", current.engineMode == "full" && current.nativeEngineVersion == "pr", null) {
                    settingsStore.update { it.copy(engineMode = "full", nativeEngineVersion = "pr") }
                    dialog?.dismiss()
                }
            } else {
                addEngineRow("Full PR", false, { downloadFullPrEngine() }) {
                    dialog?.dismiss()
                    downloadFullPrEngine()
                }
            }
        }

        dialog = AlertDialog.Builder(this)
            .setTitle("Engines")
            .setView(box)
            .setNegativeButton("Close", null)
            .create()
        dialog?.show()
        applyWindowOverlayProtection(dialog?.window)
    }

    private fun downloadFullWasmEngine() {
        if (StockfishEngineAssets.isFullInstalled(this)) {
            settingsStore.update { it.copy(engineMode = "full", nativeEngineVersion = "stable") }
            return
        }
        val progressLabel = TextView(this).apply {
            text = "Downloading engine… 0%"
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 14f
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
            addView(progressLabel)
            addView(progressBar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(24)
            ).apply { topMargin = dp(12) })
        }
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("Full")
            .setView(content)
            .setCancelable(false)
            .create()
        progressDialog.show()
        applyWindowOverlayProtection(progressDialog.window)
        StockfishEngineAssets.downloadFull(
            this,
            { received, total ->
                val percent = ((received * 100L) / total.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                runOnUiThread {
                    progressBar.progress = percent
                    progressLabel.text = "Downloading engine… $percent%"
                }
            },
            { success ->
                runOnUiThread {
                    progressDialog.dismiss()
                    if (success) {
                        settingsStore.update { it.copy(engineMode = "full", nativeEngineVersion = "stable") }
                        Toast.makeText(this, "Full downloaded and selected.", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "Full download failed. Current engine selection was kept.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }

    private fun downloadFullPrEngine() {
        if (!Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }) {
            Toast.makeText(this, "Full PR requires an ARM64 device.", Toast.LENGTH_LONG).show()
            return
        }
        val progressLabel = TextView(this).apply {
            text = "Downloading engine… 0%"
            setTextColor(Color.parseColor("#E8EBE2"))
            textSize = 14f
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
            addView(progressLabel)
            addView(progressBar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(24)
            ).apply { topMargin = dp(12) })
        }
        val progressDialog = AlertDialog.Builder(this)
            .setTitle("Full PR")
            .setView(content)
            .setCancelable(false)
            .create()
        progressDialog.show()
        applyWindowOverlayProtection(progressDialog.window)
        StockfishPrEngineAssets.download(
            this,
            { received, total ->
                val percent = ((received * 100L) / total.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                runOnUiThread {
                    progressBar.progress = percent
                    progressLabel.text = "Downloading engine… $percent%"
                }
            },
            { success ->
                runOnUiThread {
                    progressDialog.dismiss()
                    if (success) {
                        settingsStore.update { it.copy(engineMode = "full", nativeEngineVersion = "pr") }
                        Toast.makeText(this, "Full PR downloaded and selected.", Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(this, "Full PR download failed. Current engine selection was kept.", Toast.LENGTH_LONG).show()
                    }
                }
            }
        )
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return powerManager.isIgnoringBatteryOptimizations(packageName)
    }

    private fun refreshBatteryOptimizationButton() {
        val button = batteryOptimizationButton ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || isIgnoringBatteryOptimizations()) {
            button.text = "Unrestricted battery usage: enabled"
            button.isEnabled = false
        } else {
            button.text = "Allow unrestricted battery usage"
            button.isEnabled = true
        }
    }

    private fun requestUnrestrictedBatteryUsage() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || isIgnoringBatteryOptimizations()) {
            refreshBatteryOptimizationButton()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Allow unrestricted battery usage?")
            .setMessage("This lets DuckChess+ run its lightweight board-presence checks more reliably in the background. It can increase battery use. You can decline and continue using DuckChess+ normally.")
            .setNegativeButton("Not now", null)
            .setPositiveButton("Continue") { _, _ ->
                try {
                    val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(request)
                } catch (_: Throwable) {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Throwable) {
                        Toast.makeText(this, "Open Android Settings → Apps → DuckChess+ → Battery to change this setting.", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }


    private fun openRustCoreLogsDialog() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val explanation = TextView(this).apply {
            text = "Temporary Rust-core event buffer. Entries are generated inside Rust and include board processing, state synchronization, engine request lifecycle and tactical fallback events. The in-memory buffer is bounded and is cleared when the app process ends."
            setTextColor(Color.parseColor("#AEB7A4"))
            textSize = 11f
        }
        content.addView(explanation)
        val logText = TextView(this).apply {
            text = com.duckchess.live.chess.RustChessCore.readCoreLogs()
            setTextColor(Color.parseColor("#DCE6D3"))
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val logScroll = ScrollView(this).apply {
            background = cardBg("#0D110B", "#39452E", 8)
            addView(logText)
        }
        content.addView(logScroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(340)
        ).apply { topMargin = dp(8) })
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun action(label: String, onClick: () -> Unit): Button =
            Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 11f
                setTextColor(Color.parseColor("#D9FF61"))
                background = cardBg("#222B1B", "#5E7429", 8)
                filterTouchesWhenObscured = true
                setOnClickListener { onClick() }
            }
        actions.addView(action("Refresh") {
            logText.text = com.duckchess.live.chess.RustChessCore.readCoreLogs()
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(4) })
        actions.addView(action("Copy all") {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("DuckChess+ Rust Core Logs", logText.text))
            Toast.makeText(this, "Rust logs copied", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        actions.addView(action("Save .txt") {
            val saved = ChessPlusStorage.saveRustLogs(
                this, com.duckchess.live.chess.RustChessCore.readCoreLogs()
            )
            Toast.makeText(
                this,
                if (saved != null) "Rust logs saved: ${saved.absolutePath}" else "Could not save Rust logs",
                Toast.LENGTH_LONG
            ).show()
        }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginStart = dp(4) })
        content.addView(actions, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
        ).apply { topMargin = dp(8) })
        AlertDialog.Builder(this)
            .setTitle("Rust Core Logs")
            .setView(content)
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openSettingsDialog() {
        val cfg = settingsStore.settings
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(8))
            setBackgroundColor(Color.parseColor("#171B14"))
        }

        val timeOptions = listOf("0.2 s" to 200, "0.4 s" to 400, "1 s" to 1000, "2.5 s" to 2500)
        box.addView(makeInfoLabel(
            "THINKING TIME",
            "Ignored by Maximum and Ultra, which use continuous position-driven search. Your saved time setting is preserved for Fast and Balanced."
        ))
        val timeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@LiveMainActivity, android.R.layout.simple_spinner_dropdown_item, timeOptions.map { it.first })
            setSelection(timeOptions.indexOfFirst { it.second == cfg.movetimeMs }.coerceAtLeast(1))
        }
        box.addView(timeSpinner)

        box.addView(makeInfoLabel(
            "THINKING LEVEL",
            "Fast and Balanced use the configured time and Elo setting. Maximum and Ultra use full-strength search and ignore the Elo handicap. Ultra requests a larger adaptive CPU and memory profile; Android thermal, battery, and available-memory limits still apply. Both continue analyzing the current position until it changes or analysis stops."
        ))
        val thinkingOptions = listOf(
            "Fast" to "fast",
            "Balanced" to "balanced",
            "Maximum" to "maximum",
            "Ultra" to "ultra"
        )
        val thinkingSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@LiveMainActivity, android.R.layout.simple_spinner_dropdown_item, thinkingOptions.map { it.first })
            setSelection(thinkingOptions.indexOfFirst { it.second == cfg.thinkingLevel }.coerceAtLeast(1))
        }
        box.addView(thinkingSpinner)

        box.addView(makeInfoLabel(
            "ENGINE",
            "Lite uses the compact built-in Stockfish 19 WASM engine. Full selects the verified Stockfish 19 native ARM64 engine. Maximum and Ultra honor the selected Lite or Full backend while using continuous full-strength search without the Elo handicap. Full PR remains an optional ARM64 development build."
        ))
        val hasNativeArm64 = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }
        val nativeFullPackaged = hasNativeArm64 && StockfishEngineAssets.isNativeFullPackaged(this)
        val nativeFullRunnable = hasNativeArm64 && StockfishEngineAssets.isNativeFullRunnable(this)
        val fullWasmInstalled = StockfishEngineAssets.isFullInstalled(this)
        val engineOptions = mutableListOf(
            "Lite - Built in" to ("lite" to "stable")
        )
        when {
            nativeFullPackaged -> engineOptions.add(
                (if (nativeFullRunnable) "Full - Built in" else "Full - Included (reinstall to enable)") to
                    ("full" to "stable")
            )
            fullWasmInstalled -> engineOptions.add("Full - Downloaded" to ("full" to "stable"))
            else -> engineOptions.add(
                (if (hasNativeArm64) "Full" else "Full - Download") to
                    ("full" to "stable")
            )
        }
        if (hasNativeArm64 && StockfishPrEngineAssets.isInstalled(this)) {
            engineOptions.add("Full PR - Downloaded" to ("full" to "pr"))
        }
        val engineSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@LiveMainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                engineOptions.map { it.first }
            )
            val selected = engineOptions.indexOfFirst {
                it.second.first == cfg.engineMode && it.second.second == cfg.nativeEngineVersion
            }
            setSelection(if (selected >= 0) selected else 0)
        }
        box.addView(engineSpinner)
        box.addView(makeInfoLabel(
            "SYZYGY TABLEBASES",
            "Import genuine Syzygy .rtbw/.rtbz files from a folder you choose. Files are copied into app-private storage without replacing existing files. Stockfish detects imported tables on its next startup; the current engine search is not restarted."
        ))
        val syzygyImportButton = Button(this).apply {
            text = "Import Syzygy tablebases"
            isAllCaps = false
            setTextColor(Color.parseColor("#E8EBE2"))
            background = cardBg("#222B1B", "#5E7429", 10)
            setOnClickListener {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    ),
                    REQ_SYZYGY_IMPORT
                )
            }
        }
        box.addView(syzygyImportButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(44)
        ).apply { topMargin = dp(4) })

        box.addView(makeInfoLabel(
            "YOUR PLAYING SIDE",
            "Auto follows the detected board orientation. Choose White or Black to override which side DuckChess+ treats as yours."
        ))
        val playerSideOptions = listOf("Auto-detect from board" to "auto", "I'm White" to "white", "I'm Black" to "black")
        val playerSideSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@LiveMainActivity, android.R.layout.simple_spinner_dropdown_item, playerSideOptions.map { it.first })
            setSelection(playerSideOptions.indexOfFirst { it.second == cfg.playerSide }.coerceAtLeast(0))
        }
        box.addView(playerSideSpinner)

        box.addView(makeInfoLabel(
            "SUGGESTED MOVES",
            "Maximum and Ultra use their fixed single-suggestion policy. Your saved move count is preserved for Fast and Balanced."
        ))
        val countOptions = listOf("1 move" to 1, "2 moves" to 2, "3 moves" to 3, "4 moves" to 4, "5 moves" to 5, "6 moves" to 6)
        val countSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@LiveMainActivity, android.R.layout.simple_spinner_dropdown_item, countOptions.map { it.first })
            setSelection((cfg.moveCount - 1).coerceIn(0, 5))
        }
        box.addView(countSpinner)

        fun refreshThinkingControlAvailability() {
            val selectedLevel = thinkingOptions[
                thinkingSpinner.selectedItemPosition.coerceIn(0, thinkingOptions.lastIndex)
            ].second
            val controlsIgnored = selectedLevel == "maximum" || selectedLevel == "ultra"
            val controlAlpha = if (controlsIgnored) 0.38f else 1f
            timeSpinner.isEnabled = !controlsIgnored
            timeSpinner.alpha = controlAlpha
            countSpinner.isEnabled = !controlsIgnored
            countSpinner.alpha = controlAlpha
        }
        thinkingSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshThinkingControlAvailability()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                refreshThinkingControlAvailability()
            }
        }
        refreshThinkingControlAvailability()

        box.addView(makeInfoLabel(
            "UNCLEAR PROTECTION",
            "Rust-powered full-board verification activates automatically when recognition becomes unclear. It checks fresh complete-board readings for up to 8 seconds, then waits for three consistent, high-confidence full-board frames before re-arming. Enabled by default."
        ))
        val unclearProtectionCb = CheckBox(this).apply {
            text = "Unclear Protection"
            isChecked = cfg.unclearProtectionEnabled
            setTextColor(Color.parseColor("#E8EBE2"))
        }
        box.addView(unclearProtectionCb)

        box.addView(makeInfoLabel(
            "BACKGROUND BATTERY ACCESS",
            "Unrestricted battery usage can help Android avoid delaying DuckChess+ background capture checks. It may increase battery consumption. This is optional; Deep Idle continues to work if you decline."
        ))
        batteryOptimizationButton = Button(this).apply {
            isAllCaps = false
            setTextColor(Color.parseColor("#E8EBE2"))
            background = cardBg("#222B1B", "#5E7429", 10)
            setOnClickListener { requestUnrestrictedBatteryUsage() }
        }
        box.addView(batteryOptimizationButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(42)
        ).apply {
            topMargin = dp(4)
            bottomMargin = dp(10)
        })
        refreshBatteryOptimizationButton()

        val arrowsCb = CheckBox(this).apply {
            text = "Show arrows"
            isChecked = cfg.showOverlayArrows
            setTextColor(Color.parseColor("#E8EBE2"))
        }
        val evalCb = CheckBox(this).apply {
            text = "Evaluation bar"
            isChecked = cfg.showOverlayEvalBar
            setTextColor(Color.parseColor("#E8EBE2"))
        }

        val moveQualityCb = CheckBox(this).apply {
            text = "Move Quality Feedback"
            isChecked = cfg.showMoveQualityFeedback
            setTextColor(Color.parseColor("#E8EBE2"))
        }
        box.addView(makeInfoLabel(
            "BOARD DISPLAY",
            "Choose whether suggested-move arrows and the evaluation bar appear on the live chessboard."
        ))
        box.addView(arrowsCb)
        box.addView(evalCb)
        box.addView(makeInfoLabel(
            "MOVE QUALITY FEEDBACK",
            "Show a yellow arrow and animated quality label for your latest move. Feedback stays visible through the opponent's turn and clears when your next move is detected. This setting only hides or shows feedback; it does not disable engine analysis."
        ))
        box.addView(moveQualityCb)

        val opacityHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val opacityLabel = makeLabel("ARROW OPACITY (${cfg.arrowOpacityPercent}%)")
        opacityHeader.addView(opacityLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        opacityHeader.addView(makeInfoButton(
            "Arrow opacity",
            "Controls the transparency of suggested-move arrows drawn over the live chessboard."
        ), LinearLayout.LayoutParams(dp(30), dp(30)))
        box.addView(opacityHeader)
        val alphaSeek = SeekBar(this).apply {
            max = 80
            progress = (cfg.arrowOpacityPercent - 20).coerceIn(0, 80)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    opacityLabel.text = "ARROW OPACITY (${20 + p}%)"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(alphaSeek)

        val clearThemesBtn = Button(this).apply {
            val count = LiveStateRepository.current.learnedThemeCount
            text = "Clear learned board themes ($count/50)"
            setTextColor(Color.parseColor("#FF7A70"))
            background = cardBg("#231A1A", "#523232", 8)
            isAllCaps = false
            filterTouchesWhenObscured = true
            setOnClickListener {
                SettingsStore.clearLearnedThemesOnDisk(this@LiveMainActivity)
                text = "Cleared learned board themes (0/50)"
            }
        }
        box.addView(clearThemesBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(10) })

        val clearWebSessionBtn = Button(this).apply {
            text = "Clear chess website session"
            setTextColor(Color.parseColor("#FFD29D"))
            background = cardBg("#231E16", "#5A4628", 8)
            applyStartIcon(this, R.drawable.ic_lock, Color.parseColor("#FFD29D"))
            isAllCaps = false
            filterTouchesWhenObscured = true
            setOnClickListener {
                isEnabled = false
                WebSessionCleaner.clearAllWebSessionData(
                    context = this@LiveMainActivity,
                    settingsStore = settingsStore,
                    activeWebView = null
                ) {
                    if (!isFinishing && !isDestroyed) {
                        isEnabled = true
                        Toast.makeText(
                            this@LiveMainActivity,
                            "Chess website session and cookies cleared",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
        box.addView(clearWebSessionBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(8) })

        val dialogScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#171B14"))
            filterTouchesWhenObscured = true
            addView(box)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Analysis & display settings")
            .setView(dialogScroll)
            .setPositiveButton("Save") { _, _ ->
                val selectedEngine = engineOptions[engineSpinner.selectedItemPosition.coerceIn(0, engineOptions.lastIndex)].second
                val selectedMode = selectedEngine.first
                val selectedNativeVersion = selectedEngine.second
                val saveOtherSettings: (String, String) -> Unit = { mode, nativeVersion ->
                    settingsStore.update {
                        it.copy(
                            movetimeMs = timeOptions[timeSpinner.selectedItemPosition].second,
                            thinkingLevel = thinkingOptions[thinkingSpinner.selectedItemPosition].second,
                            moveCount = countOptions[countSpinner.selectedItemPosition].second,
                            showOverlayArrows = arrowsCb.isChecked,
                            showOverlayEvalBar = evalCb.isChecked,
                            showMoveQualityFeedback = moveQualityCb.isChecked,
                            arrowOpacityPercent = 20 + alphaSeek.progress,
                            engineMode = mode,
                            nativeEngineVersion = nativeVersion,
                            playerSide = playerSideOptions[playerSideSpinner.selectedItemPosition].second,
                            unclearProtectionEnabled = unclearProtectionCb.isChecked
                        )
                    }
                }
                if (selectedNativeVersion == "pr" && !hasNativeArm64) {
                    Toast.makeText(this@LiveMainActivity, "Full PR requires an ARM64 device.", Toast.LENGTH_LONG).show()
                    saveOtherSettings("full", "stable")
                } else if (selectedMode == "lite" || nativeFullPackaged || fullWasmInstalled) {
                    saveOtherSettings(selectedMode, selectedNativeVersion)
                    if (selectedMode == "full" && !nativeFullPackaged && fullWasmInstalled) {
                        Toast.makeText(this@LiveMainActivity, "Using the downloaded Stockfish 19 Full WASM fallback. Native Full is not packaged in this APK.", Toast.LENGTH_LONG).show()
                    }
                } else {
                    AlertDialog.Builder(this@LiveMainActivity)
                        .setTitle("Download Stockfish 19 Full fallback?")
                        .setMessage("This APK does not contain a packaged Native Full engine. Download the optional Stockfish.js Full fallback? Lite remains available.")
                        .setNegativeButton("Use Lite") { _, _ -> saveOtherSettings("lite", "stable") }
                        .setPositiveButton("Download") { _, _ ->
                            val progressLabel = TextView(this@LiveMainActivity).apply {
                                text = "Downloading engine files… 0%"
                                setTextColor(Color.parseColor("#E8EBE2"))
                                textSize = 14f
                            }
                            val progressBar = ProgressBar(
                                this@LiveMainActivity,
                                null,
                                android.R.attr.progressBarStyleHorizontal
                            ).apply {
                                isIndeterminate = false
                                max = 100
                                progress = 0
                            }
                            val progressContent = LinearLayout(this@LiveMainActivity).apply {
                                orientation = LinearLayout.VERTICAL
                                setPadding(dp(20), dp(12), dp(20), dp(8))
                                addView(progressLabel)
                                addView(progressBar, LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    dp(24)
                                ).apply { topMargin = dp(12) })
                            }
                            val progressDialog = AlertDialog.Builder(this@LiveMainActivity)
                                .setTitle("Stockfish 19 Full fallback")
                                .setView(progressContent)
                                .setCancelable(false)
                                .create()
                            progressDialog.show()
                            StockfishEngineAssets.downloadFull(
                                this@LiveMainActivity,
                                { received, total ->
                                    val percent = ((received * 100L) / total.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                                    runOnUiThread {
                                        progressBar.progress = percent
                                        progressLabel.text = "Downloading engine files… $percent%"
                                    }
                                },
                                { success ->
                                    runOnUiThread {
                                        progressDialog.dismiss()
                                        if (success) {
                                            saveOtherSettings("full", "stable")
                                            Toast.makeText(this@LiveMainActivity, "Stockfish 19 Full fallback installed and selected", Toast.LENGTH_LONG).show()
                                        } else {
                                            Toast.makeText(this@LiveMainActivity, "Full fallback download failed. Lite remains selected.", Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            )
                        }
                        .show()
                }
            }
            .setNegativeButton("Close", null)
            .create()
        dialog.show()
        applyWindowOverlayProtection(dialog.window)
    }

    override fun onStateChanged(snapshot: LiveStatusSnapshot) {
        runOnUiThread {
            val hasOverlay = Settings.canDrawOverlays(this)
            if (!hasOverlay) {
                toggleBtn.text = "Grant overlay permission"
                applyStartIcon(toggleBtn, R.drawable.ic_unlock, Color.parseColor("#0F120D"))
                toggleBtn.setTextColor(Color.parseColor("#0F120D"))
                toggleBtn.background = solidBg("#FFB74D", 10)
                syncBtn.isEnabled = false
            } else if (snapshot.serviceRunning) {
                toggleBtn.text = "Stop Floating Overlay"
                applyStartIcon(toggleBtn, R.drawable.ic_stop, Color.parseColor("#0F120D"))
                toggleBtn.setTextColor(Color.parseColor("#0F120D"))
                toggleBtn.background = solidBg("#FF6B6B", 10)
                syncBtn.isEnabled = true
            } else {
                toggleBtn.text = "Enable Floating Overlay"
                applyStartIcon(toggleBtn, R.drawable.ic_play, Color.parseColor("#E8EBE2"))
                toggleBtn.setTextColor(Color.parseColor("#E8EBE2"))
                toggleBtn.background = cardBg("#222B1B", "#5E7429", 10)
                syncBtn.isEnabled = false
            }

            val statusSource = (snapshot.statusMessage + " " + snapshot.engineStatus).lowercase()
            statusLabel.text = when {
                !snapshot.serviceRunning -> "Stopped"
                !snapshot.hasProjection && !snapshot.inAppModeActive -> "Starting"
                statusSource.contains("recovering") -> "Recovering"
                statusSource.contains("unavailable") || statusSource.contains("failed") -> "Unavailable"
                statusSource.contains("checkmate") -> "Idling · Checkmate"
                statusSource.contains("idle") -> "Idling"
                snapshot.boardNormRect == null && !snapshot.inAppModeActive -> "Scanning for board"
                snapshot.analysis == null -> "Running"
                else -> "Running"
            }
            val side = if (snapshot.whiteToMove) "White" else "Black"
            turnLabel.text = "$side to move · Move ${snapshot.fullmoveNumber}"
            previewBoard.render(
                boardFen = snapshot.boardFen,
                orientation = snapshot.orientation,
                lastMoveUci = snapshot.lastMoveUci,
                checkSquare = snapshot.checkSquare,
                suggestions = snapshot.analysis?.suggestions ?: emptyList(),
                evaluation = snapshot.analysis?.evaluation
            )
        }
    }

    private fun makeCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg("#171B14", "#2A3123", 14)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
    }

    private fun makeLabel(txt: String): TextView {
        return TextView(this).apply {
            text = txt
            setTextColor(Color.parseColor("#8FA17D"))
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
        }
    }

    private fun cardBg(fillHex: String, strokeHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun solidBg(fillHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun hasUserInstalledCaCertificates(): Boolean {
        return try {
            val ks = KeyStore.getInstance("AndroidCAStore")
            ks.load(null, null)
            val aliases = ks.aliases()
            while (aliases.hasMoreElements()) {
                val alias = aliases.nextElement() ?: continue
                if (alias.startsWith("user:", ignoreCase = true)) {
                    return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun bindUpdateBanner(info: ReleaseUpdateInfo) {
        if (!this::updateBanner.isInitialized) return
        updateBannerText.text = "New version v${info.cleanVersion} · Tap to download update"
        updateBanner.setOnClickListener {
            if (hasUserInstalledCaCertificates()) {
                val warnDialog = AlertDialog.Builder(this)
                    .setTitle("Proxy / User CA certificate warning")
                    .setMessage(
                        "A custom CA certificate (HTTPS-decrypting Proxy / VPN) is installed on this device. " +
                            "An external browser may have downloaded files modified.\n\n" +
                            "Disable unfamiliar proxies/CA certificates before downloading, and only install updates signed for com.duckchess.plus."
                    )
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Open GitHub Releases") { _, _ ->
                        try {
                            val releasePageUrl = "https://github.com/NullTax/duckchess-android/releases/tag/v${info.cleanVersion}"
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(releasePageUrl)))
                        } catch (_: Throwable) {
                        }
                    }
                    .create()
                warnDialog.show()
                applyWindowOverlayProtection(warnDialog.window)
                return@setOnClickListener
            }
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
            } catch (_: Throwable) {
            }
        }
        updateBanner.visibility = View.VISIBLE
    }

    private fun checkForGitHubUpdateOnce(localVer: String) {
        cachedUpdateInfo?.let {
            bindUpdateBanner(it)
            return
        }
        synchronized(LiveMainActivity::class.java) {
            if (updateCheckStarted) return
            updateCheckStarted = true
        }
        Thread({
            var conn: HttpsURLConnection? = null
            try {
                conn = (URL(GITHUB_LATEST_RELEASE_API).openConnection() as HttpsURLConnection).apply {
                    instanceFollowRedirects = false
                    hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        val baseFactory = sslSocketFactory
                            ?: (SSLSocketFactory.getDefault() as SSLSocketFactory)
                        sslSocketFactory = Tls12OnlySocketFactory(baseFactory)
                    }
                    requestMethod = "GET"
                    connectTimeout = 4000
                    readTimeout = 4000
                    useCaches = false
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "DuckChessPlus/$localVer")
                }
                if (conn.responseCode == HttpsURLConnection.HTTP_OK &&
                    conn.contentLengthLong <= MAX_UPDATE_JSON_BYTES
                ) {
                    val body = conn.inputStream.use { readBoundedUtf8Body(it, MAX_UPDATE_JSON_BYTES) }
                    if (body != null) {
                        val json = JSONObject(body)
                        val tagName = json.optString("tag_name", "").trim()
                        val rawHtmlUrl = json.optString("html_url", "").trim()
                        var validatedApkUrl: String? = null
                        val assets = json.optJSONArray("assets")
                        if (assets != null) {
                            val maxAssets = minOf(assets.length(), 32)
                            for (i in 0 until maxAssets) {
                                val asset = assets.optJSONObject(i) ?: continue
                                val name = asset.optString("name", "")
                                val dl = asset.optString("browser_download_url", "").trim()
                                if (dl.isNotEmpty() &&
                                    (name.endsWith(".apk", ignoreCase = true) || dl.endsWith(".apk", ignoreCase = true))
                                ) {
                                    val candidate = UrlSecurityValidator.validateTrustedGitHubReleaseUrl(
                                        dl,
                                        requireApkAsset = true
                                    )
                                    if (candidate != null) {
                                        validatedApkUrl = candidate
                                        break
                                    }
                                }
                            }
                        }
                        val validatedHtmlUrl = UrlSecurityValidator.validateTrustedGitHubReleaseUrl(
                            rawHtmlUrl,
                            requireApkAsset = false
                        )
                        val targetUrl = validatedApkUrl ?: validatedHtmlUrl
                        if (tagName.isNotEmpty() &&
                            targetUrl != null &&
                            isRemoteVersionNewer(tagName, localVer)
                        ) {
                            val cleanVer = extractCleanVersion(tagName).ifEmpty {
                                tagName.removePrefix("v").removePrefix("V")
                            }
                            val info = ReleaseUpdateInfo(cleanVer, targetUrl)
                            cachedUpdateInfo = info
                            runOnUiThread {
                                if (!isFinishing && !isDestroyed) {
                                    bindUpdateBanner(info)
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }, "duckchess-github-update").apply {
            isDaemon = true
            start()
        }
    }

    private class Tls12OnlySocketFactory(
        private val delegate: SSLSocketFactory
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(): Socket = harden(delegate.createSocket())

        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            harden(delegate.createSocket(s, host, port, autoClose))

        override fun createSocket(host: String?, port: Int): Socket =
            harden(delegate.createSocket(host, port))

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int
        ): Socket = harden(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            harden(delegate.createSocket(host, port))

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int
        ): Socket = harden(delegate.createSocket(address, port, localAddress, localPort))

        private fun harden(socket: Socket): Socket {
            if (socket is SSLSocket) {
                val supported = socket.supportedProtocols ?: emptyArray()
                val modern = supported.filter { it == "TLSv1.3" || it == "TLSv1.2" }
                socket.enabledProtocols = if (modern.isNotEmpty()) {
                    modern.toTypedArray()
                } else {
                    arrayOf("TLSv1.2")
                }
            }
            return socket
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private data class ReleaseUpdateInfo(
        val cleanVersion: String,
        val downloadUrl: String
    )

    companion object {
        private const val REQ_MEDIA_PROJECTION = 4101
        private const val REQ_SYZYGY_IMPORT = 4102
        private const val REQ_CHESS_PLUS_LEGACY_STORAGE = 4111
        private const val MAX_UPDATE_JSON_BYTES = 256 * 1024
        private const val GITHUB_LATEST_RELEASE_API =
            "https://api.github.com/repos/NullTax/duckchess-android/releases/latest"

        private fun readBoundedUtf8Body(stream: InputStream, maxBytes: Int): String? {
            val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) {
                    return null
                }
                out.write(buffer, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        }

        @Volatile
        private var updateCheckStarted = false

        @Volatile
        private var cachedUpdateInfo: ReleaseUpdateInfo? = null

        private fun extractCleanVersion(raw: String): String {
            val trimmed = raw.trim().removePrefix("v").removePrefix("V")
            return Regex("\\d+(?:\\.\\d+)*").find(trimmed)?.value ?: ""
        }

        internal fun parseSemVerTuple(raw: String): List<Int> {
            val cleaned = extractCleanVersion(raw)
            if (cleaned.isEmpty()) return emptyList()
            return cleaned.split('.').mapNotNull { it.toIntOrNull() }
        }

        internal fun isRemoteVersionNewer(remoteRaw: String, localRaw: String): Boolean {
            val remote = parseSemVerTuple(remoteRaw)
            val local = parseSemVerTuple(localRaw)
            if (remote.isEmpty() || local.isEmpty()) return false
            val len = maxOf(remote.size, local.size)
            for (i in 0 until len) {
                val r = remote.getOrElse(i) { 0 }
                val l = local.getOrElse(i) { 0 }
                if (r != l) return r > l
            }
            return false
        }
    }
}
