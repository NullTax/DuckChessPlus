package com.duckchess.live.service

import org.json.JSONArray
import org.json.JSONObject
import com.duckchess.live.model.EngineLine
import com.duckchess.live.model.EngineTelemetry
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.EvalType
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveQualityFeedback
import com.duckchess.live.model.MoveSuggestion

internal data class NativeParsedUciInfo(
    val rank: Int,
    val move: String,
    val scoreType: String?,
    val scoreValue: Int?,
    val whiteExpectedScore: Float?,
    val depth: Int,
    val pv: List<String>,
    val telemetry: EngineTelemetry
)

internal data class NativeLiveFrameResult(
    val status: String, val generation: Long, val frameSequence: Long,
    val fen: String, val boardFen: String, val orientation: String,
    val whiteToMove: Boolean, val fullmoveNumber: Int,
    val left: Int, val top: Int, val size: Int, val confidence: Float,
    val changedSquares: IntArray, val moves: List<String>,
    val requestSync: Boolean, val requestNudge: Boolean, val diagnostics: String,
    val accepted: Boolean, val stale: Boolean,
    val boardChanged: Boolean, val engineInvalidated: Boolean, val statusMessage: String,
    val duckIdlerMode: String = "ACTIVE"
) {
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
                json.optBoolean("whiteToMove", true), json.optInt("fullmoveNumber", 1),
                json.optInt("left"), json.optInt("top"), json.optInt("size"),
                json.optDouble("confidence").toFloat(),
                IntArray(changed?.length() ?: 0) { changed!!.optInt(it) },
                List(moves?.length() ?: 0) { moves!!.optString(it) },
                json.optBoolean("requestSync"), json.optBoolean("requestNudge"),
                json.optString("diagnostics"),
                json.optBoolean("accepted"), json.optBoolean("stale"),
                json.optBoolean("boardChanged"),
                json.optBoolean("engineInvalidated"),
                json.optString("statusMessage", "Vision · awaiting status"),
                json.optString("duckIdlerMode", "ACTIVE")
            )
        }
    }
}

/** Rust schedules searches; Kotlin only dispatches the returned UCI job. */
internal data class NativeUserMoveOwnership(val playerIsWhite: Boolean, val userMoveIndex: Int)
internal data class NativeMoveQualityTrackingDecision(
    val shouldStart: Boolean, val preservePending: Boolean
)

internal data class NativeEngineDispatch(
    val requestGeneration: Long,
    val boardGeneration: Long,
    val fen: String,
    val isPlayerTurn: Boolean,
    val movetimeMs: Long,
    val multipv: Int,
    val elo: Int?,
    val continuous: Boolean,
    val hashMb: Int,
    val positionCommand: String,
    val sessionLockWaitUs: Long,
    val historyPreparationUs: Long
)

internal data class NativeEnginePublication(
    val accepted: Boolean,
    val isPlayerTurn: Boolean,
    val selectedMoves: List<String>,
    val statusKind: String,
    val statusMessage: String
)

/** Kotlin is a JNI and Android boundary; live analysis policy is implemented natively. */
internal object NativeLivePipeline {
    private val loaded = try {
        System.loadLibrary("duckchess_core")
        true
    } catch (_: UnsatisfiedLinkError) { false }
      catch (_: SecurityException) { false }

    fun duckIdlerTransition(previousIdle: Boolean, mode: String, boardDetected: Boolean): IntArray? {
        if (!loaded || mode.length > 32) return null
        return try {
            nativeDuckIdlerTransition(previousIdle, mode, boardDetected)
                .takeIf { it.size == 6 && it.all { value -> value == 0 || value == 1 } }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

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

    fun moveQualityTrackingDecision(
        userMoveIndex: Int,
        moveCount: Int,
        analysisMatchesPosition: Boolean,
        hasEvaluation: Boolean,
        boardChanged: Boolean,
        duckFusionCorrection: Boolean,
        status: String,
        pendingAfterMatches: Boolean,
        submittedGenerationMatches: Boolean
    ): NativeMoveQualityTrackingDecision? {
        if (!loaded || moveCount !in 0..128 || status.length > 64) return null
        return try {
            val fields = nativeMoveQualityTrackingDecision(
                userMoveIndex, moveCount, analysisMatchesPosition, hasEvaluation,
                boardChanged, duckFusionCorrection, status, pendingAfterMatches,
                submittedGenerationMatches
            ).split('\n', limit = 2)
            if (fields.size != 2 || fields.any { it !in setOf("0", "1") }) null
            else NativeMoveQualityTrackingDecision(fields[0] == "1", fields[1] == "1")
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun acceptedPositionStatus(
        whiteToMove: Boolean,
        playerIsWhite: Boolean,
        thinkingLevel: String
    ): String? {
        if (!loaded || thinkingLevel.length > 16) return null
        return try {
            nativeAcceptedPositionStatus(whiteToMove, playerIsWhite, thinkingLevel)
                .takeIf { it.isNotBlank() && it.length <= 64 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun classifyUserMoves(
        previousFen: String,
        moves: List<String>,
        playerSide: String,
        orientation: String,
        duckFusionCorrection: Boolean
    ): NativeUserMoveOwnership? {
        if (!loaded || previousFen.length > 160 || moves.size > 128) return null
        return try {
            val fields = nativeClassifyUserMoves(
                previousFen, moves.joinToString(" "), playerSide, orientation, duckFusionCorrection
            ).split('\n', limit = 2)
            if (fields.size != 2 || fields[0] !in setOf("0", "1")) null
            else NativeUserMoveOwnership(fields[0] == "1", fields[1].toIntOrNull() ?: return null)
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun scheduleEngine(
        id: Long, generation: Long, fen: String, thinkingLevel: String,
        playerSide: String, orientation: String, movetimeMs: Long, multipv: Int, elo: Int
    ): NativeEngineDispatch? {
        if (!loaded || generation <= 0L || fen.isBlank()) return null
        return try {
            val json = nativeScheduleEngine(
                id, generation, fen, thinkingLevel, playerSide, orientation,
                movetimeMs, multipv, elo
            )?.let(::JSONObject) ?: return null
            val request = json.optLong("requestGeneration")
            if (request <= 0L) return null
            NativeEngineDispatch(
                requestGeneration = request,
                boardGeneration = json.optLong("boardGeneration"),
                fen = json.optString("fen", fen),
                isPlayerTurn = json.optBoolean("isPlayerTurn"),
                movetimeMs = json.optLong("movetimeMs"),
                multipv = json.optInt("multipv", 1),
                elo = json.optInt("elo", -1).takeIf { it >= 0 },
                continuous = json.optBoolean("continuous"),
                hashMb = json.optInt("hashMb"),
                positionCommand = json.optString(
                    "positionCommand", "position fen " + json.optString("fen", fen)
                ),
                sessionLockWaitUs = json.optLong("sessionLockWaitUs"),
                historyPreparationUs = json.optLong("historyPreparationUs")
            )
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun prepareEnginePublication(
        id: Long, request: Long, generation: Long, fen: String,
        playerSide: String, orientation: String, thinkingLevel: String,
        moveCount: Int, depth: Int, finalResult: Boolean,
        freshMoves: Array<String>, previousMoves: Array<String>
    ): NativeEnginePublication? {
        if (!loaded || request <= 0L || generation <= 0L || fen.isBlank()) return null
        return try {
            val json = nativePrepareEnginePublication(
                id, request, generation, fen, playerSide, orientation, thinkingLevel,
                moveCount, depth, finalResult, freshMoves, previousMoves
            )?.let(::JSONObject) ?: return null
            val moves = json.optJSONArray("selectedMoves")
            NativeEnginePublication(
                accepted = json.optBoolean("accepted"),
                isPlayerTurn = json.optBoolean("isPlayerTurn"),
                selectedMoves = List(moves?.length() ?: 0) { moves!!.optString(it) },
                statusKind = json.optString("statusKind", "stale"),
                statusMessage = json.optString("statusMessage", "Discarded stale engine result")
            )
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun uciLineReportsMateZero(line: String): Boolean {
        if (!loaded || line.isBlank()) return false
        return try { nativeUciLineReportsMateZero(line) }
        catch (_: UnsatisfiedLinkError) { false }
          catch (_: SecurityException) { false }
          catch (_: RuntimeException) { false }
    }

    /** Engine-line interpretation and move-quality classification live in Rust. */
    fun parseUciInfo(fen: String, line: String): NativeParsedUciInfo? {
        if (!loaded || fen.isBlank() || line.isBlank()) return null
        return try {
            val json = nativeParseUciInfo(fen, line)?.let(::JSONObject) ?: return null
            val scoreType = json.optString("score_type").takeIf { it == "CP" || it == "MATE" }
            val scoreValue = scoreType?.let { json.optInt("score_value") }
            val expected = json.optDouble("white_expected_score", Double.NaN)
                .takeIf { it.isFinite() }?.toFloat()?.coerceIn(0f, 1f)
            val rawPv = json.optJSONArray("pv") ?: return null
            val pv = List(rawPv.length()) { rawPv.optString(it) }.filter { it.isNotBlank() }
            val move = json.optString("move").takeIf { it.isNotBlank() } ?: return null
            if (pv.isEmpty() || pv.first() != move) return null
            NativeParsedUciInfo(
                rank = json.optInt("rank", 1).coerceIn(1, 6),
                move = move,
                scoreType = scoreType,
                scoreValue = scoreValue,
                whiteExpectedScore = expected,
                depth = json.optInt("depth").coerceAtLeast(0),
                pv = pv,
                telemetry = EngineTelemetry(
                    selDepth = json.optInt("sel_depth").coerceAtLeast(0),
                    nodes = json.optLong("nodes").coerceAtLeast(0L),
                    nodesPerSecond = json.optLong("nodes_per_second").coerceAtLeast(0L),
                    hashFullPermille = json.optInt("hash_full_permille").coerceIn(0, 1_000),
                    tablebaseHits = json.optLong("tablebase_hits").coerceAtLeast(0L),
                    elapsedMs = json.optLong("elapsed_ms").coerceAtLeast(0L)
                )
            )
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun classifyEngineLines(
        fen: String, lines: List<EngineLine>, maxSuggestions: Int
    ): List<MoveSuggestion>? {
        if (!loaded || fen.isBlank() || lines.isEmpty()) return null
        return try {
            val payload = JSONArray()
            lines.take(24).forEachIndexed { index, line ->
                val item = JSONObject()
                    .put("rank", line.rank.takeIf { it > 0 } ?: index + 1)
                    .put("move", line.move)
                    .put("san", line.san)
                    .put("depth", line.depth)
                    .put("score_type", line.evaluation?.type?.name)
                    .put("score_value", line.evaluation?.value)
                val pv = JSONArray()
                line.pv.take(64).forEach { pv.put(it) }
                item.put("pv", pv)
                payload.put(item)
            }
            val raw = nativeClassifyEngineLines(fen, payload.toString(), maxSuggestions.coerceIn(1, 6))
                ?: return null
            val array = JSONObject(raw).optJSONArray("suggestions") ?: return emptyList()
            List(array.length()) { index ->
                val item = array.getJSONObject(index)
                val type = when (item.optString("evaluation_type")) {
                    "MATE" -> EvalType.MATE
                    "CP" -> EvalType.CP
                    else -> null
                }
                val score = type?.let {
                    EvalScore(it, item.optInt("evaluation_value"))
                }
                MoveSuggestion(
                    move = item.optString("move"),
                    san = item.optString("san"),
                    category = MoveCategory.fromWireName(item.optString("category")),
                    evaluation = score,
                    depth = item.optInt("depth"),
                    lossCp = item.optInt("loss_cp"),
                    reason = item.optString("reason").takeIf { value -> value.isNotBlank() && value != "null" }
                )
            }.filter { it.move.length in 4..5 }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    /** Enqueue played-move grading without running classification on Stockfish's callback thread. */
    fun submitPlayedMoveQuality(
        id: Long,
        fenBefore: String,
        move: String,
        fenAfter: String,
        beforeEvaluation: EvalScore,
        afterEvaluation: EvalScore,
        brilliantHint: Boolean,
        generation: Long
    ): Boolean {
        if (!loaded || id <= 0L || fenBefore.isBlank() || fenAfter.isBlank() ||
            move.length !in 4..5 || generation <= 0L) return false
        return try {
            nativeSubmitPlayedMoveQuality(
                id, generation, fenBefore, move, fenAfter,
                beforeEvaluation.type.name, beforeEvaluation.value,
                afterEvaluation.type.name, afterEvaluation.value, brilliantHint
            )
        } catch (_: UnsatisfiedLinkError) { false }
          catch (_: SecurityException) { false }
          catch (_: RuntimeException) { false }
    }

    /** Poll only completed work for the exact current board generation and FEN. */
    fun pollPlayedMoveQuality(
        id: Long,
        generation: Long,
        fen: String
    ): MoveQualityFeedback? {
        if (!loaded || id <= 0L || generation <= 0L || fen.isBlank()) return null
        return try {
            val raw = nativePollPlayedMoveQuality(id, generation, fen) ?: return null
            val json = JSONObject(raw)
            MoveQualityFeedback(
                move = json.optString("move"),
                category = MoveCategory.fromWireName(json.optString("category")),
                lossCp = json.optInt("loss_cp"),
                generation = generation
            ).takeIf { it.move.length in 4..5 }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun acceptsEngineResult(id: Long, request: Long, generation: Long, fen: String): Boolean {
        if (!loaded || request <= 0 || generation <= 0) return false
        return try { nativeAcceptEngineResult(id, request, generation, fen) }
        catch (_: UnsatisfiedLinkError) { false }
          catch (_: SecurityException) { false }
    }

    fun invalidateEngine(id: Long) { if (loaded && id > 0) nativeInvalidateEngine(id) }

    fun completeEngineRequest(id: Long, request: Long, generation: Long, fen: String): Boolean {
        if (!loaded || id <= 0L || request <= 0L || generation <= 0L || fen.isBlank()) return false
        return try { nativeCompleteEngineRequest(id, request, generation, fen) }
        catch (_: UnsatisfiedLinkError) { false }
        catch (_: SecurityException) { false }
    }

    fun enterDuckIdlerCheckmate(id: Long, requestGeneration: Long, boardGeneration: Long, fen: String): Boolean {
        if (!loaded || id <= 0L || requestGeneration <= 0L || boardGeneration <= 0L || fen.isBlank()) return false
        return try { nativeEnterDuckIdlerCheckmate(id, requestGeneration, boardGeneration, fen) }
        catch (_: UnsatisfiedLinkError) { false }
        catch (_: SecurityException) { false }
    }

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

    // Thin Android broadcast adapter; screen-off policy is implemented in Rust.
    fun handleScreenOff(id: Long) { if (loaded && id > 0) nativeHandleScreenOff(id) }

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
        id: Long,
        generation: Long,
        fen: String,
        blackOrientation: Boolean,
        moves: Array<String>,
        categories: IntArray = IntArray(moves.size) { 1 },
        maskOnlyMove: String? = null,
        replaceEmpty: Boolean = false
    ): FloatArray? {
        if (!loaded || generation <= 0 || categories.size != moves.size ||
            moves.size > 24 || categories.any { it !in 0..3 } ||
            moves.any { !isValidUciMove(it) } ||
            (maskOnlyMove != null && !isValidUciMove(maskOnlyMove))) return null
        val appendMaskMove = maskOnlyMove != null
        val expectedCoordinates = (moves.size + if (appendMaskMove) 1 else 0) * 4
        return try {
            val coordinates = nativeArrowCoordinates(
                id, generation, fen, blackOrientation, moves, categories,
                maskOnlyMove.orEmpty(), replaceEmpty
            )
            if (coordinates.size != expectedCoordinates || coordinates.any { !it.isFinite() }) {
                null
            } else {
                // The extra quality-symbol badge marker is retained in Rust's
                // ArrowPublisher for recognition masking only; Kotlin renders no feedback arrow.
                coordinates.copyOfRange(0, moves.size * 4)
            }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    private fun isValidUciMove(move: String): Boolean =
        move.length in 4..5 &&
            move[0] in 'a'..'h' && move[1] in '1'..'8' &&
            move[2] in 'a'..'h' && move[3] in '1'..'8' &&
            (move.length == 4 || move[4] in "qrbn")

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

    @JvmStatic private external fun nativeDuckIdlerTransition(previousIdle: Boolean, mode: String, boardDetected: Boolean): IntArray
    @JvmStatic private external fun nativeResetSession(id: Long)
    @JvmStatic private external fun nativeDestroySession(id: Long)
    @JvmStatic private external fun nativeForceSync(id: Long, manual: Boolean)
    @JvmStatic private external fun nativeProcessFrame(
        id: Long, pixels: IntArray, width: Int, height: Int, sequence: Long,
        timestampMs: Long, forceSync: Boolean, preferredSide: String
    ): String?
    @JvmStatic private external fun nativeMoveQualityTrackingDecision(
        userMoveIndex: Int, moveCount: Int, analysisMatchesPosition: Boolean, hasEvaluation: Boolean,
        boardChanged: Boolean, duckFusionCorrection: Boolean, status: String,
        pendingAfterMatches: Boolean, submittedGenerationMatches: Boolean
    ): String

    @JvmStatic private external fun nativeAcceptedPositionStatus(
        whiteToMove: Boolean, playerIsWhite: Boolean, thinkingLevel: String
    ): String

    @JvmStatic private external fun nativeClassifyUserMoves(
        previousFen: String, moves: String, playerSide: String, orientation: String,
        duckFusionCorrection: Boolean
    ): String
    @JvmStatic private external fun nativeScheduleEngine(
        id: Long, generation: Long, fen: String, thinkingLevel: String, playerSide: String,
        orientation: String, movetimeMs: Long, multipv: Int, elo: Int
    ): String?
    @JvmStatic private external fun nativePrepareEnginePublication(
        id: Long, request: Long, generation: Long, fen: String, playerSide: String,
        orientation: String, thinkingLevel: String, moveCount: Int, depth: Int,
        finalResult: Boolean, freshMoves: Array<String>, previousMoves: Array<String>
    ): String?
    @JvmStatic private external fun nativeParseUciInfo(fen: String, line: String): String?
    @JvmStatic private external fun nativeUciLineReportsMateZero(line: String): Boolean
    @JvmStatic private external fun nativeClassifyEngineLines(
        fen: String, linesJson: String, maxSuggestions: Int
    ): String?
    @JvmStatic private external fun nativeSubmitPlayedMoveQuality(
        id: Long, generation: Long, fenBefore: String, move: String, fenAfter: String,
        beforeType: String, beforeValue: Int, afterType: String, afterValue: Int,
        brilliantHint: Boolean
    ): Boolean
    @JvmStatic private external fun nativePollPlayedMoveQuality(
        id: Long, generation: Long, fen: String
    ): String?
    @JvmStatic private external fun nativeAcceptEngineResult(
        id: Long, request: Long, generation: Long, fen: String
    ): Boolean
    @JvmStatic private external fun nativeInvalidateEngine(id: Long)
    @JvmStatic private external fun nativeCompleteEngineRequest(
        id: Long, request: Long, generation: Long, fen: String
    ): Boolean
    @JvmStatic private external fun nativeEnterDuckIdlerCheckmate(
        id: Long, requestGeneration: Long, boardGeneration: Long, fen: String
    ): Boolean
    @JvmStatic private external fun nativeValidateAutoPlay(
        id: Long, generation: Long, fen: String, move: String, packageName: String, text: String,
        nowMs: Long, countdownMs: Long
    ): Boolean
    @JvmStatic private external fun nativeCanDispatchAutoPlay(
        id: Long, generation: Long, fen: String, move: String, packageName: String, text: String, nowMs: Long
    ): Boolean
    @JvmStatic private external fun nativeCancelAutoPlay(id: Long)
    @JvmStatic private external fun nativeHandleScreenOff(id: Long)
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
        id: Long, generation: Long, fen: String, blackOrientation: Boolean,
        moves: Array<String>, categories: IntArray, maskOnlyMove: String, replaceEmpty: Boolean
    ): FloatArray
    @JvmStatic private external fun nativeNextCaptureIntervalMs(id: Long, modalOccluded: Boolean, scrollRelocating: Boolean): Int
    @JvmStatic private external fun nativeDiagnostics(id: Long): String?
}
