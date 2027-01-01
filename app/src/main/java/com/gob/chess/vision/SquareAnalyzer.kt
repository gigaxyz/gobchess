package com.gob.chess.vision

import kotlin.math.abs

object SquareAnalyzer {
    internal const val SAMPLE_N = 14
    private const val INNER_AREA = 100f

    // 8 temiz yan-kenar pikseli (i=0 ve i=13, j=4,6,8,10): köşe koordinat ve taş uçlarından tamamen uzak
    private val EDGE_IDX = intArrayOf(56, 84, 112, 140, 69, 97, 125, 153)

    class PieceDiff(
        val diffCount: IntArray,
        val occA: FloatArray,
        val occB: FloatArray,
        val edgeSumA: IntArray,
        val edgeSumB: IntArray,
        val bodyLumA: FloatArray,
        val bodyLumB: FloatArray,
        val bodyCountA: IntArray,
        val bodyCountB: IntArray,
        val centroidXB: FloatArray = FloatArray(64) { 6.5f },
        val centroidYB: FloatArray = FloatArray(64) { 6.5f },
        val bgShift: FloatArray = FloatArray(64)
    ) {
        fun reversed(): PieceDiff = PieceDiff(
            diffCount = IntArray(64) { diffCount[63 - it] },
            occA = FloatArray(64) { occA[63 - it] },
            occB = FloatArray(64) { occB[63 - it] },
            edgeSumA = IntArray(64) { edgeSumA[63 - it] },
            edgeSumB = IntArray(64) { edgeSumB[63 - it] },
            bodyLumA = FloatArray(64) { bodyLumA[63 - it] },
            bodyLumB = FloatArray(64) { bodyLumB[63 - it] },
            bodyCountA = IntArray(64) { bodyCountA[63 - it] },
            bodyCountB = IntArray(64) { bodyCountB[63 - it] },
            centroidXB = FloatArray(64) { (SAMPLE_N - 1f) - centroidXB[63 - it] },
            centroidYB = FloatArray(64) { (SAMPLE_N - 1f) - centroidYB[63 - it] },
            bgShift = FloatArray(64) { bgShift[63 - it] }
        )
    }

    fun sample(f: Frame, r: BoardRect): IntArray {
        val cw = r.sqW
        val ch = r.sqH
        val x0 = r.fx - f.originX
        val y0 = r.fy - f.originY
        val out = IntArray(64 * SAMPLE_N * SAMPLE_N)
        var k = 0
        for (sq in 0 until 64) {
            val sx = x0 + (sq % 8) * cw
            val sy = y0 + (sq / 8) * ch
            for (j in 0 until SAMPLE_N) {
                val v = (j + 0.5f) / SAMPLE_N * 0.90f + 0.05f
                val fy = sy + v * ch - 0.5f
                for (i in 0 until SAMPLE_N) {
                    val u = (i + 0.5f) / SAMPLE_N * 0.90f + 0.05f
                    out[k++] = f.atBilinear(sx + u * cw - 0.5f, fy)
                }
            }
        }
        return out
    }

    /** Sıfır tahsisli hızlı fark kontrolü (sabit karede <0.05 ms çıkış). */
    fun hasAnyDiff(a: IntArray, b: IntArray): Boolean {
        val sqSize = SAMPLE_N * SAMPLE_N
        val limit = (sqSize * 0.05f).toInt()
        for (sq in 0 until 64) {
            var n = 0
            val start = sq * sqSize
            val end = start + sqSize
            for (k in start until end) {
                val p = a[k]
                val q = b[k]
                if (abs(((p shr 16) and 255) - ((q shr 16) and 255)) > 18 ||
                    abs(((p shr 8) and 255) - ((q shr 8) and 255)) > 18 ||
                    abs((p and 255) - (q and 255)) > 18
                ) {
                    if (++n > limit) return true
                }
            }
        }
        return false
    }

    fun changed(a: IntArray, b: IntArray): BooleanArray = BooleanArray(64) { sq ->
        var n = 0
        val start = sq * SAMPLE_N * SAMPLE_N
        val end = start + SAMPLE_N * SAMPLE_N
        for (k in start until end) {
            val p = a[k]
            val q = b[k]
            if (abs(((p shr 16) and 255) - ((q shr 16) and 255)) > 18 ||
                abs(((p shr 8) and 255) - ((q shr 8) and 255)) > 18 ||
                abs((p and 255) - (q and 255)) > 18
            ) n++
        }
        n > SAMPLE_N * SAMPLE_N * 0.05f
    }

    /**
     * Arka plandan arındırılmış fark analizi:
     * Son hamle vurgusu, şah kırmızı parlaması ve premove tonlarını yok sayarken gerçek taş değişimini yakalar.
     */
    fun pieceDiff(a: IntArray, b: IntArray): PieceDiff {
        val diffCount = IntArray(64)
        val occA = FloatArray(64)
        val occB = FloatArray(64)
        val edgeSumA = IntArray(64)
        val edgeSumB = IntArray(64)
        val bodyLumA = FloatArray(64)
        val bodyLumB = FloatArray(64)
        val bodyCountA = IntArray(64)
        val bodyCountB = IntArray(64)
        val centroidXB = FloatArray(64) { 6.5f }
        val centroidYB = FloatArray(64) { 6.5f }
        val bgShiftArr = FloatArray(64)

        val rBuf = IntArray(8)
        val gBuf = IntArray(8)
        val bBuf = IntArray(8)
        val bgTolSq = 23 * 23

        for (sq in 0 until 64) {
            val base = sq * SAMPLE_N * SAMPLE_N
            val bgA = medianEdgeColor(a, base, rBuf, gBuf, bBuf)
            val bgB = medianEdgeColor(b, base, rBuf, gBuf, bBuf)
            val bgAr = (bgA shr 16) and 255; val bgAg = (bgA shr 8) and 255; val bgAb = bgA and 255
            val bgBr = (bgB shr 16) and 255; val bgBg = (bgB shr 8) and 255; val bgBb = bgB and 255
            val bgShift = colorDist(bgA, bgB)
            bgShiftArr[sq] = bgShift

            val rawTol = (22f + bgShift * 0.35f).coerceAtMost(50f)
            val rawTolSq = (rawTol * rawTol).toInt()
            val subTol = (24f + bgShift * 0.16f).coerceAtMost(38f)
            val subTolSq = (subTol * subTol).toInt()

            var diffs = 0
            var cA = 0; var cB = 0
            var eA = 0; var eB = 0
            var sA = 0f; var sB = 0f
            var bcA = 0; var bcB = 0
            var sumXB = 0f; var sumYB = 0f; var sumWB = 0f

            for (j in 2..11) {
                val row = base + j * SAMPLE_N
                for (i in 2..11) {
                    val idx = row + i
                    val p = a[idx]
                    val q = b[idx]
                    val edgeA = localEdge(p, a[idx + 1], a[idx + SAMPLE_N])
                    val edgeB = localEdge(q, b[idx + 1], b[idx + SAMPLE_N])
                    val dBgA = colorDistSq(p, bgA)
                    val dBgB = colorDistSq(q, bgB)

                    val pIsFg = dBgA > bgTolSq || edgeA >= 25
                    val qIsFg = dBgB > bgTolSq || edgeB >= 25

                    if (edgeA >= 24) eA++
                    if (edgeB >= 24) eB++
                    if (pIsFg) {
                        cA++
                        if (edgeA < 22) { sA += lumaOf(p); bcA++ }
                    }
                    if (qIsFg) {
                        cB++
                        val w = if (edgeB >= 22) 1.5f else 1f
                        sumXB += i * w
                        sumYB += j * w
                        sumWB += w
                        if (edgeB < 22) { sB += lumaOf(q); bcB++ }
                    }

                    val hasEdge = edgeA >= 19 || edgeB >= 19
                    if (hasEdge) {
                        if (pIsFg != qIsFg) {
                            diffs++
                        } else if (pIsFg) {
                            val pr = ((p shr 16) and 255) - bgAr
                            val pg = ((p shr 8) and 255) - bgAg
                            val pb = (p and 255) - bgAb
                            val qr = ((q shr 16) and 255) - bgBr
                            val qg = ((q shr 8) and 255) - bgBg
                            val qb = (q and 255) - bgBb
                            val dr = pr - qr; val dg = pg - qg; val db = pb - qb
                            val subSq = dr * dr + dg * dg + db * db
                            if (subSq > subTolSq && colorDistSq(p, q) > rawTolSq) diffs++
                        }
                    }
                }
            }
            diffCount[sq] = diffs
            occA[sq] = cA / INNER_AREA
            occB[sq] = cB / INNER_AREA
            edgeSumA[sq] = eA
            edgeSumB[sq] = eB
            bodyCountA[sq] = bcA
            bodyCountB[sq] = bcB
            bodyLumA[sq] = if (bcA > 0) sA / bcA else 0f
            bodyLumB[sq] = if (bcB > 0) sB / bcB else 0f
            if (sumWB > 0f) {
                centroidXB[sq] = sumXB / sumWB
                centroidYB[sq] = sumYB / sumWB
            }
        }
        return PieceDiff(diffCount, occA, occB, edgeSumA, edgeSumB, bodyLumA, bodyLumB, bodyCountA, bodyCountB, centroidXB, centroidYB, bgShiftArr)
    }

    fun highlighted(f: Frame, r: BoardRect): BooleanArray {
        val cells = BoardLocator.backgrounds(
            f, r.fx - f.originX, r.fy - f.originY, r.fWidth, r.fHeight
        )
        val m = BoardLocator.classColors(cells)
        val sep = colorDist(m[0], m[1])
        val thresh = (sep * 0.42f).coerceIn(16f, 28f)
        return BooleanArray(64) {
            val base = m[((it / 8) + (it % 8)) and 1]
            colorDist(cells[it], base) > thresh || chromaShift(cells[it], base) > 15f
        }
    }

    internal fun medianEdgeColor(arr: IntArray, base: Int, r: IntArray, g: IntArray, b: IntArray): Int {
        for (k in 0 until 8) {
            val c = arr[base + EDGE_IDX[k]]
            r[k] = (c shr 16) and 255
            g[k] = (c shr 8) and 255
            b[k] = c and 255
        }
        r.sort(); g.sort(); b.sort()
        return (0xFF shl 24) or (((r[3] + r[4]) / 2) shl 16) or (((g[3] + g[4]) / 2) shl 8) or ((b[3] + b[4]) / 2)
    }

    internal fun localEdge(p: Int, right: Int, down: Int): Int {
        val dr = abs(((p shr 16) and 255) - ((right shr 16) and 255))
        val dg = abs(((p shr 8) and 255) - ((right shr 8) and 255))
        val db = abs((p and 255) - (right and 255))
        val xr = abs(((p shr 16) and 255) - ((down shr 16) and 255))
        val xg = abs(((p shr 8) and 255) - ((down shr 8) and 255))
        val xb = abs((p and 255) - (down and 255))
        return maxOf(maxOf(dr, dg, db), maxOf(xr, xg, xb))
    }
}
