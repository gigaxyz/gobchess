package com.gob.chess.ui

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Tek parça vektör ok katmanı: birleşim izi yok, at hamleleri yuvarlatılmış L-dirsekli,
 * koyu dış konturlu, kaynak/hedef kare vurgulu ve yumuşak giriş animasyonlu.
 */
class ArrowOverlay(ctx: Context) : View(ctx) {

    data class Arrow(
        val fromX: Float, val fromY: Float,
        val toX: Float, val toY: Float,
        val sqSize: Float,
        val color: Int = 0xFF22C55E.toInt(),
        val alpha: Int = 215,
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
    private val animDurationMs = 160f

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val casingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.4f * dp
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sqFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sqStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val tick = object : Runnable {
        override fun run() {
            val t = ((SystemClock.uptimeMillis() - animStart) / animDurationMs).coerceIn(0f, 1f)
            val inv = 1f - t
            animProgress = 1f - inv * inv * inv // ease-out cubic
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
            animProgress = 0.08f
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
        // En iyi hamlenin kaynak ve hedef kare vurgusu
        arrows.firstOrNull()?.let { best -> drawSquareHighlights(c, best, fade) }

        // Ters sıra çiz: #1 en iyi ok her zaman üstte kalsın
        for (i in arrows.lastIndex downTo 0) {
            val a = arrows[i]
            val p = if (a.rank == 0) animProgress else 1f
            val f = if (a.rank == 0) fade else 1f
            drawArrow(c, a, p, f)
        }
    }

    private fun drawSquareHighlights(c: Canvas, a: Arrow, fade: Float) {
        val half = a.sqSize * 0.45f
        val rad = a.sqSize * 0.11f
        sqStrokePaint.strokeWidth = (a.sqSize * 0.042f).coerceAtLeast(1.8f * dp)

        // Kaynak kare (ince çerçeve, taşı kapatmaz)
        sqRect.set(a.fromX - half, a.fromY - half, a.fromX + half, a.fromY + half)
        sqStrokePaint.color = a.color
        sqStrokePaint.alpha = (115 * fade).toInt()
        c.drawRoundRect(sqRect, rad, rad, sqStrokePaint)

        // Hedef kare (çok hafif iç dolgu + belirgin çerçeve)
        sqRect.set(a.toX - half, a.toY - half, a.toX + half, a.toY + half)
        sqFillPaint.color = a.color
        sqFillPaint.alpha = (34 * fade).toInt()
        c.drawRoundRect(sqRect, rad, rad, sqFillPaint)
        sqStrokePaint.alpha = (175 * fade).toInt()
        c.drawRoundRect(sqRect, rad, rad, sqStrokePaint)
    }

    private fun drawArrow(c: Canvas, a: Arrow, progress: Float, fade: Float) {
        val built = if (a.isKnight) buildKnightPath(a, progress) else buildStraightPath(a, progress)
        if (!built) return

        val effectiveAlpha = (a.alpha * fade).toInt().coerceIn(0, 255)

        // Hafif alt gölge (BlurMaskFilter yok: GPU'da ultra hızlı ve keskin)
        c.save()
        c.translate(0f, 1.8f * dp)
        shadowPaint.color = Color.BLACK
        shadowPaint.alpha = (effectiveAlpha * 0.28f).toInt()
        c.drawPath(workPath, shadowPaint)
        c.restore()

        // Koyu ince dış kontur (açık/yeşil/sarı tüm temalarda yüksek kontrast)
        casingPaint.strokeWidth = if (a.rank == 0) 2.5f * dp else 1.8f * dp
        casingPaint.color = 0xFF0A0F16.toInt()
        casingPaint.alpha = (effectiveAlpha * 0.65f).toInt()
        c.drawPath(workPath, casingPaint)

        // Tek parça temiz ana gövde
        fillPaint.color = a.color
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
        val s = sq * if (primary) 0.076f else 0.050f
        val headHalf = sq * if (primary) 0.205f else 0.140f
        val headLen = sq * if (primary) 0.34f else 0.24f

        val tailOff = sq * if (primary) 0.11f else 0.17f
        val tipPull = sq * 0.04f
        val tailX = a.fromX + ux * tailOff
        val tailY = a.fromY + uy * tailOff
        val fullTipX = a.toX - ux * tipPull
        val fullTipY = a.toY - uy * tipPull
        val fullLen = hypot(fullTipX - tailX, fullTipY - tailY)
        if (fullLen < 6f) return false

        val scale = 0.28f + 0.72f * progress
        val curTipX = tailX + (fullTipX - tailX) * scale
        val curTipY = tailY + (fullTipY - tailY) * scale
        val curLen = fullLen * scale
        val effHead = minOf(headLen, curLen * 0.56f)
        val baseX = curTipX - ux * effHead
        val baseY = curTipY - uy * effHead
        val tailBackX = tailX - ux * (s * 0.90f)
        val tailBackY = tailY - uy * (s * 0.90f)

        workPath.reset()
        workPath.moveTo(tailX + nx * s, tailY + ny * s)
        workPath.lineTo(baseX + nx * s, baseY + ny * s)
        workPath.lineTo(baseX + nx * headHalf, baseY + ny * headHalf)
        workPath.lineTo(curTipX, curTipY)
        workPath.lineTo(baseX - nx * headHalf, baseY - ny * headHalf)
        workPath.lineTo(baseX - nx * s, baseY - ny * s)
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

        val u1x = (cx - a.fromX) / l1
        val u1y = (cy - a.fromY) / l1
        val u2x = (a.toX - cx) / l2
        val u2y = (a.toY - cy) / l2
        val n1x = -u1y; val n1y = u1x
        val n2x = -u2y; val n2y = u2x
        val cross = u1x * u2y - u1y * u2x

        val primary = a.rank == 0
        val s = sq * if (primary) 0.076f else 0.050f
        val headHalf = sq * if (primary) 0.205f else 0.140f
        val headLen = sq * if (primary) 0.34f else 0.24f
        val tailOff = sq * if (primary) 0.11f else 0.17f

        val rIn = s * 0.65f
        val rOut = s * 2.4f
        val rPlus = if (cross > 0f) rIn else rOut
        val rMinus = if (cross > 0f) rOut else rIn
        val cornerClear = s + maxOf(rIn, rOut)

        val tipFrac = 0.72f + 0.24f * progress
        val curL2 = (l2 * tipFrac).coerceAtLeast(cornerClear + headLen + sq * 0.04f)
            .coerceAtMost(l2 - sq * 0.04f)
        val effHead = headLen.coerceAtMost((curL2 - cornerClear - sq * 0.02f).coerceAtLeast(sq * 0.16f))
        val baseL2 = curL2 - effHead

        val tailX = a.fromX + u1x * tailOff
        val tailY = a.fromY + u1y * tailOff
        val tailBackX = tailX - u1x * (s * 0.90f)
        val tailBackY = tailY - u1y * (s * 0.90f)

        val tipX = cx + u2x * curL2
        val tipY = cy + u2y * curL2
        val baseX = cx + u2x * baseL2
        val baseY = cy + u2y * baseL2

        val cpx = cx + (n1x + n2x) * s
        val cpy = cy + (n1y + n2y) * s
        val cmx = cx - (n1x + n2x) * s
        val cmy = cy - (n1y + n2y) * s

        workPath.reset()
        workPath.moveTo(tailX + n1x * s, tailY + n1y * s)
        workPath.lineTo(cpx - u1x * rPlus, cpy - u1y * rPlus)
        workPath.quadTo(cpx, cpy, cpx + u2x * rPlus, cpy + u2y * rPlus)
        workPath.lineTo(baseX + n2x * s, baseY + n2y * s)
        workPath.lineTo(baseX + n2x * headHalf, baseY + n2y * headHalf)
        workPath.lineTo(tipX, tipY)
        workPath.lineTo(baseX - n2x * headHalf, baseY - n2y * headHalf)
        workPath.lineTo(baseX - n2x * s, baseY - n2y * s)
        workPath.lineTo(cmx + u2x * rMinus, cmy + u2y * rMinus)
        workPath.quadTo(cmx, cmy, cmx - u1x * rMinus, cmy - u1y * rMinus)
        workPath.lineTo(tailX - n1x * s, tailY - n1y * s)
        workPath.quadTo(tailBackX, tailBackY, tailX + n1x * s, tailY + n1y * s)
        workPath.close()
        return true
    }
}
