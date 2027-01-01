package com.gob.chess.vision

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

class Frame(
    val pixels: IntArray,
    val width: Int,
    val height: Int,
    val originX: Int = 0,
    val originY: Int = 0
) {
    fun at(x: Int, y: Int): Int =
        pixels[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]

    /** Alt-piksel hassasiyetinde bilinear RGB örnekleme (sıfır tahsis). */
    fun atBilinear(fx: Float, fy: Float): Int {
        val maxX = (width - 1).toFloat()
        val maxY = (height - 1).toFloat()
        val cx = fx.coerceIn(0f, maxX)
        val cy = fy.coerceIn(0f, maxY)
        val x0 = cx.toInt()
        val y0 = cy.toInt()
        val x1 = if (x0 + 1 < width) x0 + 1 else x0
        val y1 = if (y0 + 1 < height) y0 + 1 else y0
        val tx = cx - x0
        val ty = cy - y0
        val itx = 1f - tx
        val ity = 1f - ty

        val w00 = itx * ity
        val w10 = tx * ity
        val w01 = itx * ty
        val w11 = tx * ty

        val row0 = y0 * width
        val row1 = y1 * width
        val p00 = pixels[row0 + x0]
        val p10 = pixels[row0 + x1]
        val p01 = pixels[row1 + x0]
        val p11 = pixels[row1 + x1]

        val r = (((p00 shr 16) and 255) * w00 + ((p10 shr 16) and 255) * w10 +
            ((p01 shr 16) and 255) * w01 + ((p11 shr 16) and 255) * w11 + 0.5f).toInt().coerceIn(0, 255)
        val g = (((p00 shr 8) and 255) * w00 + ((p10 shr 8) and 255) * w10 +
            ((p01 shr 8) and 255) * w01 + ((p11 shr 8) and 255) * w11 + 0.5f).toInt().coerceIn(0, 255)
        val b = ((p00 and 255) * w00 + (p10 and 255) * w10 +
            (p01 and 255) * w01 + (p11 and 255) * w11 + 0.5f).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}

/**
 * Mevcut BoardRect(x, y, size) çağrılarıyla tam uyumlu alt-piksel tahta geometrisi.
 * fx/fy/fWidth/fHeight gerçek Huber IRLS ızgara oturtmasından gelir.
 */
data class BoardRect(
    val x: Int,
    val y: Int,
    val size: Int,
    val fx: Float = x.toFloat(),
    val fy: Float = y.toFloat(),
    val fWidth: Float = size.toFloat(),
    val fHeight: Float = size.toFloat(),
    val rmsePx: Float = 0f,
    val isLightTheme: Boolean = true
) {
    val sqW: Float get() = fWidth / 8f
    val sqH: Float get() = fHeight / 8f
    val right: Float get() = fx + fWidth
    val bottom: Float get() = fy + fHeight
    val centerX: Float get() = fx + fWidth * 0.5f
    val centerY: Float get() = fy + fHeight * 0.5f
}

/**
 * Sabitken sıfır titreşim, hızlı kaymada sıfır gecikme veren adaptif One-Euro Filter.
 */
class OneEuroFilter(
    private val minCutoff: Double = 0.80,
    private val beta: Double = 0.14,
    private val dCutoff: Double = 1.2
) {
    private var init = false
    private var prevRaw = 0.0
    private var prevOut = 0.0
    private var prevDeriv = 0.0
    private var prevTimeMs = 0L

    fun reset() {
        init = false
        prevRaw = 0.0
        prevOut = 0.0
        prevDeriv = 0.0
        prevTimeMs = 0L
    }

    fun filter(value: Double, timestampMs: Long): Double {
        if (!value.isFinite()) return prevOut
        if (!init) {
            init = true
            prevRaw = value
            prevOut = value
            prevDeriv = 0.0
            prevTimeMs = timestampMs
            return value
        }
        val dt = ((timestampMs - prevTimeMs) / 1000.0).coerceIn(0.008, 0.5)
        prevTimeMs = timestampMs

        val dx = (value - prevRaw) / dt
        prevRaw = value
        val ad = alpha(dt, dCutoff)
        val edx = ad * dx + (1.0 - ad) * prevDeriv
        prevDeriv = edx

        val cutoff = minCutoff + beta * abs(edx)
        val a = alpha(dt, cutoff)
        val out = a * value + (1.0 - a) * prevOut
        prevOut = out
        return out
    }

    private fun alpha(dt: Double, cutoff: Double): Double {
        val r = 2.0 * PI * cutoff * dt
        return r / (r + 1.0)
    }
}

internal fun colorDistSq(a: Int, b: Int): Int {
    val r = ((a shr 16) and 255) - ((b shr 16) and 255)
    val g = ((a shr 8) and 255) - ((b shr 8) and 255)
    val bl = (a and 255) - (b and 255)
    return r * r + g * g + bl * bl
}

internal fun colorDist(a: Int, b: Int): Float = sqrt(colorDistSq(a, b).toFloat())

internal fun colorDistL1(a: Int, b: Int): Int {
    val r = abs(((a shr 16) and 255) - ((b shr 16) and 255))
    val g = abs(((a shr 8) and 255) - ((b shr 8) and 255))
    val bl = abs((a and 255) - (b and 255))
    return r + g + bl
}

internal fun lumaOf(c: Int): Float =
    ((c shr 16) and 255) * 0.299f + ((c shr 8) and 255) * 0.587f + (c and 255) * 0.114f

internal fun chromaShift(a: Int, b: Int): Float {
    val yA = lumaOf(a)
    val yB = lumaOf(b)
    val cbA = (a and 255) - yA
    val crA = ((a shr 16) and 255) - yA
    val cbB = (b and 255) - yB
    val crB = ((b shr 16) and 255) - yB
    return hypot(cbA - cbB, crA - crB)
}

internal fun median4(a: Int, b: Int, c: Int, d: Int): Int {
    fun ch(s: Int): Int {
        val p = (a shr s) and 255
        val q = (b shr s) and 255
        val r = (c shr s) and 255
        val t = (d shr s) and 255
        return (p + q + r + t - minOf(p, q, minOf(r, t)) - maxOf(p, q, maxOf(r, t))) / 2
    }
    return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}
