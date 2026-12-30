package com.gob.chess.vision

import com.gob.chess.core.GameTracker
import com.gob.chess.core.PositionDecoder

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
        const val RETRY_MS = 1_200L
        const val MAX_RETRIES = 3
        val START_REVERSED = PositionDecoder.START.reversed()
    }

    var manual: BoardRect? = null
    var autoLocate = true
    var requiredStill = 2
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
    private var blackBottom: Boolean? = null
    private var modelRotated = false

    fun reset() {
        rect = null; lastRect = null; lastSeen = 0L; modelRotated = false
        resetGame()
    }

    private fun resetGame() {
        previous = null; processed = null; accepted = null
        still = 0; bad = 0; retryCount = 0; retryAt = 0L; blackBottom = null
        tracker.reset()
    }

    fun flipSideToMove(): Event {
        val r = rect ?: return Event.Idle
        val fen = tracker.flipSide() ?: return Event.Idle
        return Event.Position(fen, r, blackBottom ?: false, false)
    }

    fun process(f: Frame, now: Long): Event {
        if (lastSeen == 0L) lastSeen = now
        var r = rect
        if (r != null && BoardLocator.isBoard(f, r)) {
            bad = 0
        } else {
            if (r != null && ++bad < 3) return Event.Idle
            val m = manual?.let { BoardLocator.snap(f, it) ?: it.takeIf { c -> BoardLocator.isBoard(f, c) } }
            val near = if (m == null) lastRect?.let { BoardLocator.snap(f, it) } else null
            r = m ?: near ?: if (autoLocate) BoardLocator.locate(f) else null
            if (r == null) return if (now - lastSeen > LOST_MS) Event.Lost else Event.Searching
            rect = r; lastRect = r
            previous = null; processed = null; accepted = null
            still = 0; bad = 0; retryCount = 0; retryAt = 0L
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

        val reading = recognizer.recognize(f, area)
        processed = cur
        var probs = if (modelRotated) reading.probs.reversedArray() else reading.probs
        var seen = PositionDecoder.argmax(probs)
        if (seen == START_REVERSED) {
            modelRotated = !modelRotated
            probs = probs.reversedArray()
            seen = PositionDecoder.argmax(probs)
        }
        val black = forcedBlackBottom
            ?: if (blackBottom == null || seen == PositionDecoder.START)
                reading.blackAtBottom ?: blackBottom ?: false
            else blackBottom!!
        blackBottom = black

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
                if (retryCount < MAX_RETRIES) { retryCount++; retryAt = now + RETRY_MS }
                Event.Rejected(u.reason)
            }
        }
    }
}
