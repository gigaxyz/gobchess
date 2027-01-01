package com.gob.chess.core

import com.github.bhlangonijr.chesslib.Board

/**
 * Constrained decoding: project a noisy vision placement onto the nearest
 * legal successor of the previous board. Preserves castling, en-passant and
 * clocks because we only advance via doMove().
 */
object PositionRefiner {

    data class Refined(
        val board: Board,
        val plies: Int,
        val matchScore: Float,
        val changedSquares: Int
    )

    fun refine(
        previous: Board,
        observedPlacement: String,
        squareConf: FloatArray? = null,
        maxPlies: Int = 3
    ): Refined? {
        val target = expand(observedPlacement)
        if (target.length != 64) return null

        val prevPlacement = expand(previous.fen.substringBefore(' '))
        if (prevPlacement.length != 64) return null

        if (prevPlacement == target) {
            return Refined(copyBoard(previous), 0, 1f, 0)
        }

        val prevPieces = prevPlacement.count { it != '.' }
        val obsPieces = target.count { it != '.' }
        if (obsPieces > prevPieces) return null
        if (prevPieces - obsPieces > maxPlies) return null

        data class Node(val board: Board, val depth: Int)

        val queue = ArrayDeque<Node>()
        queue.add(Node(copyBoard(previous), 0))

        var best: Refined? = null
        val seen = HashSet<String>()
        seen.add(prevPlacement)

        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (node.depth >= maxPlies) continue

            for (m in node.board.legalMoves()) {
                val next = copyBoard(node.board)
                next.doMove(m)
                val p = expand(next.fen.substringBefore(' '))
                if (p.length != 64) continue

                if (p == target) {
                    return Refined(next, node.depth + 1, 1f, hamming(p, prevPlacement))
                }

                val score = matchScore(p, target, squareConf)
                if (score >= 0.90f || (score >= 0.84f && node.depth == 0)) {
                    if (best == null || score > best.matchScore ||
                        (kotlin.math.abs(score - best.matchScore) < 1e-4f && node.depth + 1 < best.plies)
                    ) {
                        best = Refined(next, node.depth + 1, score, hamming(p, prevPlacement))
                    }
                }

                if (node.depth + 1 < maxPlies && p !in seen) {
                    seen.add(p)
                    queue.add(Node(next, node.depth + 1))
                }
            }
        }
        return best
    }

    private fun matchScore(candidate: String, observed: String, conf: FloatArray?): Float {
        var score = 0f
        var weight = 0f
        for (i in 0 until 64) {
            val w = (conf?.getOrElse(i) { 0.7f } ?: 0.7f).coerceIn(0.12f, 1f)
            weight += w
            if (candidate[i] == observed[i]) score += w
        }
        return if (weight > 0f) score / weight else 0f
    }

    private fun hamming(a: String, b: String): Int {
        var d = 0
        for (i in a.indices) if (a[i] != b[i]) d++
        return d
    }

    fun expand(placement: String): String {
        val sb = StringBuilder(64)
        for (row in placement.split('/')) {
            for (ch in row) {
                if (ch in '1'..'8') repeat(ch - '0') { sb.append('.') }
                else sb.append(ch)
            }
        }
        return if (sb.length == 64) sb.toString() else ""
    }

    private fun copyBoard(b: Board): Board = Board().also { it.loadFromFen(b.fen) }
}
