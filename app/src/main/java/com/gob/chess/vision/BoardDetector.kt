package com.gob.chess.vision

import com.gob.chess.core.GameTracker
import com.gob.chess.core.PositionDecoder
import com.gob.chess.util.AppLog
import kotlin.math.abs

class BoardDetector(private val recognizer: PieceRecognizer, private val tracker: GameTracker) {

    sealed class Event {
        object Idle : Event()
        object Searching : Event()
        object Lost : Event()
        class Rejected(val reason: String) : Event()
        class Position(
            val fen: String, val rect: BoardRect,
            val blackAtBottom: Boolean, val sideGuessed: Boolean
        ) : Event()
    }

    private companion object {
        const val LOST_MS = 10_000L
        const val RESET_GAP_MS = 2_000L
        const val LOCATE_INTERVAL_MS = 1_400L
        const val FAST_RETRY_MS = 1_200L
        const val SLOW_RETRY_MS = 5_000L
        const val MAX_FAST_RETRIES = 3
        val START_REVERSED = PositionDecoder.START.reversed()
    }

    var manual: BoardRect? = null
    var autoLocate = true
    var requiredStill = 1
    var forcedBlackBottom: Boolean? = null
        set(v) { if (field != v) { field = v; resetGame() } }

    private var rect: BoardRect? = null
    private var lastRect: BoardRect? = null
    private var previous: IntArray? = null
    private var processed: IntArray? = null
    private var accepted: IntArray? = null
    private var still = 0
    private var bad = 0
    private var retryCount = 0
    private var lastSeen = 0L
    private var retryAt = 0L
    private var nextLocateAt = 0L
    private var blackBottom: Boolean? = null
    private var outputIsScreenOrder: Boolean? = null
    private var loggedBoard = false

    fun reset() {
        rect = null; lastRect = null; lastSeen = 0L; nextLocateAt = 0L
        resetGame()
    }

    private fun resetGame() {
        previous = null; processed = null; accepted = null
        still = 0; bad = 0; retryCount = 0; retryAt = 0L
        blackBottom = null; loggedBoard = false
        tracker.reset()
    }

    fun flipSideToMove(): Event {
        val r = rect ?: return Event.Idle
        val fen = tracker.flipSide() ?: return Event.Idle
        return Event.Position(fen, r, blackBottom ?: false, false)
    }

    private fun hamming(a: String, b: String): Int {
        var d = 0
        for (i in 0 until minOf(a.length, b.length)) if (a[i] != b[i]) d++
        return d + abs(a.length - b.length)
    }

    fun process(f: Frame, now: Long): Event {
        if (lastSeen == 0L) lastSeen = now
        var r = rect
        if (r != null && BoardLocator.isBoard(f, r)) {
            bad = 0
            nextLocateAt = 0L
        } else {
            if (r != null && ++bad < 3) return Event.Idle
            val m = manual?.let { BoardLocator.snap(f, it) ?: it.takeIf { c -> BoardLocator.isBoard(f, c) } }
            val near = if (m == null) lastRect?.let { BoardLocator.snap(f, it) } else null
            r = m ?: near ?: if (autoLocate && now >= nextLocateAt) {
                nextLocateAt = now + LOCATE_INTERVAL_MS
                BoardLocator.locate(f)
            } else null
            if (r == null) return if (now - lastSeen > LOST_MS) Event.Lost else Event.Searching

            val wasGap = now - lastSeen > RESET_GAP_MS
            val moved = lastRect?.let {
                abs(r.x - it.x) > 12 || abs(r.y - it.y) > 12 || abs(r.size - it.size) > 12
            } ?: true
            if (wasGap || moved) resetGame()

            rect = r; lastRect = r
            previous = null; processed = null; accepted = null
            still = 0; bad = 0; retryCount = 0; retryAt = 0L; nextLocateAt = 0L
        }
        lastSeen = now
        val area: BoardRect = r

        val cur = SquareAnalyzer.sample(f, area)
        val prev = previous
        previous = cur
        still = if (prev != null && SquareAnalyzer.changed(prev, cur).none { it }) still + 1 else 0
        if (still < requiredStill) return Event.Idle

        val done = processed
        val same = done != null && SquareAnalyzer.changed(done, cur).none { it }
        if (!same) { retryCount = 0; retryAt = 0L }
        val retrying = same && retryAt != 0L && now >= retryAt
        if (same && !retrying) return Event.Idle
        retryAt = 0L

        // Hızlı optik yol: temiz normal hamle, alış ve rok hareketlerinde ONNX'i atla (~2 ms)
        val acc = accepted
        val knownBlack = blackBottom
        if (acc != null && knownBlack != null && tracker.placement != null && !retrying) {
            val rawDiff = SquareAnalyzer.pieceDiff(acc, cur)
            val fenDiff = if (knownBlack) rawDiff.reversed() else rawDiff
            when (val fast = tracker.tryFastMove(fenDiff)) {
                is GameTracker.Update.Position -> {
                    accepted = cur
                    processed = cur
                    retryCount = 0
                    retryAt = 0L
                    return Event.Position(fast.fen, area, knownBlack, false)
                }
                GameTracker.Update.Unchanged -> {
                    processed = cur
                    retryCount = 0
                    retryAt = 0L
                    return Event.Idle
                }
                else -> Unit // Belirsiz → ONNX ile tam okuma
            }
        }

        val reading = recognizer.recognize(f, area)
        processed = cur
        val rawSeen = PositionDecoder.argmax(reading.probs)
        val rawDistStart = hamming(rawSeen, PositionDecoder.START)
        val rawDistRev = hamming(rawSeen, START_REVERSED)

        if (outputIsScreenOrder == null) {
            if (rawDistRev <= 4 && rawDistRev + 8 < rawDistStart) {
                outputIsScreenOrder = true
                AppLog.i("Model çıktı sırası algılandı: EKRAN sırası (hata=$rawDistRev)")
            } else if (rawDistStart <= 4 && (forcedBlackBottom == true || reading.blackAtBottom == true)) {
                outputIsScreenOrder = false
                AppLog.i("Model çıktı sırası algılandı: FEN sırası (hata=$rawDistStart)")
            }
        }

        val black = forcedBlackBottom
            ?: if (blackBottom == null || rawDistStart <= 4 || rawDistRev <= 4)
                reading.blackAtBottom ?: blackBottom ?: (rawDistRev <= 4 && rawDistRev + 8 < rawDistStart)
            else blackBottom!!
        blackBottom = black

        val probs = if (outputIsScreenOrder == true && black) reading.probs.reversedArray() else reading.probs
        val seen = PositionDecoder.argmax(probs)
        if (!loggedBoard) {
            loggedBoard = true
            AppLog.i("İlk okuma (black=$black, screenOrder=$outputIsScreenOrder):\n${seen.chunked(8).joinToString("\n")}")
        }

        fun toFenOrder(a: BooleanArray) = BooleanArray(64) { a[if (black) 63 - it else it] }
        val changed = accepted?.let { toFenOrder(SquareAnalyzer.changed(it, cur)) }
        val marks = toFenOrder(SquareAnalyzer.highlighted(f, area))

        return when (val u = tracker.accept(probs, changed, marks, !black, retrying)) {
            is GameTracker.Update.Position -> {
                accepted = cur; retryCount = 0; retryAt = 0L
                Event.Position(u.fen, area, black, u.sideGuessed)
            }
            GameTracker.Update.Unchanged -> {
                if (seen == tracker.placement) accepted = cur
                retryCount = 0; retryAt = 0L
                Event.Idle
            }
            is GameTracker.Update.Rejected -> {
                val delay = if (retryCount < MAX_FAST_RETRIES) FAST_RETRY_MS else SLOW_RETRY_MS
                if (retryCount < MAX_FAST_RETRIES) retryCount++
                retryAt = now + delay
                Event.Rejected(u.reason)
            }
        }
    }
}
