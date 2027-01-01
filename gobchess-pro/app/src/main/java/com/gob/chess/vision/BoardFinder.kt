package com.gob.chess.vision

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Automatic chessboard locator (no OpenCV).
 *
 * Pipeline:
 * 1. Downscale
 * 2. Local variance map (high variance ≈ alternating light/dark squares)
 * 3. Sliding-window search for largest high-score square region
 * 4. Border refinement using edge energy
 */
object BoardFinder {

    data class BoardRect(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val score: Float
    ) {
        val width get() = right - left
        val height get() = bottom - top
        val isValid: Boolean
            get() = width >= 180 && height >= 180 &&
                abs(width.toFloat() / height - 1f) < 0.18f
    }

    fun find(screenshot: Bitmap): BoardRect? {
        val w = screenshot.width
        val h = screenshot.height
        if (w < 300 || h < 300) return null

        val target = 180
        val scale = min(w, h).toFloat() / target
        val sw = (w / scale).toInt().coerceAtLeast(48)
        val sh = (h / scale).toInt().coerceAtLeast(48)

        val small = Bitmap.createScaledBitmap(screenshot, sw, sh, true)
        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        if (small !== screenshot) small.recycle()

        val lum = FloatArray(sw * sh)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            lum[i] = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
        }

        // 6×6 block variance
        val block = 6
        val bw = sw / block
        val bh = sh / block
        val variance = Array(bh) { FloatArray(bw) }

        for (by in 0 until bh) {
            for (bx in 0 until bw) {
                var sum = 0f
                var sum2 = 0f
                var n = 0
                val y0 = by * block
                val x0 = bx * block
                for (y in y0 until y0 + block) {
                    for (x in x0 until x0 + block) {
                        val v = lum[y * sw + x]
                        sum += v
                        sum2 += v * v
                        n++
                    }
                }
                val mean = sum / n
                variance[by][bx] = (sum2 / n) - mean * mean
            }
        }

        var best: BoardRect? = null
        val minBlocks = 7

        for (size in minBlocks..min(bw, bh)) {
            for (by in 0..bh - size) {
                for (bx in 0..bw - size) {
                    var score = 0f
                    var cells = 0
                    // Prefer interior high variance (chessboard pattern)
                    // and slightly penalize very edge-heavy boxes
                    for (y in by until by + size) {
                        for (x in bx until bx + size) {
                            score += variance[y][x]
                            cells++
                        }
                    }
                    score /= cells

                    val cx = (bx + size / 2f) / bw
                    val cy = (by + size / 2f) / bh
                    val centerBonus = 1f - 0.30f * (abs(cx - 0.5f) + abs(cy - 0.5f))
                    val sizeBonus = 0.55f + 0.45f * (size / max(bw, bh).toFloat())
                    val finalScore = score * centerBonus * sizeBonus

                    if (finalScore > (best?.score ?: 0.010f)) {
                        val left = (bx * block * scale).toInt().coerceAtLeast(0)
                        val top = (by * block * scale).toInt().coerceAtLeast(0)
                        val right = ((bx + size) * block * scale).toInt().coerceAtMost(w)
                        val bottom = ((by + size) * block * scale).toInt().coerceAtMost(h)
                        val c = BoardRect(left, top, right, bottom, finalScore)
                        if (c.isValid) best = c
                    }
                }
            }
        }

        return best?.let { refine(screenshot, it) } ?: best
    }

    private fun refine(bmp: Bitmap, r: BoardRect): BoardRect {
        val margin = min(r.width, r.height) / 14
        if (margin < 3) return r

        fun lum(px: Int): Float {
            val r0 = (px shr 16) and 0xFF
            val g0 = (px shr 8) and 0xFF
            val b0 = px and 0xFF
            return (0.299f * r0 + 0.587f * g0 + 0.114f * b0) / 255f
        }

        fun colEnergy(x: Int, y1: Int, y2: Int): Float {
            var e = 0f
            val xx = x.coerceIn(0, bmp.width - 1)
            val ya = y1.coerceIn(0, bmp.height - 1)
            val yb = y2.coerceIn(0, bmp.height - 1)
            for (y in ya until yb - 1) {
                e += abs(lum(bmp.getPixel(xx, y)) - lum(bmp.getPixel(xx, y + 1)))
            }
            return e / (yb - ya).coerceAtLeast(1)
        }

        fun rowEnergy(y: Int, x1: Int, x2: Int): Float {
            var e = 0f
            val yy = y.coerceIn(0, bmp.height - 1)
            val xa = x1.coerceIn(0, bmp.width - 1)
            val xb = x2.coerceIn(0, bmp.width - 1)
            for (x in xa until xb - 1) {
                e += abs(lum(bmp.getPixel(x, yy)) - lum(bmp.getPixel(x + 1, yy)))
            }
            return e / (xb - xa).coerceAtLeast(1)
        }

        var left = r.left
        var right = r.right
        var top = r.top
        var bottom = r.bottom

        if (colEnergy(left + margin, top, bottom) > colEnergy(left, top, bottom) * 1.35f)
            left += margin / 2
        if (colEnergy(right - 1 - margin, top, bottom) > colEnergy(right - 1, top, bottom) * 1.35f)
            right -= margin / 2
        if (rowEnergy(top + margin, left, right) > rowEnergy(top, left, right) * 1.35f)
            top += margin / 2
        if (rowEnergy(bottom - 1 - margin, left, right) > rowEnergy(bottom - 1, left, right) * 1.35f)
            bottom -= margin / 2

        val refined = BoardRect(left, top, right, bottom, r.score)
        return if (refined.isValid) refined else r
    }
}
