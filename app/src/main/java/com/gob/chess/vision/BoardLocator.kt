package com.gob.chess.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Alt-piksel hassasiyetinde satranç tahtası bulma ve ROI takip motoru:
 * - Köşe koordinat harflerinden (a..h, 1..8) ve taş uçlarından kaçınan yan-kenar örneklemesi
 * - 7-çizgili comb filter + hızlı dama tarama birleşik aday üretimi (küçük/bölünmüş ekran dahil)
 * - Simetrik sınır gradyanı + parabolik tepe enterpolasyonu + 4-iterasyon Huber IRLS ızgara oturtma
 * - Dış çerçeve sonlanma doğrulaması (1 kare kaymış alt-izgaraları reddeder)
 * - Açık / koyu tema tespiti (ArrowOverlay adaptif kontrast halkası için)
 */
object BoardLocator {
    private val BG_U = floatArrayOf(0.09f, 0.91f, 0.09f, 0.91f)
    private val BG_V = floatArrayOf(0.35f, 0.35f, 0.65f, 0.65f)
    private val LINE_T = floatArrayOf(0.28f, 0.50f, 0.72f)
    private val PROBE = intArrayOf(0, 0, 0, 4, 1, 6, 3, 2, 4, 4, 6, 1, 7, 3, 7, 6)
    private const val SMALL_COMB = 260
    private const val SMALL_CHECK = 220
    private const val SEP_SQ_PROBE = 400

    private class Cand(val score: Float, val x: Float, val y: Float, val s: Float)
    private class AxisFit(val origin: Float, val cell: Float, val rmse: Float)
    private class Fit(
        val score: Float,
        val fx: Float,
        val fy: Float,
        val fWidth: Float,
        val fHeight: Float,
        val rmse: Float,
        val isLightTheme: Boolean
    )

    fun locateInitial(f: Frame, hint: BoardRect?): BoardRect? =
        hint?.let { snap(f, it) ?: it.takeIf { c -> isBoard(f, c, relaxed = true) } } ?: locate(f)

    fun locate(f: Frame): BoardRect? {
        if (f.width < 96 || f.height < 96) return null
        val seeds = ArrayList<Cand>(20)
        collectCombSeeds(f, seeds)
        collectCheckerSeeds(f, seeds)
        if (seeds.isEmpty()) return null

        seeds.sortByDescending { it.score }
        val unique = ArrayList<Cand>(12)
        for (c in seeds) {
            val dup = unique.any {
                val tol = max(c.s, it.s) / 20f
                abs(c.x - it.x) <= tol && abs(c.y - it.y) <= tol && abs(c.s - it.s) <= tol * 1.4f
            }
            if (!dup) {
                unique.add(c)
                if (unique.size >= 12) break
            }
        }

        var best: Fit? = null
        for (seed in unique) {
            val fit = refineFit(f, seed.x, seed.y, seed.s, seed.s, strict = true) ?: continue
            if (best == null || fit.score > best.score) best = fit
        }
        return best?.let { toRect(f, it) }
    }

    /** Kilitli tahta çevresinde hızlı, yüksek hassasiyetli alt-piksel kayma düzeltmesi. */
    fun snap(f: Frame, r: BoardRect): BoardRect? {
        val lx = r.fx - f.originX
        val ly = r.fy - f.originY
        val fit = refineFit(f, lx, ly, r.fWidth, r.fHeight, strict = false) ?: return null
        return toRect(f, fit)
    }

    /** Kilitli kare için ultra-hızlı (tek geçişli) mikro hizalama; sıfır duraklama takibi. */
    fun microSnap(f: Frame, r: BoardRect): BoardRect? {
        val lx = r.fx - f.originX
        val ly = r.fy - f.originY
        val cw = r.fWidth / 8f
        val ch = r.fHeight / 8f
        if (cw < 12f || ch < 12f) return null
        val rad = max(4, (min(cw, ch) * 0.16f).toInt())
        val xFit = fitAxisHuber(f, vertical = true, initOrigin = lx, initCell = cw, crossOrigin = ly, crossCell = ch, radiusPx = rad)
            ?: return null
        val yFit = fitAxisHuber(f, vertical = false, initOrigin = ly, initCell = ch, crossOrigin = xFit.origin, crossCell = xFit.cell, radiusPx = rad)
            ?: return null
        val aspect = xFit.cell / yFit.cell
        if (aspect !in 0.90f..1.11f) return null
        val fw = xFit.cell * 8f
        val fh = yFit.cell * 8f
        val cells = backgrounds(f, xFit.origin, yFit.origin, fw, fh)
        val (inl, sep) = classify(cells)
        if (inl < 36 || sep < 16f) return null
        if (quickInternalEdgeRatio(f, xFit.origin, yFit.origin, fw, fh, sep) < 0.40f) return null
        val rmse = sqrt(0.5f * (xFit.rmse * xFit.rmse + yFit.rmse * yFit.rmse))
        return toRect(f, Fit(1f, xFit.origin, yFit.origin, fw, fh, rmse, isLightTheme(cells)))
    }

    fun isBoard(f: Frame, r: BoardRect, relaxed: Boolean = false): Boolean {
        val x = r.fx - f.originX
        val y = r.fy - f.originY
        val fw = r.fWidth
        val fh = r.fHeight
        if (x < -12f || y < -12f || x + fw > f.width + 12f || y + fh > f.height + 12f) return false
        val (inl, sep) = classify(backgrounds(f, x, y, fw, fh))
        val minInl = if (relaxed) 34 else 46
        val minSep = if (relaxed) 16f else 20f
        if (inl < minInl || sep < minSep) return false
        val edgeRatio = quickInternalEdgeRatio(f, x, y, fw, fh, sep)
        return edgeRatio >= if (relaxed) 0.40f else 0.55f
    }

    fun backgrounds(f: Frame, x: Float, y: Float, s: Float): IntArray =
        backgrounds(f, x, y, s, s)

    fun backgrounds(f: Frame, x: Float, y: Float, fw: Float, fh: Float): IntArray {
        val cw = fw / 8f
        val ch = fh / 8f
        return IntArray(64) { i ->
            val r = i / 8
            val q = i % 8
            val p0 = f.at((x + (q + BG_U[0]) * cw).toInt(), (y + (r + BG_V[0]) * ch).toInt())
            val p1 = f.at((x + (q + BG_U[1]) * cw).toInt(), (y + (r + BG_V[1]) * ch).toInt())
            val p2 = f.at((x + (q + BG_U[2]) * cw).toInt(), (y + (r + BG_V[2]) * ch).toInt())
            val p3 = f.at((x + (q + BG_U[3]) * cw).toInt(), (y + (r + BG_V[3]) * ch).toInt())
            median4(p0, p1, p2, p3)
        }
    }

    fun classColors(cells: IntArray): IntArray = IntArray(2) { parity ->
        val r = IntArray(32)
        val g = IntArray(32)
        val b = IntArray(32)
        var n = 0
        for (i in 0 until 64) {
            if (((i / 8) + (i % 8)) and 1 != parity) continue
            val c = cells[i]
            r[n] = (c shr 16) and 255
            g[n] = (c shr 8) and 255
            b[n] = c and 255
            n++
        }
        r.sort(); g.sort(); b.sort()
        fun trimMean(a: IntArray): Int {
            var sum = 0
            for (k in 12..19) sum += a[k]
            return sum / 8
        }
        (0xFF shl 24) or (trimMean(r) shl 16) or (trimMean(g) shl 8) or trimMean(b)
    }

    fun isLightTheme(cells: IntArray): Boolean {
        val m = classColors(cells)
        return (lumaOf(m[0]) + lumaOf(m[1])) * 0.5f >= 122f
    }

    internal fun paritySeparation(cells: IntArray): Float {
        val m = classColors(cells)
        return colorDist(m[0], m[1])
    }

    private fun classify(cells: IntArray): Pair<Int, Float> {
        val m = classColors(cells)
        val sep = colorDist(m[0], m[1])
        val thresh = max(12f, sep * 0.34f)
        val threshSq = thresh * thresh
        var inl = 0
        for (i in 0 until 64) {
            if (colorDistSq(cells[i], m[((i / 8) + (i % 8)) and 1]) <= threshSq) inl++
        }
        return inl to sep
    }

    // -------------------------------------------------------------------------
    // Aday Üretici A: 7-çizgili comb filter (sınır çizgisiz ve 32 taşlı tahtalar dahil)
    // -------------------------------------------------------------------------

    private fun collectCombSeeds(f: Frame, out: MutableList<Cand>) {
        val scale = max(1f, min(f.width, f.height) / SMALL_COMB.toFloat())
        val ds = shrink(f, scale)
        val dw = ds.width
        val dh = ds.height
        val gx = FloatArray(dw * dh)
        val gy = FloatArray(dw * dh)

        for (y in 0 until dh) {
            val row = y * dw
            for (x in 1 until dw) {
                gx[row + x] = min(85f, colorDistL1(ds.pixels[row + x - 1], ds.pixels[row + x]).toFloat())
            }
        }
        for (y in 1 until dh) {
            val row = y * dw
            val up = (y - 1) * dw
            for (x in 0 until dw) {
                gy[row + x] = min(85f, colorDistL1(ds.pixels[up + x], ds.pixels[row + x]).toFloat())
            }
        }

        val minDim = min(dw, dh)
        val minCell = minDim * 0.38f / 8f
        val maxCell = minDim * 1.00f / 8f
        val profile = FloatArray(max(dw, dh))

        val bandH = max(24, (minDim * 0.28f).toInt())
        val bandStep = max(14, bandH / 2)
        val found = ArrayList<Cand>(12)

        var yStart = 0
        while (yStart + bandH <= dh) {
            for (x in 0 until dw) {
                var sum = 0f
                var y = yStart
                var cnt = 0
                while (y < yStart + bandH) {
                    sum += gx[y * dw + x]
                    cnt++
                    y += 2
                }
                profile[x] = if (cnt > 0) sum / cnt else 0f
            }
            val topX = bestComb1D(profile, dw, minCell, maxCell, 0.7f)
            if (topX != null) {
                val x0 = topX.first
                val cell = topX.second
                val topY = bestYComb(gy, dw, dh, x0, cell, yStart + bandH * 0.5f, profile)
                if (topY != null) {
                    found.add(Cand(topX.third + topY.second, x0 * scale, topY.first * scale, cell * 8f * scale))
                }
            }
            yStart += bandStep
        }

        // Dikey telefonda tam/yakın genişlikte hızlı yedek tarama
        if (dw <= dh) {
            for (m in intArrayOf(0, 2, 5, 8, 12, 16)) {
                val cell = (dw - m * 2f) / 8f
                if (cell in minCell..maxCell) {
                    val topY = bestYComb(gy, dw, dh, m.toFloat(), cell, dh * 0.5f, profile)
                    if (topY != null) {
                        found.add(Cand(topY.second * 1.2f, m * scale, topY.first * scale, cell * 8f * scale))
                    }
                }
            }
        }

        found.sortByDescending { it.score }
        for (i in 0 until min(8, found.size)) out.add(found[i])
    }

    private fun bestComb1D(
        profile: FloatArray,
        len: Int,
        minCell: Float,
        maxCell: Float,
        step: Float
    ): Triple<Float, Float, Float>? {
        var best = 5.5f
        var bx = 0f
        var bc = 0f
        var cell = minCell
        while (cell <= maxCell) {
            val maxStart = (len - 8f * cell).toInt()
            var start = 0
            val sStep = max(1, (cell * 0.14f).toInt())
            while (start <= maxStart) {
                var peak = 0f
                var valley = 0f
                for (k in 1..7) {
                    val px = (start + k * cell).roundToInt().coerceIn(0, len - 1)
                    var p = profile[px]
                    if (px > 0 && profile[px - 1] > p) p = profile[px - 1]
                    if (px < len - 1 && profile[px + 1] > p) p = profile[px + 1]
                    peak += p
                }
                for (k in 0..7) {
                    val vx = (start + (k + 0.5f) * cell).roundToInt().coerceIn(0, len - 1)
                    valley += profile[vx]
                }
                val score = (peak / 7f) - 1.15f * (valley / 8f)
                if (score > best) {
                    best = score
                    bx = start.toFloat()
                    bc = cell
                }
                start += sStep
            }
            cell += step
        }
        return if (bc > 0f) Triple(bx, bc, best) else null
    }

    private fun bestYComb(
        gy: FloatArray,
        dw: Int,
        dh: Int,
        x0: Float,
        cell: Float,
        yHintCenter: Float,
        profile: FloatArray
    ): Pair<Float, Float>? {
        val span = 8f * cell
        val maxY = (dh - span).toInt()
        if (maxY < 0) return null
        val xs = x0.toInt().coerceIn(0, dw - 1)
        val xe = (x0 + span).toInt().coerceIn(xs + 1, dw)
        val step = max(2, (xe - xs) / 24)

        for (y in 0 until dh) {
            val row = y * dw
            var sum = 0f
            var cnt = 0
            var x = xs + 1
            while (x < xe - 1) {
                sum += gy[row + x]
                cnt++
                x += step
            }
            profile[y] = if (cnt > 0) sum / cnt else 0f
        }

        val yFrom = max(0, (yHintCenter - span * 0.90f).toInt())
        val yTo = min(maxY, (yHintCenter + span * 0.40f).toInt())
        val yStep = max(1, (cell * 0.08f).toInt())
        var best = 3.8f
        var by = 0
        var y = yFrom
        while (y <= yTo) {
            var peak = 0f
            var valley = 0f
            for (k in 1..7) {
                val py = (y + k * cell).roundToInt().coerceIn(0, dh - 1)
                var p = profile[py]
                if (py > 0 && profile[py - 1] > p) p = profile[py - 1]
                if (py < dh - 1 && profile[py + 1] > p) p = profile[py + 1]
                peak += p
            }
            for (k in 0..7) {
                val vy = (y + (k + 0.5f) * cell).roundToInt().coerceIn(0, dh - 1)
                valley += profile[vy]
            }
            val score = (peak / 7f) - 1.15f * (valley / 8f)
            if (score > best) {
                best = score
                by = y
            }
            y += yStep
        }
        return if (best > 3.8f) by.toFloat() to best else null
    }

    // -------------------------------------------------------------------------
    // Aday Üretici B: Klasik dama parite taraması (bulanık çizgilerde garanti bulucu)
    // -------------------------------------------------------------------------

    private fun collectCheckerSeeds(f: Frame, out: MutableList<Cand>) {
        val k = max(1f, min(f.width, f.height) / SMALL_CHECK.toFloat())
        val small = shrink(f, k)
        val w = small.width
        val h = small.height
        val cells = IntArray(64)
        val off = Array(8) { IntArray(2) }
        val found = ArrayList<Cand>(12)
        val minSide = min(w, h)
        var s = (minSide * 0.40f).toInt()
        while (s <= minSide) {
            val c = s / 8f
            for (i in 0 until 8) {
                off[i][0] = ((i + 0.14f) * c).toInt()
                off[i][1] = ((i + 0.86f) * c).toInt()
            }
            var y = 0
            while (y + s <= h) {
                var x = 0
                while (x + s <= w) {
                    var hits = 0
                    var p = 0
                    while (p < PROBE.size) {
                        val py = y + ((PROBE[p] + 0.5f) * c).toInt()
                        val q = PROBE[p + 1]
                        if (colorDistSq(small.at(x + off[q][0], py), small.at(x + off[q + 1][0], py)) > SEP_SQ_PROBE) {
                            hits++
                        }
                        p += 2
                    }
                    if (hits >= 5) {
                        for (r in 0 until 8) for (q in 0 until 8) {
                            val cx0 = x + off[q][0]; val cx1 = x + off[q][1]
                            val cy0 = y + ((r + 0.35f) * c).toInt(); val cy1 = y + ((r + 0.65f) * c).toInt()
                            cells[r * 8 + q] = median4(
                                small.at(cx0, cy0), small.at(cx1, cy0), small.at(cx0, cy1), small.at(cx1, cy1)
                            )
                        }
                        val (inl, sep) = classify(cells)
                        if (sep >= 18f && inl >= 46) {
                            found.add(Cand(inl * 10f + sep * 0.4f + s * 0.1f, x * k, y * k, s * k))
                        }
                    }
                    x += 2
                }
                y += 2
            }
            s += 4
        }
        found.sortByDescending { it.score }
        for (i in 0 until min(8, found.size)) out.add(found[i])
    }

    // -------------------------------------------------------------------------
    // Alt-piksel Huber IRLS Izgara Oturtma
    // -------------------------------------------------------------------------

    private fun refineFit(
        f: Frame,
        x0: Float,
        y0: Float,
        w0: Float,
        h0: Float,
        strict: Boolean
    ): Fit? {
        if (w0 < 64f || h0 < 64f) return null
        val qCells = backgrounds(f, x0, y0, w0, h0)
        val (qInl, qSep) = classify(qCells)
        if (qInl < 30 || qSep < 14f) return null

        var ox = x0
        var oy = y0
        var cw = w0 / 8f
        var ch = h0 / 8f
        var rmse = 0f

        // 2 geçiş: kaba yakalama -> sıkı alt-piksel oturtma
        for (pass in 0..1) {
            val rad = if (pass == 0) max(6, (min(cw, ch) * 0.28f).toInt()) else max(4, (min(cw, ch) * 0.12f).toInt())
            val xFit = fitAxisHuber(f, vertical = true, initOrigin = ox, initCell = cw, crossOrigin = oy, crossCell = ch, radiusPx = rad)
                ?: return null
            val yFit = fitAxisHuber(f, vertical = false, initOrigin = oy, initCell = ch, crossOrigin = xFit.origin, crossCell = xFit.cell, radiusPx = rad)
                ?: return null
            ox = xFit.origin
            oy = yFit.origin
            cw = xFit.cell
            ch = yFit.cell
            rmse = sqrt(0.5f * (xFit.rmse * xFit.rmse + yFit.rmse * yFit.rmse))
        }

        val aspect = cw / ch
        if (aspect !in 0.90f..1.11f) return null
        val fw = cw * 8f
        val fh = ch * 8f
        if (ox < -10f || oy < -10f || ox + fw > f.width + 10f || oy + fh > f.height + 10f) return null

        val cells = backgrounds(f, ox, oy, fw, fh)
        val (inl, sep) = classify(cells)
        val minInl = if (strict) 46 else 38
        val minSep = if (strict) 19f else 16f
        if (inl < minInl || sep < minSep) return null

        val edgeRatio = quickInternalEdgeRatio(f, ox, oy, fw, fh, sep)
        if (edgeRatio < if (strict) 0.50f else 0.36f) return null

        val m = classColors(cells)
        val extScore = exteriorTerminationScore(f, ox, oy, cw, ch, m[0], m[1], max(14f, sep * 0.38f))
        val geomBonus = (1f - (rmse / max(1f, min(cw, ch) * 0.08f))).coerceIn(0f, 1f)
        val score = ((inl / 64f).pow(3) * 0.48f + edgeRatio * 0.30f + extScore * 0.14f + geomBonus * 0.08f) *
            min(sep, 90f)
        return Fit(score, ox, oy, fw, fh, rmse, isLightTheme(cells))
    }

    /**
     * 9 ızgara çizgisini (k=0..8) simetrik sınır farkıyla bulup parabolik tepe + 4 iterasyon Huber IRLS
     * ile doğrusal modele (origin + k * cell) oturtur.
     */
    private fun fitAxisHuber(
        f: Frame,
        vertical: Boolean,
        initOrigin: Float,
        initCell: Float,
        crossOrigin: Float,
        crossCell: Float,
        radiusPx: Int
    ): AxisFit? {
        val profLen = radiusPx * 2 + 3
        val profile = FloatArray(profLen)
        val linePos = DoubleArray(9)
        val lineW = DoubleArray(9)
        val axisLimit = if (vertical) f.width else f.height
        val crossLimit = if (vertical) f.height else f.width
        var valid = 0

        for (k in 0..8) {
            val expected = initOrigin + k * initCell
            val centerIdx = expected.roundToInt()
            // İç çizgiler (k=1..7) kenarlıksız tahtalarda bile güvenilirdir.
            val priorW = if (k == 0 || k == 8) 0.40 else 1.0

            var maxVal = 0f
            var maxIdx = radiusPx + 1
            var sumVal = 0f
            var bins = 0

            for (idx in 0 until profLen) {
                val pos = centerIdx - radiusPx - 1 + idx
                if (pos !in 2 until (axisLimit - 2)) {
                    profile[idx] = 0f
                    continue
                }
                var energy = 0f
                var hits = 0
                for (c in 0..7) {
                    val cBase = crossOrigin + c * crossCell
                    for (t in LINE_T) {
                        val cp = (cBase + t * crossCell).roundToInt()
                        if (cp in 1 until (crossLimit - 1)) {
                            val d1 = if (vertical) {
                                colorDistL1(f.pixels[cp * f.width + (pos - 1)], f.pixels[cp * f.width + pos])
                            } else {
                                colorDistL1(f.pixels[(pos - 1) * f.width + cp], f.pixels[pos * f.width + cp])
                            }
                            val d2 = if (vertical) {
                                colorDistL1(f.pixels[cp * f.width + (pos - 2)], f.pixels[cp * f.width + (pos + 1)])
                            } else {
                                colorDistL1(f.pixels[(pos - 2) * f.width + cp], f.pixels[(pos + 1) * f.width + cp])
                            }
                            energy += min(115f, d1 * 0.72f + d2 * 0.28f)
                            hits++
                        }
                    }
                }
                val avg = if (hits > 0) energy / hits else 0f
                profile[idx] = avg
                sumVal += avg
                bins++
                if (idx in 1 until (profLen - 1) && avg > maxVal) {
                    maxVal = avg
                    maxIdx = idx
                }
            }

            val mean = if (bins > 0) sumVal / bins else 0f
            val prom = maxVal - mean
            if (maxVal >= 7.0f && prom >= 2.0f) {
                val l = profile[maxIdx - 1].toDouble()
                val cVal = profile[maxIdx].toDouble()
                val r = profile[maxIdx + 1].toDouble()
                val denom = l - 2.0 * cVal + r
                val sub = if (abs(denom) > 1e-6 && denom < 0.0) {
                    (0.5 * (l - r) / denom).coerceIn(-0.5, 0.5)
                } else 0.0
                linePos[k] = (centerIdx - radiusPx - 1 + maxIdx) + sub
                lineW[k] = priorW * (prom / 24.0).coerceIn(0.4, 2.0)
                valid++
            } else {
                linePos[k] = expected.toDouble()
                lineW[k] = 0.0
            }
        }
        if (valid < 5) return null

        val delta = max(1.2, initCell * 0.025)
        val w = DoubleArray(9) { lineW[it] }
        var slope = initCell.toDouble()
        var intercept = initOrigin.toDouble()

        repeat(4) {
            var sw = 0.0; var sk = 0.0; var sk2 = 0.0; var sy = 0.0; var sky = 0.0
            for (k in 0..8) {
                val wk = w[k]
                if (wk <= 0.0) continue
                sw += wk; sk += wk * k; sk2 += wk * k * k
                sy += wk * linePos[k]; sky += wk * k * linePos[k]
            }
            val det = sw * sk2 - sk * sk
            if (abs(det) < 1e-6) return null
            slope = (sw * sky - sk * sy) / det
            intercept = (sy - slope * sk) / sw

            for (k in 0..8) {
                val baseW = lineW[k]
                val res = abs(linePos[k] - (intercept + slope * k))
                w[k] = when {
                    baseW <= 0.0 -> 0.0
                    res > delta -> baseW * (delta / res)
                    else -> baseW
                }
            }
        }

        if (slope < 8.0 || abs(slope - initCell) > initCell * 0.16) return null
        var sqErr = 0.0
        var cnt = 0
        for (k in 0..8) {
            if (lineW[k] > 0.0) {
                val r = linePos[k] - (intercept + slope * k)
                sqErr += r * r
                cnt++
            }
        }
        val rmse = if (cnt > 0) sqrt(sqErr / cnt).toFloat() else 0f
        return AxisFit(intercept.toFloat(), slope.toFloat(), rmse)
    }

    private fun quickInternalEdgeRatio(f: Frame, x: Float, y: Float, fw: Float, fh: Float, sep: Float): Float {
        val cw = fw / 8f
        val ch = fh / 8f
        val thresh = max(8f, sep * 0.24f)
        var hits = 0
        var total = 0
        for (k in 1..7) {
            val gx = (x + k * cw).roundToInt()
            val gy = (y + k * ch).roundToInt()
            for (c in 0..7 step 2) {
                val vy = (y + (c + 0.5f) * ch).roundToInt()
                if (gx in 2 until (f.width - 2) && vy in 0 until f.height) {
                    if (colorDist(f.pixels[vy * f.width + (gx - 2)], f.pixels[vy * f.width + (gx + 1)]) >= thresh) hits++
                    total++
                }
                val hx = (x + (c + 0.5f) * cw).roundToInt()
                if (hx in 0 until f.width && gy in 2 until (f.height - 2)) {
                    if (colorDist(f.pixels[(gy - 2) * f.width + hx], f.pixels[(gy + 1) * f.width + hx]) >= thresh) hits++
                    total++
                }
            }
        }
        return if (total > 0) hits.toFloat() / total else 0f
    }

    private fun exteriorTerminationScore(
        f: Frame,
        ox: Float,
        oy: Float,
        cw: Float,
        ch: Float,
        c0: Int,
        c1: Int,
        thresh: Float
    ): Float {
        var checked = 0
        var outside = 0
        for (c in 0..7) {
            val sx = (ox + (c + 0.5f) * cw).roundToInt()
            if (sx in 0 until f.width) {
                val yUp = (oy - 0.5f * ch).roundToInt()
                if (yUp in 0 until f.height) {
                    val exp = if (((-1 + c) and 1) == 0) c0 else c1
                    if (colorDist(f.pixels[yUp * f.width + sx], exp) > thresh) outside++
                    checked++
                }
                val yDn = (oy + 8.5f * ch).roundToInt()
                if (yDn in 0 until f.height) {
                    val exp = if (((8 + c) and 1) == 0) c0 else c1
                    if (colorDist(f.pixels[yDn * f.width + sx], exp) > thresh) outside++
                    checked++
                }
            }
            val sy = (oy + (c + 0.5f) * ch).roundToInt()
            if (sy in 0 until f.height) {
                val xL = (ox - 0.5f * cw).roundToInt()
                if (xL in 0 until f.width) {
                    val exp = if (((c - 1) and 1) == 0) c0 else c1
                    if (colorDist(f.pixels[sy * f.width + xL], exp) > thresh) outside++
                    checked++
                }
                val xR = (ox + 8.5f * cw).roundToInt()
                if (xR in 0 until f.width) {
                    val exp = if (((c + 8) and 1) == 0) c0 else c1
                    if (colorDist(f.pixels[sy * f.width + xR], exp) > thresh) outside++
                    checked++
                }
            }
        }
        return if (checked >= 8) outside.toFloat() / checked else 0.7f
    }

    private fun toRect(f: Frame, t: Fit): BoardRect {
        val maxW = f.width.toFloat()
        val maxH = f.height.toFloat()
        val fw = t.fWidth.coerceIn(64f, maxW)
        val fh = t.fHeight.coerceIn(64f, maxH)
        val fx = t.fx.coerceIn(0f, (maxW - fw).coerceAtLeast(0f))
        val fy = t.fy.coerceIn(0f, (maxH - fh).coerceAtLeast(0f))
        val size = min(((fw + fh) * 0.5f).roundToInt(), min(f.width, f.height)).coerceAtLeast(1)
        val x = fx.roundToInt().coerceIn(0, (f.width - size).coerceAtLeast(0))
        val y = fy.roundToInt().coerceIn(0, (f.height - size).coerceAtLeast(0))
        return BoardRect(
            x = x + f.originX,
            y = y + f.originY,
            size = size,
            fx = fx + f.originX,
            fy = fy + f.originY,
            fWidth = fw,
            fHeight = fh,
            rmsePx = t.rmse,
            isLightTheme = t.isLightTheme
        )
    }

    private fun shrink(f: Frame, k: Float): Frame {
        val w = max(1, (f.width / k).roundToInt())
        val h = max(1, (f.height / k).roundToInt())
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val y0 = (y * k).toInt()
            val y1 = max(y0 + 1, min(f.height, ((y + 1) * k).toInt()))
            for (x in 0 until w) {
                val x0 = (x * k).toInt()
                val x1 = max(x0 + 1, min(f.width, ((x + 1) * k).toInt()))
                var r = 0; var g = 0; var b = 0; var n = 0
                for (yy in y0 until y1) {
                    val row = yy * f.width
                    for (xx in x0 until x1) {
                        val p = f.pixels[row + xx]
                        r += (p shr 16) and 255; g += (p shr 8) and 255; b += p and 255; n++
                    }
                }
                out[y * w + x] = (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
        return Frame(out, w, h)
    }
}
