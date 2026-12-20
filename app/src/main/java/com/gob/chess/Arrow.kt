package com.gob.chess

import android.content.Context
import android.graphics.*
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class ArrowView(ctx: Context) : View(ctx) {
    private var fx = 0f; private var fy = 0f
    private var tx = 0f; private var ty = 0f
    private var shown = false
    private var col = Color.GREEN
    private val dp = ctx.resources.displayMetrics.density

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 9 * ctx.resources.displayMetrics.density
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    fun setArrow(fromX: Float, fromY: Float, toX: Float, toY: Float, color: Int) {
        fx = fromX; fy = fromY; tx = toX; ty = toY; col = color; shown = true
        linePaint.color = col; linePaint.alpha = 210
        headPaint.color = col; headPaint.alpha = 230
        dotPaint.color = col; dotPaint.alpha = 160
        invalidate()
    }

    fun clear() { shown = false; invalidate() }

    override fun onDraw(c: Canvas) {
        if (!shown) return
        val headLen = 20 * dp
        val ang = atan2((ty - fy).toDouble(), (tx - fx).toDouble())
        val shortenTo = 14 * dp
        val endX = tx - (shortenTo * cos(ang)).toFloat()
        val endY = ty - (shortenTo * sin(ang)).toFloat()
        c.drawCircle(fx, fy, 10 * dp, dotPaint)
        c.drawLine(fx, fy, endX, endY, linePaint)
        val a1 = ang + Math.PI * 0.82
        val a2 = ang - Math.PI * 0.82
        val path = Path().apply {
            moveTo(endX, endY)
            lineTo((endX + headLen * cos(a1)).toFloat(), (endY + headLen * sin(a1)).toFloat())
            lineTo((tx).toFloat(), (ty).toFloat())
            lineTo((endX + headLen * cos(a2)).toFloat(), (endY + headLen * sin(a2)).toFloat())
            close()
        }
        c.drawPath(path, headPaint)
    }
}
