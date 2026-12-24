package com.duckchess.live.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import com.duckchess.live.debug.WirelessDebuggingPairingCoordinator
import com.duckchess.live.model.NormalizedRect

/** Window awareness and opt-in two-tap execution. Vision/Rust remain responsible for capture and verification. */
class DuckChessAccessibilityService : AccessibilityService() {
    @Volatile private var foregroundPackage: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        active = this
        AccessibilityWindowSignals.recordWindowChange()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                event.packageName?.toString()?.let { foregroundPackage = it }
                AccessibilityWindowSignals.recordWindowChange()
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> AccessibilityWindowSignals.recordWindowChange()
        }
        WirelessDebuggingPairingCoordinator.inspectSettingsPairingScreen(this, event?.packageName?.toString())
    }

    override fun onInterrupt() = Unit
    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (active === this) active = null
        return super.onUnbind(intent)
    }
    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    private fun executeTwoTapMove(uci: String, board: NormalizedRect, orientation: String,
        screenWidth: Int, screenHeight: Int, callback: (Boolean, String) -> Unit) {
        val pkg = foregroundPackage.orEmpty().lowercase()
        if (pkg.isBlank() || isBlockedTarget(pkg)) {
            callback(false, "Auto Play blocked for this foreground app"); return
        }
        val points = BoardTapGeometry.mapMove(uci, board, orientation, screenWidth, screenHeight)
        if (points == null) { callback(false, "Invalid move or board coordinates"); return }
        dispatchTap(points.first.x, points.first.y) { first ->
            if (!first) { callback(false, "Source tap was not dispatched"); return@dispatchTap }
            mainHandler.postDelayed({
                dispatchTap(points.second.x, points.second.y) { second ->
                    callback(second, if (second) "Both move taps dispatched" else "Destination tap was not dispatched")
                }
            }, 110L)
        }
    }

    private fun dispatchTap(x: Float, y: Float, callback: (Boolean) -> Unit) {
        val path = Path().apply { moveTo(x, y); lineTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 70L)).build()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = callback(true)
            override fun onCancelled(gestureDescription: GestureDescription?) = callback(false)
        }, mainHandler)
        if (!accepted) callback(false)
    }

    private fun isBlockedTarget(pkg: String): Boolean {
        if (pkg == "com.duckchess.plus" || pkg == "com.chess" || pkg == "org.lichess.mobileapp") return true
        return listOf("chrome", "firefox", "browser", "opera", "edge", "duckduckgo", "webview").any { blocked -> pkg.contains(blocked) }
    }

    companion object {
        @Volatile private var active: DuckChessAccessibilityService? = null
        fun dispatchMove(uci: String, board: NormalizedRect, orientation: String,
            screenWidth: Int, screenHeight: Int, callback: (Boolean, String) -> Unit): Boolean {
            val service = active ?: return false
            service.mainHandler.post { service.executeTwoTapMove(uci, board, orientation, screenWidth, screenHeight, callback) }
            return true
        }
        fun isConnected(): Boolean = active != null
    }
}
