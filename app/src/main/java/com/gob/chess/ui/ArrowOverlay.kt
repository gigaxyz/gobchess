package com.gob.chess.ui

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Yayın kalitesinde vektör ok katmanı:
 * - Renk geçişli (LinearGradient), çentikli uçlu, ek yeri olmayan tek parça oklar
 * - Yuvarlatılmış L-dirsekli at okları
 * - Çift katmanlı yumuşak gölge + ince koyu kontur
 * - Kaynak/hedef karelerde taşı kapatmayan L-köşe parantezleri
 */
class ArrowOverlay(ctx: Context) : View(ctx) {

    data class Arrow(
        val fromX: Float, val fromY: Float,
        val toX: Float, val toY: Float,
        val sqSize: Float,
        val color: Int = 0xFF22C55E.toInt(),
        val endColor: Int = 0xFF16A34A.toInt(),
        val alpha: Int = 225,
        val isKnight: Boolean = false,
        val rank: Int = 0
    )

    private val arrows = ArrayList<Arrow>(4)
    private val dp = ctx.resources.displayMetrics.density
    private val origin = IntArray(2)
    private val workPath = Path()
    private val sqRect = RectF()

    private var lastPrimaryKey: String? = null
    private var animStart = 0L
    private var animProgress = 1f
    private val animDurationMs = 150f

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val casingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sqFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sqStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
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

    fun setArrows(list: List<Arrow>) {
        val newKey = list.firstOrNull()?.let {
            "${it.fromX.roundToInt()},${it.fromY.roundToInt()}->${it.toX.roundToInt()},${it.toY.roundToInt()},${it.color}"
        }
        val animate = newKey != null && newKey != lastPrimaryKey
        lastPrimaryKey = newKey
        arrows.clear()
        arrows.addAll(list)
        if (animate) {
            removeCallbacks(tick)
            animStart = SystemClock.uptimeMillis()
            animProgress = 0.22f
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
        if (arrows.isEmpty()) return
        getLocationOnScreen(origin)
        c.translate(-origin[0].toFloat(), -origin[1].toFloat())

        val fade = 0.35f + 0.65f * animProgress
        arrows.firstOrNull()?.let { best -> drawSquareBrackets(c, best, fade) }

        // Ters sırada çiz: en iyi (#1) ok her zaman en üstte kalır
        for (i in arrows.lastIndex downTo 0) {
            val a = arrows[i]
            val p = if (a.rank == 0) animProgress else 1f
            val f = if (a.rank == 0) fade else 1f
            drawArrow(c, a, p, f)
        }
    }

    private fun drawSquareBrackets(c: Canvas, a: Arrow, fade: Float) {
        val half = a.sqSize * 0.45f
        val arm = a.sqSize * 0.20f
        sqStrokePaint.color = a.color
        sqStrokePaint.strokeWidth = (a.sqSize * 0.048f).coerceAtLeast(2.2f * dp)

        // Hedef kareye hafif nefes alan dolgu
        sqRect.set(a.toX - half, a.toY - half, a.toX + half, a.toY + half)
        sqFillPaint.color = a.color
        sqFillPaint.alpha = (36 * fade).toInt()
        c.drawRoundRect(sqRect, a.sqSize * 0.12f, a.sqSize * 0.12f, sqFillPaint)

        // Kaynak kare: ince L-köşe parantezleri (taşı kapatmaz)
        sqStrokePaint.alpha = (135 * fade).toInt()
        drawCorners(c, a.fromX, a.fromY, half, arm * 0.85f)

        // Hedef kare: net L-köşe parantezleri
        sqStrokePaint.alpha = (210 * fade).toInt()
        drawCorners(c, a.toX, a.toY, half, arm)
    }

    private fun drawCorners(c: Canvas, cx: Float, cy: Float, half: Float, arm: Float) {
        val l = cx - half; val r = cx + half
        val t = cy - half; val b = cy + half
        c.drawLine(l, t + arm, l, t, sqStrokePaint); c.drawLine(l, t, l + arm, t, sqStrokePaint)
        c.drawLine(r - arm, t, r, t, sqStrokePaint); c.drawLine(r, t, r, t + arm, sqStrokePaint)
        c.drawLine(l, b - arm, l, b, sqStrokePaint); c.drawLine(l, b, l + arm, b, sqStrokePaint)
        c.drawLine(r - arm, b, r, b, sqStrokePaint); c.drawLine(r, b, r, b - arm, sqStrokePaint)
    }

    private fun drawArrow(c: Canvas, a: Arrow, progress: Float, fade: Float) {
        val built = if (a.isKnight) buildKnightPath(a, progress) else buildStraightPath(a, progress)
        if (!built) return

        val effectiveAlpha = (a.alpha * fade).toInt().coerceIn(0, 255)
        val primary = a.rank == 0

        // Çift katmanlı yumuşak temas gölgesi (BlurMaskFilter kullanmadan hızlı ve keskin)
        shadowPaint.color = Color.BLACK
        c.save()
        c.translate(0f, 2.8f * dp)
        shadowPaint.alpha = (effectiveAlpha * (if (primary) 0.22f else 0.14f)).toInt()
        c.drawPath(workPath, shadowPaint)
        c.restore()

        c.save()
        c.translate(0f, 1.3f * dp)
        shadowPaint.alpha = (effectiveAlpha * (if (primary) 0.26f else 0.16f)).toInt()
        c.drawPath(workPath, shadowPaint)
        c.restore()

        // Koyu ince dış kontur (açık/yeşil/sarı/ahşap her temada maksimum okunabilirlik)
        casingPaint.strokeWidth = if (primary) 2.2f * dp else 1.5f * dp
        casingPaint.color = 0xFF090E15.toInt()
        casingPaint.alpha = (effectiveAlpha * if (primary) 0.72f else 0.50f).toInt()
        c.drawPath(workPath, casingPaint)

        // Ana gövde (#1 için kuyruktan uca yumuşak renk geçişi)
        if (primary) {
            fillPaint.shader = LinearGradient(
                a.fromX, a.fromY, a.toX, a.toY,
                a.color, a.endColor, Shader.TileMode.CLAMP
            )
            fillPaint.color = Color.WHITE
        } else {
            fillPaint.shader = null
            fillPaint.color = a.color
        }
        fillPaint.alpha = effectiveAlpha
        c.drawPath(workPath, fillPaint)
    }

    private fun buildStraightPath(a: Arrow, progress: Float): Boolean {
        val dx = a.toX - a.fromX
        val dy = a.toY - a.fromY
        val dist = hypot(dx, dy)
        if (dist < 4f) return false

        val ux = dx / dist
        val uy = dy / dist
        val nx = -uy
        val ny = ux
        val sq = a.sqSize

        val primary = a.rank == 0
        val s = sq * if (primary) 0.072f else 0.048f
        val headHalf = sq * if (primary) 0.215f else 0.142f
        val headLen = sq * if (primary) 0.35f else 0.25f

        val tailOff = sq * if (primary) 0.13f else 0.18f
        val tipPull = sq * 0.03f
        val tailX = a.fromX + ux * tailOff
        val tailY = a.fromY + uy * tailOff
        val fullTipX = a.toX - ux * tipPull
        val fullTipY = a.toY - uy * tipPull
        val fullLen = hypot(fullTipX - tailX, fullTipY - tailY)
        if (fullLen < 6f) return false

        val scale = 0.34f + 0.66f * progress
        val curTipX = tailX + (fullTipX - tailX) * scale
        val curTipY = tailY + (fullTipY - tailY) * scale
        val curLen = fullLen * scale
        val effHead = minOf(headLen, curLen * 0.56f)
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
        val dx = a.toX - a.fromX
        val dy = a.toY - a.fromY
        val horizFirst = abs(dx) > abs(dy)
        val cx = if (horizFirst) a.toX else a.fromX
        val cy = if (horizFirst) a.fromY else a.toY

        val l1 = hypot(cx - a.fromX, cy - a.fromY)
        val l2 = hypot(a.toX - cx, a.toY - cy)
        val sq = a.sqSize
        if (l1 < sq * 1.2f || l2 < sq * 0.65f) return buildStraightPath(a, progress)

        val u1x = (cx - a.fromX) / l1; val u1y = (cy - a.fromY) / l1
        val u2x = (a.toX - cx) / l2; val u2y = (a.toY - cy) / l2
        val n1x = -u1y; val n1y = u1x
        val n2x = -u2y; val n2y = u2x
        val cross = u1x * u2y - u1y * u2x

        val primary = a.rank == 0
        val s = sq * if (primary) 0.072f else 0.048f
        val headHalf = sq * if (primary) 0.215f else 0.142f
        val headLen = sq * if (primary) 0.35f else 0.25f
        val tailOff = sq * if (primary) 0.14f else 0.18f

        val rIn = s * 0.65f
        val rOut = s * 2.2f
        val rPlus = if (cross > 0f) rIn else rOut
        val rMinus = if (cross > 0f) rOut else rIn
        val cornerClear = s + maxOf(rIn, rOut)

        val tipFrac = 0.68f + 0.29f * progress
        val curL2 = (l2 * tipFrac)
            .coerceAtLeast(cornerClear + headLen + sq * 0.04f)
            .coerceAtMost(l2 - sq * 0.03f)
        val effHead = headLen.coerceAtMost((curL2 - cornerClear - sq * 0.02f).coerceAtLeast(sq * 0.16f))
        val baseL2 = curL2 - effHead
        val notch = effHead * 0.20f

        val tailX = a.fromX + u1x * tailOff
        val tailY = a.fromY + u1y * tailOff
        val tailBackX = tailX - u1x * (s * 1.15f)
        val tailBackY = tailY - u1y * (s * 1.15f)

        val tipX = cx + u2x * curL2
        val tipY = cy + u2y * curL2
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
