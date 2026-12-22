package com.gob.chess

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Side

const val START = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"

fun expand(p: String): List<String> = p.split('/').map { r ->
    buildString {
        for (ch in r) {
            if (ch.isDigit()) repeat(ch - '0') { append('.') }
            else append(ch)
        }
    }
}

fun charAt(p: String, sq: String): Char {
    val ex = expand(p)
    val f = sq[0] - 'a'
    val rk = sq[1] - '1'
    return ex.getOrNull(7 - rk)?.getOrNull(f) ?: '.'
}

class Tracker {
    var board: Board? = null
    private var initialized = false

    private fun pl(b: Board) = b.fen.substringBefore(' ')

    fun update(p: String, initialSide: Side): Boolean {
        val b = board

        if (b == null) {
            if (initialized) return false

            return try {
                val candidate = if (p == START) {
                    Board()
                } else {
                    Board().also {
                        val turn = if (initialSide == Side.WHITE) "w" else "b"
                        it.loadFromFen("$p $turn - - 0 1")
                    }
                }
                board = candidate
                initialized = true
                true
            } catch (_: Exception) {
                board = null
                false
            }
        }

        if (pl(b) == p) return true

        val candidates = mutableSetOf<String>()

        for (m1 in b.legalMoves()) {
            b.doMove(m1)
            if (pl(b) == p) candidates.add(b.fen)
            b.undoMove()
        }

        for (m1 in b.legalMoves()) {
            b.doMove(m1)
            for (m2 in b.legalMoves()) {
                b.doMove(m2)
                if (pl(b) == p) candidates.add(b.fen)
                b.undoMove()
            }
            b.undoMove()
        }

        if (candidates.size != 1) {
            board = null
            return false
        }

        return try {
            board = Board().also { it.loadFromFen(candidates.first()) }
            true
        } catch (_: Exception) {
            board = null
            false
        }
    }
}
