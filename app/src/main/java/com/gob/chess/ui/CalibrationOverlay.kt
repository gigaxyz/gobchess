package com.gob.chess.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.gob.chess.vision.BoardRect
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Etkileşimli 8x8 ızgara kalibrasyonu: tahta üzerinde şeffaf pencere açar,
 * sürükleme + 4 köşeden kare boyutlandırma + tek tuşla otomatik oturtma sunar.
 */
class CalibrationOverlay(
    ctx: Context,
    initial: BoardRect,
    private val onAutoSnap: (BoardRect) -> Unit,
    private val onResetAuto: () -> Unit,
    private val onConfirm: (BoardRect) -> Unit,
    private val onCancel: () -> Unit
) : FrameLayout(ctx) {

    private val dp = ctx.resources.displayMetrics.density
    private val origin = IntArray(2)
    private var rect = initial

    private var mode = 0 // 0=boş, 1=taşı, 2=TL, 3=TR, 4=BL, 5=BR
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragOriginRect = initial
    private var anchorX = 0f
    private var anchorY = 0f

    private val dimPaint = Paint().apply { color = 0x99000000.toInt() }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAA4ADE80.toInt()
        strokeWidth = 1.2f * dp
        style = Paint.Style.STROKE
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF22C55E.toInt()
        strokeWidth = 2.8f * dp
        style = Paint.Style.STROKE
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF22C55E.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 5f * dp
        strokeCap = Paint.Cap.ROUND
    }
    private val handleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF0B1218.toInt()
        style = Paint.Style.FILL
    }
    private val handleDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF4ADE80.toInt()
        style = Paint.Style.FILL
    }

    private val bar: LinearLayout

    init {
        setWillNotDraw(false)
        bar = buildToolbar(ctx)
        addView(
            bar,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        )
        post { positionToolbar() }
    }

    fun setBoardRect(r: BoardRect) {
        rect = r
        invalidate()
        positionToolbar()
    }

    private fun buildToolbar(ctx: Context): LinearLayout {
        fun px(v: Int) = (v * dp).toInt()
        fun pill(text: String, bg: Int, fg: Int, bold: Boolean = false, click: () -> Unit) = TextView(ctx).apply {
            this.text = text
            textSize = 13f
            setTextColor(fg)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(px(12), px(8), px(12), px(8))
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = 10f * dp
            }
            setOnClickListener { click() }
        }

        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(8), px(8), px(8), px(8))
            background = GradientDrawable().apply {
                setColor(0xF00D1218.toInt())
                cornerRadius = 14f * dp
                setStroke(px(1).coerceAtLeast(1), 0xFF2B3543.toInt())
            }
            val gap = px(6)
            addView(pill("Oto", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) { onAutoSnap(rect) })
            addView(
                pill("Sıfırla", 0xFF1E293B.toInt(), 0xFF94A3B8.toInt()) { onResetAuto() },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap }
            )
            addView(
                pill("✕", 0xFF3F1D21.toInt(), 0xFFFCA5A5.toInt()) { onCancel() },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap }
            )
            addView(
                pill("✓ Onayla", 0xFF16A34A.toInt(), Color.WHITE, bold = true) { onConfirm(rect) },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap }
            )
        }
    }

    private fun positionToolbar() {
        val barH = if (bar.height > 0) bar.height else (52 * dp).toInt()
        val margin = (14 * dp).toInt()
        val topSafe = (42 * dp).toInt()
        val rTop = rect.y - origin[1]
        val rBot = rTop + rect.size
        val h = if (height > 0) height else resources.displayMetrics.heightPixels
        val y = when {
            rTop - barH - margin >= topSafe -> rTop - barH - margin
            rBot + barH + margin <= h - margin -> rBot + margin
            else -> topSafe
        }
        bar.translationY = y.toFloat()
    }

    override fun onDraw(c: Canvas) {
        getLocationOnScreen(origin)
        c.save()
        c.translate(-origin[0].toFloat(), -origin[1].toFloat())

        val dm = resources.displayMetrics
        val sw = maxOf(width, dm.widthPixels) + origin[0] + 100f
        val sh = maxOf(height, dm.heightPixels) + origin[1] + 100f
        val l = rect.x.toFloat()
        val t = rect.y.toFloat()
        val r = l + rect.size
        val b = t + rect.size

        // Şeffaf pencere dışını karart (PorterDuff.CLEAR yerine 4 temiz dikdörtgen)
        c.drawRect(origin[0].toFloat(), origin[1].toFloat(), sw, t, dimPaint)
        c.drawRect(origin[0].toFloat(), b, sw, sh, dimPaint)
        c.drawRect(origin[0].toFloat(), t, l, b, dimPaint)
        c.drawRect(r, t, sw, b, dimPaint)

        // İç 8x8 kılavuz çizgileri
        val step = rect.size / 8f
        for (i in 1..7) {
            c.drawLine(l + step * i, t, l + step * i, b, gridPaint)
            c.drawLine(l, t + step * i, r, t + step * i, gridPaint)
        }
        c.drawRect(l, t, r, b, borderPaint)

        // 4 köşe tutamağı
        val arm = (22 * dp).coerceAtMost(rect.size * 0.14f)
        c.drawLine(l, t + arm, l, t, handlePaint); c.drawLine(l, t, l + arm, t, handlePaint)
        c.drawLine(r - arm, t, r, t, handlePaint); c.drawLine(r, t, r, t + arm, handlePaint)
        c.drawLine(l, b - arm, l, b, handlePaint); c.drawLine(l, b, l + arm, b, handlePaint)
        c.drawLine(r - arm, b, r, b, handlePaint); c.drawLine(r, b, r, b - arm, handlePaint)

        val dr = 9 * dp
        val ir = 4.5f * dp
        val corners = arrayOf(l to t, r to t, l to b, r to b)
        for ((cx, cy) in corners) {
            c.drawCircle(cx, cy, dr, handleBgPaint)
            c.drawCircle(cx, cy, ir, handleDotPaint)
        }
        c.restore()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.rawX
        val y = e.rawY
        val dm = resources.displayMetrics
        val minSize = 180f
        val maxSide = maxOf(dm.widthPixels, 180).toFloat()
        val hit = 44 * dp

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val l = rect.x.toFloat(); val t = rect.y.toFloat()
                val r = l + rect.size; val b = t + rect.size
                mode = when {
                    hypot(x - l, y - t) <= hit -> 2
                    hypot(x - r, y - t) <= hit -> 3
                    hypot(x - l, y - b) <= hit -> 4
                    hypot(x - r, y - b) <= hit -> 5
                    x in l..r && y in t..b -> 1
                    else -> 0
                }
                dragStartX = x; dragStartY = y; dragOriginRect = rect
                when (mode) {
                    2 -> { anchorX = r; anchorY = b }
                    3 -> { anchorX = l; anchorY = b }
                    4 -> { anchorX = r; anchorY = t }
                    5 -> { anchorX = l; anchorY = t }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                when (mode) {
                    1 -> {
                        val nx = (dragOriginRect.x + (x - dragStartX)).roundToInt()
                            .coerceIn(0, (dm.widthPixels - rect.size).coerceAtLeast(0))
                        val ny = (dragOriginRect.y + (y - dragStartY)).roundToInt()
                            .coerceIn(0, (dm.heightPixels - rect.size).coerceAtLeast(0))
                        rect = BoardRect(nx, ny, rect.size)
                    }
                    2, 3, 4, 5 -> {
                        val dx = when (mode) { 2, 4 -> anchorX - x; else -> x - anchorX }
                        val dy = when (mode) { 2, 3 -> anchorY - y; else -> y - anchorY }
                        val rawSize = maxOf(dx, dy).coerceIn(minSize, maxSide)
                        val nx = when (mode) { 2, 4 -> (anchorX - rawSize).roundToInt(); else -> anchorX.roundToInt() }
                        val ny = when (mode) { 2, 3 -> (anchorY - rawSize).roundToInt(); else -> anchorY.roundToInt() }
                        val clampedSize = rawSize.roundToInt()
                            .coerceAtMost(dm.widthPixels)
                            .coerceAtMost(dm.heightPixels)
                        val cx = nx.coerceIn(0, (dm.widthPixels - clampedSize).coerceAtLeast(0))
                        val cy = ny.coerceIn(0, (dm.heightPixels - clampedSize).coerceAtLeast(0))
                        rect = BoardRect(cx, cy, clampedSize)
                    }
                    else -> return true
                }
                invalidate()
                positionToolbar()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mode = 0
                return true
            }
        }
        return true
    }
}
