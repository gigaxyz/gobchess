package com.gob.chess.core

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.Move
import kotlin.math.ln

object PositionDecoder {
    const val CLASSES = ".PNBRQKpnbrqk"
    val START = expand("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR")
    private val CHAR_IDX = IntArray(128) { -1 }.also { a ->
        CLASSES.forEachIndexed { i, c -> a[c.code] = i }
    }

    private const val MIN_MARGIN = 3.0
    private const val MAX_MISMATCH = 2

    fun expand(fen: String): String = buildString(64) {
        for (ch in fen) {
            if (ch == ' ') break
            when {
                ch in '1'..'8' -> repeat(ch - '0') { append('.') }
                ch != '/' -> append(ch)
            }
        }
    }

    fun argmax(p: Array<FloatArray>): String = String(CharArray(64) { sq ->
        var best = 0
        for (i in 1 until 13) if (p[sq][i] > p[sq][best]) best = i
        CLASSES[best]
    })

    fun decode(current: Board, p: Array<FloatArray>, changed: BooleanArray?): List<Move>? {
        val logp = Array(64) { s -> DoubleArray(13) { ln(maxOf(p[s][it].toDouble(), 1e-6)) } }
        val board = Board().also { it.loadFromFen(current.fen) }
        val found = HashMap<String, Pair<Double, List<Move>>>()
        val path = ArrayList<Move>(2)

        fun visit(depth: Int) {
            val placement = expand(board.fen)
            val existing = found[placement]
            if (existing == null || existing.second.size > path.size) {
                var score = 0.0
                for (s in 0 until 64) {
                    val idx = CHAR_IDX[placement[s].code]
                    score += if (idx >= 0) logp[s][idx] else -13.8
                }
                found[placement] = score to ArrayList(path)
            }
            if (depth == 0) return
            for (m in board.legalMoves()) {
                board.doMove(m); path.add(m)
                visit(depth - 1)
                path.removeAt(path.lastIndex); board.undoMove()
            }
        }
        visit(2)

        var best: Map.Entry<String, Pair<Double, List<Move>>>? = null
        var second = Double.NEGATIVE_INFINITY
        for (e in found) {
            val b = best
            if (b == null || e.value.first > b.value.first) {
                if (b != null) second = b.value.first
                best = e
            } else if (e.value.first > second) second = e.value.first
        }
        val (placement, value) = best ?: return null
        val seen = argmax(p)
        if ((0 until 64).count { seen[it] != placement[it] } > MAX_MISMATCH) return null
        val moves = value.second
        if (moves.isEmpty()) return moves
        if (value.first - second < MIN_MARGIN) return null
        val before = expand(current.fen)
        for (s in 0 until 64) {
            if (before[s] == placement[s]) continue
            if (p[s][CHAR_IDX[placement[s].code]] < 0.5f) return null
            if (changed != null && !changed[s]) return null
        }
        return moves
    }
}
