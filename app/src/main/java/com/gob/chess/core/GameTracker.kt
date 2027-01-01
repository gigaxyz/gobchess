package com.gob.chess.core

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.move.Move
import com.gob.chess.util.AppLog
import com.gob.chess.vision.SquareAnalyzer
import kotlin.math.abs
import kotlin.math.hypot

class GameTracker {

    private companion object {
        const val START_FULL_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"
        const val MAX_CHAIN_MOVES = 160
        const val MAX_CENTROID_OFFSET = 2.8f
    }

    sealed class Update {
        class Position(
            val fen: String,
            val posCmd: String,
            val sideGuessed: Boolean,
            val source: String = "ONNX"
        ) : Update()
        object Unchanged : Update()
        class Rejected(val reason: String) : Update()
    }

    private var board: Board? = null
    private var anchorFen: String? = null
    private val moveChain = ArrayList<String>()
    private val history = ArrayDeque<String>()
    private val historyMoveLen = ArrayDeque<Int>()

    val placement: String? get() = board?.let { PositionDecoder.expand(it.fen) }

    private fun safeLog(msg: String) {
        try { AppLog.i(msg) } catch (_: Throwable) {}
    }

    fun reset() {
        board = null
        anchorFen = null
        moveChain.clear()
        history.clear()
        historyMoveLen.clear()
    }

    fun positionCommand(): String {
        val b = board ?: return ""
        val anchor = anchorFen
        if (anchor == null || moveChain.isEmpty()) return "position fen ${b.fen}"
        val prefix = if (anchor == START_FULL_FEN) "startpos" else "fen $anchor"
        return "position $prefix moves ${moveChain.joinToString(" ")}"
    }

    private fun setFreshAnchor(b: Board) {
        board = b
        anchorFen = b.fen
        moveChain.clear()
        history.clear()
        historyMoveLen.clear()
    }

    private fun pushMoves(current: Board, moves: List<Move>) {
        for (m in moves) {
            history.addLast(current.fen)
            historyMoveLen.addLast(moveChain.size)
            current.doMove(m)
            moveChain.add(m.toString().lowercase())
            while (history.size > 40) {
                history.removeFirst()
                historyMoveLen.removeFirst()
            }
        }
        if (moveChain.size > MAX_CHAIN_MOVES) {
            anchorFen = current.fen
            moveChain.clear()
            history.clear()
            historyMoveLen.clear()
        }
    }

    private fun restoreFromHistory(seen: String): Update.Position? {
        if (seen == PositionDecoder.START) {
            val b = Board()
            setFreshAnchor(b)
            return Update.Position(b.fen, positionCommand(), false, "ONNX")
        }
        val i = history.indexOfLast { PositionDecoder.expand(it) == seen }
        if (i >= 0) {
            val b = Board().also { it.loadFromFen(history[i]) }
            val targetLen = historyMoveLen[i]
            while (history.size > i) {
                history.removeLast()
                historyMoveLen.removeLast()
            }
            while (moveChain.size > targetLen) moveChain.removeAt(moveChain.lastIndex)
            board = b
            return Update.Position(b.fen, positionCommand(), false, "UNDO")
        }
        return null
    }

    private fun sqName(i: Int) = "${'a' + (i % 8)}${'8' - (i / 8)}"

    /**
     * Kenar-enerjili ve kütle merkezi korumalı hızlı optik doğrulama:
     * normal hamle (2 kare), geçerken alma (3 kare) ve rok (4 kare) hareketlerini ~1 ms'de onaylar.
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
        if (changed.isEmpty() && maxDiff <= 3) return Update.Unchanged

        val onlyDots = changed.isNotEmpty() && changed.all { s ->
            diff.occA[s] <= 0.11f && diff.occB[s] <= 0.11f &&
                diff.edgeSumA[s] <= 10 && diff.edgeSumB[s] <= 10 &&
                diff.diffCount[s] <= 14
        }
        if (onlyDots) return Update.Unchanged
        if (changed.size != 2 && changed.size != 3 && changed.size != 4) return null

        var matchedMove: Move? = null
        var matchedFrom = -1
        var matchedTo = -1
        var matchedCastle = false
        var matchedEpCap = -1
        var matchedSet: IntArray? = null

        for (m in current.legalMoves()) {
            val uci = m.toString().lowercase()
            if (uci.length != 4) continue // Terfi: şablon/ONNX doğrulaması gerekir
            val from = (7 - (uci[1] - '1')) * 8 + (uci[0] - 'a')
            val to = (7 - (uci[3] - '1')) * 8 + (uci[2] - 'a')
            if (from !in 0..63 || to !in 0..63) continue
            val piece = before[from]
            val isPawn = piece == 'P' || piece == 'p'
            val isEp = isPawn && (from % 8) != (to % 8) && before[to] == '.'
            val epCap = if (isEp) (from / 8) * 8 + (to % 8) else -1
            val isKing = piece == 'K' || piece == 'k'
            val isCastle = isKing && abs((from % 8) - (to % 8)) == 2

            val sqs = when {
                isEp -> intArrayOf(from, to, epCap)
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
            matchedEpCap = epCap
            matchedSet = sqs
        }

        val move = matchedMove ?: return null
        val sqs = matchedSet ?: return null

        val vacated: IntArray
        val filled: IntArray
        when {
            matchedCastle -> {
                val rookFrom = when (matchedTo) { 62 -> 63; 58 -> 56; 6 -> 7; else -> 0 }
                val rookTo = when (matchedTo) { 62 -> 61; 58 -> 59; 6 -> 5; else -> 3 }
                vacated = intArrayOf(matchedFrom, rookFrom)
                filled = intArrayOf(matchedTo, rookTo)
            }
            matchedEpCap >= 0 -> {
                vacated = intArrayOf(matchedFrom, matchedEpCap)
                filled = intArrayOf(matchedTo)
            }
            else -> {
                vacated = intArrayOf(matchedFrom)
                filled = intArrayOf(matchedTo)
            }
        }

        for (v in vacated) {
            if (diff.edgeSumA[v] < 7 && diff.occA[v] < 0.14f) return null
            if (diff.edgeSumB[v] > 4 || diff.occB[v] > 0.10f) return null
        }
        for (f in filled) {
            if (diff.edgeSumB[f] < 7 || diff.occB[f] < 0.13f) return null
            // Kayma animasyonu ortasında kare merkezinden sapmış taşı onaylama
            val cxOff = diff.centroidXB[f] - 6.5f
            val cyOff = diff.centroidYB[f] - 6.5f
            if (hypot(cxOff, cyOff) > MAX_CENTROID_OFFSET) return null
        }
        if (!matchedCastle && matchedEpCap < 0 && before[matchedTo] != '.' && diff.diffCount[matchedTo] < 10) {
            return null
        }
        if (!matchedCastle &&
            diff.bodyCountA[matchedFrom] >= 8 && diff.bodyCountB[matchedTo] >= 8 &&
            abs(diff.bodyLumA[matchedFrom] - diff.bodyLumB[matchedTo]) > 105f
        ) return null
        if (sqs.any { diff.diffCount[it] < 5 }) return null

        pushMoves(current, listOf(move))
        val tag = if (matchedEpCap >= 0) "FAST-EP" else "FAST"
        safeLog("Hızlı hamle ($tag): ${move.toString().lowercase()}")
        return Update.Position(current.fen, positionCommand(), false, tag)
    }

    fun acceptMovesOnly(
        p: Array<FloatArray>,
        changed: BooleanArray?,
        source: String = "TPL"
    ): Update? {
        val current = board ?: return null
        if (PositionDecoder.argmax(p) == placement) return Update.Unchanged
        val moves = PositionDecoder.decode(current, p, changed) ?: return null
        if (moves.isEmpty()) return Update.Unchanged
        pushMoves(current, moves)
        safeLog("Şablon hamle ($source): ${moves.joinToString(" ") { it.toString().lowercase() }}")
        return Update.Position(current.fen, positionCommand(), false, source)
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
            if (moves != null && moves.isNotEmpty()) {
                pushMoves(current, moves)
                return Update.Position(current.fen, positionCommand(), false, "ONNX")
            }
            if (minP >= 0.5f) restoreFromHistory(seen)?.let { return it }
            if (moves != null) return Update.Unchanged
        } else if (minP >= 0.5f) {
            restoreFromHistory(seen)?.let { return it }
        }

        val strongEnough = minP >= 0.6f ||
            (confirmed && avgP >= 0.90f && secondMinP >= 0.60f && minP >= 0.40f)
        if (!strongEnough) {
            val detail = "düşük güven ${sqName(weakSq)}=%${(minP * 100).toInt()}"
            safeLog("Red: $detail (parça='${seen[weakSq]}', ort=%${(avgP * 100).toInt()}, onay=$confirmed)")
            return Update.Rejected(detail)
        }
        if (current != null && !confirmed) {
            safeLog("Red: açıklanamayan değişim (en zayıf ${sqName(weakSq)}=%${(minP * 100).toInt()})")
            return Update.Rejected("açıklanamayan değişim, tekrar bakılıyor")
        }
        if (!basicValid(seen)) {
            safeLog("Red: temel satranç kuralına aykırı diziliş")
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
        setFreshAnchor(Board().also { it.loadFromFen(fen) })
        return Update.Position(fen, positionCommand(), guessed, "ONNX")
    }

    fun flipSide(): Update.Position? {
        val b = board ?: return null
        val white = b.fen.split(' ')[1] == "w"
        val fen = buildFen(PositionDecoder.expand(b.fen), !white) ?: return null
        val flipped = Board().also { it.loadFromFen(fen) }
        setFreshAnchor(flipped)
        return Update.Position(fen, positionCommand(), false, "FLIP")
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
