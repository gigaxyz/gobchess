package com.gob.chess.ui

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

class ArrowOverlay(ctx: Context) : View(ctx) {

    data class Arrow(
        val fromX: Float, val fromY: Float,
        val toX: Float, val toY: Float,
        val sqSize: Float,
        val color: Int = 0xFF22C55E.toInt(),
        val endColor: Int = 0xFF16A34A.toInt(),
        val alpha: Int = 225,
        val isKnight: Boolean = false,
        val rank: Int = 0, // 0=#1, 1..3=MultiPV, 97=rok kalesi, 98=tehdit, 99=beklenen cevap
        val badge: String? = null,
        val dashed: Boolean = false,
        val laneOffset: Float = 0f,
        val isCapture: Boolean = false,
        val promotionLabel: String? = null,
        val moveKey: String? = null
    )

    private val arrows = ArrayList<Arrow>(8)
    private val dp = ctx.resources.displayMetrics.density
    private val origin = IntArray(2)
    private val workPath = Path()
    private val sqRect = RectF()
    private val badgeRect = RectF()

    private var lightThemeBoard = true
    private var captureReticleEnabled = true
    private var hasBoardBounds = false
    private var boardLeft = 0f
    private var boardTop = 0f
    private var boardRight = 0f
    private var boardBottom = 0f

    private var lastPrimaryKey: String? = null
    private var animStart = 0L
    private var animProgress = 1f
    private val animDurationMs = 140f

    // Önbellekli LinearGradient (onDraw içinde sıfır tahsis)
    private var cachedGrad: LinearGradient? = null
    private var gradFx = Float.NaN
    private var gradFy = Float.NaN
    private var gradTx = Float.NaN
    private var gradTy = Float.NaN
    private var gradC1 = 0
    private var gradC2 = 0

    // Son ok uç konumu (terfi rozeti için)
    private var lastTipX = 0f
    private var lastTipY = 0f

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val casingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        pathEffect = DashPathEffect(floatArrayOf(8f * dp, 5.5f * dp), 0f)
    }
    private val sqFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sqStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * dp
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textSize = 9.5f * dp
        textAlign = Paint.Align.CENTER
    }
    private val promoTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF07110A.toInt()
        typeface = Typeface.DEFAULT_BOLD
        textSize = 10.5f * dp
        textAlign = Paint.Align.CENTER
    }

    private val tick = object : Runnable {
        override fun run() {
            val t = ((SystemClock.uptimeMillis() - animStart) / animDurationMs).coerceIn(0f, 1f)
            val inv = 1f - t
            animProgress = 1f - inv * inv * inv
            invalidate()
            if (t < 1f) postOnAnimation(this)
        }
    }

    fun setBoardTheme(isLightTheme: Boolean) {
        if (lightThemeBoard != isLightTheme) {
            lightThemeBoard = isLightTheme
            invalidate()
        }
    }

    fun setCaptureReticleEnabled(enabled: Boolean) {
        if (captureReticleEnabled != enabled) {
            captureReticleEnabled = enabled
            invalidate()
        }
    }

    fun setBoardBounds(left: Float, top: Float, right: Float, bottom: Float) {
        hasBoardBounds = right > left && bottom > top
        boardLeft = left; boardTop = top; boardRight = right; boardBottom = bottom
    }

    fun setArrows(list: List<Arrow>) {
        var primary: Arrow? = null
        for (i in list.indices) {
            if (list[i].rank == 0) { primary = list[i]; break }
        }
        val newKey = primary?.let {
            it.moveKey ?: "${(it.fromX / 8f).roundToInt()},${(it.fromY / 8f).roundToInt()}->${(it.toX / 8f).roundToInt()},${(it.toY / 8f).roundToInt()},${it.color}"
        }
        val animate = newKey != null && newKey != lastPrimaryKey
        lastPrimaryKey = newKey
        arrows.clear()
        arrows.addAll(list)
        if (animate) {
            removeCallbacks(tick)
            animStart = SystemClock.uptimeMillis()
            animProgress = 0.25f
            postOnAnimation(tick)
        } else {
            animProgress = 1f
            invalidate()
        }
    }

    fun clear() {
        removeCallbacks(tick)
        lastPrimaryKey = null
        arrows.clear()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val count = arrows.size
        if (count == 0) return
        getLocationOnScreen(origin)
        c.translate(-origin[0].toFloat(), -origin[1].toFloat())

        val fade = 0.35f + 0.65f * animProgress
        var best: Arrow? = null
        for (i in 0 until count) {
            if (arrows[i].rank == 0) { best = arrows[i]; break }
        }
        if (best != null) drawSquareHighlights(c, best, fade)

        // Çizim sırası (tahsis yok): beklenen cevap (99) → tehdit (98) → rok kalesi (97) → MultiPV (3..1) → #1 (0) → rozetler
        for (i in 0 until count) if (arrows[i].rank == 99) drawDashedArrow(c, arrows[i], fade)
        for (i in 0 until count) if (arrows[i].rank == 98) drawDashedArrow(c, arrows[i], 1f)
        for (i in 0 until count) if (arrows[i].rank == 97) drawArrow(c, arrows[i], fade, fade)
        for (r in 3 downTo 1) {
            for (i in 0 until count) {
                val a = arrows[i]
                if (a.rank == r) drawArrow(c, a, 1f, 1f)
            }
        }
        if (best != null) {
            drawArrow(c, best, animProgress, fade)
            if (!best.promotionLabel.isNullOrEmpty() && animProgress > 0.6f) {
                drawPromotionPill(c, lastTipX, lastTipY, best)
            }
        }
        for (i in 0 until count) {
            val a = arrows[i]
            if (a.rank in 1..3 && !a.badge.isNullOrEmpty()) drawBadge(c, a)
        }
    }

    private fun drawSquareHighlights(c: Canvas, a: Arrow, fade: Float) {
        val half = a.sqSize * 0.45f
        val arm = a.sqSize * 0.21f
        sqStrokePaint.color = a.color
        sqStrokePaint.strokeWidth = (a.sqSize * 0.048f).coerceAtLeast(2.2f * dp)

        sqRect.set(a.toX - half, a.toY - half, a.toX + half, a.toY + half)
        sqFillPaint.color = a.color
        sqFillPaint.alpha = (34 * fade).toInt()
        c.drawRoundRect(sqRect, a.sqSize * 0.12f, a.sqSize * 0.12f, sqFillPaint)

        sqStrokePaint.alpha = (135 * fade).toInt()
        drawCorners(c, a.fromX, a.fromY, half, arm * 0.85f)

        if (a.isCapture && captureReticleEnabled) {
            sqStrokePaint.color = 0xFFFB7185.toInt()
            sqStrokePaint.alpha = (225 * fade).toInt()
            drawCorners(c, a.toX, a.toY, half, arm)
            sqStrokePaint.strokeWidth = (a.sqSize * 0.036f).coerceAtLeast(1.8f * dp)
            c.drawCircle(a.toX, a.toY, a.sqSize * 0.40f, sqStrokePaint)
        } else {
            sqStrokePaint.alpha = (210 * fade).toInt()
            drawCorners(c, a.toX, a.toY, half, arm)
        }
    }

    private fun drawCorners(c: Canvas, cx: Float, cy: Float, half: Float, arm: Float) {
        val l = cx - half; val r = cx + half
        val t = cy - half; val b = cy + half
        c.drawLine(l, t + arm, l, t, sqStrokePaint); c.drawLine(l, t, l + arm, t, sqStrokePaint)
        c.drawLine(r - arm, t, r, t, sqStrokePaint); c.drawLine(r, t, r, t + arm, sqStrokePaint)
        c.drawLine(l, b - arm, l, b, sqStrokePaint); c.drawLine(l, b, l + arm, b, sqStrokePaint)
        c.drawLine(r - arm, b, r, b, sqStrokePaint); c.drawLine(r, b, r, b - arm, sqStrokePaint)
    }

    private fun drawDashedArrow(c: Canvas, a: Arrow, fade: Float) {
        val dx = a.toX - a.fromX
        val dy = a.toY - a.fromY
        val dist = hypot(dx, dy)
        if (dist < 10f) return
        val sq = a.sqSize
        val headLen = sq * 0.22f
        val headHalf = sq * 0.12f
        val effAlpha = (a.alpha * fade).toInt().coerceIn(0, 255)

        dashPaint.strokeWidth = (sq * 0.055f).coerceIn(2.6f * dp, 5.2f * dp)
        dashPaint.color = a.color
        dashPaint.alpha = effAlpha

        val hux: Float
        val huy: Float
        workPath.reset()
        if (a.isKnight) {
            val horizFirst = abs(dx) > abs(dy)
            val cx = if (horizFirst) a.toX else a.fromX
            val cy = if (horizFirst) a.fromY else a.toY
            val l1 = hypot(cx - a.fromX, cy - a.fromY)
            val l2 = hypot(a.toX - cx, a.toY - cy)
            if (l1 < 8f || l2 < 8f) return
            val u1x = (cx - a.fromX) / l1; val u1y = (cy - a.fromY) / l1
            hux = (a.toX - cx) / l2; huy = (a.toY - cy) / l2
            val startX = a.fromX + u1x * (sq * 0.18f)
            val startY = a.fromY + u1y * (sq * 0.18f)
            val tipX = a.toX - hux * (sq * 0.08f)
            val tipY = a.toY - huy * (sq * 0.08f)
            val endLineX = tipX - hux * (headLen * 0.65f)
            val endLineY = tipY - huy * (headLen * 0.65f)
            val r = min(sq * 0.28f, min(l1 * 0.35f, l2 * 0.35f))
            workPath.moveTo(startX, startY)
            workPath.lineTo(cx - u1x * r, cy - u1y * r)
            workPath.quadTo(cx, cy, cx + hux * r, cy + huy * r)
            workPath.lineTo(endLineX, endLineY)
        } else {
            hux = dx / dist; huy = dy / dist
            val startX = a.fromX + hux * (sq * 0.18f)
            val startY = a.fromY + huy * (sq * 0.18f)
            val tipX = a.toX - hux * (sq * 0.08f)
            val tipY = a.toY - huy * (sq * 0.08f)
            val endLineX = tipX - hux * (headLen * 0.65f)
            val endLineY = tipY - huy * (headLen * 0.65f)
            workPath.moveTo(startX, startY)
            workPath.lineTo(endLineX, endLineY)
        }
        c.drawPath(workPath, dashPaint)

        val hnx = -huy; val hny = hux
        val tipX2 = a.toX - hux * (sq * 0.08f)
        val tipY2 = a.toY - huy * (sq * 0.08f)
        val baseX = tipX2 - hux * headLen
        val baseY = tipY2 - huy * headLen
        workPath.reset()
        workPath.moveTo(tipX2, tipY2)
        workPath.lineTo(baseX + hnx * headHalf, baseY + hny * headHalf)
        workPath.lineTo(baseX - hnx * headHalf, baseY - hny * headHalf)
        workPath.close()
        fillPaint.shader = null
        fillPaint.color = a.color
        fillPaint.alpha = effAlpha
        c.drawPath(workPath, fillPaint)
    }

    private fun drawBadge(c: Canvas, a: Arrow) {
        val text = a.badge ?: return
        var mx: Float
        var my: Float
        if (a.isKnight) {
            val dx = a.toX - a.fromX
            val dy = a.toY - a.fromY
            val horizFirst = abs(dx) > abs(dy)
            val cx = if (horizFirst) a.toX else a.fromX
            val cy = if (horizFirst) a.fromY else a.toY
            val l1 = hypot(cx - a.fromX, cy - a.fromY).coerceAtLeast(1f)
            val u1x = (cx - a.fromX) / l1
            val u1y = (cy - a.fromY) / l1
            val n1x = -u1y; val n1y = u1x
            mx = a.fromX + (cx - a.fromX) * 0.56f + n1x * (a.laneOffset * 1.15f)
            my = a.fromY + (cy - a.fromY) * 0.56f + n1y * (a.laneOffset * 1.15f)
        } else {
            val dx = a.toX - a.fromX
            val dy = a.toY - a.fromY
            val dist = hypot(dx, dy).coerceAtLeast(1f)
            val ux = dx / dist; val uy = dy / dist
            val nx = -uy; val ny = ux
            mx = a.fromX + ux * (dist * 0.60f) + nx * (a.laneOffset * 1.15f)
            my = a.fromY + uy * (dist * 0.60f) + ny * (a.laneOffset * 1.15f)
        }
        val tw = badgeTextPaint.measureText(text)
        val pw = tw + 8f * dp
        val ph = 15f * dp
        if (hasBoardBounds) {
            mx = mx.coerceIn(boardLeft + pw * 0.5f + 2f, (boardRight - pw * 0.5f - 2f).coerceAtLeast(boardLeft + pw * 0.5f))
            my = my.coerceIn(boardTop + ph * 0.5f + 2f, (boardBottom - ph * 0.5f - 2f).coerceAtLeast(boardTop + ph * 0.5f))
        }
        badgeRect.set(mx - pw / 2f, my - ph / 2f, mx + pw / 2f, my + ph / 2f)
        badgeBgPaint.color = 0xE60D1218.toInt()
        c.drawRoundRect(badgeRect, 5f * dp, 5f * dp, badgeBgPaint)
        badgeBorderPaint.color = a.color
        badgeBorderPaint.alpha = 210
        c.drawRoundRect(badgeRect, 5f * dp, 5f * dp, badgeBorderPaint)
        val fm = badgeTextPaint.fontMetrics
        c.drawText(text, mx, my - (fm.ascent + fm.descent) / 2f, badgeTextPaint)
    }

    private fun drawPromotionPill(c: Canvas, tipX: Float, tipY: Float, a: Arrow) {
        val text = a.promotionLabel ?: return
        val tw = promoTextPaint.measureText(text)
        val pw = tw + 9f * dp
        val ph = 17f * dp
        var mx = tipX + a.sqSize * 0.24f
        var my = tipY - a.sqSize * 0.24f
        if (hasBoardBounds) {
            mx = mx.coerceIn(boardLeft + pw * 0.5f + 2f, (boardRight - pw * 0.5f - 2f).coerceAtLeast(boardLeft + pw * 0.5f))
            my = my.coerceIn(boardTop + ph * 0.5f + 2f, (boardBottom - ph * 0.5f - 2f).coerceAtLeast(boardTop + ph * 0.5f))
        }
        badgeRect.set(mx - pw / 2f, my - ph / 2f, mx + pw / 2f, my + ph / 2f)
        badgeBgPaint.color = 0xFFFDE047.toInt()
        c.drawRoundRect(badgeRect, 6f * dp, 6f * dp, badgeBgPaint)
        badgeBorderPaint.color = 0xFF0A0F18.toInt()
        badgeBorderPaint.alpha = 200
        c.drawRoundRect(badgeRect, 6f * dp, 6f * dp, badgeBorderPaint)
        val fm = promoTextPaint.fontMetrics
        c.drawText(text, mx, my - (fm.ascent + fm.descent) / 2f, promoTextPaint)
    }

    private fun getPrimaryGradient(a: Arrow): LinearGradient {
        val g = cachedGrad
        if (g != null && gradFx == a.fromX && gradFy == a.fromY &&
            gradTx == a.toX && gradTy == a.toY && gradC1 == a.color && gradC2 == a.endColor
        ) return g
        return LinearGradient(a.fromX, a.fromY, a.toX, a.toY, a.color, a.endColor, Shader.TileMode.CLAMP).also {
            cachedGrad = it
            gradFx = a.fromX; gradFy = a.fromY
            gradTx = a.toX; gradTy = a.toY
            gradC1 = a.color; gradC2 = a.endColor
        }
    }

    private fun drawArrow(c: Canvas, a: Arrow, progress: Float, fade: Float) {
        val built = if (a.isKnight) buildKnightPath(a, progress) else buildStraightPath(a, progress)
        if (!built) return

        val effectiveAlpha = (a.alpha * fade).toInt().coerceIn(0, 255)
        val primary = a.rank == 0
        val companion = a.rank == 97

        shadowPaint.color = Color.BLACK
        c.save()
        c.translate(0f, 2.5f * dp)
        shadowPaint.alpha = (effectiveAlpha * (if (primary) 0.22f else 0.13f)).toInt()
        c.drawPath(workPath, shadowPaint)
        c.restore()

        if (primary) {
            c.save()
            c.translate(0f, 1.1f * dp)
            shadowPaint.alpha = (effectiveAlpha * 0.24f).toInt()
            c.drawPath(workPath, shadowPaint)
            c.restore()
        }

        // Açık/koyu tema uyumlu kontrast kontur (koyu tahtada açık hale)
        casingPaint.strokeWidth = when {
            primary -> if (lightThemeBoard) 2.2f * dp else 2.6f * dp
            companion -> 1.4f * dp
            else -> 1.5f * dp
        }
        casingPaint.color = if (lightThemeBoard) 0xFF090E15.toInt() else 0xFFF1F5F9.toInt()
        casingPaint.alpha = (effectiveAlpha * when {
            primary -> if (lightThemeBoard) 0.72f else 0.56f
            else -> if (lightThemeBoard) 0.48f else 0.34f
        }).toInt()
        c.drawPath(workPath, casingPaint)

        if (primary) {
            fillPaint.shader = getPrimaryGradient(a)
            fillPaint.color = Color.WHITE
        } else {
            fillPaint.shader = null
            fillPaint.color = a.color
        }
        fillPaint.alpha = effectiveAlpha
        c.drawPath(workPath, fillPaint)
    }

    private fun buildStraightPath(a: Arrow, progress: Float): Boolean {
        val rawDx = a.toX - a.fromX
        val rawDy = a.toY - a.fromY
        val rawDist = hypot(rawDx, rawDy)
        if (rawDist < 4f) return false
        val rnx = -rawDy / rawDist
        val rny = rawDx / rawDist

        val fx = a.fromX + rnx * a.laneOffset
        val fy = a.fromY + rny * a.laneOffset
        val tx = a.toX + rnx * (a.laneOffset * 0.35f)
        val ty = a.toY + rny * (a.laneOffset * 0.35f)

        val dx = tx - fx
        val dy = ty - fy
        val dist = hypot(dx, dy)
        if (dist < 4f) return false

        val ux = dx / dist; val uy = dy / dist
        val nx = -uy; val ny = ux
        val sq = a.sqSize

        val primary = a.rank == 0
        val companion = a.rank == 97
        val s = sq * when {
            primary -> 0.072f
            companion -> 0.040f
            else -> 0.046f
        }
        val headHalf = sq * when {
            primary -> 0.215f
            companion -> 0.118f
            else -> 0.136f
        }
        val headLen = sq * when {
            primary -> 0.35f
            companion -> 0.21f
            else -> 0.24f
        }

        val tailOff = sq * if (primary) 0.13f else 0.19f
        val tipPull = sq * 0.03f
        val tailX = fx + ux * tailOff
        val tailY = fy + uy * tailOff
        val fullTipX = tx - ux * tipPull
        val fullTipY = ty - uy * tipPull
        val fullLen = hypot(fullTipX - tailX, fullTipY - tailY)
        if (fullLen < 6f) return false

        val scale = 0.36f + 0.64f * progress
        val curTipX = tailX + (fullTipX - tailX) * scale
        val curTipY = tailY + (fullTipY - tailY) * scale
        lastTipX = curTipX; lastTipY = curTipY
        val curLen = fullLen * scale
        val effHead = min(headLen, curLen * 0.56f)
        val baseX = curTipX - ux * effHead
        val baseY = curTipY - uy * effHead
        val notch = effHead * 0.20f
        val neckX = baseX + ux * notch
        val neckY = baseY + uy * notch
        val tailBackX = tailX - ux * (s * 1.15f)
        val tailBackY = tailY - uy * (s * 1.15f)

        workPath.reset()
        workPath.moveTo(tailX + nx * s, tailY + ny * s)
        workPath.lineTo(neckX + nx * s, neckY + ny * s)
        workPath.lineTo(baseX + nx * headHalf, baseY + ny * headHalf)
        workPath.lineTo(curTipX, curTipY)
        workPath.lineTo(baseX - nx * headHalf, baseY - ny * headHalf)
        workPath.lineTo(neckX - nx * s, neckY - ny * s)
        workPath.lineTo(tailX - nx * s, tailY - ny * s)
        workPath.quadTo(tailBackX, tailBackY, tailX + nx * s, tailY + ny * s)
        workPath.close()
        return true
    }

    private fun buildKnightPath(a: Arrow, progress: Float): Boolean {
        val rawDx = a.toX - a.fromX
        val rawDy = a.toY - a.fromY
        val horizFirst = abs(rawDx) > abs(rawDy)
        val rawCx = if (horizFirst) a.toX else a.fromX
        val rawCy = if (horizFirst) a.fromY else a.toY

        val l1Raw = hypot(rawCx - a.fromX, rawCy - a.fromY)
        val l2Raw = hypot(a.toX - rawCx, a.toY - rawCy)
        val sq = a.sqSize
        if (l1Raw < sq * 1.2f || l2Raw < sq * 0.65f) return buildStraightPath(a, progress)

        val u1x = (rawCx - a.fromX) / l1Raw; val u1y = (rawCy - a.fromY) / l1Raw
        val u2x = (a.toX - rawCx) / l2Raw; val u2y = (a.toY - rawCy) / l2Raw
        val n1x = -u1y; val n1y = u1x
        val n2x = -u2y; val n2y = u2x
        val cross = u1x * u2y - u1y * u2x

        // laneOffset'i 90° dikliğini bozmadan iki bacağa da uygula
        val maxLane = sq * 0.16f
        val lane = a.laneOffset.coerceIn(-maxLane, maxLane)
        val fx = a.fromX + n1x * lane
        val fy = a.fromY + n1y * lane
        val cx = rawCx + n1x * lane + n2x * (lane * 0.45f)
        val cy = rawCy + n1y * lane + n2y * (lane * 0.45f)
        val tx = a.toX + n2x * (lane * 0.45f)
        val ty = a.toY + n2y * (lane * 0.45f)

        val l1 = (cx - fx) * u1x + (cy - fy) * u1y
        val l2 = (tx - cx) * u2x + (ty - cy) * u2y
        if (l1 < sq * 0.9f || l2 < sq * 0.52f) return buildStraightPath(a, progress)

        val primary = a.rank == 0
        val s = sq * if (primary) 0.072f else 0.046f
        val headHalf = sq * if (primary) 0.215f else 0.136f
        val headLen = sq * if (primary) 0.35f else 0.24f
        val tailOff = sq * if (primary) 0.14f else 0.19f

        // Eşmerkezli yay yarıçapları (iç/dış kenar kalınlığı her noktada sabit = 2*s)
        val avail = min(l1 - tailOff - s, l2 - headLen - sq * 0.04f).coerceAtLeast(s * 0.4f)
        val rIn = min(s * 0.90f, avail * 0.65f).coerceAtLeast(s * 0.25f)
        val rOut = rIn + s * 2f
        val rPlus = if (cross > 0f) rIn else rOut
        val rMinus = if (cross > 0f) rOut else rIn
        val cornerClear = s + rIn

        val tipFrac = 0.70f + 0.27f * progress
        val curL2 = (l2 * tipFrac)
            .coerceAtLeast(cornerClear + headLen + sq * 0.04f)
            .coerceAtMost(l2 - sq * 0.03f)
        val effHead = headLen.coerceAtMost((curL2 - cornerClear - sq * 0.02f).coerceAtLeast(sq * 0.15f))
        val baseL2 = curL2 - effHead
        val notch = effHead * 0.20f

        val tailX = fx + u1x * tailOff
        val tailY = fy + u1y * tailOff
        val tailBackX = tailX - u1x * (s * 1.15f)
        val tailBackY = tailY - u1y * (s * 1.15f)

        val tipX = cx + u2x * curL2
        val tipY = cy + u2y * curL2
        lastTipX = tipX; lastTipY = tipY
        val baseX = cx + u2x * baseL2
        val baseY = cy + u2y * baseL2
        val neckX = baseX + u2x * notch
        val neckY = baseY + u2y * notch

        val cpx = cx + (n1x + n2x) * s
        val cpy = cy + (n1y + n2y) * s
        val cmx = cx - (n1x + n2x) * s
        val cmy = cy - (n1y + n2y) * s

        workPath.reset()
        workPath.moveTo(tailX + n1x * s, tailY + n1y * s)
        workPath.lineTo(cpx - u1x * rPlus, cpy - u1y * rPlus)
        workPath.quadTo(cpx, cpy, cpx + u2x * rPlus, cpy + u2y * rPlus)
        workPath.lineTo(neckX + n2x * s, neckY + n2y * s)
        workPath.lineTo(baseX + n2x * headHalf, baseY + n2y * headHalf)
        workPath.lineTo(tipX, tipY)
        workPath.lineTo(baseX - n2x * headHalf, baseY - n2y * headHalf)
        workPath.lineTo(neckX - n2x * s, neckY - n2y * s)
        workPath.lineTo(cmx + u2x * rMinus, cmy + u2y * rMinus)
        workPath.quadTo(cmx, cmy, cmx - u1x * rMinus, cmy - u1y * rMinus)
        workPath.lineTo(tailX - n1x * s, tailY - n1y * s)
        workPath.quadTo(tailBackX, tailBackY, tailX + n1x * s, tailY + n1y * s)
        workPath.close()
        return true
    }
}
