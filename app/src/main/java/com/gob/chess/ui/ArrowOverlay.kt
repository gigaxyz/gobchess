package com.gob.chess.ui

import android.content.Context
import android.graphics.*
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

class ArrowOverlay(context: Context) : View(context) {

    class Arrow(
        val x1: Float, val y1: Float,
        val x2: Float, val y2: Float,
        val sqSize: Float,
        val color: Int,
        val endColor: Int? = null,
        val widthFactor: Float = 1f,
        val opacity: Float = 0.90f,
        val laneOffset: Float = 0f,
        val badge: String? = null,
        val dashed: Boolean = false,
        val rank: Int = 1,
        val isCapture: Boolean = false,
        val isCheck: Boolean = false,
        val isPromotion: Boolean = false
    )

    private val dp = resources.displayMetrics.density
    private var arrows: List<Arrow> = emptyList()
    private var appearProgress = 1f
    private var animStart = 0L
    private var animFrom = 1f
    private var pulseStart = 0L
    private var lightThemeBoard = true
    private var lastSignature = ""
    private var currentBoardRect: RectF? = null

    private var cachedGradKey = ""
    private var cachedGrad: LinearGradient? = null

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x38000000
    }
    private val casingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dashedGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dashedMainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val haloStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val badgeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * dp
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val workPath = Path()
    private val arcRect = RectF()
    private val pathBounds = RectF()
    private val dashCache = HashMap<Int, DashPathEffect>()
    private val shadowDx = 0f
    private val shadowDy = 1.4f * dp

    private val posOffset = IntArray(2)
    private var offX = 0f
    private var offY = 0f

    private fun getDashEffect(sq: Float): DashPathEffect {
        val key = (sq * 2f).roundToInt()
        return dashCache.getOrPut(key) {
            DashPathEffect(floatArrayOf(sq * 0.22f, sq * 0.14f), 0f)
        }
    }

    fun setArrows(list: List<Arrow>, lightBoard: Boolean = lightThemeBoard) {
        val sig = buildString(list.size * 32) {
            append(if (lightBoard) 'L' else 'D')
            for (a in list) {
                append('|')
                append(a.rank).append(':')
                append(a.x1.roundToInt()).append(',').append(a.y1.roundToInt()).append('>')
                append(a.x2.roundToInt()).append(',').append(a.y2.roundToInt()).append(':')
                append(a.color).append(':').append(a.badge ?: "").append(':').append(if (a.dashed) 'd' else 's')
            }
        }
        lightThemeBoard = lightBoard
        if (sig == lastSignature && list.isNotEmpty()) {
            arrows = list
            invalidate()
            return
        }
        lastSignature = sig
        cachedGradKey = ""
        cachedGrad = null

        val wasEmpty = arrows.isEmpty()
        arrows = list
        if (list.isEmpty()) {
            appearProgress = 0f
            animStart = 0L
            pulseStart = 0L
        } else {
            val now = System.nanoTime() / 1_000_000L
            animFrom = if (wasEmpty) 0f else 0.35f
            appearProgress = animFrom
            animStart = now
            pulseStart = now
        }
        invalidate()
    }

    fun setBoardRect(rect: RectF?) {
        currentBoardRect = rect
    }

    /** Tahta hafif kaydığında mevcut okları animasyon yenilemeden ve sıçratmadan anında taşır. */
    fun shiftArrows(dx: Float, dy: Float, newSqSize: Float) {
        if (arrows.isEmpty() || (abs(dx) < 0.1f && abs(dy) < 0.1f)) return
        arrows = arrows.map { a ->
            Arrow(
                a.x1 + dx, a.y1 + dy, a.x2 + dx, a.y2 + dy, newSqSize,
                a.color, a.endColor, a.widthFactor, a.opacity, a.laneOffset,
                a.badge, a.dashed, a.rank, a.isCapture, a.isCheck, a.isPromotion
            )
        }
        cachedGradKey = ""
        cachedGrad = null
        invalidate()
    }

    fun clear() {
        if (arrows.isEmpty() && lastSignature.isEmpty()) return
        arrows = emptyList()
        lastSignature = ""
        cachedGradKey = ""
        cachedGrad = null
        appearProgress = 0f
        animStart = 0L
        pulseStart = 0L
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        if (arrows.isEmpty()) return

        getLocationOnScreen(posOffset)
        offX = posOffset[0].toFloat()
        offY = posOffset[1].toFloat()

        val nowMs = System.nanoTime() / 1_000_000L
        var needsNextFrame = false

        if (animStart != 0L) {
            val t = ((nowMs - animStart) / 145f).coerceIn(0f, 1f)
            val eased = 1f - (1f - t) * (1f - t) * (1f - t)
            appearProgress = animFrom + (1f - animFrom) * eased
            if (t < 1f) needsNextFrame = true else animStart = 0L
        } else {
            appearProgress = 1f
        }

        val pulseElapsed = nowMs - pulseStart
        val pulseActive = pulseStart != 0L && pulseElapsed in 0..460L
        if (pulseActive) needsNextFrame = true

        // İkincil oklar altta, tehdit oku ortada, ana ok en üstte
        for (i in arrows.indices.reversed()) {
            val a = arrows[i]
            if (a.dashed) {
                drawDashed(c, a, appearProgress)
            } else {
                drawArrow(c, a, appearProgress, if (a.rank == 1 && pulseActive) pulseElapsed / 460f else -1f)
            }
        }
        if (needsNextFrame) postInvalidateOnAnimation()
    }

    private fun buildStraightPath(
        path: Path,
        sx: Float, sy: Float, ex: Float, ey: Float,
        s: Float, h: Float, headLen: Float,
        backset: Float, targetPad: Float
    ): Pair<Float, Float>? {
        val dx = ex - sx
        val dy = ey - sy
        val dist = hypot(dx, dy)
        if (dist <= backset + targetPad + headLen * 0.45f) return null
        val ux = dx / dist
        val uy = dy / dist
        val px = -uy
        val py = ux

        val startX = sx + ux * backset
        val startY = sy + uy * backset
        val tipX = ex - ux * targetPad
        val tipY = ey - uy * targetPad
        val baseX = tipX - ux * headLen
        val baseY = tipY - uy * headLen

        val r = s * 0.5f
        val notch = headLen * 0.14f
        val waistX = baseX + ux * notch
        val waistY = baseY + uy * notch

        path.rewind()
        path.moveTo(startX + px * r, startY + py * r)
        path.lineTo(waistX + px * r, waistY + py * r)
        path.lineTo(baseX + px * h, baseY + py * h)
        path.lineTo(tipX, tipY)
        path.lineTo(baseX - px * h, baseY - py * h)
        path.lineTo(waistX - px * r, waistY - py * r)
        path.lineTo(startX - px * r, startY - py * r)
        path.quadTo(startX - ux * (r * 1.18f), startY - uy * (r * 1.18f), startX + px * r, startY + py * r)
        path.close()
        return tipX to tipY
    }

    private fun buildKnightPath(
        path: Path,
        sx: Float, sy: Float, ex: Float, ey: Float,
        sq: Float, s: Float, h: Float, headLen: Float,
        laneOffset: Float, backset: Float, targetPad: Float
    ): Pair<Float, Float>? {
        val dx = ex - sx
        val dy = ey - sy
        val horizFirst = abs(dx) > abs(dy)
        val cx = if (horizFirst) ex else sx
        val cy = if (horizFirst) sy else ey

        val dir1x = if (horizFirst) (if (dx >= 0f) 1f else -1f) else 0f
        val dir1y = if (horizFirst) 0f else (if (dy >= 0f) 1f else -1f)
        val dir2x = if (horizFirst) 0f else (if (dx >= 0f) 1f else -1f)
        val dir2y = if (horizFirst) (if (dy >= 0f) 1f else -1f) else 0f

        val p1x = -dir1y; val p1y = dir1x
        val p2x = -dir2y; val p2y = dir2x

        val maxLane = sq * 0.19f
        val lOff = laneOffset.coerceIn(-maxLane, maxLane)
        val sStartX = sx + p1x * lOff
        val sStartY = sy + p1y * lOff
        val cornerX = cx + p1x * lOff + p2x * lOff
        val cornerY = cy + p1y * lOff + p2y * lOff
        val tipBaseX = ex + p2x * lOff
        val tipBaseY = ey + p2y * lOff

        val cross = dir1x * dir2y - dir1y * dir2x
        val turnSign = if (cross >= 0f) 1f else -1f

        val rIn = (sq * 0.19f).coerceAtLeast(s * 0.55f)
        val rOut = rIn + 2f * s
        val rMid = rIn + s

        val leg1Len = hypot(cornerX - sStartX, cornerY - sStartY)
        val leg2Len = hypot(tipBaseX - cornerX, tipBaseY - cornerY)
        val useR = minOf(rMid, leg1Len * 0.65f, leg2Len * 0.65f)
        val actualRin = (useR - s * 0.5f).coerceAtLeast(s * 0.3f)
        val actualRout = actualRin + s
        val r = s * 0.5f

        val arcCenterX = cornerX - dir1x * useR + dir2x * useR
        val arcCenterY = cornerY - dir1y * useR + dir2y * useR

        val startX = sStartX + dir1x * backset
        val startY = sStartY + dir1y * backset
        val tipX = tipBaseX - dir2x * targetPad
        val tipY = tipBaseY - dir2y * targetPad
        val baseX = tipX - dir2x * headLen
        val baseY = tipY - dir2y * headLen
        val notch = headLen * 0.14f
        val waistX = baseX + dir2x * notch
        val waistY = baseY + dir2y * notch

        val outerStartX = cornerX - dir1x * useR - p1x * (turnSign * r)
        val outerStartY = cornerY - dir1y * useR - p1y * (turnSign * r)
        val innerEndX = cornerX + dir2x * useR + p2x * (turnSign * r)
        val innerEndY = cornerY + dir2y * useR + p2y * (turnSign * r)

        val angStart = Math.toDegrees(atan2((outerStartY - arcCenterY).toDouble(), (outerStartX - arcCenterX).toDouble())).toFloat()
        val sweep = if (turnSign > 0f) 90f else -90f

        path.rewind()
        path.moveTo(startX - p1x * (turnSign * r), startY - p1y * (turnSign * r))
        path.lineTo(outerStartX, outerStartY)
        arcRect.set(arcCenterX - actualRout, arcCenterY - actualRout, arcCenterX + actualRout, arcCenterY + actualRout)
        path.arcTo(arcRect, angStart, sweep, false)
        path.lineTo(waistX - p2x * (turnSign * r), waistY - p2y * (turnSign * r))
        path.lineTo(baseX - p2x * (turnSign * h), baseY - p2y * (turnSign * h))
        path.lineTo(tipX, tipY)
        path.lineTo(baseX + p2x * (turnSign * h), baseY + p2y * (turnSign * h))
        path.lineTo(waistX + p2x * (turnSign * r), waistY + p2y * (turnSign * r))
        path.lineTo(innerEndX, innerEndY)
        arcRect.set(arcCenterX - actualRin, arcCenterY - actualRin, arcCenterX + actualRin, arcCenterY + actualRin)
        path.arcTo(arcRect, angStart + sweep, -sweep, false)
        path.lineTo(startX + p1x * (turnSign * r), startY + p1y * (turnSign * r))
        path.quadTo(
            startX - dir1x * (r * 1.18f),
            startY - dir1y * (r * 1.18f),
            startX - p1x * (turnSign * r),
            startY - p1y * (turnSign * r)
        )
        path.close()
        return tipX to tipY
    }

    private fun getPrimaryGradient(a: Arrow): LinearGradient {
        val sx = a.x1 - offX
        val sy = a.y1 - offY
        val ex = a.x2 - offX
        val ey = a.y2 - offY
        val c1 = a.color or (0xFF shl 24)
        val c2 = (a.endColor ?: a.color) or (0xFF shl 24)
        val key = "${sx.roundToInt()},${sy.roundToInt()},${ex.roundToInt()},${ey.roundToInt()},$c1,$c2"
        val cur = cachedGrad
        if (cur != null && key == cachedGradKey) return cur
        val grad = LinearGradient(sx, sy, ex, ey, c1, c2, Shader.TileMode.CLAMP)
        cachedGradKey = key
        cachedGrad = grad
        return grad
    }

    private fun drawArrow(c: Canvas, a: Arrow, progress: Float, pulseT: Float) {
        val sq = a.sqSize.coerceAtLeast(24f)
        val dx = a.x2 - a.x1
        val dy = a.y2 - a.y1
        val dist = hypot(dx, dy)
        if (dist < sq * 0.35f) return

        val primary = a.rank == 1
        val companion = a.rank == 0
        val widthBase = (sq * (if (primary) 0.148f else 0.112f)).coerceIn(3.5f * dp, 22f * dp)
        val s = widthBase * a.widthFactor
        val h = s * 1.56f
        val headLen = s * 2.15f
        val backset = sq * (if (primary) 0.15f else 0.19f)
        val targetPad = sq * (when {
            a.isCapture -> 0.24f
            primary -> 0.11f
            else -> 0.14f
        })

        val fDx = abs(dx) / sq
        val fDy = abs(dy) / sq
        val isKnight = (abs(fDx - 1f) < 0.35f && abs(fDy - 2f) < 0.35f) ||
            (abs(fDx - 2f) < 0.35f && abs(fDy - 1f) < 0.35f)

        val sx0 = a.x1 - offX
        val sy0 = a.y1 - offY
        val ex0 = a.x2 - offX
        val ey0 = a.y2 - offY

        val effectiveAlpha = (255f * a.opacity * progress.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        if (effectiveAlpha < 8) return

        // Hedef kare vurgusu: alma / şah / terfi veya ilk an nabzı
        if (primary && a.isCapture) {
            haloStrokePaint.color = a.endColor ?: a.color
            haloStrokePaint.strokeWidth = max(2.8f * dp, sq * 0.055f)
            haloStrokePaint.alpha = (effectiveAlpha * 0.72f).toInt()
            c.drawCircle(ex0, ey0, sq * 0.42f, haloStrokePaint)
        } else if (primary && a.isCheck) {
            haloStrokePaint.color = 0xFFEF4444.toInt()
            haloStrokePaint.strokeWidth = max(2.6f * dp, sq * 0.05f)
            haloStrokePaint.alpha = (effectiveAlpha * 0.68f).toInt()
            c.drawCircle(ex0, ey0, sq * 0.43f, haloStrokePaint)
        }
        if (pulseT >= 0f && !a.isCapture) {
            val easeOut = 1f - (1f - pulseT) * (1f - pulseT)
            haloStrokePaint.color = a.endColor ?: a.color
            haloStrokePaint.strokeWidth = (2.6f * (1f - easeOut * 0.5f)) * dp
            haloStrokePaint.alpha = ((1f - easeOut) * 145f).toInt().coerceIn(0, 255)
            c.drawCircle(ex0, ey0, sq * (0.28f + 0.16f * easeOut), haloStrokePaint)
        }

        val tip = if (isKnight) {
            buildKnightPath(workPath, sx0, sy0, ex0, ey0, sq, s, h, headLen, a.laneOffset, backset, targetPad)
        } else {
            val ux = dx / dist; val uy = dy / dist
            val px = -uy; val py = ux
            val off = a.laneOffset.coerceIn(-sq * 0.18f, sq * 0.18f)
            buildStraightPath(workPath, sx0 + px * off, sy0 + py * off, ex0 + px * off, ey0 + py * off, s, h, headLen, backset, targetPad)
        } ?: return

        // 1) Yumuşak yönlü düşme gölgesi
        c.save()
        c.translate(shadowDx, shadowDy)
        shadowPaint.alpha = (effectiveAlpha * (if (primary) 0.24f else 0.14f)).toInt()
        c.drawPath(workPath, shadowPaint)
        c.restore()

        // 2) Adaptif kontrast dış halkası + gövde (yarı saydamlıkta konturun içe taşmaması için tek katman)
        val casingColor = if (lightThemeBoard) 0xFF090E15.toInt() else 0xFFF1F5F9.toInt()
        val casingAlphaRatio = when {
            primary -> if (lightThemeBoard) 0.72f else 0.56f
            else -> if (lightThemeBoard) 0.48f else 0.34f
        }
        casingPaint.strokeWidth = when {
            primary -> if (lightThemeBoard) 2.2f * dp else 2.6f * dp
            companion -> 1.4f * dp
            else -> 1.5f * dp
        }
        casingPaint.color = casingColor

        val opaqueColor = a.color or (0xFF shl 24)
        if (effectiveAlpha < 250) {
            workPath.computeBounds(pathBounds, true)
            val pad = casingPaint.strokeWidth + 4f * dp
            pathBounds.inset(-pad, -pad)
            val layer = c.saveLayerAlpha(pathBounds, effectiveAlpha)
            casingPaint.alpha = (255f * casingAlphaRatio).toInt().coerceIn(0, 255)
            c.drawPath(workPath, casingPaint)

            if (primary) {
                fillPaint.shader = getPrimaryGradient(a)
                fillPaint.color = Color.WHITE
            } else {
                fillPaint.shader = null
                fillPaint.color = opaqueColor
            }
            fillPaint.alpha = 255
            c.drawPath(workPath, fillPaint)
            c.restoreToCount(layer)
        } else {
            casingPaint.alpha = (effectiveAlpha * casingAlphaRatio).toInt()
            c.drawPath(workPath, casingPaint)

            if (primary) {
                fillPaint.shader = getPrimaryGradient(a)
                fillPaint.color = Color.WHITE
            } else {
                fillPaint.shader = null
                fillPaint.color = opaqueColor
            }
            fillPaint.alpha = effectiveAlpha
            c.drawPath(workPath, fillPaint)
        }

        // 3) Kompakt sıralama / terfi rozeti (isteğe bağlı)
        val badgeText = a.badge
        if (!badgeText.isNullOrEmpty()) {
            val br = max(sq * 0.145f, 8.2f * dp)
            val bx = (tip.first + ex0) * 0.5f
            val by = (tip.second + ey0) * 0.5f
            val clampX = currentBoardRect?.let { bx.coerceIn(it.left - offX + br, it.right - offX - br) } ?: bx
            val clampY = currentBoardRect?.let { by.coerceIn(it.top - offY + br, it.bottom - offY - br) } ?: by

            badgeFillPaint.color = 0xFF0D1117.toInt()
            badgeFillPaint.alpha = (effectiveAlpha * 0.94f).toInt()
            c.drawCircle(clampX, clampY, br, badgeFillPaint)
            badgeStrokePaint.color = a.endColor ?: a.color
            badgeStrokePaint.alpha = effectiveAlpha
            c.drawCircle(clampX, clampY, br, badgeStrokePaint)
            badgeTextPaint.color = Color.WHITE
            badgeTextPaint.alpha = effectiveAlpha
            badgeTextPaint.textSize = br * 1.15f
            val fm = badgeTextPaint.fontMetrics
            c.drawText(badgeText, clampX, clampY - (fm.ascent + fm.descent) * 0.5f, badgeTextPaint)
        }
    }

    private fun drawDashed(c: Canvas, a: Arrow, progress: Float) {
        val sq = a.sqSize.coerceAtLeast(24f)
        val sx = a.x1 - offX
        val sy = a.y1 - offY
        val ex = a.x2 - offX
        val ey = a.y2 - offY
        val dx = ex - sx
        val dy = ey - sy
        val dist = hypot(dx, dy)
        if (dist < sq * 0.3f) return
        val ux = dx / dist
        val uy = dy / dist
        val pad = sq * 0.20f
        val ax = sx + ux * pad
        val ay = sy + uy * pad
        val bx = ex - ux * (pad * 1.2f)
        val by = ey - uy * (pad * 1.2f)
        val alpha = (255f * a.opacity * progress.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        val w = max(2.8f * dp, sq * 0.088f * a.widthFactor)
        val dash = getDashEffect(sq)

        dashedGlowPaint.color = if (lightThemeBoard) 0xFF090E15.toInt() else 0xFFFFFFFF.toInt()
        dashedGlowPaint.alpha = (alpha * 0.42f).toInt()
        dashedGlowPaint.strokeWidth = w + 3.2f * dp
        dashedGlowPaint.pathEffect = dash
        c.drawLine(ax, ay, bx, by, dashedGlowPaint)

        dashedMainPaint.color = a.color
        dashedMainPaint.alpha = alpha
        dashedMainPaint.strokeWidth = w
        dashedMainPaint.pathEffect = dash
        c.drawLine(ax, ay, bx, by, dashedMainPaint)

        val headLen = sq * 0.28f
        val ang = atan2(dy, dx)
        val leftX = bx - headLen * cos(ang - PI / 6.0).toFloat()
        val leftY = by - headLen * sin(ang - PI / 6.0).toFloat()
        val rightX = bx - headLen * cos(ang + PI / 6.0).toFloat()
        val rightY = by - headLen * sin(ang + PI / 6.0).toFloat()

        dashedGlowPaint.pathEffect = null
        dashedMainPaint.pathEffect = null
        workPath.rewind()
        workPath.moveTo(leftX, leftY)
        workPath.lineTo(bx, by)
        workPath.lineTo(rightX, rightY)
        c.drawPath(workPath, dashedGlowPaint)
        c.drawPath(workPath, dashedMainPaint)
    }
}
