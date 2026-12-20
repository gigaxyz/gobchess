package com.gob.chess

import com.github.bhlangonijr.chesslib.Board

const val START = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"

fun expand(p: String): List<String> = p.split('/').map { r ->
    buildString { for (ch in r) if (ch.isDigit()) repeat(ch - '0') { append('.') } else append(ch) }
}

fun charAt(p: String, sq: String): Char {
    val ex = expand(p)
    val f = sq[0] - 'a'
    val rk = sq[1] - '1'
    return ex.getOrNull(7 - rk)?.getOrNull(f) ?: '.'
}

class Tracker(val white: Boolean) {
    var board: Board? = null

    private fun pl(b: Board) = b.fen.substringBefore(' ')

    private fun fromPlacement(p: String): Board? {
        val rows = p.split('/')
        if (rows.size != 8) return null
        if (p.count { it == 'K' } != 1 || p.count { it == 'k' } != 1) return null
        if (rows[0].any { it == 'P' || it == 'p' } || rows[7].any { it == 'P' || it == 'p' }) return null
        var c = ""
        if (charAt(p, "e1") == 'K') {
            if (charAt(p, "h1") == 'R') c += "K"
            if (charAt(p, "a1") == 'R') c += "Q"
        }
        if (charAt(p, "e8") == 'k') {
            if (charAt(p, "h8") == 'r') c += "k"
            if (charAt(p, "a8") == 'r') c += "q"
        }
        val fen = "$p ${if (white) "w" else "b"} ${c.ifEmpty { "-" }} - 0 1"
        return try { Board().also { it.loadFromFen(fen) } } catch (e: Exception) { null }
    }

    /** Yeni okunan yerlesimi izlenen oyuna isler. Gecerli bir tahta varsa true. */
    fun update(p: String): Boolean {
        val b = board
        if (p == START) { board = Board(); return true }
        if (b == null) { board = fromPlacement(p); return board != null }
        if (pl(b) == p) return true
        for (m1 in b.legalMoves()) {
            b.doMove(m1)
            if (pl(b) == p) return true
            b.undoMove()
        }
        for (m1 in b.legalMoves()) {
            b.doMove(m1)
            for (m2 in b.legalMoves()) {
                b.doMove(m2)
                if (pl(b) == p) return true
                b.undoMove()
            }
            b.undoMove()
        }
        board = fromPlacement(p)
        return board != null
    }
}
