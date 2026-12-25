package com.duckchess.live.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.duckchess.live.debug.WirelessDebuggingPairingCoordinator
import com.duckchess.live.model.NormalizedRect

/** Android-only window observation and gesture dispatch. Move policy and geometry live in Rust. */
class DuckChessAccessibilityService : AccessibilityService() {
    private val mainHandler = Handler(Looper.getMainLooper())

    data class ForegroundSnapshot(val packageName: String, val visibleText: String)

    override fun onServiceConnected() {
        super.onServiceConnected()
        active = this
        AccessibilityWindowSignals.recordWindowChange()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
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

    private fun readActiveWindowSnapshot(): ForegroundSnapshot? {
        val root = rootInActiveWindow ?: return null
        val packageName = root.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return null
        val text = StringBuilder(512)
        fun collect(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 12 || text.length >= 12_000) return
            node.text?.toString()?.let { text.append(' ').append(it) }
            node.contentDescription?.toString()?.let { text.append(' ').append(it) }
            for (i in 0 until minOf(node.childCount, 80)) collect(node.getChild(i), depth + 1)
        }
        collect(root, 0)
        return ForegroundSnapshot(packageName, text.toString())
    }

    private fun executeMove(
        sessionId: Long,
        uci: String,
        board: NormalizedRect,
        orientation: String,
        screenWidth: Int,
        screenHeight: Int,
        expectedGeneration: Long,
        expectedFen: String,
        currentGeneration: () -> Long,
        callback: (Boolean, String) -> Unit
    ) {
        fun fail(reason: String) { callback(false, reason) }
        if (currentGeneration() != expectedGeneration) {
            fail("Board changed before Auto Play could tap")
            return
        }
        val firstWindow = readActiveWindowSnapshot()
        if (firstWindow == null) {
            fail("No active foreground window")
            return
        }
        if (!NativeLivePipeline.canDispatchAutoPlay(
                sessionId, expectedGeneration, expectedFen, uci,
                firstWindow.packageName, firstWindow.visibleText,
                android.os.SystemClock.elapsedRealtime()
            )) {
            fail("Auto Play blocked · Unsupported target, bot not detected, or move is stale")
            return
        }
        val left = board.left * screenWidth
        val top = board.top * screenHeight
        val size = minOf(board.width() * screenWidth, board.height() * screenHeight)
        val points = NativeLivePipeline.tapPoints(
            sessionId, expectedGeneration, expectedFen, uci,
            left, top, size, screenWidth, screenHeight, orientation == "black"
        )
        if (points == null) {
            fail("Rust rejected move geometry or board generation")
            return
        }

        fun validateCurrentWindow(): Boolean {
            if (currentGeneration() != expectedGeneration) return false
            val current = readActiveWindowSnapshot() ?: return false
            if (current.packageName != firstWindow.packageName) return false
            return NativeLivePipeline.validateTap(
                sessionId, expectedGeneration, expectedFen, uci,
                current.packageName, current.visibleText
            )
        }

        if (!validateCurrentWindow()) {
            fail("Board or foreground bot target changed before source tap")
            return
        }
        dispatchTap(points[0], points[1]) { first ->
            if (!first) {
                fail("Source tap was not dispatched")
                return@dispatchTap
            }
            mainHandler.postDelayed({
                if (!validateCurrentWindow()) {
                    fail("Board or foreground target changed · destination tap cancelled")
                    return@postDelayed
                }
                dispatchTap(points[2], points[3]) { second ->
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

    companion object {
        @Volatile private var active: DuckChessAccessibilityService? = null

        fun activeWindowForAutoPlay(): Pair<String, String>? =
            active?.readActiveWindowSnapshot()?.let { it.packageName to it.visibleText }

        fun dispatchMove(
            sessionId: Long,
            uci: String,
            board: NormalizedRect,
            orientation: String,
            screenWidth: Int,
            screenHeight: Int,
            expectedGeneration: Long,
            expectedFen: String,
            currentGeneration: () -> Long,
            callback: (Boolean, String) -> Unit
        ): Boolean {
            val service = active ?: return false
            service.mainHandler.post {
                service.executeMove(
                    sessionId, uci, board, orientation, screenWidth, screenHeight,
                    expectedGeneration, expectedFen, currentGeneration, callback
                )
            }
            return true
        }

        fun isConnected(): Boolean = active != null
    }
}
