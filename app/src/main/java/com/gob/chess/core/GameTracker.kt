package com.gob.chess.core

import com.github.bhlangonijr.chesslib.Board
import com.gob.chess.util.AppLog
import kotlin.math.abs

class GameTracker {

    sealed class Update {
        class Position(val fen: String, val sideGuessed: Boolean) : Update()
        object Unchanged : Update()
        class Rejected(val reason: String) : Update()
    }

    private var board: Board? = null
    private val history = ArrayDeque<String>()

    val placement: String? get() = board?.let { PositionDecoder.expand(it.fen) }

    fun reset() { board = null; history.clear() }

    private fun sqName(i: Int) = "${'a' + (i % 8)}${'8' - (i / 8)}"

    fun accept(
        p: Array<FloatArray>, changed: BooleanArray?, marks: BooleanArray,
        bottomIsWhite: Boolean, confirmed: Boolean
    ): Update {
        val seen = PositionDecoder.argmax(p)
        val maxes = FloatArray(64) { p[it].maxOf { v -> v } }
        var weakSq = 0
        for (i in 1 until 64) if (maxes[i] < maxes[weakSq]) weakSq = i
        val sorted = maxes.sortedArray()
        val minP = sorted[0]
        val secondMinP = sorted[1]
        val avgP = maxes.sum() / 64f
        val current = board

        if (current != null) {
            if (seen == placement) return Update.Unchanged
            val moves = PositionDecoder.decode(current, p, changed)
            if (moves != null) {
                if (moves.isEmpty()) return Update.Unchanged
                for (m in moves) { history.addLast(current.fen); current.doMove(m) }
                while (history.size > 40) history.removeFirst()
                return Update.Position(current.fen, false)
            }
        }

        if (seen == PositionDecoder.START && minP >= 0.5f) {
            history.clear()
            val b = Board()
            board = b
            return Update.Position(b.fen, false)
        }

        if (minP >= 0.5f) {
            val i = history.indexOfLast { PositionDecoder.expand(it) == seen }
            if (i >= 0) {
                val b = Board().also { it.loadFromFen(history[i]) }
                while (history.size > i) history.removeLast()
                board = b
                return Update.Position(b.fen, false)
            }
        }

        val strongEnough = minP >= 0.6f ||
            (confirmed && avgP >= 0.90f && secondMinP >= 0.60f && minP >= 0.40f)
        if (!strongEnough) {
            val detail = "düşük güven ${sqName(weakSq)}=%${(minP * 100).toInt()}"
            AppLog.i("Red: $detail (parça='${seen[weakSq]}', ort=%${(avgP * 100).toInt()}, onay=$confirmed)")
            return Update.Rejected(detail)
        }
        if (current != null && !confirmed) {
            AppLog.i("Red: açıklanamayan değişim, tekrar bakılıyor (en zayıf ${sqName(weakSq)}=%${(minP * 100).toInt()})")
            return Update.Rejected("açıklanamayan değişim, tekrar bakılıyor")
        }
        if (!basicValid(seen)) {
            AppLog.i("Red: temel satranç kuralına aykırı diziliş")
            return Update.Rejected("geçersiz konum")
        }

        val movers = (0 until 64).filter { marks[it] && seen[it] != '.' }
            .map { seen[it].isUpperCase() }.toSet()
        val inCheck = listOf(true, false).filter { attacked(seen, it) }
        var guessed = false
        val whiteToMove = when {
            inCheck.size == 1 -> inCheck[0]
            movers.size == 1 -> !movers.first()
            else -> { guessed = true; bottomIsWhite }
        }
        val fen = buildFen(seen, whiteToMove) ?: return Update.Rejected("geçersiz konum")
        history.clear()
        board = Board().also { it.loadFromFen(fen) }
        return Update.Position(fen, guessed)
    }

    fun flipSide(): String? {
        val b = board ?: return null
        val white = b.fen.split(' ')[1] == "w"
        val fen = buildFen(PositionDecoder.expand(b.fen), !white) ?: return null
        b.loadFromFen(fen)
        history.clear()
        return fen
    }

    private fun fenOf(p: String, white: Boolean, castle: String): String {
        val rows = p.chunked(8).joinToString("/") { row ->
            Regex("\\.+").replace(row) { it.value.length.toString() }
        }
        return "$rows ${if (white) "w" else "b"} $castle - 0 1"
    }

    private fun basicValid(p: String): Boolean {
        if (p.count { it == 'K' } != 1 || p.count { it == 'k' } != 1) return false
        if ((p.take(8) + p.takeLast(8)).any { it == 'P' || it == 'p' }) return false
        if (p.count { it == 'P' } > 8 || p.count { it == 'p' } > 8) return false
        if (p.count { it.isUpperCase() } > 16 || p.count { it.isLowerCase() } > 16) return false
        val a = p.indexOf('K'); val b = p.indexOf('k')
        return !(abs(a / 8 - b / 8) <= 1 && abs(a % 8 - b % 8) <= 1)
    }

    private fun attacked(p: String, white: Boolean): Boolean {
        if (!basicValid(p)) return false
        return Board().also { it.loadFromFen(fenOf(p, white, "-")) }.isKingAttacked
    }

    private fun buildFen(p: String, white: Boolean): String? {
        if (!basicValid(p)) return null
        if (attacked(p, !white)) return null
        val castle = buildString {
            if (p[60] == 'K' && p[63] == 'R') append('K')
            if (p[60] == 'K' && p[56] == 'R') append('Q')
            if (p[4] == 'k' && p[7] == 'r') append('k')
            if (p[4] == 'k' && p[0] == 'r') append('q')
        }.ifEmpty { "-" }
        return fenOf(p, white, castle)
    }
}
