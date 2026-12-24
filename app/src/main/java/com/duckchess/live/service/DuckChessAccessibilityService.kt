package com.duckchess.live.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.duckchess.live.debug.WirelessDebuggingPairingCoordinator

/**
 * Optional window awareness. It reads text only from Android Settings' pairing-code
 * screen while the user has explicitly activated the Wireless Debugging assistant.
 * It never performs gestures or controls apps.
 */
class DuckChessAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityWindowSignals.recordWindowChange()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> AccessibilityWindowSignals.recordWindowChange()
        }
        WirelessDebuggingPairingCoordinator.inspectSettingsPairingScreen(
            this,
            event?.packageName?.toString()
        )
    }

    override fun onInterrupt() = Unit
}
