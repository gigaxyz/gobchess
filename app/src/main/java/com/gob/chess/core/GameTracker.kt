package com.gob.chess.core

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.Move
import com.gob.chess.util.AppLog
import com.gob.chess.vision.SquareAnalyzer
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

    /**
     * Kenar-enerjili hızlı optik doğrulama: temiz 2-kare hamle/alış ve 4-kare rok hareketlerini
     * ONNX ve ekstra bekleme olmadan ilk karede (~2 ms) onaylar. Küçük hamle noktalarını yok sayar.
     */
    fun tryFastMove(diff: SquareAnalyzer.PieceDiff): Update? {
        val current = board ?: return null
        val before = PositionDecoder.expand(current.fen)

        var maxDiff = 0
        val changed = ArrayList<Int>(6)
        for (s in 0 until 64) {
            val d = diff.diffCount[s]
            if (d > maxDiff) maxDiff = d
            if (d >= 5) changed.add(s)
        }
        // Sadece vurgu/renk değişimi: ONNX'e gerek yok
        if (changed.isEmpty() && maxDiff <= 3) return Update.Unchanged

        // Kullanıcı taşa tıklayıp küçük legal hamle noktaları açtıysa bekleme/ONNX yapma
        val onlyDots = changed.isNotEmpty() && changed.all { s ->
            diff.occA[s] <= 0.11f && diff.occB[s] <= 0.11f &&
                diff.edgeSumA[s] <= 10 && diff.edgeSumB[s] <= 10 &&
                diff.diffCount[s] <= 14
        }
        if (onlyDots) return Update.Unchanged

        if (changed.size != 2 && changed.size != 4) return null

        var matchedMove: Move? = null
        var matchedFrom = -1
        var matchedTo = -1
        var matchedCastle = false
        var matchedSet: IntArray? = null

        for (m in current.legalMoves()) {
            val uci = m.toString().lowercase()
            if (uci.length != 4) continue // Terfi → ONNX
            val from = (7 - (uci[1] - '1')) * 8 + (uci[0] - 'a')
            val to = (7 - (uci[3] - '1')) * 8 + (uci[2] - 'a')
            if (from !in 0..63 || to !in 0..63) continue
            val piece = before[from]
            val isPawn = piece == 'P' || piece == 'p'
            if (isPawn && (from % 8) != (to % 8) && before[to] == '.') continue // Geçerken alma → ONNX
            val isKing = piece == 'K' || piece == 'k'
            val isCastle = isKing && abs((from % 8) - (to % 8)) == 2

            val sqs = when {
                isCastle && to == 62 -> intArrayOf(60, 61, 62, 63)
                isCastle && to == 58 -> intArrayOf(56, 58, 59, 60)
                isCastle && to == 6 -> intArrayOf(4, 5, 6, 7)
                isCastle && to == 2 -> intArrayOf(0, 2, 3, 4)
                else -> intArrayOf(from, to)
            }
            if (sqs.size != changed.size) continue
            var allIn = true
            for (q in sqs) if (q !in changed) { allIn = false; break }
            if (!allIn) continue

            if (matchedMove != null) return null
            matchedMove = m
            matchedFrom = from
            matchedTo = to
            matchedCastle = isCastle
            matchedSet = sqs
        }

        val move = matchedMove ?: return null
        val sqs = matchedSet ?: return null

        val vacated: IntArray
        val filled: IntArray
        if (matchedCastle) {
            val rookFrom = when (matchedTo) { 62 -> 63; 58 -> 56; 6 -> 7; else -> 0 }
            val rookTo = when (matchedTo) { 62 -> 61; 58 -> 59; 6 -> 5; else -> 3 }
            vacated = intArrayOf(matchedFrom, rookFrom)
            filled = intArrayOf(matchedTo, rookTo)
        } else {
            vacated = intArrayOf(matchedFrom)
            filled = intArrayOf(matchedTo)
        }

        // Fiziksel yerleşim doğrulaması (animasyon sırasında yarım kaymış taşları eler)
        for (v in vacated) {
            if (diff.edgeSumA[v] < 7 && diff.occA[v] < 0.14f) return null
            if (diff.edgeSumB[v] > 4 || diff.occB[v] > 0.10f) return null
        }
        for (f in filled) {
            if (diff.edgeSumB[f] < 7 || diff.occB[f] < 0.13f) return null
        }
        // Alışta hedef karede belirgin siluet/renk değişimi olmalı
        if (!matchedCastle && before[matchedTo] != '.' && diff.diffCount[matchedTo] < 10) return null

        // İç gövde parlaklığı koruması (kontur hariç; beyaz↔siyah karışmasını önler)
        if (!matchedCastle &&
            diff.bodyCountA[matchedFrom] >= 8 && diff.bodyCountB[matchedTo] >= 8 &&
            abs(diff.bodyLumA[matchedFrom] - diff.bodyLumB[matchedTo]) > 105f
        ) return null

        if (sqs.any { diff.diffCount[it] < 5 }) return null
        history.addLast(current.fen)
        current.doMove(move)
        while (history.size > 40) history.removeFirst()
        AppLog.i("Hızlı hamle: ${move.toString().lowercase()}")
        return Update.Position(current.fen, false)
    }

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
