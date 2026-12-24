package com.duckchess.live.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Optional, event-only assistance for waking Deep Idle after an app/window transition.
 * This service does not retrieve window contents, read text, perform gestures, or draw UI.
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
    }

    override fun onInterrupt() = Unit
}
