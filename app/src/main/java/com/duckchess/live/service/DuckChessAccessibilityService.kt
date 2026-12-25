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
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        active = this
        AccessibilityWindowSignals.recordWindowChange()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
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

    private data class ForegroundWindowSnapshot(
        val packageName: String?,
        val visibleText: String
    )

    private fun readActiveWindowSnapshot(): ForegroundWindowSnapshot {
        val root = rootInActiveWindow ?: return ForegroundWindowSnapshot(null, "")
        val text = StringBuilder(512)
        fun collect(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 12 || text.length >= 12_000) return
            node.text?.toString()?.let { text.append(' ').append(it) }
            node.contentDescription?.toString()?.let { text.append(' ').append(it) }
            for (index in 0 until minOf(node.childCount, 80)) {
                collect(node.getChild(index), depth + 1)
            }
        }
        collect(root, 0)
        return ForegroundWindowSnapshot(root.packageName?.toString(), text.toString())
    }

    private fun executeTwoTapMove(
        uci: String,
        board: NormalizedRect,
        orientation: String,
        screenWidth: Int,
        screenHeight: Int,
        expectedGeneration: Long,
        currentGeneration: () -> Long,
        callback: (Boolean, String) -> Unit
    ) {
        if (currentGeneration() != expectedGeneration) {
            callback(false, "Board changed before Auto Play could tap"); return
        }
        val initialWindow = readActiveWindowSnapshot()
        val initialDecision = AutoPlayTargetPolicy.evaluate(
            initialWindow.packageName, initialWindow.visibleText
        )
        if (!initialDecision.allowed) {
            callback(false, "Auto Play blocked · ${AutoPlayTargetPolicy.describeBlocked(initialDecision)}")
            return
        }
        val points = BoardTapGeometry.mapMove(uci, board, orientation, screenWidth, screenHeight)
        if (points == null) { callback(false, "Invalid move or board coordinates"); return }

        // A board generation is checked immediately before each gesture.
        if (currentGeneration() != expectedGeneration) {
            callback(false, "Board changed before source tap"); return
        }
        dispatchTap(points.first.x, points.first.y) { first ->
            if (!first) { callback(false, "Source tap was not dispatched"); return@dispatchTap }
            mainHandler.postDelayed({
                if (currentGeneration() != expectedGeneration) {
                    callback(false, "Board changed after source tap · destination tap cancelled")
                    return@postDelayed
                }
                val destinationWindow = readActiveWindowSnapshot()
                val destinationDecision = AutoPlayTargetPolicy.evaluate(
                    destinationWindow.packageName, destinationWindow.visibleText
                )
                if (!destinationDecision.allowed ||
                    destinationWindow.packageName != initialWindow.packageName
                ) {
                    val reason = if (!destinationDecision.allowed) {
                        AutoPlayTargetPolicy.describeBlocked(destinationDecision)
                    } else {
                        "Foreground app changed between move taps"
                    }
                    callback(false, "Auto Play stopped · $reason")
                    return@postDelayed
                }
                if (currentGeneration() != expectedGeneration) {
                    callback(false, "Board changed before destination tap")
                    return@postDelayed
                }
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


    companion object {
        @Volatile private var active: DuckChessAccessibilityService? = null
        fun dispatchMove(
            uci: String,
            board: NormalizedRect,
            orientation: String,
            screenWidth: Int,
            screenHeight: Int,
            expectedGeneration: Long,
            currentGeneration: () -> Long,
            callback: (Boolean, String) -> Unit
        ): Boolean {
            val service = active ?: return false
            service.mainHandler.post {
                service.executeTwoTapMove(
                    uci, board, orientation, screenWidth, screenHeight,
                    expectedGeneration, currentGeneration, callback
                )
            }
            return true
        }
        fun isConnected(): Boolean = active != null
    }
}
