package com.gob.chess

import com.gob.chess.core.GameTracker
import com.gob.chess.core.PositionDecoder
import com.gob.chess.vision.BoardLocator
import com.gob.chess.vision.Frame
import com.gob.chess.vision.SquareAnalyzer
import com.gob.chess.vision.TemplateCache
import org.junit.Assert.*
import org.junit.Test

class CoreLogicTest {

    private fun startProbs(): Array<FloatArray> {
        val s = PositionDecoder.START
        return Array(64) { sq ->
            val idx = PositionDecoder.CLASSES.indexOf(s[sq])
            FloatArray(13) { i -> if (i == idx) 0.99f else 0.01f / 12f }
        }
    }

    @Test
    fun trackerMaintainsContinuousMoveChainAndUndo() {
        val tracker = GameTracker()
        val init = tracker.accept(startProbs(), null, BooleanArray(64), true, true)
        assertTrue(init is GameTracker.Update.Position)
        val p0 = init as GameTracker.Update.Position
        assertTrue(p0.posCmd.startsWith("position fen "))

        val e4 = startProbs().also {
            it[52] = FloatArray(13) { i -> if (i == 0) 0.99f else 0.01f / 12f } // e2 empty
            it[36] = FloatArray(13) { i -> if (i == 1) 0.99f else 0.01f / 12f } // e4 P
        }
        val ch1 = BooleanArray(64).apply { this[52] = true; this[36] = true }
        val r1 = tracker.acceptMovesOnly(e4, ch1, "TPL") as GameTracker.Update.Position
        assertEquals("position startpos moves e2e4", r1.posCmd)

        val e5 = e4.map { it.copyOf() }.toTypedArray().also {
            it[12] = FloatArray(13) { i -> if (i == 0) 0.99f else 0.01f / 12f } // e7 empty
            it[28] = FloatArray(13) { i -> if (i == 7) 0.99f else 0.01f / 12f } // e5 p
        }
        val ch2 = BooleanArray(64).apply { this[12] = true; this[28] = true }
        val r2 = tracker.acceptMovesOnly(e5, ch2, "TPL") as GameTracker.Update.Position
        assertEquals("position startpos moves e2e4 e7e5", r2.posCmd)

        // Geri alma (e4'e dönüş) hamle zincirini doğru kesmeli
        val undo = tracker.accept(e4, null, BooleanArray(64), true, true) as GameTracker.Update.Position
        assertEquals("UNDO", undo.source)
        assertEquals("position startpos moves e2e4", undo.posCmd)
    }

    @Test
    fun locatorFindsSyntheticCheckerboard() {
        val w = 400; val h = 400
        val px = IntArray(w * h) { 0xFF101820.toInt() }
        val x0 = 40; val y0 = 60; val size = 320; val cell = size / 8
        for (y in y0 until y0 + size) {
            val r = (y - y0) / cell
            for (x in x0 until x0 + size) {
                val c = (x - x0) / cell
                px[y * w + x] = if ((r + c) % 2 == 0) 0xFFEEEED2.toInt() else 0xFF769656.toInt()
            }
        }
        val found = BoardLocator.locate(Frame(px, w, h))
        assertNotNull(found)
        assertEquals(x0.toFloat(), found!!.x.toFloat(), 6f)
        assertEquals(y0.toFloat(), found.y.toFloat(), 6f)
        assertEquals(size.toFloat(), found.size.toFloat(), 6f)
    }

    @Test
    fun templateCacheLearnsAndClassifiesDoubleMove() {
        val n = SquareAnalyzer.SAMPLE_N
        fun paintSample(boardStr: String): IntArray {
            val arr = IntArray(64 * n * n)
            for (sq in 0 until 64) {
                val light = ((sq / 8) + (sq % 8)) % 2 == 0
                val bg = if (light) 0xFFEEEED2.toInt() else 0xFF769656.toInt()
                val ch = boardStr[sq]
                val fg = when (ch) {
                    'P' -> 0xFFF8F8F8.toInt()
                    'p' -> 0xFF222222.toInt()
                    'N' -> 0xFFD9C7A7.toInt()
                    'n' -> 0xFF3E352F.toInt()
                    'R' -> 0xFFC5D5E4.toInt()
                    'r' -> 0xFF1D2C3A.toInt()
                    else -> if (ch.isUpperCase()) 0xFFE6E6FA.toInt() else 0xFF2F2F3F.toInt()
                }
                val base = sq * n * n
                for (j in 0 until n) for (i in 0 until n) {
                    val inside = ch != '.' && i in 4..9 && j in 4..9
                    arr[base + j * n + i] = if (inside) fg else bg
                }
            }
            return arr
        }

        val startArr = paintSample(PositionDecoder.START)
        val cache = TemplateCache()
        cache.learn(startArr, startProbs(), BooleanArray(64), blackAtBottom = false)
        assertTrue(cache.learnedCount() >= 10)

        // 1. e2e4 e7e5 çift hamlesi (4 kare değişti)
        val after = PositionDecoder.START.toCharArray().apply {
            this[52] = '.'; this[36] = 'P'
            this[12] = '.'; this[28] = 'p'
        }.let { String(it) }
        val afterArr = paintSample(after)
        assertTrue(SquareAnalyzer.hasAnyDiff(startArr, afterArr))

        val diff = SquareAnalyzer.pieceDiff(startArr, afterArr)
        val cls = cache.classifyChanged(afterArr, diff, PositionDecoder.START, blackAtBottom = false)
        assertNotNull(cls)
        assertEquals(after, PositionDecoder.argmax(cls!!))

        val tracker = GameTracker()
        tracker.accept(startProbs(), null, BooleanArray(64), true, true)
        val chMask = BooleanArray(64) { diff.diffCount[it] >= 5 }
        val res = tracker.acceptMovesOnly(cls, chMask, "TPL") as? GameTracker.Update.Position
        assertNotNull(res)
        assertEquals("position startpos moves e2e4 e7e5", res!!.posCmd)
    }
}
