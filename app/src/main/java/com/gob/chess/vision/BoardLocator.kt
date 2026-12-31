package com.gob.chess.vision

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

object BoardLocator {
    private val OFF = floatArrayOf(0.10f, 0.90f)
    private val PROBE = intArrayOf(0, 0, 0, 4, 1, 6, 3, 2, 4, 4, 6, 1, 7, 3, 7, 6)
    private const val SMALL = 360
    private const val SEP_SQ = 576

    private class Cand(val inl: Int, val sep: Float, val x: Int, val y: Int, val s: Int)
    private class Fit(val score: Float, val x: Float, val y: Float, val s: Float)

    fun locateInitial(f: Frame, hint: BoardRect?): BoardRect? =
        hint?.let { snap(f, it) ?: it.takeIf { c -> isBoard(f, c, relaxed = true) } } ?: locate(f)

    fun locate(f: Frame): BoardRect? {
        if (f.width < 120 || f.height < 120) return null
        val k = maxOf(1f, min(f.width, f.height) / SMALL.toFloat())
        val small = shrink(f, k)
        val w = small.width
        val h = small.height
        val cands = ArrayList<Cand>()
        val cells = IntArray(64)
        val off = Array(8) { IntArray(2) }
        var s = (min(w, h) * 0.5f).toInt()
        while (s <= min(w, h)) {
            val c = s / 8f
            for (i in 0 until 8) for (j in 0 until 2) off[i][j] = ((i + OFF[j]) * c).toInt()
            var y = 0
            while (y + s <= h) {
                var x = 0
                while (x + s <= w) {
                    var hits = 0
                    var p = 0
                    while (p < PROBE.size) {
                        val py = y + off[PROBE[p]][0]
                        val q = PROBE[p + 1]
                        if (colorDistSq(small.at(x + off[q][0], py), small.at(x + off[q + 1][0], py)) > SEP_SQ) hits++
                        p += 2
                    }
                    if (hits >= 6) {
                        for (r in 0 until 8) for (q in 0 until 8) {
                            val x0 = x + off[q][0]; val x1 = x + off[q][1]
                            val y0 = y + off[r][0]; val y1 = y + off[r][1]
                            cells[r * 8 + q] = median4(
                                small.at(x0, y0), small.at(x1, y0), small.at(x0, y1), small.at(x1, y1)
                            )
                        }
                        val (inl, sep) = classify(cells)
                        if (sep > 24f && inl >= 50) cands.add(Cand(inl, sep, x, y, s))
                    }
                    x += 2
                }
                y += 2
            }
            s += 3
        }
        cands.sortWith(
            compareByDescending<Cand> { it.inl }
                .thenByDescending { it.sep }
                .thenByDescending { it.s }
        )
        val seeds = ArrayList<Cand>()
        for (c in cands) {
            val t = c.s / 24f
            if (seeds.all { abs(c.x - it.x) > t || abs(c.y - it.y) > t || abs(c.s - it.s) > t }) seeds.add(c)
            if (seeds.size >= 12) break
        }
        val best = seeds.mapNotNull { refine(f, it.x * k, it.y * k, it.s * k) }.maxByOrNull { it.score }
        return best?.let { toRect(f, it) }
    }

    fun snap(f: Frame, r: BoardRect): BoardRect? =
        refine(f, (r.x - f.originX).toFloat(), (r.y - f.originY).toFloat(), r.size.toFloat())
            ?.let { toRect(f, it) }

    fun isBoard(f: Frame, r: BoardRect, relaxed: Boolean = false): Boolean {
        val x = r.x - f.originX
        val y = r.y - f.originY
        if (x < -8 || y < -8 || x + r.size > f.width + 8 || y + r.size > f.height + 8) return false
        val (inl, sep) = classify(backgrounds(f, x.toFloat(), y.toFloat(), r.size.toFloat()))
        return if (relaxed) inl >= 36 && sep >= 18f else inl >= 48 && sep >= 24f
    }

    fun backgrounds(f: Frame, x: Float, y: Float, s: Float): IntArray {
        val c = s / 8f
        return IntArray(64) { i ->
            val r = i / 8; val q = i % 8
            val x0 = (x + (q + OFF[0]) * c).toInt(); val x1 = (x + (q + OFF[1]) * c).toInt()
            val y0 = (y + (r + OFF[0]) * c).toInt(); val y1 = (y + (r + OFF[1]) * c).toInt()
            median4(f.at(x0, y0), f.at(x1, y0), f.at(x0, y1), f.at(x1, y1))
        }
    }

    fun classColors(cells: IntArray): IntArray = IntArray(2) { parity ->
        val v = Array(3) { IntArray(32) }
        var n = 0
        for (i in 0 until 64) {
            if ((i / 8 + i % 8) % 2 != parity) continue
            for (ch in 0 until 3) v[ch][n] = (cells[i] shr (16 - 8 * ch)) and 255
            n++
        }
        v.forEach { it.sort() }
        fun m(ch: Int) = (v[ch][15] + v[ch][16]) / 2
        (m(0) shl 16) or (m(1) shl 8) or m(2)
    }

    private fun classify(cells: IntArray): Pair<Int, Float> {
        val m = classColors(cells)
        val sep = colorDist(m[0], m[1])
        val threshSq = (sep * 0.32f) * (sep * 0.32f)
        var inl = 0
        for (i in 0 until 64) if (colorDistSq(cells[i], m[(i / 8 + i % 8) % 2]) < threshSq) inl++
        return inl to sep
    }

    private fun lineScore(f: Frame, p: Float, o: Float, s: Float, vertical: Boolean): Float {
        val c = s / 8f
        var total = 0f
        for (k in 0..8) {
            val pos = (p + k * c).roundToInt()
            var sum = 0f
            for (i in 0 until 8) for (off in OFF) {
                val t = (o + (i + off) * c).roundToInt()
                val d = if (vertical) colorDist(f.at(pos - 3, t), f.at(pos + 2, t))
                else colorDist(f.at(t, pos - 3), f.at(t, pos + 2))
                sum += min(d, 40f)
            }
            total += sum / 16f
        }
        return total
    }

    private fun refine(f: Frame, x0: Float, y0: Float, s0: Float): Fit? {
        val (quickInl, quickSep) = classify(backgrounds(f, x0, y0, s0))
        if (quickInl < 36 || quickSep < 18f) return null
        val maxSide = min(f.width, f.height) + 8
        var x = x0; var y = y0; var s = s0; var value = 0f
        for (inc in intArrayOf(4, 1)) {
            val r = if (inc == 4) (s / 8f * 0.35f).toInt() else 4
            var bv = -1f; var bx = x; var by = y; var bs = s
            for (ds in -r..r step inc) {
                val ns = s + ds
                if (ns < 64f || ns > maxSide) continue
                var vx = -1f; var cx = x; var vy = -1f; var cy = y
                for (dx in -r..r step inc) {
                    if (x + dx < -6 || x + dx + ns > f.width + 6) continue
                    val v = lineScore(f, x + dx, y, ns, true)
                    if (v > vx) { vx = v; cx = x + dx }
                }
                if (vx < 0) continue
                for (dy in -r..r step inc) {
                    if (y + dy < -6 || y + dy + ns > f.height + 6) continue
                    val v = lineScore(f, y + dy, cx, ns, false)
                    if (v > vy) { vy = v; cy = y + dy }
                }
                if (vy < 0) continue
                if (vx + vy > bv) { bv = vx + vy; bx = cx; by = cy; bs = ns }
            }
            if (bv < 0) return null
            x = bx; y = by; s = bs; value = bv
        }
        val (inl, sep) = classify(backgrounds(f, x, y, s))
        if (inl < 52 || sep < 24f) return null
        return Fit(value * (inl / 64f).pow(4), x, y, s)
    }

    private fun toRect(f: Frame, t: Fit): BoardRect {
        val size = min(t.s.roundToInt(), min(f.width, f.height)).coerceAtLeast(1)
        val x = t.x.roundToInt().coerceIn(0, f.width - size)
        val y = t.y.roundToInt().coerceIn(0, f.height - size)
        return BoardRect(x + f.originX, y + f.originY, size)
    }

    private fun shrink(f: Frame, k: Float): Frame {
        val w = maxOf(1, (f.width / k).roundToInt())
        val h = maxOf(1, (f.height / k).roundToInt())
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val y0 = (y * k).toInt()
            val y1 = maxOf(y0 + 1, min(f.height, ((y + 1) * k).toInt()))
            for (x in 0 until w) {
                val x0 = (x * k).toInt()
                val x1 = maxOf(x0 + 1, min(f.width, ((x + 1) * k).toInt()))
                var r = 0; var g = 0; var b = 0; var n = 0
                for (yy in y0 until y1) for (xx in x0 until x1) {
                    val p = f.at(xx, yy)
                    r += (p shr 16) and 255; g += (p shr 8) and 255; b += p and 255; n++
                }
                out[y * w + x] = ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
        return Frame(out, w, h)
    }
}
