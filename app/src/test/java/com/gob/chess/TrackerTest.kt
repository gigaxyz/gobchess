package com.gob.chess

import com.gob.chess.core.GameTracker
import com.gob.chess.core.PositionDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Model yerine elle kurulan olasılıklarla hamle takibi. */
class TrackerTest {
    private val start = PositionDecoder.START
    private val e4 = PositionDecoder.expand("rnbqkbnr/pppppppp/8/8/4P3/8/PPPP1PPP/RNBQKBNR")
    private val e4e5 = PositionDecoder.expand("rnbqkbnr/pppp1ppp/8/4p3/4P3/8/PPPP1PPP/RNBQKBNR")

    private fun probs(board: String) = Array(64) { s ->
        FloatArray(13) { c -> if (PositionDecoder.CLASSES[c] == board[s]) 0.99f else 0.01f / 12f }
    }

    private fun GameTracker.see(board: String) =
        accept(probs(board), null, BooleanArray(64), bottomIsWhite = true, confirmed = false)

    private fun started() = GameTracker().also { it.see(start) }

    @Test fun oneMove() {
        val t = started()
        assertTrue(t.see(e4) is GameTracker.Update.Position)
        assertEquals(e4, t.placement)
    }

    @Test fun twoMovesBetweenFrames() {
        val t = started()
        t.see(e4e5)
        assertEquals(e4e5, t.placement)
    }

    @Test fun oneMisreadSquareInventsNoMove() {
        val t = started()
        val noisy = start.toCharArray().also { it[52] = '.' }
        t.see(String(noisy))
        assertEquals(start, t.placement)
    }

    @Test fun takeBack() {
        val t = started()
        t.see(e4)
        t.see(e4e5)
        val u = t.see(e4)
        assertTrue(u is GameTracker.Update.Position && u.posCmd.endsWith("moves e2e4"))
        assertEquals(e4, t.placement)
    }

    @Test fun newGame() {
        val t = started()
        t.see(e4)
        t.see(start)
        assertEquals(start, t.placement)
    }
}
