package com.gob.chess.ui

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.gob.chess.vision.BoardRect
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

class CalibrationOverlay(
    context: Context,
    initial: BoardRect,
    private val onConfirm: (BoardRect) -> Unit,
    private val onCancel: () -> Unit,
    private val onAuto: () -> Unit
) : FrameLayout(context) {

    private var rect = initial
    private var mode = 0 // 0=yok, 1=taşı, 2=sol-üst, 3=sağ-üst, 4=sol-alt, 5=sağ-alt
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragOriginRect = initial
    private var anchorX = 0f
    private var anchorY = 0f
    private var activeCornerX = 0f
    private var activeCornerY = 0f

    private val dp = resources.displayMetrics.density
    private val panel: LinearLayout

    private val dim = Paint().apply { color = 0x80000000.toInt() }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF4ADE80.toInt(); style = Paint.Style.STROKE; strokeWidth = 2.6f * dp
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE
        strokeWidth = 4.6f * dp; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val gridPaint = Paint().apply { color = 0x804ADE80.toInt(); strokeWidth = 1.1f * dp }
    private val loupeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE60D1117.toInt() }
    private val loupeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF4ADE80.toInt(); style = Paint.Style.STROKE; strokeWidth = 2f * dp
    }
    private val crossPaint = Paint().apply { color = 0xCCFFFFFF.toInt(); strokeWidth = 1.2f * dp }

    init {
        setWillNotDraw(false)
        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                setColor(0xEE161B22.toInt())
                cornerRadius = 18 * dp
                setStroke((1 * dp).toInt(), 0x55FFFFFF)
            }
            setPadding((10 * dp).toInt(), (8 * dp).toInt(), (10 * dp).toInt(), (8 * dp).toInt())
        }
        panel.addView(TextView(context).apply {
            text = "Tahtayı tam oturt (büyüteçli köşeler)"
            textSize = 11.5f; setTextColor(0xFF9CA3AF.toInt())
            setPadding(0, 0, 0, (4 * dp).toInt())
        })
        val nudgeRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun microBtn(label: String, action: () -> Unit) = Button(context).apply {
            text = label; textSize = 12f; setTextColor(Color.WHITE)
            setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
            minWidth = 0; minimumWidth = 0
            background = GradientDrawable().apply { setColor(0xFF21262D.toInt()); cornerRadius = 10 * dp }
            setOnClickListener { action() }
        }
        val np = { LinearLayout.LayoutParams(-2, (32 * dp).toInt()).apply { leftMargin = (3 * dp).toInt(); rightMargin = (3 * dp).toInt() } }
        nudgeRow.addView(microBtn("←") { nudge(-1, 0) }, np())
        nudgeRow.addView(microBtn("→") { nudge(1, 0) }, np())
        nudgeRow.addView(microBtn("↑") { nudge(0, -1) }, np())
        nudgeRow.addView(microBtn("↓") { nudge(0, 1) }, np())
        nudgeRow.addView(microBtn("−") { nudge(0, 0, -4) }, np())
        nudgeRow.addView(microBtn("+") { nudge(0, 0, 4) }, np())
        panel.addView(nudgeRow)

        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        fun btn(label: String, color: Int, action: () -> Unit) = Button(context).apply {
            text = label; textSize = 12.5f; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { setColor(color); cornerRadius = 12 * dp }
            setOnClickListener { action() }
        }
        val lp = { LinearLayout.LayoutParams(-2, (38 * dp).toInt()).apply {
            leftMargin = (4 * dp).toInt(); rightMargin = (4 * dp).toInt(); topMargin = (6 * dp).toInt()
        } }
        row.addView(btn("İptal", 0xFF30363D.toInt(), onCancel), lp())
        row.addView(btn("Otomatik", 0xFF1F6FEB.toInt(), onAuto), lp())
        row.addView(btn("Onayla", 0xFF238636.toInt()) { onConfirm(rect) }, lp())
        panel.addView(row)
        addView(panel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        post { positionPanel() }
    }

    fun setBoardRect(r: BoardRect) {
        rect = r
        invalidate()
        positionPanel()
    }

    private fun screenBounds(): Pair<Int, Int> {
        val w = if (width > 0) width else resources.displayMetrics.widthPixels
        val h = if (height > 0) height else resources.displayMetrics.heightPixels
        return w to h
    }

    private fun nudge(dx: Int, dy: Int, dSize: Int = 0) {
        val (sw, sh) = screenBounds()
        val aspect = if (rect.fHeight > 1f) (rect.fWidth / rect.fHeight).coerceIn(0.90f, 1.11f) else 1f
        val maxH = min(sh.toFloat(), sw.toFloat() / aspect).coerceAtLeast(180f)
        val newH = (rect.fHeight + dSize).coerceIn(180f, maxH)
        val newW = (newH * aspect).coerceIn(180f, sw.toFloat())
        val nfx = (rect.fx + dx).coerceIn(0f, (sw - newW).coerceAtLeast(0f))
        val nfy = (rect.fy + dy).coerceIn(0f, (sh - newH).coerceAtLeast(0f))
        val newSize = ((newW + newH) * 0.5f).roundToInt()
        rect = rect.copy(
            x = nfx.roundToInt(), y = nfy.roundToInt(), size = newSize,
            fx = nfx, fy = nfy, fWidth = newW, fHeight = newH
        )
        invalidate()
        positionPanel()
    }

    private fun positionPanel() {
        val ph = if (panel.height > 0) panel.height else (112 * dp).toInt()
        val pw = if (panel.width > 0) panel.width else (312 * dp).toInt()
        val origin = IntArray(2).also { getLocationOnScreen(it) }
        val rTop = rect.fy - origin[1]
        val rBot = rTop + rect.fHeight
        val y = when {
            rBot + ph + 16 * dp < height -> rBot + 12 * dp
            rTop - ph - 16 * dp > 0 -> rTop - ph - 12 * dp
            else -> height - ph - 16 * dp
        }
        panel.x = ((width - pw) / 2f).coerceAtLeast(8 * dp)
        panel.y = y.coerceIn(12 * dp, (height - ph - 12 * dp).coerceAtLeast(12 * dp))
    }

    override fun onDraw(c: Canvas) {
        val origin = IntArray(2).also { getLocationOnScreen(it) }
        c.save()
        c.translate(-origin[0].toFloat(), -origin[1].toFloat())
        val ox = origin[0].toFloat(); val oy = origin[1].toFloat()
        val l = rect.fx
        val t = rect.fy
        val r = rect.right
        val b = rect.bottom

        c.drawRect(ox, oy, ox + width, t, dim)
        c.drawRect(ox, b, ox + width, oy + height, dim)
        c.drawRect(ox, t, l, b, dim)
        c.drawRect(r, t, ox + width, b, dim)

        val stepX = rect.fWidth / 8f
        val stepY = rect.fHeight / 8f
        for (i in 1..7) {
            c.drawLine(l + stepX * i, t, l + stepX * i, b, gridPaint)
            c.drawLine(l, t + stepY * i, r, t + stepY * i, gridPaint)
        }
        c.drawRect(l, t, r, b, borderPaint)

        val arm = (22 * dp).coerceAtMost(min(rect.fWidth, rect.fHeight) * 0.14f)
        // Sol-üst
        c.drawLine(l, t + arm, l, t, cornerPaint); c.drawLine(l, t, l + arm, t, cornerPaint)
        // Sağ-üst
        c.drawLine(r - arm, t, r, t, cornerPaint); c.drawLine(r, t, r, t + arm, cornerPaint)
        // Sol-alt
        c.drawLine(l, b - arm, l, b, cornerPaint); c.drawLine(l, b, l + arm, b, cornerPaint)
        // Sağ-alt
        c.drawLine(r - arm, b, r, b, cornerPaint); c.drawLine(r, b, r, b - arm, cornerPaint)

        // Aktif köşe sürüklenirken parmak üstünde canlı nişangah büyüteci
        if (mode in 2..5) {
            val lr = 36 * dp
            val lx = activeCornerX.coerceIn(ox + lr + 8 * dp, ox + width - lr - 8 * dp)
            val ly = (activeCornerY - 76 * dp).let {
                if (it < oy + lr + 10 * dp) activeCornerY + 76 * dp else it
            }
            c.drawCircle(lx, ly, lr, loupeFill)
            c.drawCircle(lx, ly, lr, loupeStroke)
            c.drawLine(lx - 14 * dp, ly, lx + 14 * dp, ly, crossPaint)
            c.drawLine(lx, ly - 14 * dp, lx, ly + 14 * dp, crossPaint)
        }
        c.restore()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val origin = IntArray(2).also { getLocationOnScreen(it) }
        val x = e.x + origin[0]
        val y = e.y + origin[1]
        val hit = 40 * dp
        val (sw, sh) = screenBounds()
        val minSize = 180f
        val maxSide = min(sw, sh).toFloat().coerceAtLeast(minSize)

        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val l = rect.fx; val t = rect.fy
                val r = rect.right; val b = rect.bottom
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
                    2 -> { anchorX = r; anchorY = b; activeCornerX = l; activeCornerY = t }
                    3 -> { anchorX = l; anchorY = b; activeCornerX = r; activeCornerY = t }
                    4 -> { anchorX = r; anchorY = t; activeCornerX = l; activeCornerY = b }
                    5 -> { anchorX = l; anchorY = t; activeCornerX = r; activeCornerY = b }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                when (mode) {
                    1 -> {
                        val nfx = (dragOriginRect.fx + (x - dragStartX)).coerceIn(0f, (sw - rect.fWidth).coerceAtLeast(0f))
                        val nfy = (dragOriginRect.fy + (y - dragStartY)).coerceIn(0f, (sh - rect.fHeight).coerceAtLeast(0f))
                        rect = rect.copy(
                            x = nfx.roundToInt(), y = nfy.roundToInt(),
                            size = ((rect.fWidth + rect.fHeight) * 0.5f).roundToInt(),
                            fx = nfx, fy = nfy
                        )
                    }
                    2, 3, 4, 5 -> {
                        val availW = when (mode) { 2, 4 -> anchorX; else -> sw - anchorX }
                        val availH = when (mode) { 2, 3 -> anchorY; else -> sh - anchorY }
                        val cornerMax = minOf(maxSide, availW, availH).coerceAtLeast(minSize)
                        val dx = when (mode) { 2, 4 -> anchorX - x; else -> x - anchorX }
                        val dy = when (mode) { 2, 3 -> anchorY - y; else -> y - anchorY }
                        val newSize = maxOf(dx, dy).coerceIn(minSize, cornerMax)
                        val nfx = when (mode) { 2, 4 -> (anchorX - newSize).coerceAtLeast(0f); else -> anchorX.coerceAtMost(sw - newSize) }
                        val nfy = when (mode) { 2, 3 -> (anchorY - newSize).coerceAtLeast(0f); else -> anchorY.coerceAtMost(sh - newSize) }
                        val sInt = newSize.roundToInt()
                        rect = BoardRect(
                            x = nfx.roundToInt(), y = nfy.roundToInt(), size = sInt,
                            fx = nfx, fy = nfy, fWidth = newSize, fHeight = newSize
                        )
                        activeCornerX = when (mode) { 2, 4 -> nfx; else -> nfx + newSize }
                        activeCornerY = when (mode) { 2, 3 -> nfy; else -> nfy + newSize }
                    }
                    else -> return true
                }
                invalidate()
                positionPanel()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mode = 0
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(e)
    }
}
