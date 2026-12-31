package com.gob.chess.vision

import kotlin.math.abs

object SquareAnalyzer {
    internal const val SAMPLE_N = 14
    private const val INNER_AREA = 100f

    class PieceDiff(
        val diffCount: IntArray,
        val occA: FloatArray,
        val occB: FloatArray,
        val edgeSumA: IntArray,
        val edgeSumB: IntArray,
        val bodyLumA: FloatArray,
        val bodyLumB: FloatArray,
        val bodyCountA: IntArray,
        val bodyCountB: IntArray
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
            bodyCountB = IntArray(64) { bodyCountB[63 - it] }
        )
    }

    // 8 kenar-orta piksel: köşe koordinat harflerinden (a..h, 1..8) ve taş merkezinden uzak
    private val EDGE_IDX = intArrayOf(70, 112, 83, 125, 5, 8, 187, 190)

    fun sample(f: Frame, r: BoardRect): IntArray {
        val c = r.size / 8f
        val x0 = r.x - f.originX
        val y0 = r.y - f.originY
        val out = IntArray(64 * SAMPLE_N * SAMPLE_N)
        var k = 0
        for (sq in 0 until 64) for (j in 0 until SAMPLE_N) for (i in 0 until SAMPLE_N) {
            val u = (i + 0.5f) / SAMPLE_N * 0.90f + 0.05f
            val v = (j + 0.5f) / SAMPLE_N * 0.90f + 0.05f
            out[k++] = f.at((x0 + (sq % 8 + u) * c).toInt(), (y0 + (sq / 8 + v) * c).toInt())
        }
        return out
    }

    /** Sıfır tahsisli hızlı fark kontrolü: idle karelerde gereksiz analizleri atlar. */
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

    /** Vurgu, solma ve şah çekme parlamalarını yok sayarak gerçek taş/siluet değişimini ölçer. */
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

        val rBuf = IntArray(8)
        val gBuf = IntArray(8)
        val bBuf = IntArray(8)
        val bgTolSq = 24 * 24

        for (sq in 0 until 64) {
            val base = sq * SAMPLE_N * SAMPLE_N
            val bgA = medianEdgeColor(a, base, rBuf, gBuf, bBuf)
            val bgB = medianEdgeColor(b, base, rBuf, gBuf, bBuf)
            val bgShift = colorDist(bgA, bgB)
            val pieceTol = (24f + bgShift * 0.45f).coerceAtMost(58f)
            val pieceTolSq = (pieceTol * pieceTol).toInt()

            var diffs = 0
            var cA = 0
            var cB = 0
            var eA = 0
            var eB = 0
            var sA = 0f
            var sB = 0f
            var bcA = 0
            var bcB = 0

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

                    val pIsFg = dBgA > bgTolSq || edgeA >= 26
                    val qIsFg = dBgB > bgTolSq || edgeB >= 26

                    if (edgeA >= 24) eA++
                    if (edgeB >= 24) eB++
                    if (pIsFg) {
                        cA++
                        if (edgeA < 22) { sA += luma(p); bcA++ }
                    }
                    if (qIsFg) {
                        cB++
                        if (edgeB < 22) { sB += luma(q); bcB++ }
                    }

                    val hasEdge = edgeA >= 20 || edgeB >= 20
                    if (hasEdge && (pIsFg != qIsFg || (pIsFg && qIsFg && colorDistSq(p, q) > pieceTolSq))) {
                        diffs++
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
        }
        return PieceDiff(diffCount, occA, occB, edgeSumA, edgeSumB, bodyLumA, bodyLumB, bodyCountA, bodyCountB)
    }

    fun highlighted(f: Frame, r: BoardRect): BooleanArray {
        val cells = BoardLocator.backgrounds(
            f, (r.x - f.originX).toFloat(), (r.y - f.originY).toFloat(), r.size.toFloat()
        )
        val m = BoardLocator.classColors(cells)
        return BooleanArray(64) { colorDist(cells[it], m[(it / 8 + it % 8) % 2]) > 25f }
    }

    internal fun medianEdgeColor(arr: IntArray, base: Int, r: IntArray, g: IntArray, b: IntArray): Int {
        for (k in 0 until 8) {
            val c = arr[base + EDGE_IDX[k]]
            r[k] = (c shr 16) and 255
            g[k] = (c shr 8) and 255
            b[k] = c and 255
        }
        r.sort(); g.sort(); b.sort()
        return (((r[3] + r[4]) / 2) shl 16) or (((g[3] + g[4]) / 2) shl 8) or ((b[3] + b[4]) / 2)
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

    private fun luma(c: Int): Float =
        ((c shr 16) and 255) * 0.299f + ((c shr 8) and 255) * 0.587f + (c and 255) * 0.114f
}
