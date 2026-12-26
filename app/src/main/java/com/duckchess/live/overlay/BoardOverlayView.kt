package com.duckchess.live.overlay

import android.content.Context
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AnticipateOvershootInterpolator
import android.view.animation.BounceInterpolator
import android.view.animation.OvershootInterpolator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.View
import com.duckchess.live.chess.ChessPosition
import com.duckchess.live.model.EvalScore
import com.duckchess.live.model.MoveCategory
import com.duckchess.live.model.MoveSuggestion
import com.duckchess.live.model.MoveQualityFeedback
import com.duckchess.live.model.NormalizedRect
import com.duckchess.live.service.NativeLivePipeline
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen transparent overlay that draws:
 * - Primary recommendation in green; alternative engine lines in yellow; premoves in red
 * - Animated move-quality symbols for the player's latest completed move
 * - Promotion piece callout badges (=Q / =N / =R / =B)
 * - Adaptive EvalBar (vertical when margin >= 22dp, sleek horizontal when board is full-width)
 *
 * Compensates for notch/status-bar offset via getLocationOnScreen() on every draw & touch.
 */
class BoardOverlayView(context: Context) : View(context) {
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(235, 255, 255, 255)
    }
    private val promoTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isFakeBoldText = true
    }
    private val evalTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(9.5f)
        isFakeBoldText = true
    }
    private val premoveTintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
    }
    private val arrowHeadPath = Path()
    private val arrowShaftPath = Path()
    private val nudgePaint = Paint()
    private val qualityLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        isFakeBoldText = true
    }
    private val qualityLabelBackground = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val qualityLabelOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var moveQualityFeedback: MoveQualityFeedback? = null
    private var showMoveQualityFeedback = true
    private var qualityFeedbackAlpha = 0f
    private var qualityFeedbackAnimator: ValueAnimator? = null
    private var qualityFeedbackAnimationToken = 0

    private var boardNormRect: NormalizedRect? = null
    private var orientation: String = "white"
    private var showArrows: Boolean = true
    private var showEvalBar: Boolean = true
    private var arrowAlpha: Int = 224
    private var evaluation: EvalScore? = null
    private var suggestions: List<MoveSuggestion> = emptyList()
    private var nativeArrowCoordinates: FloatArray = FloatArray(0)
    private var suppressArrowsTemporarily: Boolean = false
    private var nudgeToggle: Boolean = false

    private var realScreenW: Int = 1080
    private var realScreenH: Int = 2400
    private val locOnScreen = IntArray(2)
    var useLocalContainerBounds: Boolean = false
    var onViewportChanged: ((Int, Int) -> Unit)? = null

    fun setScreenMetrics(w: Int, h: Int) {
        realScreenW = max(1, w)
        realScreenH = max(1, h)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // A visible overlay may be reattached after its service/window lifecycle changes.
        // Force the retained latest arrow snapshot to be painted on the first frame.
        postInvalidateOnAnimation()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility == View.VISIBLE) {
            postInvalidateOnAnimation()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w >= 360 && h >= 360 && (w != oldw || h != oldh)) {
            onViewportChanged?.invoke(w, h)
        }
    }

    fun setBoardNormRect(rect: NormalizedRect?) {
        if (boardNormRect == rect) return
        boardNormRect = rect
        postInvalidateOnAnimation()
    }

    fun getBoardNormRect(): NormalizedRect? = boardNormRect

    /**
     * Toggles a 1x1 near-transparent corner pixel so Android SurfaceFlinger immediately
     * pushes a fresh VirtualDisplay buffer into ImageReader even when the chess app is static.
     */
    fun nudgeCompositorFlush() {
        nudgeToggle = !nudgeToggle
        invalidate()
    }

    fun setArrowsSuppressed(suppressed: Boolean) {
        if (suppressArrowsTemporarily != suppressed) {
            suppressArrowsTemporarily = suppressed
            invalidate()
        }
    }

    fun updateDisplay(
        suggestions: List<MoveSuggestion>,
        evaluation: EvalScore?,
        orientation: String,
        showArrows: Boolean,
        showEvalBar: Boolean,
        arrowOpacityPercent: Int,
        nativeCoordinates: FloatArray? = null
    ) {
        val nextOrientation = if (orientation == "black") "black" else "white"
        val nextAlpha = ((arrowOpacityPercent.coerceIn(20, 100) / 100f) * 255f).toInt().coerceIn(40, 255)
        val nextSuggestions = suggestions.toList()
        val cachedCoordinates = nativeCoordinates?.copyOf()
            ?.takeIf { it.size == nextSuggestions.size * 4 && it.all(Float::isFinite) }
            ?: FloatArray(nextSuggestions.size * 4) { Float.NaN }
        if (this.suggestions == nextSuggestions && this.nativeArrowCoordinates.contentEquals(cachedCoordinates) &&
            this.evaluation == evaluation && this.orientation == nextOrientation &&
            this.showArrows == showArrows && this.showEvalBar == showEvalBar &&
            this.arrowAlpha == nextAlpha
        ) return
        this.nativeArrowCoordinates = cachedCoordinates
        this.suggestions = nextSuggestions
        this.evaluation = evaluation
        this.orientation = nextOrientation
        this.showArrows = showArrows
        this.showEvalBar = showEvalBar
        this.arrowAlpha = nextAlpha
        postInvalidateOnAnimation()
    }

    fun setMoveQualityFeedback(feedback: MoveQualityFeedback?, enabled: Boolean) {
        val next = feedback.takeIf { enabled }
        if (showMoveQualityFeedback == enabled && moveQualityFeedback == next &&
            (next == null || qualityFeedbackAlpha >= 0.999f)) return
        showMoveQualityFeedback = enabled
        qualityFeedbackAnimator?.cancel()
        if (next == null) {
            // Dismiss immediately when the player's next move is recognized.
            moveQualityFeedback = null
            qualityFeedbackAlpha = 0f
            qualityFeedbackAnimationToken++
            postInvalidateOnAnimation()
            return
        }
        val changed = moveQualityFeedback != next
        moveQualityFeedback = next
        if (changed || qualityFeedbackAlpha < 0.999f) {
            qualityFeedbackAlpha = 0f
            animateQualityFeedback(1f)
        } else {
            postInvalidateOnAnimation()
        }
    }

    private fun animateQualityFeedback(target: Float) {
        qualityFeedbackAnimator?.cancel()
        val token = ++qualityFeedbackAnimationToken
        val category = moveQualityFeedback?.category ?: MoveCategory.GOOD
        val duration = when (category) {
            MoveCategory.BRILLIANT -> 560L
            MoveCategory.BEST -> 470L
            MoveCategory.EXCELLENT -> 320L
            MoveCategory.GOOD -> 240L
            MoveCategory.INACCURACY -> 390L
            MoveCategory.MISTAKE -> 440L
            MoveCategory.BLUNDER -> 520L
            else -> 260L
        }
        val effect = when (category) {
            MoveCategory.BRILLIANT, MoveCategory.MISTAKE -> OvershootInterpolator(1.65f)
            MoveCategory.BEST, MoveCategory.BLUNDER -> BounceInterpolator()
            MoveCategory.EXCELLENT -> DecelerateInterpolator(1.6f)
            MoveCategory.GOOD -> AccelerateDecelerateInterpolator()
            MoveCategory.INACCURACY -> AnticipateOvershootInterpolator(1.15f)
            else -> DecelerateInterpolator()
        }
        qualityFeedbackAnimator = ValueAnimator.ofFloat(0f, target).apply {
            this.duration = duration
            interpolator = effect
            addUpdateListener {
                if (token != qualityFeedbackAnimationToken) return@addUpdateListener
                qualityFeedbackAlpha = (it.animatedValue as Float).coerceIn(0f, 1f)
                postInvalidateOnAnimation()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (token != qualityFeedbackAnimationToken) return
                    qualityFeedbackAlpha = target
                    postInvalidateOnAnimation()
                }
            })
            start()
        }
    }

    private fun effectiveAlpha(baseAlpha: Int): Int {
        return if (!useLocalContainerBounds && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (baseAlpha * 1.18f).coerceAtMost(255f).toInt().coerceIn(0, 255)
        } else {
            baseAlpha.coerceIn(0, 255)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        nudgePaint.color = if (nudgeToggle) Color.argb(2, 1, 1, 1) else Color.argb(1, 1, 1, 1)
        canvas.drawPoint(0f, 0f, nudgePaint)

        val norm = boardNormRect ?: return
        val captureWidth: Int
        val captureHeight: Int
        val originX: Int
        val originY: Int
        if (useLocalContainerBounds) {
            captureWidth = width
            captureHeight = height
            originX = 0
            originY = 0
        } else {
            getLocationOnScreen(locOnScreen)
            captureWidth = realScreenW
            captureHeight = realScreenH
            originX = locOnScreen[0]
            originY = locOnScreen[1]
        }
        val bounds = NativeLivePipeline.mapCaptureRect(
            floatArrayOf(norm.left, norm.top, norm.right, norm.bottom),
            captureWidth, captureHeight, originX, originY
        ) ?: return
        val left = bounds[0]
        val top = bounds[1]
        val bw = bounds[2]
        val bh = bounds[3]
        if (bw < 40f || bh < 40f) return

        // Adaptive Eval Bar (drawn outside the 8x8 board area)
        if (showEvalBar && evaluation != null) {
            drawAdaptiveEvalBar(canvas, left, top, bw, bh, evaluation!!)
        }

        // Arrows
        if (showArrows && !suppressArrowsTemporarily && suggestions.isNotEmpty()) {
        val cell = min(bw, bh) / 8f
        val drawArrowAlpha = effectiveAlpha(arrowAlpha)

        // Draw from back to front so top suggestion renders on top
        for (idx in suggestions.indices.reversed()) {
            val s = suggestions[idx]
            if (s.move.length < 4) continue
            val fromTo = s.move.substring(0, 4)
            val coordOffset = idx * 4
            val cached = nativeArrowCoordinates
            val x1: Float
            val y1: Float
            val x2: Float
            val y2: Float
            if (coordOffset + 3 < cached.size &&
                cached[coordOffset].isFinite() && cached[coordOffset + 1].isFinite() &&
                cached[coordOffset + 2].isFinite() && cached[coordOffset + 3].isFinite()
            ) {
                x1 = left + cached[coordOffset] * bw
                y1 = top + cached[coordOffset + 1] * bh
                x2 = left + cached[coordOffset + 2] * bw
                y2 = top + cached[coordOffset + 3] * bh
            } else {
                // Coordinates must come from the canonical Rust arrow snapshot.
                continue
            }
            val promoBadge = s.promotionBadgeLabel()
            val dupRank = if (promoBadge != null) {
                (0 until idx).count {
                    suggestions[it].move.length >= 4 && suggestions[it].move.substring(0, 4) == fromTo
                }
            } else 0

            val (baseColor, widthScale) = when {
                s.category == MoveCategory.PREMOVE -> Color.rgb(255, 92, 85) to 0.18f
                idx == 0 -> Color.rgb(91, 207, 106) to 0.19f
                else -> Color.rgb(255, 213, 79) to 0.19f
            }

            if (s.category == MoveCategory.PREMOVE) {
                drawSquareTint(canvas, s.move.substring(0, 2), left, top, bw, bh, Color.argb(effectiveAlpha(65), 246, 68, 78))
                drawSquareTint(canvas, s.move.substring(2, 4), left, top, bw, bh, Color.argb(effectiveAlpha(105), 246, 68, 78))
            }

            val dx = x2 - x1
            val dy = y2 - y1
            val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (len < 1f) continue

            val perpShift = if (dupRank > 0) {
                (if (dupRank % 2 == 1) 1f else -1f) * ((dupRank + 1) / 2) * (cell * 0.055f)
            } else 0f
            val directUx = dx / len
            val directUy = dy / len
            val sx1 = x1 - directUy * perpShift
            val sy1 = y1 + directUx * perpShift
            val sx2 = x2 - directUy * perpShift
            val sy2 = y2 + directUx * perpShift

            val fromFile = s.move[0] - 'a'
            val fromRank = s.move[1] - '1'
            val toFile = s.move[2] - 'a'
            val toRank = s.move[3] - '1'
            val fileDelta = kotlin.math.abs(toFile - fromFile)
            val rankDelta = kotlin.math.abs(toRank - fromRank)
            val isKnightMove = (fileDelta == 1 && rankDelta == 2) || (fileDelta == 2 && rankDelta == 1)
            val elbowX = if (fileDelta == 2) sx2 else sx1
            val elbowY = if (fileDelta == 2) sy1 else sy2
            val finalDx = if (isKnightMove) sx2 - elbowX else dx
            val finalDy = if (isKnightMove) sy2 - elbowY else dy
            val finalLen = hypot(finalDx.toDouble(), finalDy.toDouble()).toFloat()
            if (finalLen < 1f) continue
            val ux = finalDx / finalLen
            val uy = finalDy / finalLen

            val tipBack = cell * (0.13f + 0.04f * min(2, dupRank))
            val tipX = sx2 - ux * tipBack
            val tipY = sy2 - uy * tipBack
            val lineEndX = tipX - ux * (cell * 0.23f)
            val lineEndY = tipY - uy * (cell * 0.23f)
            arrowShaftPath.reset()
            arrowShaftPath.moveTo(sx1, sy1)
            if (isKnightMove) arrowShaftPath.lineTo(elbowX, elbowY)
            arrowShaftPath.lineTo(lineEndX, lineEndY)

            linePaint.color = baseColor
            linePaint.alpha = drawArrowAlpha
            linePaint.strokeWidth = max(dp(3.5f), cell * widthScale)
            linePaint.strokeJoin = Paint.Join.MITER
            canvas.drawPath(arrowShaftPath, linePaint)

            val nx = -uy * (cell * 0.25f)
            val ny = ux * (cell * 0.25f)
            arrowHeadPath.reset()
            arrowHeadPath.moveTo(tipX, tipY)
            arrowHeadPath.lineTo(lineEndX + nx, lineEndY + ny)
            arrowHeadPath.lineTo(lineEndX - nx, lineEndY - ny)
            arrowHeadPath.close()
            fillPaint.color = baseColor
            fillPaint.alpha = drawArrowAlpha
            canvas.drawPath(arrowHeadPath, fillPaint)

            if (promoBadge != null) {
                drawPromotionBadge(canvas, x2, y2, cell, promoBadge, s.promotionPieceChar(), dupRank)
            }
        }
        }

        if (showMoveQualityFeedback && qualityFeedbackAlpha > 0.001f) {
            moveQualityFeedback?.let { feedback ->
                drawMoveQualitySymbol(canvas, feedback, left, top, bw, bh, min(bw, bh) / 8f)
            }
        }
    }

    private fun drawMoveQualitySymbol(
        canvas: Canvas,
        feedback: MoveQualityFeedback,
        left: Float,
        top: Float,
        boardWidth: Float,
        boardHeight: Float,
        cell: Float
    ) {
        if (feedback.move.length < 4 || cell < 1f) return
        val toFile = feedback.move[2] - 'a'
        val toRank = feedback.move[3] - '1'
        if (toFile !in 0..7 || toRank !in 0..7) return

        val black = orientation == "black"
        val column = if (black) 7 - toFile else toFile
        val row = if (black) toRank else 7 - toRank
        val endX = left + (column + 0.5f) * boardWidth / 8f
        val endY = top + (row + 0.5f) * boardHeight / 8f

        val (symbol, color) = when (feedback.category) {
            MoveCategory.BRILLIANT -> "!!" to Color.rgb(40, 218, 196)
            MoveCategory.BEST -> "★" to Color.rgb(174, 202, 74)
            MoveCategory.EXCELLENT -> "!" to Color.rgb(82, 211, 123)
            MoveCategory.GOOD -> "✓" to Color.rgb(132, 190, 139)
            MoveCategory.INACCURACY -> "?!" to Color.rgb(244, 199, 66)
            MoveCategory.MISTAKE -> "?" to Color.rgb(245, 145, 65)
            MoveCategory.BLUNDER -> "??" to Color.rgb(239, 83, 80)
            else -> "✓" to Color.rgb(132, 190, 139)
        }

        val progress = qualityFeedbackAlpha.coerceIn(0f, 1f)
        val badgeWidth = cell * 0.46f
        val badgeHeight = cell * 0.34f
        val centerX = (endX + cell * 0.25f)
            .coerceIn(left + badgeWidth * 0.5f, left + boardWidth - badgeWidth * 0.5f)
        val centerY = (endY - cell * 0.25f)
            .coerceIn(top + badgeHeight * 0.5f, top + boardHeight - badgeHeight * 0.5f)

        val pop = when (feedback.category) {
            MoveCategory.BRILLIANT, MoveCategory.MISTAKE -> OvershootInterpolator(1.65f).getInterpolation(progress)
            MoveCategory.BEST, MoveCategory.BLUNDER -> BounceInterpolator().getInterpolation(progress)
            MoveCategory.EXCELLENT -> DecelerateInterpolator(1.6f).getInterpolation(progress)
            MoveCategory.GOOD -> AccelerateDecelerateInterpolator().getInterpolation(progress)
            MoveCategory.INACCURACY -> AnticipateOvershootInterpolator(1.15f).getInterpolation(progress)
            else -> progress
        }
        val scale = when (feedback.category) {
            MoveCategory.BRILLIANT -> 0.48f + 0.62f * pop
            MoveCategory.BEST -> 0.52f + 0.48f * pop
            MoveCategory.EXCELLENT -> 0.78f + 0.22f * pop
            MoveCategory.GOOD -> 0.90f + 0.10f * pop
            MoveCategory.INACCURACY -> 0.74f + 0.26f * pop
            MoveCategory.MISTAKE -> 0.54f + 0.52f * pop
            MoveCategory.BLUNDER -> 0.38f + 0.68f * pop
            else -> 0.9f + 0.1f * pop
        }
        val shake = when (feedback.category) {
            MoveCategory.INACCURACY -> kotlin.math.sin(progress * Math.PI * 3.0).toFloat() * cell * 0.035f * (1f - progress)
            MoveCategory.MISTAKE -> kotlin.math.sin(progress * Math.PI * 5.0).toFloat() * cell * 0.055f * (1f - progress)
            MoveCategory.BLUNDER -> kotlin.math.sin(progress * Math.PI * 4.0).toFloat() * cell * 0.04f * (1f - progress)
            else -> 0f
        }
        val rotation = when (feedback.category) {
            MoveCategory.BRILLIANT -> -22f * (1f - progress)
            MoveCategory.BEST -> 34f * (1f - progress)
            MoveCategory.MISTAKE -> 7f * (1f - progress)
            MoveCategory.BLUNDER -> -10f * (1f - progress)
            else -> 0f
        }
        val alpha = (effectiveAlpha(246) * progress).toInt().coerceIn(0, 255)
        if (alpha <= 0) return

        val halfW = badgeWidth * 0.5f
        val halfH = badgeHeight * 0.5f
        val badge = RectF(-halfW, -halfH, halfW, halfH)
        canvas.save()
        canvas.translate(centerX + shake, centerY)
        canvas.rotate(rotation)
        canvas.scale(scale.coerceIn(0.35f, 1.22f), scale.coerceIn(0.35f, 1.22f))

        // Cinematic accents are attached to the symbol, never to the suggestion arrows.
        if (feedback.category == MoveCategory.BRILLIANT && progress < 0.92f) {
            qualityLabelOutline.color = color
            qualityLabelOutline.alpha = (alpha * (1f - progress) * 0.82f).toInt()
            qualityLabelOutline.strokeWidth = max(dp(1f), cell * 0.022f)
            val inner = cell * 0.07f
            val outer = cell * (0.13f + 0.02f * progress)
            for (ray in 0 until 8) {
                val angle = ray * (Math.PI / 4.0)
                canvas.drawLine(
                    kotlin.math.cos(angle).toFloat() * inner,
                    kotlin.math.sin(angle).toFloat() * inner,
                    kotlin.math.cos(angle).toFloat() * outer,
                    kotlin.math.sin(angle).toFloat() * outer,
                    qualityLabelOutline
                )
            }
        } else if (feedback.category == MoveCategory.BLUNDER && progress < 0.9f) {
            qualityLabelOutline.color = color
            qualityLabelOutline.alpha = (alpha * (1f - progress) * 0.78f).toInt()
            qualityLabelOutline.strokeWidth = max(dp(1f), cell * 0.028f)
            val radius = cell * (0.12f + progress * 0.025f)
            canvas.drawCircle(0f, 0f, radius, qualityLabelOutline)
        }

        qualityLabelBackground.color = Color.rgb(25, 29, 25)
        qualityLabelBackground.alpha = (alpha * 0.94f).toInt()
        canvas.drawRoundRect(badge, cell * 0.085f, cell * 0.085f, qualityLabelBackground)

        qualityLabelOutline.color = color
        qualityLabelOutline.alpha = alpha
        qualityLabelOutline.strokeWidth = max(dp(1f), cell * 0.018f)
        canvas.drawRoundRect(badge, cell * 0.085f, cell * 0.085f, qualityLabelOutline)

        qualityLabelPaint.color = color
        qualityLabelPaint.alpha = alpha
        qualityLabelPaint.textSize = max(dp(8f), cell * 0.28f)
        val textWidth = qualityLabelPaint.measureText(symbol)
        val availableWidth = badgeWidth * 0.86f
        if (textWidth > availableWidth) qualityLabelPaint.textSize *= availableWidth / textWidth
        val metrics = qualityLabelPaint.fontMetrics
        val baseline = -(metrics.ascent + metrics.descent) * 0.5f
        canvas.drawText(symbol, 0f, baseline, qualityLabelPaint)
        canvas.restore()
    }

    private fun drawPromotionBadge(
        canvas: Canvas,
        ex: Float,
        ey: Float,
        cell: Float,
        promoBadge: String,
        promoChar: Char?,
        dupRank: Int
    ) {
        // Strictly within corner badge slot (ex + 0.21*cell, ey - 0.21*cell) with radius <= 0.21*cell
        // so the native Rust capture mask neutralizes it during MediaProjection capture.
        val slotCx = ex + cell * 0.21f
        val slotCy = ey - cell * 0.21f
        val shift = if (dupRank > 0) {
            (if (dupRank % 2 == 1) -1f else 1f) * (cell * 0.045f)
        } else 0f
        val r = if (dupRank > 0) {
            (cell * 0.16f).coerceAtMost(cell * 0.165f)
        } else {
            (cell * 0.195f).coerceAtMost(cell * 0.21f)
        }
        val cx = slotCx + shift
        val cy = slotCy

        val accentColor = when (promoChar) {
            'n' -> Color.parseColor("#26C2A3")
            'r' -> Color.parseColor("#64B5F6")
            'b' -> Color.parseColor("#FFB74D")
            else -> Color.parseColor("#FFD54F")
        }

        fillPaint.color = Color.parseColor("#141911")
        fillPaint.alpha = effectiveAlpha(248)
        canvas.drawCircle(cx, cy, r, fillPaint)

        badgeStrokePaint.color = accentColor
        badgeStrokePaint.alpha = effectiveAlpha(250)
        badgeStrokePaint.strokeWidth = max(1.6f, cell * 0.032f)
        canvas.drawCircle(cx, cy, r, badgeStrokePaint)
        badgeStrokePaint.color = Color.argb(235, 255, 255, 255)

        promoTextPaint.color = accentColor
        promoTextPaint.alpha = 255
        promoTextPaint.textSize = max(dp(7.5f), r * 1.02f).coerceAtMost(r * 1.18f)
        val fm = promoTextPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(promoBadge, cx, baseline, promoTextPaint)
    }

    private fun drawAdaptiveEvalBar(
        canvas: Canvas,
        left: Float,
        top: Float,
        bw: Float,
        bh: Float,
        eval: EvalScore
    ) {
        val whiteFrac = eval.whiteFraction()
        val label = eval.formatText()
        val barThickness = dp(14f)
        val gap = dp(3f)

        if (left >= barThickness + gap) {
            // Vertical bar on left of board
            val bx = left - gap - barThickness
            val rect = RectF(bx, top, bx + barThickness, top + bh)
            fillPaint.color = Color.parseColor("#262421")
            fillPaint.alpha = effectiveAlpha(235)
            canvas.drawRoundRect(rect, dp(4f), dp(4f), fillPaint)

            val whiteH = bh * whiteFrac
            fillPaint.color = Color.parseColor("#F0F2EC")
            fillPaint.alpha = effectiveAlpha(245)
            if (orientation == "white") {
                canvas.drawRoundRect(RectF(bx, top + bh - whiteH, bx + barThickness, top + bh), dp(3f), dp(3f), fillPaint)
            } else {
                canvas.drawRoundRect(RectF(bx, top, bx + barThickness, top + whiteH), dp(3f), dp(3f), fillPaint)
            }
            evalTextPaint.color = if (whiteFrac >= 0.5f) Color.parseColor("#262421") else Color.parseColor("#F0F2EC")
            val textY = if ((whiteFrac >= 0.5f) == (orientation == "white")) top + bh - dp(4f) else top + dp(11f)
            evalTextPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(label, bx + barThickness * 0.5f, textY, evalTextPaint)
        } else {
            // Full-width mobile board: sleek horizontal bar flush above (or below) the board
            val barH = dp(12f)
            val by = if (top >= barH + gap + dp(4f)) top - barH - gap else top + bh + gap
            val rect = RectF(left + dp(2f), by, left + bw - dp(2f), by + barH)
            fillPaint.color = Color.parseColor("#262421")
            fillPaint.alpha = effectiveAlpha(235)
            canvas.drawRoundRect(rect, dp(4f), dp(4f), fillPaint)

            val whiteW = rect.width() * whiteFrac
            fillPaint.color = Color.parseColor("#F0F2EC")
            fillPaint.alpha = effectiveAlpha(245)
            canvas.drawRoundRect(RectF(rect.left, rect.top, rect.left + whiteW, rect.bottom), dp(4f), dp(4f), fillPaint)

            evalTextPaint.color = Color.parseColor("#D9FF61")
            evalTextPaint.textAlign = Paint.Align.RIGHT
            canvas.drawText(label, rect.right - dp(4f), rect.bottom - dp(2f), evalTextPaint)
        }
    }

    private fun drawSquareTint(
        canvas: Canvas,
        sqName: String,
        left: Float,
        top: Float,
        bw: Float,
        bh: Float,
        color: Int
    ) {
        val sq = ChessPosition.parseSquare(sqName)
        if (sq < 0) return
        val vis = ChessPosition.squareToVisualIndex(sq, orientation)
        val col = vis % 8
        val row = vis / 8
        val cw = bw / 8f
        val ch = bh / 8f
        // Keep premove indicators on the square perimeter so the piece silhouette remains visible.
        val stroke = max(dp(2f), min(cw, ch) * 0.04f)
        premoveTintPaint.color = color
        premoveTintPaint.strokeWidth = stroke
        val inset = stroke * 0.5f
        canvas.drawRect(
            left + col * cw + inset,
            top + row * ch + inset,
            left + (col + 1) * cw - inset,
            top + (row + 1) * ch - inset,
            premoveTintPaint
        )
    }

    private fun squareCenter(sqName: String, left: Float, top: Float, bw: Float, bh: Float): FloatArray? {
        val sq = ChessPosition.parseSquare(sqName)
        if (sq < 0) return null
        val vis = ChessPosition.squareToVisualIndex(sq, orientation)
        val col = vis % 8
        val row = vis / 8
        return floatArrayOf(left + (col + 0.5f) * (bw / 8f), top + (row + 0.5f) * (bh / 8f))
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density
}
