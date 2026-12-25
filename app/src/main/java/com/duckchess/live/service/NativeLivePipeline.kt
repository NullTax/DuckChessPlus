package com.duckchess.live.service

import org.json.JSONObject

internal data class NativeLiveFrameResult(
    val status: String, val generation: Long, val frameSequence: Long,
    val fen: String, val boardFen: String, val orientation: String,
    val left: Int, val top: Int, val size: Int, val confidence: Float,
    val changedSquares: IntArray, val moves: List<String>,
    val requestSync: Boolean, val requestNudge: Boolean, val diagnostics: String
) {
    val accepted: Boolean get() = status == "ACCEPTED_SYNC" || status == "ACCEPTED_MOVE" ||
        status == "ACCEPTED_FORCE_RECOVERY" || status == "RECOVERED_UNCHANGED"

    companion object {
        fun parse(raw: String): NativeLiveFrameResult {
            val json = JSONObject(raw)
            val changed = json.optJSONArray("changedSquares")
            val moves = json.optJSONArray("moves")
            return NativeLiveFrameResult(
                json.optString("status", "NATIVE_ERROR"),
                json.optLong("generation"), json.optLong("frameSequence"),
                json.optString("fen"), json.optString("boardFen"),
                json.optString("orientation", "white"),
                json.optInt("left"), json.optInt("top"), json.optInt("size"),
                json.optDouble("confidence").toFloat(),
                IntArray(changed?.length() ?: 0) { changed!!.optInt(it) },
                List(moves?.length() ?: 0) { moves!!.optString(it) },
                json.optBoolean("requestSync"), json.optBoolean("requestNudge"),
                json.optString("diagnostics")
            )
        }
    }
}

/** Kotlin is a JNI and Android boundary; live analysis policy is implemented natively. */
internal data class NativeEngineProfile(
    val isPlayerTurn: Boolean,
    val movetimeMs: Long,
    val multipv: Int,
    val elo: Int?,
    val continuous: Boolean,
    val hashMb: Int
)

internal object NativeLivePipeline {
    private val loaded = try {
        System.loadLibrary("duckchess_core")
        true
    } catch (_: UnsatisfiedLinkError) { false }
      catch (_: SecurityException) { false }

    fun reset(id: Long) { if (loaded && id > 0) nativeResetSession(id) }
    fun destroy(id: Long) { if (loaded && id > 0) nativeDestroySession(id) }
    fun forceSync(id: Long, manual: Boolean) { if (loaded && id > 0) nativeForceSync(id, manual) }

    fun processFrame(
        id: Long, pixels: IntArray, width: Int, height: Int, sequence: Long,
        timestampMs: Long, force: Boolean, preferredSide: String
    ): NativeLiveFrameResult? {
        if (!loaded || id <= 0 || width <= 0 || height <= 0 ||
            pixels.size.toLong() != width.toLong() * height || sequence <= 0) return null
        return try {
            nativeProcessFrame(id, pixels, width, height, sequence, timestampMs, force, preferredSide)
                ?.let(NativeLiveFrameResult::parse)
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun engineProfile(
        id: Long, generation: Long, fen: String, thinkingLevel: String,
        playerSide: String, orientation: String, movetimeMs: Long, multipv: Int, elo: Int
    ): NativeEngineProfile? {
        if (!loaded || generation <= 0L || fen.isBlank()) return null
        return try {
            val values = nativeEngineProfile(
                id, generation, fen, thinkingLevel, playerSide, orientation,
                movetimeMs, multipv, elo
            )
            if (values.size != 6) null else NativeEngineProfile(
                isPlayerTurn = values[0] != 0,
                movetimeMs = values[1].toLong(),
                multipv = values[2],
                elo = values[3].takeIf { it >= 0 },
                continuous = values[4] != 0,
                hashMb = values[5]
            )
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun beginEngineSearch(id: Long, boardGeneration: Long, fen: String): Long {
        if (!loaded || boardGeneration <= 0 || fen.isBlank()) return 0
        return try { nativeBeginEngineSearch(id, boardGeneration, fen) }
        catch (_: UnsatisfiedLinkError) { 0 }
          catch (_: SecurityException) { 0 }
    }

    fun acceptsEngineResult(id: Long, request: Long, generation: Long, fen: String): Boolean {
        if (!loaded || request <= 0 || generation <= 0) return false
        return try { nativeAcceptEngineResult(id, request, generation, fen) }
        catch (_: UnsatisfiedLinkError) { false }
          catch (_: SecurityException) { false }
    }

    fun invalidateEngine(id: Long) { if (loaded && id > 0) nativeInvalidateEngine(id) }

    fun validateAutoPlay(
        id: Long, generation: Long, fen: String, move: String, packageName: String, text: String,
        nowMs: Long, countdownMs: Long
    ): Boolean {
        if (!loaded || generation <= 0 || fen.isBlank() || move.length !in 4..5) return false
        return try { nativeValidateAutoPlay(id, generation, fen, move, packageName, text, nowMs, countdownMs) }
        catch (_: UnsatisfiedLinkError) { false }
          catch (_: SecurityException) { false }
    }

    fun canDispatchAutoPlay(
        id: Long, generation: Long, fen: String, move: String, packageName: String, text: String, nowMs: Long
    ): Boolean {
        if (!loaded || generation <= 0 || fen.isBlank()) return false
        return try { nativeCanDispatchAutoPlay(id, generation, fen, move, packageName, text, nowMs) }
        catch (_: UnsatisfiedLinkError) { false }
          catch (_: SecurityException) { false }
    }

    fun cancelAutoPlay(id: Long) { if (loaded && id > 0) nativeCancelAutoPlay(id) }

    fun validateTap(
        id: Long, generation: Long, fen: String, move: String, packageName: String, text: String
    ): Boolean {
        if (!loaded || generation <= 0) return false
        return try { nativeValidateTap(id, generation, fen, move, packageName, text) }
        catch (_: UnsatisfiedLinkError) { false }
          catch (_: SecurityException) { false }
    }

    fun tapPoints(
        id: Long, generation: Long, fen: String, move: String,
        left: Float, top: Float, size: Float, screenWidth: Int, screenHeight: Int,
        blackOrientation: Boolean
    ): FloatArray? {
        if (!loaded || generation <= 0) return null
        return try {
            nativeTapPoints(
                id, generation, fen, move, left, top, size,
                screenWidth, screenHeight, blackOrientation
            ).takeIf { values -> values.size == 4 && values.all { it.isFinite() } }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun arrowCoordinates(
        id: Long, generation: Long, fen: String, blackOrientation: Boolean, moves: Array<String>
    ): FloatArray? {
        if (!loaded || generation <= 0) return null
        return try {
            nativeArrowCoordinates(id, generation, fen, blackOrientation, moves)
                .takeIf { values -> values.size % 4 == 0 && values.all { it.isFinite() } }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun mapCaptureRect(
        rect: FloatArray, captureWidth: Int, captureHeight: Int, originX: Int, originY: Int
    ): FloatArray? {
        if (!loaded || rect.size != 4) return null
        return try {
            nativeMapCaptureRect(rect[0], rect[1], rect[2], rect[3],
                captureWidth, captureHeight, originX, originY)
                .takeIf { values -> values.size == 4 && values.all { it.isFinite() } }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun nextCaptureIntervalMs(id: Long, modalOccluded: Boolean, scrollRelocating: Boolean): Long {
        if (!loaded || id <= 0L) return 165L
        return try {
            nativeNextCaptureIntervalMs(id, modalOccluded, scrollRelocating).toLong().coerceIn(40L, 1_000L)
        } catch (_: UnsatisfiedLinkError) { 165L }
          catch (_: SecurityException) { 165L }
    }

    fun diagnostics(id: Long): String {
        if (!loaded || id <= 0) return "Native live pipeline unavailable"
        return try { nativeDiagnostics(id).orEmpty() }
        catch (_: UnsatisfiedLinkError) { "Native live pipeline unavailable" }
    }

    @JvmStatic private external fun nativeResetSession(id: Long)
    @JvmStatic private external fun nativeDestroySession(id: Long)
    @JvmStatic private external fun nativeForceSync(id: Long, manual: Boolean)
    @JvmStatic private external fun nativeProcessFrame(
        id: Long, pixels: IntArray, width: Int, height: Int, sequence: Long,
        timestampMs: Long, forceSync: Boolean, preferredSide: String
    ): String?
    @JvmStatic private external fun nativeEngineProfile(
        id: Long, generation: Long, fen: String, thinkingLevel: String,
        playerSide: String, orientation: String, movetimeMs: Long, multipv: Int, elo: Int
    ): IntArray
    @JvmStatic private external fun nativeBeginEngineSearch(id: Long, generation: Long, fen: String): Long
    @JvmStatic private external fun nativeAcceptEngineResult(
        id: Long, request: Long, generation: Long, fen: String
    ): Boolean
    @JvmStatic private external fun nativeInvalidateEngine(id: Long)
    @JvmStatic private external fun nativeValidateAutoPlay(
        id: Long, generation: Long, fen: String, move: String, packageName: String, text: String,
        nowMs: Long, countdownMs: Long
    ): Boolean
    @JvmStatic private external fun nativeCanDispatchAutoPlay(
        id: Long, generation: Long, fen: String, move: String, packageName: String, text: String, nowMs: Long
    ): Boolean
    @JvmStatic private external fun nativeCancelAutoPlay(id: Long)
    @JvmStatic private external fun nativeValidateTap(
        id: Long, generation: Long, fen: String, move: String, packageName: String, text: String
    ): Boolean
    @JvmStatic private external fun nativeMapCaptureRect(
        left: Float, top: Float, right: Float, bottom: Float,
        captureWidth: Int, captureHeight: Int, originX: Int, originY: Int
    ): FloatArray
    @JvmStatic private external fun nativeTapPoints(
        id: Long, generation: Long, fen: String, move: String, left: Float, top: Float,
        size: Float, screenWidth: Int, screenHeight: Int, blackOrientation: Boolean
    ): FloatArray
    @JvmStatic private external fun nativeArrowCoordinates(
        id: Long, generation: Long, fen: String, blackOrientation: Boolean, moves: Array<String>
    ): FloatArray
    @JvmStatic private external fun nativeNextCaptureIntervalMs(id: Long, modalOccluded: Boolean, scrollRelocating: Boolean): Int
    @JvmStatic private external fun nativeDiagnostics(id: Long): String?
}
