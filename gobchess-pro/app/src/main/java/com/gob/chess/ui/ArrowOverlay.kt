package com.gob.chess.ui

import android.content.Context
import android.graphics.*
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * High-quality arrow overlay for the suggested move.
 * Supports multiple arrows (MultiPV ready) but currently draws one.
 */
class ArrowOverlay(ctx: Context) : View(ctx) {

    data class Arrow(
        val fromX: Float, val fromY: Float,
        val toX: Float, val toY: Float,
        val color: Int = Color.GREEN,
        val alpha: Int = 220
    )

    private val arrows = mutableListOf<Arrow>()
    private val dp = ctx.resources.displayMetrics.density

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 10f * dp
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 18f * dp
        maskFilter = BlurMaskFilter(8f * dp, BlurMaskFilter.Blur.NORMAL)
    }
    private val startDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    fun setArrows(list: List<Arrow>) {
        arrows.clear()
        arrows.addAll(list)
        invalidate()
    }

    fun setSingle(fromX: Float, fromY: Float, toX: Float, toY: Float, color: Int) {
        setArrows(listOf(Arrow(fromX, fromY, toX, toY, color)))
    }

    fun clear() {
        arrows.clear()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        for (a in arrows) {
            drawArrow(c, a)
        }
    }

    private fun drawArrow(c: Canvas, a: Arrow) {
        val ang = atan2((a.toY - a.fromY).toDouble(), (a.toX - a.fromX).toDouble())
        val headLen = 22f * dp
        val shorten = 16f * dp

        val endX = a.toX - (shorten * cos(ang)).toFloat()
        val endY = a.toY - (shorten * sin(ang)).toFloat()

        // Soft glow
        glowPaint.color = a.color
        glowPaint.alpha = (a.alpha * 0.35f).toInt()
        c.drawLine(a.fromX, a.fromY, endX, endY, glowPaint)

        // Main shaft
        linePaint.color = a.color
        linePaint.alpha = a.alpha
        c.drawLine(a.fromX, a.fromY, endX, endY, linePaint)

        // Start circle
        startDotPaint.color = a.color
        startDotPaint.alpha = (a.alpha * 0.7f).toInt()
        c.drawCircle(a.fromX, a.fromY, 9f * dp, startDotPaint)

        // Arrow head
        val a1 = ang + Math.PI * 0.78
        val a2 = ang - Math.PI * 0.78
        val path = Path().apply {
            moveTo(a.toX, a.toY)
            lineTo(
                (endX + headLen * cos(a1)).toFloat(),
                (endY + headLen * sin(a1)).toFloat()
            )
            lineTo(
                (endX + headLen * cos(a2)).toFloat(),
                (endY + headLen * sin(a2)).toFloat()
            )
            close()
        }
        headPaint.color = a.color
        headPaint.alpha = a.alpha
        c.drawPath(path, headPaint)
    }
}
