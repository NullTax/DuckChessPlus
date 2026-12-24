package com.duckchess.live.service

import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight signal shared by the optional AccessibilityService and the capture worker.
 * It carries no screen content or package identity; it only tells Deep Idle that a window
 * transition occurred and that the next available capture frame should be probed immediately.
 */
internal object AccessibilityWindowSignals {
    private val revisionCounter = AtomicLong(0L)

    val revision: Long
        get() = revisionCounter.get()

    @Volatile
    var onWindowChange: (() -> Unit)? = null

    fun recordWindowChange() {
        revisionCounter.incrementAndGet()
        try {
            onWindowChange?.invoke()
        } catch (_: RuntimeException) {
            // Accessibility must never take down the system-bound service.
        }
    }
}
