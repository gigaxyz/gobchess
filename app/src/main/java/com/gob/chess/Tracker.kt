package com.gob.chess

import com.github.bhlangonijr.chesslib.Board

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

    private fun pl(b: Board) = b.fen.substringBefore(' ')

    fun update(p: String): Boolean {
        val b = board

        if (b == null && p == START) {
            board = Board()
            return true
        }

        // Oyun geçmişi bilinmiyorsa hamle sırası ve özel haklar tahmin edilmez.
        if (b == null) return false

        if (pl(b) == p) return true

        val candidates = mutableSetOf<String>()

        // Bir yasal hamle ilerlemesini dene.
        for (m1 in b.legalMoves()) {
            b.doMove(m1)
            if (pl(b) == p) candidates.add(b.fen)
            b.undoMove()
        }

        // İki yasal hamle ilerlemesini dene.
        for (m1 in b.legalMoves()) {
            b.doMove(m1)

            for (m2 in b.legalMoves()) {
                b.doMove(m2)
                if (pl(b) == p) candidates.add(b.fen)
                b.undoMove()
            }

            b.undoMove()
        }

        // Tek ve kesin bir oyun durumu bulunamadıysa takip sıfırlanır.
        if (candidates.size != 1) {
            board = null
            return false
        }

        return try {
            board = Board().also { it.loadFromFen(candidates.first()) }
            true
        } catch (e: Exception) {
            board = null
            false
        }
    }
}
