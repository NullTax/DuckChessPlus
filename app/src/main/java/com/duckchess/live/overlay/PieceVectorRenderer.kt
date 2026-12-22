package com.duckchess.live.overlay

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.core.graphics.PathParser

/**
 * Renders crisp CBurnett vector chess pieces onto an Android Canvas.
 * Paths are ported directly from backend/app/desktop/pieces.py.
 */
object PieceVectorRenderer {
    private data class PieceLayer(
        val pathData: String,
        val fillColor: Int?,
        val strokeColor: Int?,
        val strokeWidth: Float
    )

    private val parsedCache = HashMap<String, Path>()

    private fun pathFor(data: String): Path {
        return parsedCache.getOrPut(data) { PathParser.createPathFromPathData(data) }
    }

    private val layersByPiece: Map<Char, List<PieceLayer>> by lazy {
        val wFill = Color.WHITE
        val wStroke = Color.parseColor("#262421")
        val bFill = Color.parseColor("#3A3835")
        val bStroke = Color.parseColor("#181715")
        val bHighlight = Color.parseColor("#9E9B94")

        mapOf(
            'P' to listOf(
                PieceLayer(
                    "M22.5,9 c-2.21,0 -4,1.79 -4,4 0,0.89 0.29,1.71 0.78,2.38 C17.33,16.5 16,18.59 16,21 c0,2.03 0.94,3.84 2.41,5.03 -3,1.06 -7.41,5.55 -7.41,13.47 h23 c0,-7.92 -4.41,-12.41 -7.41,-13.47 1.47,-1.19 2.41,-3 2.41,-5.03 0,-2.41 -1.33,-4.5 -3.28,-5.62 0.49,-0.67 0.78,-1.49 0.78,-2.38 0,-2.21 -1.79,-4 -4,-4 z",
                    wFill, wStroke, 1.65f
                ),
                PieceLayer("M12.5,37.5 h20", null, Color.parseColor("#D4D4D4"), 1.2f)
            ),
            'p' to listOf(
                PieceLayer(
                    "M22.5,9 c-2.21,0 -4,1.79 -4,4 0,0.89 0.29,1.71 0.78,2.38 C17.33,16.5 16,18.59 16,21 c0,2.03 0.94,3.84 2.41,5.03 -3,1.06 -7.41,5.55 -7.41,13.47 h23 c0,-7.92 -4.41,-12.41 -7.41,-13.47 1.47,-1.19 2.41,-3 2.41,-5.03 0,-2.41 -1.33,-4.5 -3.28,-5.62 0.49,-0.67 0.78,-1.49 0.78,-2.38 0,-2.21 -1.79,-4 -4,-4 z",
                    bFill, bStroke, 1.65f
                ),
                PieceLayer("M12.5,37.5 h20", null, Color.parseColor("#5A5753"), 1.1f)
            ),
            'R' to listOf(
                PieceLayer("M9,39 h27 v-3 H9 v3 z M12,36 v-4 h21 v4 H12 z M11,14 V9 h4 v2 h5 V9 h5 v2 h5 V9 h4 v5", wFill, wStroke, 1.6f),
                PieceLayer("M34,14 l-3,3 H14 l-3,-3", wFill, wStroke, 1.6f),
                PieceLayer("M31,17 v12.5 H14 V17", wFill, wStroke, 1.6f),
                PieceLayer("M31,29.5 l1.5,2.5 h-20 l1.5,-2.5", wFill, wStroke, 1.6f),
                PieceLayer("M11,14 h23", null, wStroke, 1.6f)
            ),
            'r' to listOf(
                PieceLayer("M9,39 h27 v-3 H9 v3 z M12.5,32 l1.5,-2.5 h17 l1.5,2.5 h-20 z M12,36 v-4 h21 v4 H12 z", bFill, bStroke, 1.6f),
                PieceLayer("M14,29.5 v-13 h17 v13 H14 z", bFill, bStroke, 1.6f),
                PieceLayer("M14,16.5 L11,14 h23 l-3,2.5 H14 z M11,14 V9 h4 v2 h5 V9 h5 v2 h5 V9 h4 v5 H11 z", bFill, bStroke, 1.6f),
                PieceLayer("M12,35.5 h21 M13,31.5 h19 M14,29.5 h17 M14,16.5 h17 M11,14 h23", null, Color.parseColor("#8D8A84"), 1.0f)
            ),
            'N' to listOf(
                PieceLayer("M22,10 c10.5,1 16.5,8 16,29 H15 c0,-9 10,-6.5 8,-21", wFill, wStroke, 1.6f),
                PieceLayer("M24,18 c0.38,2.91 -5.55,7.37 -8,9 -3,2 -2.82,4.34 -5,4 -1.042,-0.94 1.41,-3.04 0,-3 -1,0 0.19,1.23 -1,2 -1,0 -4.003,1 -4,-4 0,-2 6,-12 6,-12 s1.89,-1.9 2,-3.5 c-0.73,-0.994 -0.5,-2 -0.5,-3 1,-1 3,2.5 3,2.5 h2 s0.78,-1.992 2.5,-3 c1,0 1,3 1,3", wFill, wStroke, 1.6f)
            ),
            'n' to listOf(
                PieceLayer("M22,10 c10.5,1 16.5,8 16,29 H15 c0,-9 10,-6.5 8,-21", bFill, bStroke, 1.6f),
                PieceLayer("M24,18 c0.38,2.91 -5.55,7.37 -8,9 -3,2 -2.82,4.34 -5,4 -1.042,-0.94 1.41,-3.04 0,-3 -1,0 0.19,1.23 -1,2 -1,0 -4.003,1 -4,-4 0,-2 6,-12 6,-12 s1.89,-1.9 2,-3.5 c-0.73,-0.994 -0.5,-2 -0.5,-3 1,-1 3,2.5 3,2.5 h2 s0.78,-1.992 2.5,-3 c1,0 1,3 1,3", bFill, bStroke, 1.6f),
                PieceLayer("M24.55,10.4 l-0.45,1.45 0.5,0.15 c3.15,1 5.65,2.49 7.9,6.75 S35.75,29.06 35.25,39 l-0.05,0.5 h2.25 l0.05,-0.5 c0.5,-10.06 -0.88,-16.85 -3.25,-21.34 -2.37,-4.49 -5.79,-6.64 -9.19,-7.16 l-0.51,-0.1 z", Color.parseColor("#8D8A84"), null, 0f)
            ),
            'B' to listOf(
                PieceLayer("M9,36 c3.39,-0.97 10.11,0.43 13.5,-2 3.39,2.43 10.11,1.03 13.5,2 0,0 1.65,0.54 3,2 -0.68,0.97 -1.65,0.99 -3,0.5 -3.39,-0.97 -10.11,0.46 -13.5,-1 -3.39,1.46 -10.11,0.03 -13.5,1 -1.354,0.49 -2.323,0.47 -3,-0.5 1.354,-1.94 3,-2 3,-2 z", wFill, wStroke, 1.6f),
                PieceLayer("M15,32 c2.5,2.5 12.5,2.5 15,0 0.5,-1.5 0,-2 0,-2 0,-2.5 -2.5,-4 -2.5,-4 5.5,-1.5 6,-11.5 -5,-15.5 -11,4 -10.5,14 -5,15.5 0,0 -2.5,1.5 -2.5,4 0,0 -0.5,0.5 0,2 z", wFill, wStroke, 1.6f),
                PieceLayer("M25,8 a2.5,2.5 0 1,1 -5,0 a2.5,2.5 0 1,1 5,0 z", wFill, wStroke, 1.6f),
                PieceLayer("M17.5,26 h10 M15,30 h15 M22.5,15.5 v5 M20,18 h5", null, wStroke, 1.6f)
            ),
            'b' to listOf(
                PieceLayer("M9,36 c3.39,-0.97 10.11,0.43 13.5,-2 3.39,2.43 10.11,1.03 13.5,2 0,0 1.65,0.54 3,2 -0.68,0.97 -1.65,0.99 -3,0.5 -3.39,-0.97 -10.11,0.46 -13.5,-1 -3.39,1.46 -10.11,0.03 -13.5,1 -1.354,0.49 -2.323,0.47 -3,-0.5 1.354,-1.94 3,-2 3,-2 z", bFill, bStroke, 1.6f),
                PieceLayer("M15,32 c2.5,2.5 12.5,2.5 15,0 0.5,-1.5 0,-2 0,-2 0,-2.5 -2.5,-4 -2.5,-4 5.5,-1.5 6,-11.5 -5,-15.5 -11,4 -10.5,14 -5,15.5 0,0 -2.5,1.5 -2.5,4 0,0 -0.5,0.5 0,2 z", bFill, bStroke, 1.6f),
                PieceLayer("M25,8 a2.5,2.5 0 1,1 -5,0 a2.5,2.5 0 1,1 5,0 z", bFill, bStroke, 1.6f),
                PieceLayer("M17.5,26 h10 M15,30 h15 M22.5,15.5 v5 M20,18 h5", null, Color.parseColor("#D9D6D0"), 1.2f)
            ),
            'Q' to listOf(
                PieceLayer("M9,26 c8.5,-1.5 21,-1.5 27,0 l2,-12 -7,11 V11 l-5.5,13.5 -3,-15 -3,15 -5.5,-13.5 V25 L7,14 l2,12 z", wFill, wStroke, 1.55f),
                PieceLayer("M9,26 c0,2 1.5,2 2.5,4 1,1.5 1,1 0.5,3.5 -1.5,1 -1.5,2.5 -1.5,2.5 -1.5,1.5 0.5,2.5 0.5,2.5 6.5,1 16.5,1 23,0 0,0 1.5,-1 0,-2.5 0,0 0.5,-1.5 -1,-2.5 -0.5,-2.5 -0.5,-2 0.5,-3.5 1,-2 2.5,-2 2.5,-4 -8.5,-1.5 -18.5,-1.5 -27,0 z", wFill, wStroke, 1.55f),
                PieceLayer("M11.5,30 c3.5,-1 18.5,-1 22,0 M12,33.5 c6,-1 15,-1 21,0", null, wStroke, 1.55f)
            ),
            'q' to listOf(
                PieceLayer("M9,26 c8.5,-1.5 21,-1.5 27,0 l2.5,-12.5 L31,25 l-0.3,-14.1 -5.2,13.6 -3,-14.5 -3,14.5 -5.2,-13.6 L14,25 6.5,13.5 9,26 z", bFill, bStroke, 1.55f),
                PieceLayer("M9,26 c0,2 1.5,2 2.5,4 1,1.5 1,1 0.5,3.5 -1.5,1 -1.5,2.5 -1.5,2.5 -1.5,1.5 0.5,2.5 0.5,2.5 6.5,1 16.5,1 23,0 0,0 1.5,-1 0,-2.5 0,0 0.5,-1.5 -1,-2.5 -0.5,-2.5 -0.5,-2 0.5,-3.5 1,-2 2.5,-2 2.5,-4 -8.5,-1.5 -18.5,-1.5 -27,0 z", bFill, bStroke, 1.55f),
                PieceLayer("M11,29.5 c3.5,-1 19.5,-1 23,0 M12,33 c6,-1 15,-1 21,0 M11.5,37 c6.5,1 15.5,1 22,0", null, bHighlight, 1.0f)
            ),
            'K' to listOf(
                PieceLayer("M22.5,11.63 V6 M20,8 h5", null, wStroke, 1.6f),
                PieceLayer("M22.5,25 s4.5,-7.5 3,-10.5 c0,0 -1,-2.5 -3,-2.5 s-3,2.5 -3,2.5 c-1.5,3 3,10.5 3,10.5", wFill, wStroke, 1.6f),
                PieceLayer("M11.5,37 c5.5,3.5 15.5,3.5 21,0 v-7 s9,-4.5 6,-10.5 c-4,-6.5 -13.5,-3.5 -16,4 V27 v-3.5 c-3.5,-7.5 -13,-10.5 -16,-4 -3,6 5,10 5,10 V37 z", wFill, wStroke, 1.6f),
                PieceLayer("M11.5,30 c5.5,-3 15.5,-3 21,0 M11.5,33.5 c5.5,-3 15.5,-3 21,0 M11.5,37 c5.5,-3 15.5,-3 21,0", null, wStroke, 1.6f)
            ),
            'k' to listOf(
                PieceLayer("M22.5,11.63 V6 M20,8 h5", null, bStroke, 1.6f),
                PieceLayer("M22.5,25 s4.5,-7.5 3,-10.5 c0,0 -1,-2.5 -3,-2.5 s-3,2.5 -3,2.5 c-1.5,3 3,10.5 3,10.5", bFill, bStroke, 1.6f),
                PieceLayer("M11.5,37 c5.5,3.5 15.5,3.5 21,0 v-7 s9,-4.5 6,-10.5 c-4,-6.5 -13.5,-3.5 -16,4 V27 v-3.5 c-3.5,-7.5 -13,-10.5 -16,-4 -3,6 5,10 5,10 V37 z", bFill, bStroke, 1.6f),
                PieceLayer("M11.5,30 c5.5,-3 15.5,-3 21,0 M11.5,33.5 c5.5,-3 15.5,-3 21,0 M11.5,37 c5.5,-3 15.5,-3 21,0", null, bHighlight, 1.1f)
            )
        )
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    fun drawPiece(canvas: Canvas, piece: Char, bounds: RectF) {
        val layers = layersByPiece[piece] ?: return
        val scaleX = bounds.width() / 45f
        val scaleY = bounds.height() / 45f
        canvas.save()
        canvas.translate(bounds.left, bounds.top)
        canvas.scale(scaleX, scaleY)
        for (layer in layers) {
            val p = pathFor(layer.pathData)
            if (layer.fillColor != null) {
                fillPaint.color = layer.fillColor
                canvas.drawPath(p, fillPaint)
            }
            if (layer.strokeColor != null && layer.strokeWidth > 0f) {
                strokePaint.color = layer.strokeColor
                strokePaint.strokeWidth = layer.strokeWidth
                canvas.drawPath(p, strokePaint)
            }
        }
        if (piece == 'Q' || piece == 'q') {
            val isW = piece == 'Q'
            fillPaint.color = if (isW) Color.WHITE else Color.parseColor("#3A3835")
            strokePaint.color = if (isW) Color.parseColor("#262421") else Color.parseColor("#181715")
            strokePaint.strokeWidth = 1.55f
            val tips = arrayOf(6f to 12f, 14f to 9f, 22.5f to 8f, 31f to 9f, 39f to 12f)
            for ((cx, cy) in tips) {
                canvas.drawCircle(cx, cy, 2.2f, fillPaint)
                canvas.drawCircle(cx, cy, 2.2f, strokePaint)
            }
        }
        canvas.restore()
    }
}
