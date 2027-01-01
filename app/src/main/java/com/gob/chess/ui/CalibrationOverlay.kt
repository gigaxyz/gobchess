package com.gob.chess.ui

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.gob.chess.vision.BoardRect
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

class CalibrationOverlay(
    ctx: Context,
    initial: BoardRect,
    private val calBitmap: Bitmap? = null,
    private val bitmapOriginX: Int = 0,
    private val bitmapOriginY: Int = 0,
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
    private var activeCornerX = 0f
    private var activeCornerY = 0f
    private var fineStep = 1
    private var showNudge = false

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

    // 2.5× köşe büyüteci (loupe) ön-tahsisli nesneleri
    private val loupeClipPath = Path()
    private val loupeSrc = Rect()
    private val loupeDst = RectF()
    private val loupeBmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val loupeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * dp
        color = 0xFF4ADE80.toInt()
    }
    private val loupeCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * dp
        color = 0xEE4ADE80.toInt()
    }
    private val loupeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF0B1218.toInt()
        style = Paint.Style.FILL
    }

    private val panel: LinearLayout
    private lateinit var nudgeRow: LinearLayout
    private lateinit var stepBtn: TextView

    init {
        setWillNotDraw(false)
        panel = buildPanel(ctx)
        addView(
            panel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
        )
        post { positionPanel() }
    }

    fun setBoardRect(r: BoardRect) {
        rect = BoardRect(
            x = r.x, y = r.y, size = r.size,
            fx = r.x.toFloat(), fy = r.y.toFloat(),
            fWidth = r.size.toFloat(), fHeight = r.size.toFloat(),
            rmsePx = r.rmsePx, isLightTheme = r.isLightTheme
        )
        invalidate()
        positionPanel()
    }

    private fun screenBounds(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val w = if (width > 0) width else dm.widthPixels
        val h = if (height > 0) height else dm.heightPixels
        return w.coerceAtLeast(180) to h.coerceAtLeast(180)
    }

    private fun nudge(dx: Int, dy: Int, dSize: Int = 0) {
        val (sw, sh) = screenBounds()
        val maxSide = min(sw, sh).coerceAtLeast(180)
        val newSize = (rect.size + dSize).coerceIn(180, maxSide)
        val nx = (rect.x + dx).coerceIn(0, (sw - newSize).coerceAtLeast(0))
        val ny = (rect.y + dy).coerceIn(0, (sh - newSize).coerceAtLeast(0))
        rect = BoardRect(
            x = nx, y = ny, size = newSize,
            fx = nx.toFloat(), fy = ny.toFloat(),
            fWidth = newSize.toFloat(), fHeight = newSize.toFloat()
        )
        invalidate()
        positionPanel()
    }

    private fun buildPanel(ctx: Context): LinearLayout {
        fun px(v: Int) = (v * dp).toInt()
        fun pill(text: String, bg: Int, fg: Int, bold: Boolean = false, click: () -> Unit) = TextView(ctx).apply {
            this.text = text
            textSize = 12.5f
            setTextColor(fg)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(px(10), px(7), px(10), px(7))
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = 9f * dp
            }
            setOnClickListener { click() }
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(px(8), px(7), px(8), px(7))
            background = GradientDrawable().apply {
                setColor(0xF00D1218.toInt())
                cornerRadius = 14f * dp
                setStroke(px(1).coerceAtLeast(1), 0xFF2B3543.toInt())
            }
        }

        val gap = px(5)
        val topBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(pill("Oto", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) { onAutoSnap(rect) })
            addView(
                pill("İnce", 0xFF1E293B.toInt(), 0xFF93C5FD.toInt()) {
                    showNudge = !showNudge
                    nudgeRow.visibility = if (showNudge) View.VISIBLE else View.GONE
                    post { positionPanel() }
                },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap }
            )
            addView(
                pill("Sıfırla", 0xFF1E293B.toInt(), 0xFF94A3B8.toInt()) { onResetAuto() },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap }
            )
            addView(
                pill("✕", 0xFF3F1D21.toInt(), 0xFFFCA5A5.toInt()) { onCancel() },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap }
            )
            addView(
                pill("✓", 0xFF16A34A.toInt(), Color.WHITE, bold = true) { onConfirm(rect) },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap }
            )
        }

        stepBtn = pill("${fineStep}px", 0xFF0F2942.toInt(), 0xFF7DD3FC.toInt(), bold = true) {
            fineStep = if (fineStep == 1) 4 else 1
            stepBtn.text = "${fineStep}px"
        }

        nudgeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            addView(pill("←", 0xFF1E293B.toInt(), Color.WHITE) { nudge(-fineStep, 0) })
            addView(pill("↑", 0xFF1E293B.toInt(), Color.WHITE) { nudge(0, -fineStep) },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap })
            addView(pill("↓", 0xFF1E293B.toInt(), Color.WHITE) { nudge(0, fineStep) },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap })
            addView(pill("→", 0xFF1E293B.toInt(), Color.WHITE) { nudge(fineStep, 0) },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap })
            addView(pill("−", 0xFF1E293B.toInt(), 0xFFFCA5A5.toInt()) { nudge(0, 0, -fineStep * 2) },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap })
            addView(pill("+", 0xFF1E293B.toInt(), 0xFF86EFAC.toInt()) { nudge(0, 0, fineStep * 2) },
                LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap })
            addView(stepBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = gap })
        }

        container.addView(topBar)
        container.addView(nudgeRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(6) })
        return container
    }

    private fun positionPanel() {
        val barH = if (panel.height > 0) panel.height else (54 * dp).toInt()
        val margin = (12 * dp).toInt()
        val topSafe = (36 * dp).toInt()
        val rTop = rect.y - origin[1]
        val rBot = rTop + rect.size
        val h = if (height > 0) height else resources.displayMetrics.heightPixels
        val y = when {
            rTop - barH - margin >= topSafe -> rTop - barH - margin
            rBot + barH + margin <= h - margin -> rBot + margin
            else -> topSafe
        }
        panel.translationY = y.toFloat()
    }

    override fun onDraw(c: Canvas) {
        getLocationOnScreen(origin)
        c.save()
        c.translate(-origin[0].toFloat(), -origin[1].toFloat())

        val (vw, vh) = screenBounds()
        val sw = vw + origin[0] + 100f
        val sh = vh + origin[1] + 100f
        val l = rect.x.toFloat()
        val t = rect.y.toFloat()
        val r = l + rect.size
        val b = t + rect.size

        // Şeffaf pencere dışını karart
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
        c.drawCircle(l, t, dr, handleBgPaint); c.drawCircle(l, t, ir, handleDotPaint)
        c.drawCircle(r, t, dr, handleBgPaint); c.drawCircle(r, t, ir, handleDotPaint)
        c.drawCircle(l, b, dr, handleBgPaint); c.drawCircle(l, b, ir, handleDotPaint)
        c.drawCircle(r, b, dr, handleBgPaint); c.drawCircle(r, b, ir, handleDotPaint)

        // Köşe sürüklenirken 2.5× büyüteç merceği göster
        if (mode in 2..5 && calBitmap != null && !calBitmap.isRecycled) {
            drawLoupe(c, activeCornerX, activeCornerY, calBitmap, vw, vh)
        }
        c.restore()
    }

    private fun drawLoupe(c: Canvas, cx: Float, cy: Float, bmp: Bitmap, vw: Int, vh: Int) {
        val radius = 52f * dp
        val zoom = 2.5f
        val srcHalf = (radius / zoom).roundToInt().coerceAtLeast(12)
        val bx = (cx - bitmapOriginX).roundToInt()
        val by = (cy - bitmapOriginY).roundToInt()

        val lx = (origin[0] + vw * 0.5f).let { mid ->
            if (cx < mid) (cx + radius + 28f * dp).coerceAtMost(origin[0] + vw - radius - 8f * dp)
            else (cx - radius - 28f * dp).coerceAtLeast(origin[0] + radius + 8f * dp)
        }
        val ly = (cy - radius - 48f * dp).let { above ->
            if (above - radius >= origin[1] + 24f * dp) above
            else (cy + radius + 48f * dp).coerceAtMost(origin[1] + vh - radius - 16f * dp)
        }

        val sl = (bx - srcHalf).coerceIn(0, (bmp.width - 1).coerceAtLeast(0))
        val st = (by - srcHalf).coerceIn(0, (bmp.height - 1).coerceAtLeast(0))
        val sr = (bx + srcHalf).coerceIn(sl + 1, bmp.width)
        val sb = (by + srcHalf).coerceIn(st + 1, bmp.height)

        loupeSrc.set(sl, st, sr, sb)
        loupeDst.set(lx - radius, ly - radius, lx + radius, ly + radius)

        c.drawCircle(lx, ly, radius + 2f * dp, loupeBgPaint)
        c.save()
        loupeClipPath.reset()
        loupeClipPath.addCircle(lx, ly, radius, Path.Direction.CW)
        c.clipPath(loupeClipPath)
        c.drawBitmap(bmp, loupeSrc, loupeDst, loupeBmpPaint)
        // Kılavuz artı işareti
        c.drawLine(lx - radius * 0.45f, ly, lx + radius * 0.45f, ly, loupeCrossPaint)
        c.drawLine(lx, ly - radius * 0.45f, lx, ly + radius * 0.45f, loupeCrossPaint)
        c.restore()
        c.drawCircle(lx, ly, radius, loupeRingPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.rawX
        val y = e.rawY
        val (sw, sh) = screenBounds()
        val minSize = 180f
        // Yatay ve dikey ekranda daima tahtayı görünür sınırlar içinde tut
        val maxSide = min(sw, sh).coerceAtLeast(180).toFloat()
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
                        val nx = (dragOriginRect.x + (x - dragStartX)).roundToInt()
                            .coerceIn(0, (sw - rect.size).coerceAtLeast(0))
                        val ny = (dragOriginRect.y + (y - dragStartY)).roundToInt()
                            .coerceIn(0, (sh - rect.size).coerceAtLeast(0))
                        rect = BoardRect(
                            x = nx, y = ny, size = rect.size,
                            fx = nx.toFloat(), fy = ny.toFloat(),
                            fWidth = rect.size.toFloat(), fHeight = rect.size.toFloat()
                        )
                    }
                    2, 3, 4, 5 -> {
                        val dx = when (mode) { 2, 4 -> anchorX - x; else -> x - anchorX }
                        val dy = when (mode) { 2, 3 -> anchorY - y; else -> y - anchorY }
                        val rawSize = maxOf(dx, dy).coerceIn(minSize, maxSide)
                        val nx = when (mode) { 2, 4 -> (anchorX - rawSize).roundToInt(); else -> anchorX.roundToInt() }
                        val ny = when (mode) { 2, 3 -> (anchorY - rawSize).roundToInt(); else -> anchorY.roundToInt() }
                        val clampedSize = rawSize.roundToInt().coerceIn(180, maxSide.toInt())
                        val cx = nx.coerceIn(0, (sw - clampedSize).coerceAtLeast(0))
                        val cy = ny.coerceIn(0, (sh - clampedSize).coerceAtLeast(0))
                        rect = BoardRect(
                            x = cx, y = cy, size = clampedSize,
                            fx = cx.toFloat(), fy = cy.toFloat(),
                            fWidth = clampedSize.toFloat(), fHeight = clampedSize.toFloat()
                        )
                        activeCornerX = when (mode) { 2, 4 -> cx.toFloat(); else -> (cx + clampedSize).toFloat() }
                        activeCornerY = when (mode) { 2, 3 -> cy.toFloat(); else -> (cy + clampedSize).toFloat() }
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
        return true
    }
}
