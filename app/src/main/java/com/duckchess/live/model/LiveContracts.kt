package com.duckchess.live.model

import java.util.concurrent.CopyOnWriteArrayList

enum class MoveCategory(val wireName: String, val displayLabel: String) {
    BRILLIANT("brilliant", "Brilliant"),
    BEST("best", "Best"),
    EXCELLENT("excellent", "Excellent"),
    GOOD("good", "Good"),
    INACCURACY("inaccuracy", "Inaccuracy"),
    MISTAKE("mistake", "Mistake"),
    BLUNDER("blunder", "Blunder"),
    PREMOVE("premove", "Premove");

    companion object {
        fun fromWireName(value: String?): MoveCategory =
            values().firstOrNull { it.wireName == value?.lowercase() } ?: BEST
    }
}

enum class EvalType {
    CP,
    MATE
}

/**
 * Score is always normalized from White's point of view (+ favors White, - favors Black).
 */
data class EvalScore(
    val type: EvalType,
    val value: Int,
    val whiteExpectedScore: Float? = null
) {
    fun formatText(): String {
        return if (type == EvalType.MATE) {
            if (value >= 0) "M${kotlin.math.abs(value)}" else "-M${kotlin.math.abs(value)}"
        } else {
            val pawns = value / 100.0
            if (value >= 0) String.format(java.util.Locale.US, "+%.1f", pawns)
            else String.format(java.util.Locale.US, "%.1f", pawns)
        }
    }

    fun whiteFraction(): Float {
        if (type == EvalType.MATE) {
            return if (value >= 0) 0.98f else 0.02f
        }
        whiteExpectedScore?.takeIf { it.isFinite() }?.let {
            return it.coerceIn(0.02f, 0.98f)
        }
        val clamped = value.coerceIn(-1000, 1000).toDouble()
        return (1.0 / (1.0 + kotlin.math.exp(-clamped / 250.0))).toFloat().coerceIn(0.02f, 0.98f)
    }

    fun whitePercent(): Int = (whiteFraction() * 100f).toInt().coerceIn(2, 98)
}

data class MoveSuggestion(
    val move: String,
    val san: String,
    val category: MoveCategory,
    val evaluation: EvalScore? = null,
    val depth: Int = 0,
    val lossCp: Int = 0,
    val reason: String? = null
) {
    fun promotionPieceChar(): Char? {
        if (move.length < 5) return null
        val ch = move[4].lowercaseChar()
        return if (ch == 'q' || ch == 'n' || ch == 'r' || ch == 'b') ch else null
    }

    fun promotionBadgeLabel(): String? = when (promotionPieceChar()) {
        'q' -> "=Q"
        'n' -> "=N"
        'r' -> "=R"
        'b' -> "=B"
        else -> null
    }

    // Kept as a legacy compatibility helper; visible UI uses English labels.
    fun promotionVietnameseLabel(): String? = when (promotionPieceChar()) {
        'q' -> "Phong Hậu"
        'n' -> "Phong Mã"
        'r' -> "Phong Xe"
        'b' -> "Phong Tượng"
        else -> null
    }
}

data class EngineTelemetry(
    val selDepth: Int = 0,
    val nodes: Long = 0L,
    val nodesPerSecond: Long = 0L,
    val hashFullPermille: Int = 0,
    val tablebaseHits: Long = 0L,
    val elapsedMs: Long = 0L
)

data class EngineLine(
    val rank: Int,
    val move: String,
    val san: String,
    val evaluation: EvalScore?,
    val depth: Int,
    val pv: List<String>,
    val telemetry: EngineTelemetry? = null
)

data class AnalysisSnapshot(
    val fen: String,
    val bestMove: String?,
    val bestSan: String?,
    val evaluation: EvalScore?,
    val depth: Int,
    val suggestions: List<MoveSuggestion>,
    val isPremove: Boolean = false,
    val isCheckmate: Boolean = false,
    val telemetry: EngineTelemetry? = null
)

/** Move-quality result for the player's most recently completed move. */
data class MoveQualityFeedback(
    val move: String,
    val category: MoveCategory,
    val lossCp: Int,
    val generation: Long
) {
    val label: String get() = category.displayLabel
}


data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun width(): Float = (right - left).coerceAtLeast(0f)
    fun height(): Float = (bottom - top).coerceAtLeast(0f)
}

data class LiveSettings(
    val elo: Int? = null, // null = Max strength, else approximate 200..3150
    val movetimeMs: Int = 400,
    val thinkingLevel: String = "balanced",
    val moveCount: Int = 3,
    val whiteOpeningKey: String = "",
    val blackOpeningKey: String = "",
    val arrowOpacityPercent: Int = 88,
    val showOverlayArrows: Boolean = true,
    val showOverlayEvalBar: Boolean = true,
    val showMoveQualityFeedback: Boolean = true,
    val inAppChessUrl: String = "https://www.chess.com/play/online",
    val engineMode: String = "lite",
    val nativeEngineVersion: String = "stable",
    // auto follows detected board orientation; white/black lets the player override it.
    val playerSide: String = "auto",
    val unclearProtectionEnabled: Boolean = true,
    val autoPlayEnabled: Boolean = false
) {
    fun requiresEngineReanalysis(previous: LiveSettings?): Boolean {
        if (previous == null) return true
        return elo != previous.elo ||
            movetimeMs != previous.movetimeMs ||
            thinkingLevel != previous.thinkingLevel ||
            moveCount != previous.moveCount ||
            whiteOpeningKey != previous.whiteOpeningKey ||
            blackOpeningKey != previous.blackOpeningKey ||
            engineMode != previous.engineMode ||
            nativeEngineVersion != previous.nativeEngineVersion ||
            playerSide != previous.playerSide ||
            autoPlayEnabled != previous.autoPlayEnabled
    }
}

data class LiveStatusSnapshot(
    val serviceRunning: Boolean = false,
    val hasProjection: Boolean = false,
    val inAppModeActive: Boolean = false,
    val isProtectedBlackFrame: Boolean = false,
    val isModalOccluded: Boolean = false,
    val fen: String = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
    val boardFen: String = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR",
    val orientation: String = "white",
    val whiteToMove: Boolean = true,
    val fullmoveNumber: Int = 1,
    val lastMoveUci: String? = null,
    val checkSquare: String? = null,
    val statusMessage: String = "Ready",
    val engineStatus: String = "Engine idle",
    val captureDiagnostics: String = "",
    val analysis: AnalysisSnapshot? = null,
    val moveQualityFeedback: MoveQualityFeedback? = null,
    val learnedThemeCount: Int = 0,
    val boardNormRect: NormalizedRect? = null
)

interface LiveStateListener {
    fun onStateChanged(snapshot: LiveStatusSnapshot)
}

object LiveStateRepository {
    @Volatile
    var current: LiveStatusSnapshot = LiveStatusSnapshot()
        private set

    @Volatile
    var isMainActivityVisible: Boolean = false
        private set

    @Volatile
    var onMainActivityVisibilityChanged: ((Boolean) -> Unit)? = null

    private val themeClearListeners = CopyOnWriteArrayList<() -> Unit>()
    private val listeners = CopyOnWriteArrayList<LiveStateListener>()

    fun addThemeClearListener(listener: () -> Unit) {
        themeClearListeners.addIfAbsent(listener)
    }

    fun removeThemeClearListener(listener: () -> Unit) {
        themeClearListeners.remove(listener)
    }

    fun notifyThemesCleared() {
        update { it.copy(learnedThemeCount = 0) }
        for (cb in themeClearListeners) cb.invoke()
    }

    fun setMainActivityVisible(visible: Boolean) {
        if (isMainActivityVisible != visible) {
            isMainActivityVisible = visible
            onMainActivityVisibilityChanged?.invoke(visible)
        }
    }

    fun addListener(listener: LiveStateListener) {
        listeners.addIfAbsent(listener)
        listener.onStateChanged(current)
    }

    fun removeListener(listener: LiveStateListener) {
        listeners.remove(listener)
    }

    @Synchronized
    fun update(transform: (LiveStatusSnapshot) -> LiveStatusSnapshot) {
        val next = transform(current)
        current = next
        for (listener in listeners) listener.onStateChanged(next)
    }
}
