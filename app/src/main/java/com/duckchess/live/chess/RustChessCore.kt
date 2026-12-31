package com.duckchess.live.chess

/** JNI bridge to the authoritative Rust chess, position, and live-board core. */
internal data class RustPositionAnalysis(
    val whiteAttacks: Long, val blackAttacks: Long, val plausible: Boolean,
    val whiteBitboard: Long, val blackBitboard: Long, val occupiedBitboard: Long,
    val pawnsBitboard: Long, val knightsBitboard: Long, val bishopsBitboard: Long,
    val rooksBitboard: Long, val queensBitboard: Long, val kingsBitboard: Long,
    val whiteKingSquare: Int, val blackKingSquare: Int
)

internal data class RustSignatureBatch(
    val rows: Array<FloatArray>,
    val packed: FloatArray
)

internal data class RustLegalBoardRepair(
    val board: CharArray,
    val whiteBitboard: Long,
    val blackBitboard: Long
)

internal data class RustLiveObservationDecision(
    val status: Int,
    val changedSquares: Int,
    val minimumChangedSquareConfidence: Float,
    val requiredFrames: Int
)

internal data class RustMotionTrack(
    val fromVisual: Int,
    val toVisual: Int,
    val confidence: Float
)

data class RustOpeningPreference(
    val move: String?,
    val san: String?,
    val brilliant: Boolean,
    val reason: String?,
    val forceSingle: Boolean
)
data class RustOpeningEntry(
    val key: String,
    val label: String,
    val warning: Boolean
)
data class RustEngineSelectionPolicy(
    val selectedMode: String, val usesConfirmedMoveHistory: Boolean,
    val thinkingLevelLabel: String, val hashCeilingMb: Int?
)
data class RustEngineRecoveryState(
    val failureCount: Int,
    val retryAtElapsedMs: Long
) {
    fun retryDue(nowElapsedMs: Long): Boolean = failureCount == 0 || nowElapsedMs >= retryAtElapsedMs
    fun remainingDelayMs(nowElapsedMs: Long): Long = (retryAtElapsedMs - nowElapsedMs).coerceAtLeast(0L)
}

internal data class ChessTalScanResult(
    val fen: String,
    val score: Float,
    /** CNN top-class probabilities in FEN a8..h1 order. */
    val squareConfidences: FloatArray,
    /** CNN top-two probability margins in FEN a8..h1 order. */
    val squareMargins: FloatArray
)

object RustChessCore {
    const val OBSERVATION_PENDING = 0
    const val OBSERVATION_CONFIRMED = 1
    const val OBSERVATION_UNCHANGED = 2
    const val OBSERVATION_STALE = -1
    const val OBSERVATION_INVALID = -2
    const val UNCLEAR_IDLE = 0
    const val UNCLEAR_ACTIVE = 1
    const val UNCLEAR_CONFIRMED = 2
    const val UNCLEAR_TIMED_OUT = 3
    const val UNCLEAR_WAITING_FOR_CLEAR = 4
    internal val isNativeAvailable: Boolean get() = available

    /** Rust creates Chess+ and all standard subdirectories idempotently. */
    fun ensureStorageDirectories(rootPath: String): Boolean {
        if (!available || rootPath.isBlank()) return false
        return try {
            nativeEnsureStorageDirectories(rootPath)
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    /** Prunes old tracking logs once during app startup; returns removed-file count or null. */
    fun cleanupTrackingAtStartup(rootPath: String): Int? {
        if (!available || rootPath.isBlank()) return null
        return try {
            nativeCleanupTrackingAtStartup(rootPath).takeIf { it >= 0 }
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }


    private val available: Boolean = run {
        val hostLibrary = System.getProperty("duckchess.native.library")
        try {
            if (!hostLibrary.isNullOrBlank()) {
                System.load(hostLibrary)
            } else {
                System.loadLibrary("duckchess_core")
            }
            true
        } catch (error: UnsatisfiedLinkError) {
            if (!hostLibrary.isNullOrBlank()) {
                throw IllegalStateException(
                    "Failed to load Rust host JNI library at $hostLibrary: ${error.message}", error
                )
            }
            false
        } catch (error: SecurityException) {
            if (!hostLibrary.isNullOrBlank()) {
                throw IllegalStateException(
                    "Access denied loading Rust host JNI library at $hostLibrary", error
                )
            }
            false
        }
    }


    /** Rust rasterizes the canonical-board exclusion mask for DuckChess+'s own overlay. */
    fun buildOverlayArrowMask(
        boardSize: Int,
        fromSquares: IntArray,
        toSquares: IntArray,
        categories: IntArray,
        promotions: BooleanArray,
        blackOrientation: Boolean
    ): BooleanArray? {
        val count = fromSquares.size
        if (!available || boardSize !in 64..768 || boardSize % 8 != 0 ||
            count == 0 || count > 24 || toSquares.size != count ||
            categories.size != count || promotions.size != count ||
            fromSquares.any { it !in 0..63 } || toSquares.any { it !in 0..63 } ||
            fromSquares.indices.any { fromSquares[it] == toSquares[it] } ||
            categories.any { it !in 0..3 }
        ) return null
        return try {
            nativeBuildOverlayArrowMask(
                boardSize, fromSquares, toSquares, categories, promotions, blackOrientation
            ).takeIf { it.size == boardSize * boardSize }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    /** Batch-convert [from, to, ...] square indices (a1=0) into normalized arrow endpoints. */
    fun overlayArrowCoordinates(squarePairs: IntArray, blackOrientation: Boolean): FloatArray? {
        if (!available || squarePairs.isEmpty() || squarePairs.size > 96 || squarePairs.size % 2 != 0 ||
            squarePairs.any { it !in 0..63 }) return null
        return try {
            nativeOverlayArrowCoordinates(squarePairs, blackOrientation)
                .takeIf { it.size == (squarePairs.size / 2) * 4 && it.all { value -> value.isFinite() } }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    /** Returns and optionally clears the temporary diagnostic ring buffer owned by Rust. */
    fun readCoreLogs(clear: Boolean = false): String {
        if (!available) return "Rust core library unavailable"
        return try { nativeReadCoreLogs(clear) }
        catch (_: UnsatisfiedLinkError) { "Rust diagnostic logger unavailable in this build" }
        catch (_: SecurityException) { "Rust diagnostic logger access denied" }
    }

    private fun parseEngineRecoveryState(values: LongArray?): RustEngineRecoveryState? {
        if (values == null || values.size != 2 || values[0] !in 0L..6L ||
            values[1] < 0L || (values[0] > 0L && values[1] == 0L)) return null
        return RustEngineRecoveryState(values[0].toInt(), values[1])
    }

    fun recordNativeEngineFailure(sessionId: Long, nowElapsedMs: Long): RustEngineRecoveryState? {
        if (!available || sessionId <= 0L || nowElapsedMs < 0L) return null
        return try {
            parseEngineRecoveryState(nativeRecordEngineRecoveryFailure(sessionId, nowElapsedMs))
                ?.takeIf { it.failureCount in 1..6 && it.retryAtElapsedMs >= nowElapsedMs }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun nativeEngineRecoveryState(sessionId: Long): RustEngineRecoveryState? {
        if (!available || sessionId <= 0L) return null
        return try { parseEngineRecoveryState(nativeGetEngineRecoveryState(sessionId)) }
        catch (_: NullPointerException) { null }
        catch (_: UnsatisfiedLinkError) { null }
        catch (_: SecurityException) { null }
    }

    fun resetNativeEngineRecovery(sessionId: Long) {
        if (!available || sessionId <= 0L) return
        try { nativeResetEngineRecovery(sessionId) }
        catch (_: NullPointerException) { }
        catch (_: UnsatisfiedLinkError) { }
        catch (_: SecurityException) { }
    }

    internal fun engineRetryDelayMs(failureCount: Int): Long? {
        if (!available || failureCount < 1) return null
        return try { nativeEngineRetryDelayMs(failureCount).takeIf { it in 1L..30_000L } }
        catch (_: NullPointerException) { null }
        catch (_: UnsatisfiedLinkError) { null }
        catch (_: SecurityException) { null }
    }

    internal fun engineShouldRetry(nowElapsedMs: Long, retryAtElapsedMs: Long): Boolean? {
        if (!available || nowElapsedMs < 0L || retryAtElapsedMs < 0L) return null
        return try { nativeEngineShouldRetry(nowElapsedMs, retryAtElapsedMs) }
        catch (_: NullPointerException) { null }
        catch (_: UnsatisfiedLinkError) { null }
        catch (_: SecurityException) { null }
    }

    internal fun engineRemainingDelayMs(nowElapsedMs: Long, retryAtElapsedMs: Long): Long? {
        if (!available || nowElapsedMs < 0L || retryAtElapsedMs < 0L) return null
        return try { nativeEngineRemainingDelayMs(nowElapsedMs, retryAtElapsedMs).coerceAtLeast(0L) }
        catch (_: NullPointerException) { null }
        catch (_: UnsatisfiedLinkError) { null }
        catch (_: SecurityException) { null }
    }

    fun computeNativeEngineResourceProfile(
        totalRamMb: Int,
        availableRamMb: Int,
        availableCores: Int,
        lowMemory: Boolean,
        powerSave: Boolean,
        thermalStatus: Int,
        thinkingLevel: String,
        requestedHashMb: Int
    ): IntArray? {
        if (!available) return null
        return try {
            nativeComputeEngineResourceProfile(
                totalRamMb, availableRamMb, availableCores, lowMemory, powerSave,
                thermalStatus, thinkingLevel, requestedHashMb
            )?.takeIf { it.size == 2 && it[0] in 1..16 && it[1] in 16..1024 }
        } catch (_: NullPointerException) { null }
        catch (_: UnsatisfiedLinkError) { null }
        catch (_: SecurityException) { null }
    }

    internal fun evaluateLiveObservation(
        frameSequence: Long,
        captureTimestampNs: Long,
        currentBoard: CharArray,
        observedBoard: CharArray,
        squareConfidences: FloatArray,
        overallConfidence: Float,
        blackOrientation: Boolean
    ): RustLiveObservationDecision {
        if (frameSequence <= 0L || captureTimestampNs <= 0L ||
            currentBoard.size != 64 || observedBoard.size != 64 || squareConfidences.size != 64
        ) return RustLiveObservationDecision(OBSERVATION_INVALID, 0, 0f, 3)
        if (!available) return RustLiveObservationDecision(OBSERVATION_INVALID, 0, 0f, 3)
        return try {
            val native = nativeConfirmLiveObservation(
                frameSequence, captureTimestampNs, currentBoard.concatToString(),
                observedBoard.concatToString(), squareConfidences, overallConfidence, blackOrientation
            )
            if (native.size == 4 && native[2] in 2..3) {
                RustLiveObservationDecision(
                    native[0], native[1], Float.fromBits(native[3]).coerceIn(0f, 1f), native[2]
                )
            } else RustLiveObservationDecision(OBSERVATION_INVALID, 0, 0f, 3)
        } catch (_: NullPointerException) { RustLiveObservationDecision(OBSERVATION_INVALID, 0, 0f, 3) }
          catch (_: UnsatisfiedLinkError) { RustLiveObservationDecision(OBSERVATION_INVALID, 0, 0f, 3) }
          catch (_: SecurityException) { RustLiveObservationDecision(OBSERVATION_INVALID, 0, 0f, 3) }
    }

    fun liveDiagnostics(): LongArray? {
        if (!available) return null
        return try {
            nativeGetLiveDiagnostics().takeIf { it.size == 8 }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun idleProbeDelayMs(
        hasValidBoardSync: Boolean,
        pendingSync: Boolean,
        nowElapsedMs: Long = System.nanoTime() / 1_000_000L
    ): Long? {
        if (!available || nowElapsedMs < 0L) return null
        return try {
            nativeIdleProbeDelayMs(nowElapsedMs, hasValidBoardSync, pendingSync).coerceAtLeast(0L)
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun markIdleProbeCompleted(nowElapsedMs: Long = System.nanoTime() / 1_000_000L) {
        if (!available || nowElapsedMs < 0L) return
        try { nativeMarkIdleProbeCompleted(nowElapsedMs) }
        catch (_: UnsatisfiedLinkError) { }
        catch (_: SecurityException) { }
    }

    fun resetLiveOperatingState(nowElapsedMs: Long = System.nanoTime() / 1_000_000L) {
        if (!available || nowElapsedMs < 0L) return
        try { nativeResetLiveOperatingState(nowElapsedMs) }
        catch (_: UnsatisfiedLinkError) { }
        catch (_: SecurityException) { }
    }

    fun acceptOverlayRevision(
        generation: Long,
        frameSequence: Long,
        positionKey: String,
        blackOrientation: Boolean
    ): Boolean {
        if (generation <= 0L || frameSequence <= 0L || positionKey.isBlank()) return false
        if (!available) return true
        return try {
            nativeAcceptOverlayRevision(generation, frameSequence, positionKey, blackOrientation)
        } catch (_: UnsatisfiedLinkError) { true }
          catch (_: SecurityException) { true }
    }

    fun resetOverlayRevision() {
        if (!available) return
        try { nativeResetOverlayRevision() }
        catch (_: UnsatisfiedLinkError) { }
        catch (_: SecurityException) { }
    }

    fun updateBoardPresence(present: Boolean, nowElapsedMs: Long = System.nanoTime() / 1_000_000L) {
        if (!available || nowElapsedMs < 0L) return
        try { nativeSetBoardPresence(present, nowElapsedMs) }
        catch (_: UnsatisfiedLinkError) { }
        catch (_: SecurityException) { }
    }

    @Synchronized
    fun startUnclearProtection(nowElapsedMs: Long): Int {
        if (!available || nowElapsedMs < 0L) return UNCLEAR_IDLE
        return try { nativeStartUnclearProtection(nowElapsedMs) }
        catch (_: UnsatisfiedLinkError) { UNCLEAR_IDLE }
        catch (_: SecurityException) { UNCLEAR_IDLE }
    }

    fun observeUnclearProtection(
        frameSequence: Long,
        nowElapsedMs: Long,
        trustedBoard: CharArray,
        observedBoard: CharArray,
        blackOrientation: Boolean,
        confidence: Float,
        squareConfidences: FloatArray
    ): Int {
        if (!available || frameSequence <= 0L || nowElapsedMs < 0L ||
            trustedBoard.size != 64 || observedBoard.size != 64 || squareConfidences.size != 64) return UNCLEAR_IDLE
        return try {
            nativeObserveUnclearProtection(
                frameSequence, nowElapsedMs, trustedBoard.concatToString(),
                observedBoard.concatToString(), blackOrientation, confidence, squareConfidences
            )
        } catch (_: UnsatisfiedLinkError) { UNCLEAR_IDLE }
          catch (_: SecurityException) { UNCLEAR_IDLE }
    }

    fun resetUnclearProtection() {
        if (!available) return
        try { nativeResetUnclearProtection() }
        catch (_: UnsatisfiedLinkError) { }
        catch (_: SecurityException) { }
    }

    fun rejectLiveObservationCandidate() {
        if (!available) return
        try { nativeRejectLiveObservationCandidate() }
        catch (_: UnsatisfiedLinkError) { }
        catch (_: SecurityException) { }
    }

    fun canAcceptLiveTransition(currentBoard: CharArray, observedBoard: CharArray): Boolean {
        if (!available || currentBoard.size != 64 || observedBoard.size != 64) return false
        return try {
            nativeCanAcceptLiveTransition(currentBoard.concatToString(), observedBoard.concatToString())
        } catch (_: NullPointerException) { false }
          catch (_: UnsatisfiedLinkError) { false }
          catch (_: SecurityException) { false }
    }

    fun resetLiveObservationGate() {
        if (!available) return
        try { nativeResetLiveObservationGate() }
        catch (_: UnsatisfiedLinkError) { }
        catch (_: SecurityException) { }
    }


    /**
     * Rust selects only squares whose confidence/margin is weak or whose pixels were
     * obscured by the overlay. Bit zero maps to visual square zero (a8 in FEN order).
     */
    fun squareRecoveryMask(
        confidences: FloatArray,
        margins: FloatArray,
        maskedSquares: BooleanArray
    ): Long? {
        if (!available || confidences.size != 64 || margins.size != 64 ||
            maskedSquares.size != 64) return null
        return try {
            nativeSquareRecoveryMask(confidences, margins, maskedSquares)
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun locateBoard(argb: IntArray, width: Int, height: Int): IntArray? {
        if (!available || width < 160 || height < 160 || argb.size < width * height) return null
        return try {
            nativeLocateBoard(argb, width, height)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun mightContainBoardPattern(argb: IntArray, width: Int, height: Int): Boolean? {
        if (!available || width < 10 || height < 10 ||
            width.toLong() * height.toLong() != argb.size.toLong()) return null
        return try {
            nativeMightContainBoardPattern(argb, width, height)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /**
     * Rust DuckFusion rejects recognizer disagreement and low-confidence changed squares.
     * A null result means the observation is UNKNOWN and must not reach Stockfish.
     */
    fun fuseBoardEvidence(
        trustedBoard: CharArray,
        primaryBoard: CharArray,
        secondaryBoard: CharArray?,
        secondarySquareConfidences: FloatArray?,
        secondarySquareMargins: FloatArray?,
        squareConfidences: FloatArray,
        overallConfidence: Float,
        secondaryScore: Float,
        blackOrientation: Boolean,
        secondaryMaskedSquares: BooleanArray? = null
    ): CharArray? {
        if (!available || trustedBoard.size != 64 || primaryBoard.size != 64 ||
            (secondaryBoard != null && secondaryBoard.size != 64) ||
            (secondaryBoard != null && (secondarySquareConfidences?.size != 64 || secondarySquareMargins?.size != 64 ||
                (secondaryMaskedSquares != null && secondaryMaskedSquares.size != 64))) ||
            squareConfidences.size != 64 || !overallConfidence.isFinite() ||
            (secondaryBoard != null && (!secondaryScore.isFinite() || secondaryScore < 1.0f))
        ) return null
        return try {
            nativeFuseBoardEvidence(
                trustedBoard.concatToString(), primaryBoard.concatToString(),
                secondaryBoard?.concatToString() ?: "",
                if (secondaryBoard != null) (secondaryMaskedSquares ?: BooleanArray(64)) else BooleanArray(0),
                if (secondaryBoard != null) secondarySquareConfidences ?: FloatArray(0) else FloatArray(0),
                if (secondaryBoard != null) secondarySquareMargins ?: FloatArray(0) else FloatArray(0),
                squareConfidences, overallConfidence, secondaryScore, blackOrientation
            ).takeIf { it.length == 64 && it.all { ch -> ch in ".PNBRQKpnbrqk" } }?.toCharArray()
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    internal fun chessTalScan(argb: IntArray, width: Int, height: Int, rotateForWhiteBottom: Boolean): ChessTalScanResult? {
        if (!available || width < 160 || height < 160 ||
            width.toLong() * height.toLong() != argb.size.toLong()) return null
        return try {
            val result = nativeChessTalScan(argb, width, height, rotateForWhiteBottom) ?: return null
            val parts = result.split('|', limit = 4)
            if (parts.size != 4 || parts[0].count { it == '/' } != 7 ||
                !parts[0].all { it in "prnbqkPRNBQK12345678/" }) return null
            val score = parts[1].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
            fun parseScores(raw: String): FloatArray? {
                val values = raw.split(',')
                if (values.size != 64) return null
                val parsed = FloatArray(64)
                for (index in values.indices) {
                    val value = values[index].toFloatOrNull()?.takeIf { it.isFinite() && it in 0f..1f } ?: return null
                    parsed[index] = value
                }
                return parsed
            }
            val confidences = parseScores(parts[2]) ?: return null
            val margins = parseScores(parts[3]) ?: return null
            ChessTalScanResult(parts[0], score, confidences, margins)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun isCenterModalOccluded(argb: IntArray, width: Int, height: Int, left: Int, top: Int, size: Int): Boolean? {
        if (!available || width < 160 || height < 160 || left < 0 || top < 0 || size < 120) return null
        if (left.toLong() + size > width || top.toLong() + size > height || argb.size.toLong() < width.toLong() * height) return null
        return try {
            nativeIsCenterModalOccluded(argb, width, height, left, top, size)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun verifyCachedRegion(argb: IntArray, width: Int, height: Int, left: Int, top: Int, size: Int): Boolean? {
        if (!available || width < 160 || height < 160 || left < 0 || top < 0 || size < 120) return null
        if (left.toLong() + size > width || top.toLong() + size > height || argb.size.toLong() < width.toLong() * height) return null
        return try {
            nativeVerifyCachedRegion(argb, width, height, left, top, size)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun classifyPieceSignatures(
        signatures: Array<FloatArray>,
        prototypeClasses: IntArray,
        prototypeCounts: IntArray,
        prototypeData: FloatArray,
        arrowMask: BooleanArray?,
        whiteBitboard: Long,
        blackBitboard: Long,
        occupiedBitboard: Long,
        blackOrientation: Boolean,
        maskAllowed: Boolean
    ): FloatArray? {
        if (!available || signatures.size != 64 || signatures.any { it.size != 2592 }) return null
        return try {
            val flat = FloatArray(64 * 2592)
            for (i in 0 until 64) signatures[i].copyInto(flat, i * 2592)
            classifyPieceSignaturesFlat(
                flat, prototypeClasses, prototypeCounts, prototypeData, arrowMask,
                whiteBitboard, blackBitboard, occupiedBitboard, blackOrientation, maskAllowed
            )
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun classifyPieceSignaturesFlat(
        signaturesFlat: FloatArray,
        prototypeClasses: IntArray,
        prototypeCounts: IntArray,
        prototypeData: FloatArray,
        arrowMask: BooleanArray?,
        whiteBitboard: Long,
        blackBitboard: Long,
        occupiedBitboard: Long,
        blackOrientation: Boolean,
        maskAllowed: Boolean
    ): FloatArray? {
        if (!available || signaturesFlat.size != 64 * 2592 ||
            prototypeClasses.size != 13 || prototypeCounts.size != 13 ||
            prototypeData.size != 13 * 8 * 2592 ||
            (arrowMask != null && arrowMask.size != 384 * 384)) return null
        return try {
            nativeClassifyPieceSignatures(
                signaturesFlat, prototypeClasses, prototypeCounts, prototypeData,
                arrowMask ?: BooleanArray(0), whiteBitboard, blackBitboard,
                occupiedBitboard, blackOrientation, maskAllowed
            ).takeIf { it.size >= 1 + 64 + 64 + 64 * 13 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    /**
     * Evaluates orientation using Rust's occupancy, LAB army, pawn-placement and back-rank pass.
     * Returns null when native execution is unavailable so Kotlin can run the exact fallback.
     */
    fun evaluateOrientationEvidence(
        signaturesFlat: FloatArray,
        occupancyScores: FloatArray,
        fillLabs: FloatArray,
        prototypeClasses: IntArray,
        prototypeCounts: IntArray,
        prototypeData: FloatArray,
        calibratedWhiteL: Float,
        calibratedBlackL: Float
    ): Float? {
        if (!available || signaturesFlat.size != 64 * 2592 ||
            occupancyScores.size != 64 || fillLabs.size != 192 ||
            prototypeClasses.size != 13 || prototypeCounts.size != 13 ||
            prototypeCounts.any { it !in 0..8 } ||
            prototypeData.size != 13 * 8 * 2592) return null
        return try {
            nativeEvaluateOrientationEvidence(
                signaturesFlat, occupancyScores, fillLabs, prototypeClasses, prototypeCounts,
                prototypeData, calibratedWhiteL, calibratedBlackL
            ).firstOrNull()?.takeIf { it.isFinite() }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    /** Scores every square against a theme's flattened prototype bank in Rust. */
    fun scoreThemeProfile(signaturesFlat: FloatArray, prototypeData: FloatArray): Float? {
        if (!available || signaturesFlat.size != 64 * 2592 ||
            prototypeData.isEmpty() || prototypeData.size % 2592 != 0) return null
        return try {
            nativeScoreThemeProfile(signaturesFlat, prototypeData)
                .firstOrNull()?.takeIf { it.isFinite() && it >= 0f }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    /** Completes the 64-square prototype-distance matrix inside Rust for rare repair frames. */
    fun completePieceClassDistances(
        signaturesFlat: FloatArray,
        prototypeClasses: IntArray,
        prototypeCounts: IntArray,
        prototypeData: FloatArray,
        initialCosts: FloatArray,
        blackOrientation: Boolean
    ): FloatArray? {
        if (!available || signaturesFlat.size != 64 * 2592 ||
            prototypeClasses.size != 13 || prototypeCounts.size != 13 ||
            prototypeData.size != 13 * 8 * 2592 || initialCosts.size != 64 * 13 ||
            prototypeCounts.any { it !in 0..8 }) return null
        return try {
            nativeCompletePieceClassDistances(
                signaturesFlat, prototypeClasses, prototypeCounts, prototypeData, initialCosts, blackOrientation
            ).takeIf { it.size == 64 * 13 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    /** Rust-first structural board repair; the vision engine keeps a Kotlin fallback. */
    internal fun repairLegalVisualBoard(
        board: CharArray,
        costs: FloatArray,
        fillLabs: FloatArray,
        occupiedBitboard: Long,
        whiteBitboard: Long,
        blackBitboard: Long,
        blackOrientation: Boolean
    ): RustLegalBoardRepair? {
        if (!available || board.size != 64 || board.any { it !in ".PNBRQKpnbrqk" } ||
            costs.size != 64 * 13 || fillLabs.size != 192) return null
        return try {
            val result = nativeRepairLegalVisualBoard(
                board.concatToString(), costs, fillLabs,
                occupiedBitboard, whiteBitboard, blackBitboard, blackOrientation
            )
            if (result.size != 66 || result.take(64).any { it !in 46L..122L }) return null
            val repaired = CharArray(64) { index -> result[index].toInt().toChar() }
            if (repaired.any { it !in ".PNBRQKpnbrqk" }) return null
            RustLegalBoardRepair(repaired, result[64], result[65])
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    /**
     * Runs occupancy ranking, army clustering and orientation mapping in one Rust call.
     * Returns [whiteBitboard, blackBitboard], or null when native code is unavailable.
     */
    /** Detects last-move highlight squares using Rust's native board-color sampler. */
    fun detectHighlightedMovePair(canonicalPixels: IntArray, arrowMask: BooleanArray?): IntArray? {
        if (!available || canonicalPixels.size != 384 * 384 ||
            (arrowMask != null && arrowMask.size != canonicalPixels.size)) return null
        return try {
            nativeDetectHighlightedMovePair(canonicalPixels, arrowMask ?: BooleanArray(0))
                .takeIf { it.size == 3 &&
                    ((it[0] == -1 && it[1] == -1) || (it[0] in 0..63 && it[1] in 0..63 && it[0] != it[1])) &&
                    it[2] in -1..63 &&
                    !((it[0] >= 0 && it[2] >= 0))
                }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun computeVisionBitboards(
        occupancyScores: FloatArray,
        fillLabs: FloatArray,
        calibratedWhiteL: Float,
        calibratedBlackL: Float,
        blackOrientation: Boolean
    ): LongArray? {
        if (!available || occupancyScores.size != 64 || fillLabs.size != 192) return null
        return try {
            nativeComputeVisionBitboards(
                occupancyScores, fillLabs, calibratedWhiteL, calibratedBlackL, blackOrientation
            ).takeIf { it.size == 2 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun classifyTwoArmyColors(
        fillLabs: FloatArray,
        occupiedIndices: IntArray,
        calibratedWhiteL: Float,
        calibratedBlackL: Float
    ): FloatArray? {
        if (!available || fillLabs.size != 192 || occupiedIndices.size !in 2..64 ||
            occupiedIndices.any { it !in 0..63 }) return null
        return try {
            nativeClassifyTwoArmyColors(fillLabs, occupiedIndices, calibratedWhiteL, calibratedBlackL)
                .takeIf { it.size == 128 }
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    internal fun extractAllSignaturesBatch(
        canonical: IntArray,
        arrowMask: BooleanArray?
    ): RustSignatureBatch? {
        if (!available || canonical.size != 384 * 384 ||
            (arrowMask != null && arrowMask.size != canonical.size)) return null
        return try {
            val flat = nativeExtractAllSignatures(canonical, arrowMask ?: BooleanArray(0))
            if (flat.size != 64 * 2592) return null
            val rows = Array(64) { index -> flat.copyOfRange(index * 2592, (index + 1) * 2592) }
            RustSignatureBatch(rows, flat)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun extractAllSignatures(canonical: IntArray, arrowMask: BooleanArray?): Array<FloatArray>? =
        extractAllSignaturesBatch(canonical, arrowMask)?.rows

    fun extractBoardColorFeatures(
        canonical: IntArray,
        signatures: Array<FloatArray>,
        arrowMask: BooleanArray?
    ): FloatArray? {
        if (!available || canonical.size != 384 * 384 || signatures.size != 64 ||
            signatures.any { it.size != 36 * 36 * 2 } ||
            (arrowMask != null && arrowMask.size != canonical.size)) return null
        return try {
            nativeExtractBoardColorFeatures(canonical, signatures, arrowMask ?: BooleanArray(0))
                .takeIf { it.size == 256 }
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun findExactPaths(
        board: CharArray,
        whiteToMove: Boolean,
        castlingMask: Int,
        epSquare: Int,
        targetBoard: CharArray,
        maxPlies: Int
    ): List<IntArray>? {
        if (!available || board.size != 64 || targetBoard.size != 64) return null
        return try {
            val encoded = nativeFindExactPaths(
                board.concatToString(), whiteToMove, castlingMask, epSquare,
                targetBoard.concatToString(), maxPlies.coerceIn(1, 4)
            )
            if (encoded.isEmpty()) return emptyList()
            val count = encoded[0].coerceIn(0, 512)
            val paths = ArrayList<IntArray>(count)
            var offset = 1
            repeat(count) {
                if (offset >= encoded.size) return null
                val moveCount = encoded[offset++]
                if (moveCount !in 1..4 || offset.toLong() + moveCount.toLong() * 3L > encoded.size) return null
                val path = encoded.copyOfRange(offset, offset + moveCount * 3)
                offset += moveCount * 3
                paths.add(path)
            }
            if (offset != encoded.size) null else paths
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun clampUciMultiPv(fen: String, requested: Int): Int? {
        if (!available || fen.isBlank() || fen.length > 160 || requested !in 1..6) return null
        return try {
            nativeClampUciMultiPv(fen, requested).takeIf { it in 1..6 }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun wasmSkillLevel(elo: Int?): Int? {
        if (!available) return null
        return try {
            nativeWasmSkillLevel(elo ?: -1).takeIf { it in 0..20 }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun wasmHashMb(configuredHashMb: Int): Int? {
        if (!available || configuredHashMb !in 16..1_024) return null
        return try {
            nativeWasmHashMb(configuredHashMb).takeIf { it in 16..128 }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun engineSearchDepth(thinkingLevel: String): Int? {
        if (!available || thinkingLevel.isBlank() || thinkingLevel.length > 16) return null
        return try { nativeEngineSearchDepth(thinkingLevel).takeIf { it in 0..120 } }
        catch (_: UnsatisfiedLinkError) { null }
        catch (_: SecurityException) { null }
        catch (_: RuntimeException) { null }
    }

    fun uciInfoDepth(line: String): Int? {
        if (!available || !line.startsWith("info ") || line.length > 65_536) return null
        return try { nativeUciInfoDepth(line).takeIf { it >= 0 } }
        catch (_: UnsatisfiedLinkError) { null }
        catch (_: SecurityException) { null }
        catch (_: RuntimeException) { null }
    }

    fun stockfishGoCommand(searchDepth: Int, continuous: Boolean, movetimeMs: Int): String? {
        if (!available || searchDepth !in 0..120 || movetimeMs !in 50..120_000) return null
        return try {
            nativeStockfishGoCommand(searchDepth, continuous, movetimeMs)
                .takeIf { it.isNotBlank() && it.length <= 64 }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun getEngineAnalysisCache(
        sessionId: Long,
        fen: String,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        thinkingLevel: String,
        positionCommand: String
    ): String? {
        if (!available || sessionId <= 0L || fen.isBlank() || fen.length > 160 ||
            movetimeMs !in 50..120_000 || multipv !in 1..6 ||
            thinkingLevel.length > 16 || positionCommand.length > 8_192) return null
        return try {
            nativeGetEngineAnalysisCache(
                sessionId, fen, movetimeMs, multipv, elo ?: -1,
                thinkingLevel, positionCommand
            )?.takeIf { it.isNotBlank() && it.length <= 65_536 }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun putEngineAnalysisCache(
        sessionId: Long,
        fen: String,
        movetimeMs: Int,
        multipv: Int,
        elo: Int?,
        thinkingLevel: String,
        positionCommand: String,
        payload: String
    ): Boolean {
        if (!available || sessionId <= 0L || fen.isBlank() || fen.length > 160 ||
            movetimeMs !in 50..120_000 || multipv !in 1..6 ||
            thinkingLevel.length > 16 || positionCommand.length > 8_192 ||
            payload.isBlank() || payload.length > 65_536) return false
        return try {
            nativePutEngineAnalysisCache(
                sessionId, fen, movetimeMs, multipv, elo ?: -1,
                thinkingLevel, positionCommand, payload
            )
        } catch (_: UnsatisfiedLinkError) { false }
          catch (_: SecurityException) { false }
          catch (_: RuntimeException) { false }
    }

    fun clearEngineAnalysisCache(sessionId: Long): Boolean {
        if (!available || sessionId <= 0L) return false
        return try { nativeClearEngineAnalysisCache(sessionId) }
        catch (_: UnsatisfiedLinkError) { false }
        catch (_: SecurityException) { false }
        catch (_: RuntimeException) { false }
    }

    fun beginWasmUciAccumulator(
        sessionId: Long,
        requestGeneration: Long,
        fen: String,
        multipv: Int
    ): Boolean {
        if (!available || sessionId <= 0L || requestGeneration <= 0L ||
            fen.isBlank() || fen.length > 160 || multipv !in 1..6) return false
        return try {
            nativeBeginWasmUciAccumulator(sessionId, requestGeneration, fen, multipv)
        } catch (_: UnsatisfiedLinkError) { false }
          catch (_: SecurityException) { false }
          catch (_: RuntimeException) { false }
    }

    fun accumulateWasmUciInfo(
        sessionId: Long,
        requestGeneration: Long,
        line: String,
        streamUpdates: Boolean
    ): String? {
        if (!available || sessionId <= 0L || requestGeneration <= 0L ||
            line.isBlank() || line.length > 4096) return null
        return try {
            nativeAccumulateWasmUciInfo(sessionId, requestGeneration, line, streamUpdates)
                ?.takeIf { it.isNotBlank() && it.length <= 65_536 }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun finishWasmUciAccumulator(
        sessionId: Long,
        requestGeneration: Long,
        bestMove: String?,
        noLegalBestMove: Boolean
    ): String? {
        if (!available || sessionId <= 0L || requestGeneration <= 0L ||
            (bestMove?.length ?: 0) > 5) return null
        return try {
            nativeFinishWasmUciAccumulator(
                sessionId, requestGeneration, bestMove.orEmpty(), noLegalBestMove
            )?.takeIf { it.isNotBlank() && it.length <= 65_536 }
        } catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun clearWasmUciAccumulator(sessionId: Long, requestGeneration: Long) {
        if (!available || sessionId <= 0L || requestGeneration <= 0L) return
        try { nativeClearWasmUciAccumulator(sessionId, requestGeneration) }
        catch (_: UnsatisfiedLinkError) { }
        catch (_: SecurityException) { }
        catch (_: RuntimeException) { }
    }

    fun openingEntries(white: Boolean): List<RustOpeningEntry>? {
        if (!available) return null
        return try {
            val raw = if (white) nativeWhiteOpeningEntries() else nativeBlackOpeningEntries()
            if (raw.isBlank() || raw.length > 32_768) return null
            val array = org.json.JSONArray(raw)
            if (array.length() !in 1..64) return null
            val entries = ArrayList<RustOpeningEntry>(array.length())
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: return null
                val key = item.optString("key")
                val label = item.optString("label")
                if (key.length > 64 || label.isBlank() || label.length > 256) return null
                entries.add(RustOpeningEntry(key, label, item.optBoolean("warning")))
            }
            entries
        } catch (error: NullPointerException) {
            if (System.getProperty("duckchess.native.library") != null) {
                throw IllegalStateException("Rust opening-entry response was null", error)
            }
            null
        } catch (error: UnsatisfiedLinkError) {
            if (System.getProperty("duckchess.native.library") != null) {
                throw IllegalStateException("Rust opening-entry JNI symbol is unavailable", error)
            }
            null
        } catch (error: SecurityException) {
            if (System.getProperty("duckchess.native.library") != null) {
                throw IllegalStateException("Rust opening-entry JNI call was denied", error)
            }
            null
        } catch (error: RuntimeException) {
            if (System.getProperty("duckchess.native.library") != null) {
                throw IllegalStateException("Rust opening-entry response was invalid: ${error.message}", error)
            }
            null
        }
    }

    fun openingPreference(
        fen: String,
        openingKey: String,
        mode: String,
        hasSuggestions: Boolean
    ): RustOpeningPreference? {
        if (!available || fen.length > 160 || openingKey.length > 64 ||
            mode !in setOf("candidate", "apply")) return null
        return try {
            val raw = nativeOpeningPreference(fen, openingKey, mode, hasSuggestions)
            if (raw.isBlank() || raw.length > 4096) return null
            val json = org.json.JSONObject(raw)
            val move = if (json.isNull("move")) null else json.optString("move")
                .takeIf { it.length in 4..5 }
            val san = if (json.isNull("san")) null else json.optString("san")
                .takeIf { it.isNotBlank() && it.length <= 32 }
            val brilliant = json.optBoolean("brilliant")
            val reason = if (json.isNull("reason")) null else json.optString("reason")
                .takeIf { it.isNotBlank() && it.length <= 160 }
            RustOpeningPreference(move, san, brilliant, reason, json.optBoolean("force_single"))
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
          catch (_: RuntimeException) { null }
    }

    fun beginEngineRequest(sessionId: Long, fen: String, minimumGeneration: Long): Long? {
        if (!available || sessionId <= 0L || fen.isBlank() || fen.length > 160 || minimumGeneration < 0L) return null
        return try {
            nativeBeginEngineRequest(sessionId, fen, minimumGeneration).takeIf { it > minimumGeneration }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun isCurrentEngineRequest(sessionId: Long, requestGeneration: Long): Boolean? {
        if (!available || sessionId <= 0L || requestGeneration <= 0L) return null
        return try { nativeIsCurrentEngineRequest(sessionId, requestGeneration) }
        catch (_: NullPointerException) { null }
        catch (_: UnsatisfiedLinkError) { null }
        catch (_: SecurityException) { null }
    }

    fun clearEngineRequest(sessionId: Long) {
        if (!available || sessionId <= 0L) return
        try { nativeClearEngineRequest(sessionId) }
        catch (_: NullPointerException) { }
        catch (_: UnsatisfiedLinkError) { }
        catch (_: SecurityException) { }
    }

    fun invalidateEngineRequest(sessionId: Long): Long? {
        if (!available || sessionId <= 0L) return null
        return try { nativeInvalidateEngineRequest(sessionId).takeIf { it > 0L } }
        catch (_: NullPointerException) { null }
        catch (_: UnsatisfiedLinkError) { null }
        catch (_: SecurityException) { null }
    }

    fun updateEngineSelection(
        sessionId: Long,
        configuredEngineMode: String,
        engineVersion: String,
        thinkingLevel: String
    ): Boolean? {
        if (!available || sessionId <= 0L || configuredEngineMode.length > 16 ||
            engineVersion.isBlank() || engineVersion.length > 32 || thinkingLevel.length > 16) return null
        return try {
            when (nativeUpdateEngineSelection(
                sessionId, configuredEngineMode, engineVersion, thinkingLevel
            )) {
                1 -> true
                0 -> false
                else -> null
            }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun clearEngineSelection(sessionId: Long): Boolean {
        if (!available || sessionId <= 0L) return false
        return try { nativeClearEngineSelection(sessionId) }
        catch (_: NullPointerException) { false }
        catch (_: UnsatisfiedLinkError) { false }
        catch (_: SecurityException) { false }
    }

    fun engineSelectionPolicy(
        configuredEngineMode: String,
        thinkingLevel: String,
        requestedHashMb: Int? = null
    ): RustEngineSelectionPolicy? {
        if (!available || configuredEngineMode.length > 16 || thinkingLevel.length > 16) return null
        return try {
            val fields = nativeEngineSelectionPolicy(
                configuredEngineMode, thinkingLevel, requestedHashMb ?: -1
            ).split('\n', limit = 4)
            if (fields.size != 4 || fields[0] !in setOf("lite", "full") ||
                fields[1] !in setOf("0", "1") || fields[2].isBlank()) null
            else RustEngineSelectionPolicy(
                fields[0], fields[1] == "1", fields[2], fields[3].toIntOrNull()?.takeIf { it >= 32 }
            )
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun fallbackTacticalSearch(fen: String, movetimeMs: Int, multipv: Int): String? {
        if (!available || fen.length > 160 || multipv !in 1..6) return null
        return try {
            nativeFallbackTacticalSearch(fen, movetimeMs.coerceIn(100, 1200), multipv)
                .takeIf { it.isNotBlank() && it.length <= 65_536 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun sanForMove(fen: String, uci: String): String? {
        if (!available || fen.length > 160 || uci.length !in 4..5) return null
        return try {
            nativeSanForMove(fen, uci).takeIf { it.isNotBlank() && it.length <= 16 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun openingLines(white: Boolean, openingKey: String): String? {
        if (!available || openingKey.isBlank() || openingKey.length > 64) return null
        return try {
            nativeOpeningLines(white, openingKey).takeIf { it.isNotBlank() && it.length <= 1_000_000 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun preferredOpeningMove(fen: String, lines: String): String? {
        if (!available || fen.length > 160 || lines.length > 1_000_000) return null
        return try {
            nativePreferredOpeningMove(fen, lines).takeIf { it.length in 4..5 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun isValidPosition(board: CharArray, whiteToMove: Boolean): Boolean? {
        if (!available || board.size != 64) return null
        return try {
            nativeIsValidPosition(board.concatToString(), whiteToMove)
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun formatFen(
        board: CharArray,
        whiteToMove: Boolean,
        castlingMask: Int,
        epSquare: Int,
        halfmoveClock: Int,
        fullmoveNumber: Int
    ): String? {
        if (!available || board.size != 64) return null
        return try {
            nativeFormatFen(
                board.concatToString(), whiteToMove, castlingMask, epSquare, halfmoveClock, fullmoveNumber
            ).takeIf { it.length in 20..160 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun positionKey(board: CharArray, whiteToMove: Boolean): String? {
        if (!available || board.size != 64) return null
        return try {
            nativePositionKey(board.concatToString(), whiteToMove)
                .takeIf { it.length in 3..80 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun parseFen(fen: String): LongArray? {
        if (!available || fen.length > 160) return null
        return try {
            nativeParseFen(fen).takeIf { it.size == 69 }
        } catch (_: NullPointerException) { null }
          catch (_: UnsatisfiedLinkError) { null }
          catch (_: SecurityException) { null }
    }

    fun applyMove(
        board: CharArray,
        whiteToMove: Boolean,
        castlingMask: Int,
        epSquare: Int,
        halfmoveClock: Int,
        fullmoveNumber: Int,
        from: Int,
        to: Int,
        promotion: Char
    ): LongArray? {
        if (!available || board.size != 64) return null
        return try {
            nativeApplyMove(board.concatToString(), whiteToMove, castlingMask, epSquare,
                halfmoveClock, fullmoveNumber, from, to, promotion)
                .takeIf { it.size == 69 }
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun legalMoves(board: CharArray, whiteToMove: Boolean, castlingMask: Int, epSquare: Int): IntArray? {
        if (!available || board.size != 64) return null
        return try {
            nativeLegalMoves(board.concatToString(), whiteToMove, castlingMask, epSquare)
                .takeIf { it.size % 3 == 0 }
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    @Synchronized
    internal fun updatePieceMotionTracks(
        sessionId: Long,
        currentSignatures: Array<FloatArray>,
        currentOccupancy: Long,
        blackOrientation: Boolean
    ): List<RustMotionTrack>? {
        if (!available || currentSignatures.size != 64 || currentSignatures.any { it.size != 2592 }) return null
        return try {
            val result = nativeUpdatePieceMotionTracks(sessionId, currentSignatures, currentOccupancy, blackOrientation)
            if (result.size != 13 || result[0] !in 0..4) return null
            val tracks = ArrayList<RustMotionTrack>(result[0])
            for (index in 0 until result[0]) {
                val offset = 1 + index * 3
                val from = result[offset]
                val to = result[offset + 1]
                val confidence = Float.fromBits(result[offset + 2])
                if (from !in 0..63 || to !in 0..63 || from == to || !confidence.isFinite()) return null
                tracks.add(RustMotionTrack(from, to, confidence.coerceIn(0f, 1f)))
            }
            tracks
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    @Synchronized
    fun resetPieceMotionTracker(sessionId: Long) {
        if (available) {
            try {
                nativeResetPieceMotionTracker(sessionId)
            } catch (_: UnsatisfiedLinkError) {
            } catch (_: SecurityException) {
            }
        }
    }

    fun selectLegalVisualPosition(
        current: ChessPosition,
        observedBoard: CharArray,
        observedWhiteMask: Long,
        observedBlackMask: Long,
        classCosts: FloatArray,
        motionHints: IntArray,
        maxPlies: Int = 2
    ): CharArray? {
        if (!available || observedBoard.size != 64 || classCosts.size != 64 * 13 ||
            motionHints.size > 12 || motionHints.size % 3 != 0 || maxPlies !in 1..2
        ) return null
        return try {
            nativeSelectLegalVisualPosition(
                current.board.concatToString(), current.whiteToMove, current.castlingMask,
                current.epSquare, observedBoard.concatToString(), observedWhiteMask,
                observedBlackMask, classCosts, motionHints, maxPlies
            ).takeIf { it.length == 64 && it.all { ch -> ch in ".PNBRQKpnbrqk" } }?.toCharArray()
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun matchesMoveGeometry(board: CharArray?, piece: Char, from: Int, to: Int): Boolean? {
        if (!available) return null
        val cells = board ?: CharArray(64) { '.' }
        if (cells.size != 64) return null
        return try {
            nativeMatchesMoveGeometry(cells.concatToString(), piece, from, to)
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun isPlausiblePosition(board: CharArray): Boolean? {
        if (!available || board.size != 64) return null
        return try {
            nativeIsPlausiblePosition(board.concatToString())
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        }
    }

    fun positionStatus(board: CharArray, whiteToMove: Boolean, castlingMask: Int, epSquare: Int,
        from: Int = -1, to: Int = -1, promotion: Char = '\u0000'): IntArray? {
        if (!available || board.size != 64) return null
        return try { nativePositionStatus(board.concatToString(), whiteToMove, castlingMask, epSquare, from, to, promotion).takeIf { it.size == 6 } }
        catch (_: NullPointerException) { null } catch (_: UnsatisfiedLinkError) { null } catch (_: SecurityException) { null }
    }

    fun attackMap(board: CharArray, byWhite: Boolean): Long? {
        val analysis = analyzePosition(board) ?: return null
        return if (byWhite) analysis.whiteAttacks else analysis.blackAttacks
    }

    internal fun analyzePosition(board: CharArray): RustPositionAnalysis? {
        if (!available || board.size != 64) return null
        return try {
            val result = nativeAnalyzePosition(board.concatToString())
            if (result.size < 14) null else RustPositionAnalysis(
                whiteAttacks = result[0], blackAttacks = result[1], plausible = result[2] != 0L,
                whiteBitboard = result[3], blackBitboard = result[4], occupiedBitboard = result[5],
                pawnsBitboard = result[6], knightsBitboard = result[7], bishopsBitboard = result[8],
                rooksBitboard = result[9], queensBitboard = result[10], kingsBitboard = result[11],
                whiteKingSquare = result[12].toInt(), blackKingSquare = result[13].toInt()
            )
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** Converts a direct RGBA capture buffer into [output] without per-frame allocations. */
    fun packArgbInto(
        buffer: java.nio.ByteBuffer, width: Int, height: Int,
        pixelStride: Int, rowStride: Int, output: IntArray
    ): Boolean {
        if (!available || !buffer.isDirect) return false
        return try {
            nativePackArgbInto(buffer, width, height, pixelStride, rowStride, output)
        } catch (_: UnsatisfiedLinkError) { false }
    }

    fun rgbToLabBatch(argb: IntArray): FloatArray? {
        if (!available || argb.isEmpty()) return null
        return try {
            nativeRgbToLabBatch(argb).takeIf { it.size == argb.size * 3 }
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun rgbToLumaBatch(argb: IntArray): FloatArray? {
        if (!available || argb.isEmpty() || argb.size > 4_000_000) return null
        return try {
            nativeRgbToLumaBatch(argb).takeIf { it.size == argb.size }
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun repairMaterialOverflow(board: CharArray, costs: FloatArray): CharArray? {
        if (!available || board.size != 64 || costs.size != 64 * 13) return null
        return try {
            nativeRepairMaterialOverflow(board.concatToString(), costs)
                .takeIf { it.length == 64 }
                ?.toCharArray()
        } catch (_: NullPointerException) {
            null
        } catch (_: UnsatisfiedLinkError) {
            null
        } catch (_: SecurityException) {
            null
        }
    }


    @JvmStatic
    private external fun nativeUpdatePieceMotionTracks(
        sessionId: Long,
        currentSignatures: Array<FloatArray>,
        currentOccupancy: Long,
        blackOrientation: Boolean
    ): IntArray

    @JvmStatic
    private external fun nativeResetPieceMotionTracker(sessionId: Long)

    @JvmStatic
    private external fun nativeSelectLegalVisualPosition(
        currentBoard: String,
        whiteToMove: Boolean,
        castlingMask: Int,
        epSquare: Int,
        observedBoard: String,
        observedWhiteMask: Long,
        observedBlackMask: Long,
        classCosts: FloatArray,
        motionHints: IntArray,
        maxPlies: Int
    ): String

    @JvmStatic
    private external fun nativeConfirmLiveObservation(
        frameSequence: Long,
        captureTimestampNs: Long,
        currentBoard: String,
        observedBoard: String,
        squareConfidences: FloatArray,
        overallConfidence: Float,
        blackOrientation: Boolean
    ): IntArray

    @JvmStatic
    private external fun nativeGetLiveDiagnostics(): LongArray
    private external fun nativeIdleProbeDelayMs(
        nowElapsedMs: Long, boardPresent: Boolean, pendingSync: Boolean
    ): Long
    fun adbGenerateKey(): ByteArray? = nativeAdbGenerateKey()

    fun adbPair(host: String, port: Int, code: String, keyDer: ByteArray): String =
        nativeAdbPair(host, port, code, keyDer)

    internal fun adbStartDetachedHelper(
        host: String,
        port: Int,
        keyDer: ByteArray,
        apkPath: String,
        appPid: Int,
        statusPath: String,
        logPath: String,
        token: String
    ): String = nativeAdbStartDetachedHelper(
        host, port, keyDer, apkPath, appPid, statusPath, logPath, token
    )

    @JvmStatic
    private external fun nativeAdbGenerateKey(): ByteArray?

    @JvmStatic
    private external fun nativeAdbPair(host: String, port: Int, code: String, keyDer: ByteArray): String

    @JvmStatic
    private external fun nativeAdbStartDetachedHelper(
        host: String,
        port: Int,
        keyDer: ByteArray,
        apkPath: String,
        appPid: Int,
        statusPath: String,
        logPath: String,
        token: String
    ): String

    private external fun nativeMarkIdleProbeCompleted(nowElapsedMs: Long)
    private external fun nativeResetLiveOperatingState(nowElapsedMs: Long)
    private external fun nativeAcceptOverlayRevision(
        generation: Long, frameSequence: Long, positionKey: String, blackOrientation: Boolean
    ): Boolean
    private external fun nativeResetOverlayRevision()
    private external fun nativeSetBoardPresence(present: Boolean, nowElapsedMs: Long)
    private external fun nativeStartUnclearProtection(nowElapsedMs: Long): Int

    @JvmStatic
    private external fun nativeObserveUnclearProtection(
        frameSequence: Long, nowElapsedMs: Long, trustedBoard: String,
        observedBoard: String, blackOrientation: Boolean, confidence: Float,
        squareConfidences: FloatArray
    ): Int

    @JvmStatic
    private external fun nativeResetUnclearProtection()

    @JvmStatic
    private external fun nativeRejectLiveObservationCandidate()

    @JvmStatic
    private external fun nativeCanAcceptLiveTransition(currentBoard: String, observedBoard: String): Boolean

    @JvmStatic
    private external fun nativeResetLiveObservationGate()

    @JvmStatic
    private external fun nativeEvaluateOrientationEvidence(
        signatures: FloatArray,
        occupancyScores: FloatArray,
        fillLabs: FloatArray,
        prototypeClasses: IntArray,
        prototypeCounts: IntArray,
        prototypeData: FloatArray,
        calibratedWhiteL: Float,
        calibratedBlackL: Float
    ): FloatArray

    @JvmStatic
    private external fun nativeScoreThemeProfile(
        signatures: FloatArray,
        prototypes: FloatArray
    ): FloatArray

    @JvmStatic
    private external fun nativeCompletePieceClassDistances(
        signatures: FloatArray,
        prototypeClasses: IntArray,
        prototypeCounts: IntArray,
        prototypeData: FloatArray,
        initialCosts: FloatArray,
        blackOrientation: Boolean
    ): FloatArray

    @JvmStatic
    private external fun nativeRepairLegalVisualBoard(
        board: String,
        costs: FloatArray,
        fillLabs: FloatArray,
        occupiedBitboard: Long,
        whiteBitboard: Long,
        blackBitboard: Long,
        blackOrientation: Boolean
    ): LongArray

    @JvmStatic
    private external fun nativeClassifyPieceSignatures(
        signatures: FloatArray, prototypeClasses: IntArray, prototypeCounts: IntArray, prototypeData: FloatArray,
        arrowMask: BooleanArray, whiteBitboard: Long, blackBitboard: Long, occupiedBitboard: Long,
        blackOrientation: Boolean, maskAllowed: Boolean
    ): FloatArray

    @JvmStatic
    private external fun nativeDetectHighlightedMovePair(
        canonicalPixels: IntArray,
        arrowMask: BooleanArray
    ): IntArray

    @JvmStatic
    private external fun nativeComputeVisionBitboards(
        occupancyScores: FloatArray,
        fillLabs: FloatArray,
        calibratedWhiteL: Float,
        calibratedBlackL: Float,
        blackOrientation: Boolean
    ): LongArray

    @JvmStatic
    private external fun nativeClassifyTwoArmyColors(
        fillLabs: FloatArray, occupiedIndices: IntArray, calibratedWhiteL: Float, calibratedBlackL: Float
    ): FloatArray

    @JvmStatic
    private external fun nativeExtractAllSignatures(canonical: IntArray, arrowMask: BooleanArray): FloatArray

    @JvmStatic
    private external fun nativeExtractBoardColorFeatures(
        canonical: IntArray, signatures: Array<FloatArray>, arrowMask: BooleanArray
    ): FloatArray

    @JvmStatic
    private external fun nativeFindExactPaths(
        board: String, whiteToMove: Boolean, castlingMask: Int, epSquare: Int,
        targetBoard: String, maxPlies: Int
    ): IntArray

    @JvmStatic
    private external fun nativeClampUciMultiPv(fen: String, requested: Int): Int

    @JvmStatic
    private external fun nativeWasmSkillLevel(elo: Int): Int

    @JvmStatic
    private external fun nativeWasmHashMb(configuredHashMb: Int): Int

    @JvmStatic
    private external fun nativeEngineSearchDepth(thinkingLevel: String): Int

    @JvmStatic
    private external fun nativeUciInfoDepth(line: String): Int

    @JvmStatic
    private external fun nativeStockfishGoCommand(searchDepth: Int, continuous: Boolean, movetimeMs: Int): String

    @JvmStatic
    private external fun nativeGetEngineAnalysisCache(
        sessionId: Long, fen: String, movetimeMs: Int, multipv: Int,
        elo: Int, thinkingLevel: String, positionCommand: String
    ): String?

    @JvmStatic
    private external fun nativePutEngineAnalysisCache(
        sessionId: Long, fen: String, movetimeMs: Int, multipv: Int,
        elo: Int, thinkingLevel: String, positionCommand: String, payload: String
    ): Boolean

    @JvmStatic
    private external fun nativeClearEngineAnalysisCache(sessionId: Long): Boolean

    @JvmStatic
    private external fun nativeBeginWasmUciAccumulator(
        sessionId: Long, requestGeneration: Long, fen: String, multipv: Int
    ): Boolean

    @JvmStatic
    private external fun nativeAccumulateWasmUciInfo(
        sessionId: Long, requestGeneration: Long, line: String, streamUpdates: Boolean
    ): String?

    @JvmStatic
    private external fun nativeFinishWasmUciAccumulator(
        sessionId: Long, requestGeneration: Long, bestMove: String, noLegalBestMove: Boolean
    ): String?

    @JvmStatic
    private external fun nativeClearWasmUciAccumulator(sessionId: Long, requestGeneration: Long)

    @JvmStatic
    private external fun nativeWhiteOpeningEntries(): String

    @JvmStatic
    private external fun nativeBlackOpeningEntries(): String

    @JvmStatic
    private external fun nativeOpeningPreference(
        fen: String, openingKey: String, mode: String, hasSuggestions: Boolean
    ): String

    @JvmStatic
    private external fun nativeBeginEngineRequest(sessionId: Long, fen: String, minimumGeneration: Long): Long

    @JvmStatic
    private external fun nativeIsCurrentEngineRequest(sessionId: Long, requestGeneration: Long): Boolean

    @JvmStatic
    private external fun nativeInvalidateEngineRequest(sessionId: Long): Long

    @JvmStatic
    private external fun nativeClearEngineRequest(sessionId: Long)

    @JvmStatic
    private external fun nativeUpdateEngineSelection(
        sessionId: Long, configuredEngineMode: String, engineVersion: String, thinkingLevel: String
    ): Int

    @JvmStatic
    private external fun nativeClearEngineSelection(sessionId: Long): Boolean

    @JvmStatic
    private external fun nativeEngineSelectionPolicy(
        configuredEngineMode: String, thinkingLevel: String, requestedHashMb: Int
    ): String

    @JvmStatic
    private external fun nativeFallbackTacticalSearch(fen: String, movetimeMs: Int, multipv: Int): String

    @JvmStatic
    private external fun nativeSanForMove(fen: String, uci: String): String

    @JvmStatic
    private external fun nativeOpeningLines(white: Boolean, openingKey: String): String

    @JvmStatic
    private external fun nativePreferredOpeningMove(fen: String, lines: String): String

    @JvmStatic
    private external fun nativeIsValidPosition(board: String, whiteToMove: Boolean): Boolean

    @JvmStatic
    private external fun nativeFormatFen(
        board: String, whiteToMove: Boolean, castlingMask: Int, epSquare: Int,
        halfmoveClock: Int, fullmoveNumber: Int
    ): String

    @JvmStatic
    private external fun nativePositionKey(board: String, whiteToMove: Boolean): String

    @JvmStatic
    private external fun nativeParseFen(fen: String): LongArray

    @JvmStatic
    private external fun nativeApplyMove(
        board: String, whiteToMove: Boolean, castlingMask: Int, epSquare: Int,
        halfmoveClock: Int, fullmoveNumber: Int, from: Int, to: Int, promotion: Char
    ): LongArray

    @JvmStatic
    private external fun nativeLegalMoves(board: String, whiteToMove: Boolean, castlingMask: Int, epSquare: Int): IntArray

    @JvmStatic
    private external fun nativeIsCenterModalOccluded(argb: IntArray, width: Int, height: Int, left: Int, top: Int, size: Int): Boolean

    @JvmStatic
    private external fun nativeVerifyCachedRegion(argb: IntArray, width: Int, height: Int, left: Int, top: Int, size: Int): Boolean

    @JvmStatic
    private external fun nativeSquareRecoveryMask(confidences: FloatArray, margins: FloatArray, maskedSquares: BooleanArray): Long

    @JvmStatic
    private external fun nativeLocateBoard(argb: IntArray, width: Int, height: Int): IntArray

    @JvmStatic
    private external fun nativeFuseBoardEvidence(
        trustedBoard: String,
        primaryBoard: String,
        secondaryBoard: String,
        secondaryMaskedSquares: BooleanArray,
        secondaryConfidences: FloatArray,
        secondaryMargins: FloatArray,
        squareConfidences: FloatArray,
        overallConfidence: Float,
        secondaryScore: Float,
        blackOrientation: Boolean
    ): String

    @JvmStatic
    private external fun nativeChessTalScan(argb: IntArray, width: Int, height: Int, rotateForWhiteBottom: Boolean): String?

    @JvmStatic
    private external fun nativeMightContainBoardPattern(argb: IntArray, width: Int, height: Int): Boolean

    @JvmStatic
    private external fun nativePackArgbInto(buffer: java.nio.ByteBuffer, width: Int, height: Int, pixelStride: Int, rowStride: Int, output: IntArray): Boolean

    @JvmStatic
    private external fun nativeRgbToLabBatch(argb: IntArray): FloatArray

    @JvmStatic
    private external fun nativeRgbToLumaBatch(argb: IntArray): FloatArray

    @JvmStatic
    private external fun nativePositionStatus(board: String, whiteToMove: Boolean, castlingMask: Int,
        epSquare: Int, from: Int, to: Int, promotion: Char): IntArray

    @JvmStatic
    private external fun nativeAnalyzePosition(board: String): LongArray

    @JvmStatic
    private external fun nativeRepairMaterialOverflow(board: String, costs: FloatArray): String

    @JvmStatic
    private external fun nativeIsPlausiblePosition(board: String): Boolean

    @JvmStatic
    private external fun nativeMatchesMoveGeometry(board: String, piece: Char, from: Int, to: Int): Boolean


    @JvmStatic
    private external fun nativeReadCoreLogs(clear: Boolean): String

    @JvmStatic
    private external fun nativeRecordEngineRecoveryFailure(sessionId: Long, nowElapsedMs: Long): LongArray?

    @JvmStatic
    private external fun nativeGetEngineRecoveryState(sessionId: Long): LongArray?

    @JvmStatic
    private external fun nativeResetEngineRecovery(sessionId: Long)
    @JvmStatic
    private external fun nativeEngineRetryDelayMs(failureCount: Int): Long

    @JvmStatic
    private external fun nativeEngineShouldRetry(nowElapsedMs: Long, retryAtElapsedMs: Long): Boolean

    @JvmStatic
    private external fun nativeEngineRemainingDelayMs(nowElapsedMs: Long, retryAtElapsedMs: Long): Long


    @JvmStatic
    private external fun nativeComputeEngineResourceProfile(
        totalRamMb: Int,
        availableRamMb: Int,
        availableCores: Int,
        lowMemory: Boolean,
        powerSave: Boolean,
        thermalStatus: Int,
        thinkingLevel: String,
        requestedHashMb: Int
    ): IntArray?

    @JvmStatic
    private external fun nativeBuildOverlayArrowMask(
        boardSize: Int,
        fromSquares: IntArray,
        toSquares: IntArray,
        categories: IntArray,
        promotions: BooleanArray,
        blackOrientation: Boolean
    ): BooleanArray

    @JvmStatic
    private external fun nativeOverlayArrowCoordinates(squarePairs: IntArray, blackOrientation: Boolean): FloatArray

    @JvmStatic
    private external fun nativeAttackMap(board: String, byWhite: Boolean): Long
    fun isPlausibleBootstrapPosition(board: CharArray): Boolean? {
        if (!available || board.size != 64) return null
        return try { nativeIsPlausibleBootstrapPosition(board.concatToString()) }
        catch (_: NullPointerException) { null } catch (_: UnsatisfiedLinkError) { null } catch (_: SecurityException) { null }
    }
    fun inferHomeCastlingMask(board: CharArray): Int? {
        if (!available || board.size != 64) return null
        return try { nativeInferHomeCastlingMask(board.concatToString()).takeIf { it >= 0 } }
        catch (_: NullPointerException) { null } catch (_: UnsatisfiedLinkError) { null } catch (_: SecurityException) { null }
    }
    @JvmStatic private external fun nativeEnsureStorageDirectories(rootPath: String): Boolean
    @JvmStatic private external fun nativeCleanupTrackingAtStartup(rootPath: String): Int
    @JvmStatic private external fun nativeIsPlausibleBootstrapPosition(board: String): Boolean
    @JvmStatic private external fun nativeInferHomeCastlingMask(board: String): Int
}
