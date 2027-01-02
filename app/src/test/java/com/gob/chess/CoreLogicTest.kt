package com.gob.chess

import com.github.bhlangonijr.chesslib.Board
import com.gob.chess.core.GameTracker
import com.gob.chess.core.PositionDecoder
import com.gob.chess.vision.BoardLocator
import com.gob.chess.vision.Frame
import com.gob.chess.vision.OneEuroFilter
import com.gob.chess.vision.SquareAnalyzer
import com.gob.chess.vision.TemplateCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CoreLogicTest {

    private fun probsOf(placement: String): Array<FloatArray> = Array(64) { sq ->
        val idx = PositionDecoder.CLASSES.indexOf(placement[sq])
        FloatArray(13) { i -> if (i == idx) 0.99f else 0.01f / 12f }
    }

    private fun startProbs(): Array<FloatArray> = probsOf(PositionDecoder.START)

    @Test
    fun trackerMaintainsContinuousMoveChainAndUndo() {
        val tracker = GameTracker()
        val init = tracker.accept(startProbs(), null, BooleanArray(64), true, true)
        assertTrue("Beklenen Position, gelen: $init", init is GameTracker.Update.Position)
        val p0 = init as GameTracker.Update.Position
        assertTrue(p0.posCmd.startsWith("position fen "))

        val e4 = startProbs().also {
            it[52] = FloatArray(13) { i -> if (i == 0) 0.99f else 0.01f / 12f }
            it[36] = FloatArray(13) { i -> if (i == 1) 0.99f else 0.01f / 12f }
        }
        val ch1 = BooleanArray(64).apply { this[52] = true; this[36] = true }
        val r1 = tracker.acceptMovesOnly(e4, ch1, "TPL") as GameTracker.Update.Position
        assertEquals("position startpos moves e2e4", r1.posCmd)

        val e5 = e4.map { it.copyOf() }.toTypedArray().also {
            it[12] = FloatArray(13) { i -> if (i == 0) 0.99f else 0.01f / 12f }
            it[28] = FloatArray(13) { i -> if (i == 7) 0.99f else 0.01f / 12f }
        }
        val ch2 = BooleanArray(64).apply { this[12] = true; this[28] = true }
        val r2 = tracker.acceptMovesOnly(e5, ch2, "TPL") as GameTracker.Update.Position
        assertEquals("position startpos moves e2e4 e7e5", r2.posCmd)

        val undo = tracker.accept(e4, null, BooleanArray(64), true, true)
        assertTrue("Beklenen Position (UNDO), gelen: $undo", undo is GameTracker.Update.Position)
        val undoPos = undo as GameTracker.Update.Position
        assertEquals("UNDO", undoPos.source)
        assertEquals("position startpos moves e2e4", undoPos.posCmd)
    }

    @Test
    fun trackerHandlesEnPassantFastMove() {
        // En passant hakkı yalnızca gerçek hamle zincirinden (d7d5 sonrası) doğar;
        // tek kare görüntüsünden (accept) '-' olarak başlar.
        val tracker = GameTracker()
        val init = tracker.accept(startProbs(), null, BooleanArray(64), true, true)
        assertTrue(init is GameTracker.Update.Position)

        val steps = listOf(
            "rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR" to intArrayOf(52, 36), // e2e4
            "rnbqkbnr/1ppppppp/p7/8/4P3/8/PPPP1PPP/RNBQKBNR" to intArrayOf(8, 16),  // a7a6
            "rnbqkbnr/1ppppppp/p7/4P3/8/8/PPPP1PPP/RNBQKBNR" to intArrayOf(36, 28), // e4e5
            "rnbqkbnr/1pp1pppp/p7/3pP3/8/8/PPPP1PPP/RNBQKBNR" to intArrayOf(11, 27) // d7d5
        )
        for ((placement, sqs) in steps) {
            val ch = BooleanArray(64).apply { sqs.forEach { this[it] = true } }
            val step = tracker.acceptMovesOnly(probsOf(PositionDecoder.expand(placement)), ch, "TPL")
            assertTrue("Ara hamle başarısız ($placement): $step", step is GameTracker.Update.Position)
        }

        // e5 (sq 28) -> d6 (sq 19), d5 (sq 27) boşalır
        val diff = SquareAnalyzer.PieceDiff(
            diffCount = IntArray(64).apply { this[28] = 18; this[19] = 18; this[27] = 18 },
            occA = FloatArray(64).apply { this[28] = 0.35f; this[27] = 0.35f },
            occB = FloatArray(64).apply { this[19] = 0.35f },
            edgeSumA = IntArray(64).apply { this[28] = 14; this[27] = 14 },
            edgeSumB = IntArray(64).apply { this[19] = 14 },
            bodyLumA = FloatArray(64).apply { this[28] = 220f },
            bodyLumB = FloatArray(64).apply { this[19] = 215f },
            bodyCountA = IntArray(64).apply { this[28] = 12 },
            bodyCountB = IntArray(64).apply { this[19] = 12 }
        )
        val res = tracker.tryFastMove(diff)
        assertTrue("Beklenen FAST-EP Position, gelen: $res", res is GameTracker.Update.Position)
        val pos = res as GameTracker.Update.Position
        assertEquals("FAST-EP", pos.source)
        assertTrue(pos.posCmd.endsWith("e5d6"))
    }

    @Test
    fun positionDecoderPrunesAndFindsPromotionAndCastle() {
        // Rok testi (e1g1 + h1f1)
        val castleFen = "r3k2r/8/8/8/8/8/8/R3K2R w KQkq - 0 1"
        val castleBoard = Board().also { it.loadFromFen(castleFen) }
        val afterCastle = "r3k2r/8/8/8/8/8/8/R4RK1"
        val chCastle = BooleanArray(64).apply {
            this[60] = true; this[61] = true; this[62] = true; this[63] = true
        }
        val castleMoves = requireNotNull(PositionDecoder.decode(castleBoard, probsOf(PositionDecoder.expand(afterCastle)), chCastle))
        assertEquals(listOf("e1g1"), castleMoves.map { it.toString().lowercase() })

        // Terfi testi (a7a8q)
        val promoFen = "4k3/P7/8/8/8/8/8/4K3 w - - 0 1"
        val promoBoard = Board().also { it.loadFromFen(promoFen) }
        val afterPromo = "Q3k3/8/8/8/8/8/8/4K3"
        val chPromo = BooleanArray(64).apply { this[8] = true; this[0] = true }
        val promoMoves = requireNotNull(PositionDecoder.decode(promoBoard, probsOf(PositionDecoder.expand(afterPromo)), chPromo))
        assertEquals(listOf("a7a8q"), promoMoves.map { it.toString().lowercase() })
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
        val found = requireNotNull(BoardLocator.locate(Frame(px, w, h)))
        assertEquals(x0.toFloat(), found.fx, 3f)
        assertEquals(y0.toFloat(), found.fy, 3f)
        assertEquals(size.toFloat(), found.fWidth, 3f)
        assertEquals(size.toFloat(), found.fHeight, 3f)
        assertTrue(found.isLightTheme)
    }

    @Test
    fun oneEuroFilterSmoothsJitterAndTracksFastJump() {
        val f = OneEuroFilter(minCutoff = 0.70, beta = 0.16)
        val first = f.filter(100.0, 0L)
        assertEquals(100.0, first, 1e-6)
        val jitter = f.filter(101.0, 100L)
        assertTrue("1px titreme sönümlenmeli: $jitter", abs(jitter - 100.0) < 0.75)
        val jump = f.filter(160.0, 200L)
        assertTrue("Hızlı sıçrama yakalanmalı: $jump", jump > 135.0)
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
                val fg = if (ch.isUpperCase()) 0xFFFDFDFD.toInt() else 0xFF181818.toInt()
                val base = sq * n * n
                for (j in 0 until n) for (i in 0 until n) {
                    val inside = when (ch.uppercaseChar()) {
                        'P' -> i in 4..9 && j in 4..9
                        'N' -> i in 3..6 && j in 3..10
                        'B' -> i in 7..10 && j in 3..10
                        'R' -> i in 3..10 && j in 3..6
                        'Q' -> i in 3..10 && j in 7..10
                        'K' -> i in 3..10 && j in 3..10 && (i == 3 || i == 10 || j == 3 || j == 10)
                        else -> false
                    }
                    arr[base + j * n + i] = if (inside) fg else bg
                }
            }
            return arr
        }

        val startArr = paintSample(PositionDecoder.START)
        val cache = TemplateCache()
        cache.learn(startArr, startProbs(), BooleanArray(64), blackAtBottom = false)
        assertTrue(cache.learnedCount() >= 10)

        val after = PositionDecoder.START.toCharArray().apply {
            this[52] = '.'; this[36] = 'P'
            this[12] = '.'; this[28] = 'p'
        }.let { String(it) }
        val afterArr = paintSample(after)
        assertTrue(SquareAnalyzer.hasAnyDiff(startArr, afterArr))

        val diff = SquareAnalyzer.pieceDiff(startArr, afterArr)
        val cls = requireNotNull(cache.classifyChanged(afterArr, diff, PositionDecoder.START, blackAtBottom = false))
        assertEquals(after, PositionDecoder.argmax(cls))

        val tracker = GameTracker()
        tracker.accept(startProbs(), null, BooleanArray(64), true, true)
        val chMask = BooleanArray(64) { diff.diffCount[it] >= 5 }
        val res = requireNotNull(tracker.acceptMovesOnly(cls, chMask, "TPL") as? GameTracker.Update.Position)
        assertEquals("position startpos moves e2e4 e7e5", res.posCmd)
    }
}
