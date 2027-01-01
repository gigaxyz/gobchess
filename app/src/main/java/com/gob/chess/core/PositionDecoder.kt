package com.gob.chess.core

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.Move
import kotlin.math.abs
import kotlin.math.ln

object PositionDecoder {
    const val CLASSES = ".PNBRQKpnbrqk"
    val START = expand("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR")
    private val CHAR_IDX = IntArray(128) { -1 }.also { a ->
        CLASSES.forEachIndexed { i, c -> a[c.code] = i }
    }

    private const val MIN_MARGIN = 3.0
    private const val MAX_MISMATCH = 2
    private const val RECORD_MISMATCH_SLACK = 2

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

    private fun moveSquares(uci: String, state: CharArray, outIdx: IntArray, outNew: CharArray): Int {
        val from = (7 - (uci[1] - '1')) * 8 + (uci[0] - 'a')
        val to = (7 - (uci[3] - '1')) * 8 + (uci[2] - 'a')
        val piece = state[from]
        outIdx[0] = from
        outNew[0] = '.'
        outIdx[1] = to
        outNew[1] = if (uci.length > 4) {
            if (piece.isUpperCase()) uci[4].uppercaseChar() else uci[4].lowercaseChar()
        } else {
            piece
        }
        // Geçerken alma (en passant): çapraz piyon boş kareye gidiyor
        if ((piece == 'P' || piece == 'p') && (from and 7) != (to and 7) && state[to] == '.') {
            outIdx[2] = (from and 56) + (to and 7)
            outNew[2] = '.'
            return 3
        }
        // Rok: şah 2 dosya hareket ediyor
        if ((piece == 'K' || piece == 'k') && abs((from and 7) - (to and 7)) == 2) {
            val rf: Int
            val rt: Int
            val rk: Char
            when (to) {
                62 -> { rf = 63; rt = 61; rk = 'R' }
                58 -> { rf = 56; rt = 59; rk = 'R' }
                6 -> { rf = 7; rt = 5; rk = 'r' }
                else -> { rf = 0; rt = 3; rk = 'r' }
            }
            outIdx[2] = rf; outNew[2] = '.'
            outIdx[3] = rt; outNew[3] = rk
            return 4
        }
        return 2
    }

    fun decode(current: Board, p: Array<FloatArray>, changed: BooleanArray?): List<Move>? {
        val logp = Array(64) { s -> DoubleArray(13) { ln(maxOf(p[s][it].toDouble(), 1e-6)) } }
        val before = expand(current.fen)
        val chars = before.toCharArray()
        val seen = argmax(p)

        var baseScore = 0.0
        var baseMismatch = 0
        for (s in 0 until 64) {
            val idx = CHAR_IDX[chars[s].code]
            baseScore += if (idx >= 0) logp[s][idx] else -13.8
            if (chars[s] != seen[s]) baseMismatch++
        }

        val found = HashMap<String, Pair<Double, List<Move>>>(64)
        fun record(score: Double, path: List<Move>, mismatch: Int) {
            if (mismatch > MAX_MISMATCH + RECORD_MISMATCH_SLACK) return
            val key = String(chars)
            val existing = found[key]
            if (existing == null || existing.second.size > path.size ||
                (existing.second.size == path.size && score > existing.first)
            ) {
                found[key] = score to path
            }
        }

        // 0-ply (değişmeden kalan konum)
        record(baseScore, emptyList(), baseMismatch)

        val board = Board().also { it.loadFromFen(current.fen) }
        val idx1 = IntArray(4)
        val new1 = CharArray(4)
        val old1 = CharArray(4)
        val idx2 = IntArray(4)
        val new2 = CharArray(4)
        val old2 = CharArray(4)

        val rootMoves = board.legalMoves()
        for (m1 in rootMoves) {
            val u1 = m1.toString().lowercase()
            if (u1.length < 4) continue
            val n1 = moveSquares(u1, chars, idx1, new1)
            val from1 = idx1[0]
            val to1 = idx1[1]

            // Güvenli dal budaması: karşı taraf aynı renkte boşaltılmış/rok karesini geri koyamaz
            if (changed != null) {
                if (!changed[from1]) continue
                if (n1 == 4 && (!changed[idx1[2]] || !changed[idx1[3]])) continue
                if (before[to1] == '.' && !changed[to1]) {
                    val p1 = chars[from1]
                    val isDoublePawn = (p1 == 'P' || p1 == 'p') && abs(from1 - to1) == 16
                    if (!isDoublePawn) continue
                }
            }

            var s1 = baseScore
            var mm1 = baseMismatch
            for (k in 0 until n1) {
                val sq = idx1[k]
                val o = chars[sq]
                val nw = new1[k]
                old1[k] = o
                if (o != nw) {
                    val oIdx = CHAR_IDX[o.code]
                    val nIdx = CHAR_IDX[nw.code]
                    s1 += (if (nIdx >= 0) logp[sq][nIdx] else -13.8) -
                        (if (oIdx >= 0) logp[sq][oIdx] else -13.8)
                    if (o == seen[sq]) mm1++ else if (nw == seen[sq]) mm1--
                    chars[sq] = nw
                }
            }

            // 1-ply adayı
            record(s1, listOf(m1), mm1)

            // 2-ply: yaprak katmanında hiç doMove/undoMove/fen tahsisi yok
            board.doMove(m1)
            val replyMoves = board.legalMoves()
            for (m2 in replyMoves) {
                val u2 = m2.toString().lowercase()
                if (u2.length < 4) continue
                val n2 = moveSquares(u2, chars, idx2, new2)
                var s2 = s1
                var mm2 = mm1
                for (k in 0 until n2) {
                    val sq = idx2[k]
                    val o = chars[sq]
                    val nw = new2[k]
                    old2[k] = o
                    if (o != nw) {
                        val oIdx = CHAR_IDX[o.code]
                        val nIdx = CHAR_IDX[nw.code]
                        s2 += (if (nIdx >= 0) logp[sq][nIdx] else -13.8) -
                            (if (oIdx >= 0) logp[sq][oIdx] else -13.8)
                        if (o == seen[sq]) mm2++ else if (nw == seen[sq]) mm2--
                        chars[sq] = nw
                    }
                }
                if (mm2 <= MAX_MISMATCH + RECORD_MISMATCH_SLACK) {
                    record(s2, listOf(m1, m2), mm2)
                }
                for (k in n2 - 1 downTo 0) chars[idx2[k]] = old2[k]
            }
            board.undoMove()
            for (k in n1 - 1 downTo 0) chars[idx1[k]] = old1[k]
        }

        var best: Map.Entry<String, Pair<Double, List<Move>>>? = null
        var second = Double.NEGATIVE_INFINITY
        for (e in found) {
            val b = best
            if (b == null || e.value.first > b.value.first) {
                if (b != null) second = b.value.first
                best = e
            } else if (e.value.first > second) {
                second = e.value.first
            }
        }
        val (placement, value) = best ?: return null
        if ((0 until 64).count { seen[it] != placement[it] } > MAX_MISMATCH) return null
        val moves = value.second
        if (moves.isEmpty()) return moves
        if (value.first - second < MIN_MARGIN) return null
        for (s in 0 until 64) {
            if (before[s] == placement[s]) continue
            if (p[s][CHAR_IDX[placement[s].code]] < 0.5f) return null
            if (changed != null && !changed[s]) return null
        }
        return moves
    }
}
