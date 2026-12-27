package com.duckchess.live.config

import android.content.Context
import android.content.SharedPreferences
import com.duckchess.live.model.LiveSettings
import com.duckchess.live.model.LiveStateRepository
import com.duckchess.live.security.UrlSecurityValidator
import com.duckchess.live.storage.ChessPlusStorage
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

interface SettingsListener {
    fun onSettingsChanged(settings: LiveSettings)
}

class SettingsStore private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences("duckchess_live_prefs", Context.MODE_PRIVATE)
    private val listeners = CopyOnWriteArrayList<SettingsListener>()

    @Volatile
    var settings: LiveSettings = load()
        private set

    private fun load(): LiveSettings {
        val rawElo = prefs.getInt(KEY_ELO, 3200).coerceIn(200, 3200)
        val rawStoredUrl = prefs.getString(KEY_IN_APP_URL, DEFAULT_IN_APP_URL)
        val safeUrl = UrlSecurityValidator.sanitizeUserChessUrl(rawStoredUrl)?.persistedSafeUrl
            ?: DEFAULT_IN_APP_URL
        return LiveSettings(
            elo = if (rawElo >= 3200) null else rawElo.coerceIn(200, 3190),
            movetimeMs = prefs.getInt(KEY_MOVETIME_MS, 400).coerceIn(100, 120_000),
            thinkingLevel = prefs.getString(KEY_THINKING_LEVEL, "balanced")?.takeIf { it == "fast" || it == "balanced" || it == "maximum" || it == "ultra" } ?: "balanced",
            moveCount = prefs.getInt(KEY_MOVE_COUNT, 6).coerceIn(1, 6),
            whiteOpeningKey = prefs.getString(KEY_WHITE_OPENING, "") ?: "",
            blackOpeningKey = prefs.getString(KEY_BLACK_OPENING, "") ?: "",
            arrowOpacityPercent = prefs.getInt(KEY_ARROW_OPACITY, 88).coerceIn(20, 100),
            showOverlayArrows = prefs.getBoolean(KEY_SHOW_ARROWS, true),
            showOverlayEvalBar = prefs.getBoolean(KEY_SHOW_EVAL_BAR, true),
            showMoveQualityFeedback = prefs.getBoolean(KEY_SHOW_MOVE_QUALITY_FEEDBACK, true),
            inAppChessUrl = safeUrl,
            engineMode = prefs.getString(KEY_ENGINE_MODE, "lite")?.takeIf { it == "lite" || it == "full" } ?: "lite",
            nativeEngineVersion = prefs.getString(KEY_NATIVE_ENGINE_VERSION, "stable")?.takeIf { it == "stable" || it == "pr" } ?: "stable",
            playerSide = prefs.getString(KEY_PLAYER_SIDE, "auto")?.takeIf { it == "auto" || it == "white" || it == "black" } ?: "auto",
            unclearProtectionEnabled = prefs.getBoolean(KEY_UNCLEAR_PROTECTION, true),
            autoPlayEnabled = prefs.getBoolean(KEY_AUTO_PLAY, false)
        )
    }

    fun update(transform: (LiveSettings) -> LiveSettings): LiveSettings {
        val rawNext = transform(settings)
        val safePersistedUrl = UrlSecurityValidator.sanitizeUserChessUrl(rawNext.inAppChessUrl)?.persistedSafeUrl
            ?: DEFAULT_IN_APP_URL
        val next = rawNext.copy(inAppChessUrl = safePersistedUrl)
        settings = next
        prefs.edit()
            .putInt(KEY_ELO, next.elo ?: 3200)
            .putInt(KEY_MOVETIME_MS, next.movetimeMs)
            .putString(KEY_THINKING_LEVEL, next.thinkingLevel)
            .putInt(KEY_MOVE_COUNT, next.moveCount)
            .putString(KEY_WHITE_OPENING, next.whiteOpeningKey)
            .putString(KEY_BLACK_OPENING, next.blackOpeningKey)
            .putInt(KEY_ARROW_OPACITY, next.arrowOpacityPercent)
            .putBoolean(KEY_SHOW_ARROWS, next.showOverlayArrows)
            .putBoolean(KEY_SHOW_EVAL_BAR, next.showOverlayEvalBar)
            .putBoolean(KEY_SHOW_MOVE_QUALITY_FEEDBACK, next.showMoveQualityFeedback)
            .putString(KEY_IN_APP_URL, safePersistedUrl)
            .putString(KEY_ENGINE_MODE, next.engineMode)
            .putString(KEY_NATIVE_ENGINE_VERSION, next.nativeEngineVersion)
            .putString(KEY_PLAYER_SIDE, next.playerSide)
            .putBoolean(KEY_UNCLEAR_PROTECTION, next.unclearProtectionEnabled)
            .putBoolean(KEY_AUTO_PLAY, next.autoPlayEnabled)
            .apply()
        ChessPlusStorage.exportSettings(appContext, settingsToJson(next))
        for (l in listeners) {
            l.onSettingsChanged(next)
        }
        return next
    }

    fun exportSettingsJson(): JSONObject = settingsToJson(settings)

    /**
     * Restore only recognized, schema-versioned preferences from the user-selected Chess+ folder.
     * Existing local settings remain authoritative unless the user reconnects an external backup.
     */
    fun restoreFromExternalJson(json: JSONObject): Boolean {
        if (json.optInt("schema_version", -1) != 1) return false
        val restoredUrl = json.optString("in_app_chess_url", DEFAULT_IN_APP_URL)
        val rawElo = if (json.isNull("elo")) 3200 else json.optInt("elo", 3200).coerceIn(200, 3200)
        val mode = json.optString("engine_mode", "lite").takeIf { it == "lite" || it == "full" } ?: "lite"
        val nativeVersion = json.optString("native_engine_version", "stable")
            .takeIf { it == "stable" || it == "pr" } ?: "stable"
        val side = json.optString("player_side", "auto")
            .takeIf { it == "auto" || it == "white" || it == "black" } ?: "auto"
        update { current ->
            current.copy(
                elo = if (rawElo >= 3200) null else rawElo.coerceIn(200, 3190),
                movetimeMs = json.optInt("movetime_ms", current.movetimeMs).coerceIn(100, 120_000),
                thinkingLevel = json.optString("thinking_level", current.thinkingLevel)
                    .takeIf { it == "fast" || it == "balanced" || it == "maximum" || it == "ultra" }
                    ?: current.thinkingLevel,
                moveCount = json.optInt("move_count", current.moveCount).coerceIn(1, 6),
                whiteOpeningKey = json.optString("white_opening_key", current.whiteOpeningKey).take(128),
                blackOpeningKey = json.optString("black_opening_key", current.blackOpeningKey).take(128),
                arrowOpacityPercent = json.optInt("arrow_opacity_percent", current.arrowOpacityPercent).coerceIn(20, 100),
                showOverlayArrows = json.optBoolean("show_overlay_arrows", current.showOverlayArrows),
                showOverlayEvalBar = json.optBoolean("show_overlay_eval_bar", current.showOverlayEvalBar),
                showMoveQualityFeedback = json.optBoolean("show_move_quality_feedback", current.showMoveQualityFeedback),
                inAppChessUrl = restoredUrl,
                engineMode = mode,
                nativeEngineVersion = nativeVersion,
                playerSide = side,
                unclearProtectionEnabled = json.optBoolean("unclear_protection_enabled", current.unclearProtectionEnabled),
                autoPlayEnabled = json.optBoolean("auto_play_enabled", current.autoPlayEnabled)
            )
        }
        return true
    }

    private fun settingsToJson(value: LiveSettings): JSONObject = JSONObject()
        .put("schema_version", 1)
        .put("elo", value.elo ?: JSONObject.NULL)
        .put("movetime_ms", value.movetimeMs)
        .put("thinking_level", value.thinkingLevel)
        .put("move_count", value.moveCount)
        .put("white_opening_key", value.whiteOpeningKey)
        .put("black_opening_key", value.blackOpeningKey)
        .put("arrow_opacity_percent", value.arrowOpacityPercent)
        .put("show_overlay_arrows", value.showOverlayArrows)
        .put("show_overlay_eval_bar", value.showOverlayEvalBar)
        .put("show_move_quality_feedback", value.showMoveQualityFeedback)
        .put("in_app_chess_url", value.inAppChessUrl)
        .put("engine_mode", value.engineMode)
        .put("native_engine_version", value.nativeEngineVersion)
        .put("player_side", value.playerSide)
        .put("unclear_protection_enabled", value.unclearProtectionEnabled)
        .put("auto_play_enabled", value.autoPlayEnabled)

    fun addListener(listener: SettingsListener) {
        listeners.addIfAbsent(listener)
        listener.onSettingsChanged(settings)
    }

    fun removeListener(listener: SettingsListener) {
        listeners.remove(listener)
    }

    companion object {
        private const val KEY_ELO = "analysis_elo"
        private const val KEY_MOVETIME_MS = "analysis_movetime_ms"
        private const val KEY_THINKING_LEVEL = "analysis_thinking_level"
        private const val KEY_MOVE_COUNT = "display_move_count"
        private const val KEY_WHITE_OPENING = "opening_white"
        private const val KEY_BLACK_OPENING = "opening_black"
        private const val KEY_ARROW_OPACITY = "display_arrow_opacity"
        private const val KEY_SHOW_ARROWS = "display_show_arrows"
        private const val KEY_SHOW_EVAL_BAR = "display_show_eval_bar"
        private const val KEY_SHOW_MOVE_QUALITY_FEEDBACK = "display_move_quality_feedback"
        private const val KEY_IN_APP_URL = "in_app_chess_url"
        private const val KEY_ENGINE_MODE = "stockfish_engine_mode"
        private const val KEY_NATIVE_ENGINE_VERSION = "stockfish_native_engine_version"
        private const val KEY_PLAYER_SIDE = "player_side"
        private const val KEY_UNCLEAR_PROTECTION = "unclear_protection_enabled"
        private const val KEY_AUTO_PLAY = "auto_play_enabled"
        private const val DEFAULT_IN_APP_URL = "https://www.chess.com/play/online"
        const val THEME_BANK_FILENAME = "theme_bank_v1.json"

        fun clearLearnedThemesOnDisk(context: Context) {
            try {
                File(context.applicationContext.filesDir, THEME_BANK_FILENAME).delete()
            } catch (_: Throwable) {
            }
            LiveStateRepository.notifyThemesCleared()
        }

        @Volatile
        private var instance: SettingsStore? = null

        fun get(context: Context): SettingsStore {
            return instance ?: synchronized(this) {
                instance ?: SettingsStore(context).also { instance = it }
            }
        }
    }
}
