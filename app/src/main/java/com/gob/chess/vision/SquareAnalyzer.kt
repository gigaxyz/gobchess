package com.gob.chess.vision

import kotlin.math.abs

object SquareAnalyzer {
    private const val N = 14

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
        for (k in sq * N * N until (sq + 1) * N * N) {
            val p = a[k]
            val q = b[k]
            if (abs(((p shr 16) and 255) - ((q shr 16) and 255)) > 18 ||
                abs(((p shr 8) and 255) - ((q shr 8) and 255)) > 18 ||
                abs((p and 255) - (q and 255)) > 18
            ) n++
        }
        n > N * N * 0.05f
    }

    fun highlighted(f: Frame, r: BoardRect): BooleanArray {
        val cells = BoardLocator.backgrounds(
            f, (r.x - f.originX).toFloat(), (r.y - f.originY).toFloat(), r.size.toFloat()
        )
        val m = BoardLocator.classColors(cells)
        return BooleanArray(64) { colorDist(cells[it], m[(it / 8 + it % 8) % 2]) > 25f }
    }
}
