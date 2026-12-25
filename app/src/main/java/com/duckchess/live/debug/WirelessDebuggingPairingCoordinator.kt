package com.duckchess.live.debug

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot, user-initiated pairing-code reader.
 * It inspects content only while active and only when the event originated from Android Settings.
 */
internal object WirelessDebuggingPairingCoordinator {
    private val active = AtomicBoolean(false)
    @Volatile private var callback: ((String) -> Unit)? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun start(onCode: (String) -> Unit) {
        callback = onCode
        active.set(true)
    }

    fun stop() {
        active.set(false)
        callback = null
    }

    fun inspectSettingsPairingScreen(service: AccessibilityService, packageName: String?) {
        if (!active.get() || packageName != "com.android.settings") return
        val root = try { service.rootInActiveWindow } catch (_: Throwable) { null } ?: return
        try {
            val text = StringBuilder()
            collectText(root, text, 0)
            val code = parsePairingCode(text.toString()) ?: return
            if (!active.compareAndSet(true, false)) return
            val receiver = callback
            callback = null
            if (receiver != null) mainHandler.post { receiver(code) }
        } catch (_: Throwable) {
        } finally {
            recycleNode(root)
        }
    }

    internal fun parsePairingCode(content: String): String? {
        val lower = content.lowercase()
        val pairingScreen = lower.contains("pairing code") &&
            (lower.contains("wireless debugging") || lower.contains("pair device") ||
                lower.contains("pair with device"))
        if (!pairingScreen) return null
        val match = Regex("(?<!\\d)(\\d{3})[-\\s]?(\\d{3})(?!\\d)").find(content) ?: return null
        return match.groupValues[1] + match.groupValues[2]
    }

    @Suppress("DEPRECATION")
    private fun recycleNode(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) node.recycle()
    }

    private fun collectText(node: AccessibilityNodeInfo, output: StringBuilder, depth: Int) {
        if (depth > 24) return
        node.text?.toString()?.takeIf { it.isNotBlank() }?.let {
            output.append(it).append(' ')
        }
        node.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let {
            output.append(it).append(' ')
        }
        for (index in 0 until node.childCount) {
            val child = try { node.getChild(index) } catch (_: Throwable) { null } ?: continue
            try { collectText(child, output, depth + 1) } finally {
                recycleNode(child)
            }
        }
    }
}
