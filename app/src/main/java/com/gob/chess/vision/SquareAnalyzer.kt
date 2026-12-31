package com.gob.chess.vision

import kotlin.math.abs

object SquareAnalyzer {
    private const val N = 14
    private const val INNER_AREA = 100f // 10x10 iç bölge (koordinat harfleri ve kenarlık dışı)

    class PieceDiff(
        val diffCount: IntArray,
        val occA: FloatArray,
        val occB: FloatArray,
        val fgLumA: FloatArray,
        val fgLumB: FloatArray,
        val fgCountA: IntArray,
        val fgCountB: IntArray,
        val bgLumA: FloatArray,
        val bgLumB: FloatArray
    ) {
        fun reversed(): PieceDiff = PieceDiff(
            diffCount = IntArray(64) { diffCount[63 - it] },
            occA = FloatArray(64) { occA[63 - it] },
            occB = FloatArray(64) { occB[63 - it] },
            fgLumA = FloatArray(64) { fgLumA[63 - it] },
            fgLumB = FloatArray(64) { fgLumB[63 - it] },
            fgCountA = IntArray(64) { fgCountA[63 - it] },
            fgCountB = IntArray(64) { fgCountB[63 - it] },
            bgLumA = FloatArray(64) { bgLumA[63 - it] },
            bgLumB = FloatArray(64) { bgLumB[63 - it] }
        )
    }

    fun sample(f: Frame, r: BoardRect): IntArray {
        val c = r.size / 8f
        val x0 = r.x - f.originX
        val y0 = r.y - f.originY
        val out = IntArray(64 * N * N)
        var k = 0
        for (sq in 0 until 64) for (j in 0 until N) for (i in 0 until N) {
            val u = (i + 0.5f) / N * 0.90f + 0.05f
            val v = (j + 0.5f) / N * 0.90f + 0.05f
            out[k++] = f.at((x0 + (sq % 8 + u) * c).toInt(), (y0 + (sq / 8 + v) * c).toInt())
        }
        return out
    }

    fun changed(a: IntArray, b: IntArray): BooleanArray = BooleanArray(64) { sq ->
        var n = 0
        val start = sq * N * N
        val end = start + N * N
        for (k in start until end) {
            val p = a[k]
            val q = b[k]
            if (abs(((p shr 16) and 255) - ((q shr 16) and 255)) > 18 ||
                abs(((p shr 8) and 255) - ((q shr 8) and 255)) > 18 ||
                abs((p and 255) - (q and 255)) > 18
            ) n++
        }
        n > N * N * 0.05f
    }

    /** Vurgu (highlight) renk değişimlerini yok sayarak gerçek taş/siluet değişimini ölçer. */
    fun pieceDiff(a: IntArray, b: IntArray): PieceDiff {
        val diffCount = IntArray(64)
        val occA = FloatArray(64)
        val occB = FloatArray(64)
        val fgLumA = FloatArray(64)
        val fgLumB = FloatArray(64)
        val fgCountA = IntArray(64)
        val fgCountB = IntArray(64)
        val bgLumA = FloatArray(64)
        val bgLumB = FloatArray(64)

        val bgTolSq = 22 * 22

        for (sq in 0 until 64) {
            val base = sq * N * N
            val bgA = median4(a[base], a[base + N - 1], a[base + (N - 1) * N], a[base + N * N - 1])
            val bgB = median4(b[base], b[base + N - 1], b[base + (N - 1) * N], b[base + N * N - 1])
            val bgShift = colorDist(bgA, bgB)
            val pieceTol = (22f + bgShift * 0.45f).coerceAtMost(55f)
            val pieceTolSq = (pieceTol * pieceTol).toInt()

            bgLumA[sq] = luma(bgA)
            bgLumB[sq] = luma(bgB)

            var diffs = 0
            var cA = 0
            var cB = 0
            var sA = 0f
            var sB = 0f

            for (j in 2..11) {
                val row = base + j * N
                for (i in 2..11) {
                    val p = a[row + i]
                    val q = b[row + i]
                    val pIsBg = colorDistSq(p, bgA) <= bgTolSq
                    val qIsBg = colorDistSq(q, bgB) <= bgTolSq
                    if (!pIsBg) { cA++; sA += luma(p) }
                    if (!qIsBg) { cB++; sB += luma(q) }
                    if ((pIsBg != qIsBg) || (!pIsBg && !qIsBg && colorDistSq(p, q) > pieceTolSq)) {
                        diffs++
                    }
                }
            }
            diffCount[sq] = diffs
            occA[sq] = cA / INNER_AREA
            occB[sq] = cB / INNER_AREA
            fgCountA[sq] = cA
            fgCountB[sq] = cB
            fgLumA[sq] = if (cA > 0) sA / cA else 0f
            fgLumB[sq] = if (cB > 0) sB / cB else 0f
        }
        return PieceDiff(diffCount, occA, occB, fgLumA, fgLumB, fgCountA, fgCountB, bgLumA, bgLumB)
    }

    fun highlighted(f: Frame, r: BoardRect): BooleanArray {
        val cells = BoardLocator.backgrounds(
            f, (r.x - f.originX).toFloat(), (r.y - f.originY).toFloat(), r.size.toFloat()
        )
        val m = BoardLocator.classColors(cells)
        return BooleanArray(64) { colorDist(cells[it], m[(it / 8 + it % 8) % 2]) > 25f }
    }

    private fun luma(c: Int): Float =
        ((c shr 16) and 255) * 0.299f + ((c shr 8) and 255) * 0.587f + (c and 255) * 0.114f
}
