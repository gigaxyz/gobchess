package com.gob.chess.vision

import com.gob.chess.core.GameTracker
import com.gob.chess.core.PositionDecoder
import com.gob.chess.util.AppLog
import kotlin.math.abs

class BoardDetector(private val recognizer: PieceRecognizer, private val tracker: GameTracker) {

    sealed class Event {
        object Idle : Event()
        class Searching(val clearUi: Boolean) : Event()
        object Lost : Event()
        class Rejected(val reason: String, val soft: Boolean = false) : Event()
        class Position(
            val fen: String,
            val posCmd: String,
            val rect: BoardRect,
            val blackAtBottom: Boolean,
            val sideGuessed: Boolean,
            val source: String = "ONNX",
            val detectMs: Long = 0L
        ) : Event()
    }

    private companion object {
        const val LOST_MS = 10_000L
        const val CLEAR_UI_MS = 2_200L
        const val RESET_GAP_MS = 8_000L
        const val LOCATE_INTERVAL_MS = 1_400L
        const val FAST_RETRY_MS = 900L
        const val SLOW_RETRY_MS = 4_000L
        const val MAX_FAST_RETRIES = 3
        val START_REVERSED = PositionDecoder.START.reversed()
    }

    var manual: BoardRect? = null
    var autoLocate = true
    var requiredStill = 1
    var forcedBlackBottom: Boolean? = null
        set(v) { if (field != v) { field = v; resetGame() } }

    @Volatile var needsFullFrame: Boolean = true
        private set

    private val templates = TemplateCache()
    private var rect: BoardRect? = null
    private var lastRect: BoardRect? = null
    private var previous: IntArray? = null
    private var processed: IntArray? = null
    private var accepted: IntArray? = null
    private var still = 0
    private var bad = 0
    private var retryCount = 0
    private var rejectStreak = 0
    private var lastSeen = 0L
    private var retryAt = 0L
    private var nextLocateAt = 0L
    private var blackBottom: Boolean? = null
    private var outputIsScreenOrder: Boolean? = null
    private var loggedBoard = false
    private var forceReadNext = false

    fun reset() {
        rect = null; lastRect = null; lastSeen = 0L; nextLocateAt = 0L; forceReadNext = false
        needsFullFrame = true
        resetGame()
    }

    fun setManualLocked(r: BoardRect?) {
        manual = r
        rect = r
        lastRect = r
        lastSeen = 0L
        nextLocateAt = 0L
        forceReadNext = (r != null)
        needsFullFrame = (r == null)
        resetGame()
    }

    private fun resetGame() {
        previous = null; processed = null; accepted = null
        still = 0; bad = 0; retryCount = 0; retryAt = 0L; rejectStreak = 0
        blackBottom = null; loggedBoard = false
        templates.clear()
        tracker.reset()
    }

    fun flipSideToMove(): Event {
        val r = rect ?: return Event.Idle
        val pos = tracker.flipSide() ?: return Event.Idle
        return Event.Position(pos.fen, pos.posCmd, r, blackBottom ?: false, false, "FLIP", 0L)
    }

    private fun hamming(a: String, b: String): Int {
        var d = 0
        for (i in 0 until minOf(a.length, b.length)) if (a[i] != b[i]) d++
        return d + abs(a.length - b.length)
    }

    fun process(f: Frame, now: Long): Event {
        val t0 = now
        if (lastSeen == 0L) lastSeen = now
        val forcedRead = forceReadNext && manual != null
        var r = rect

        if (forcedRead) {
            r = manual
            forceReadNext = false
            bad = 0
            nextLocateAt = 0L
        } else if (r != null && BoardLocator.isBoard(f, r, relaxed = true)) {
            bad = 0
            nextLocateAt = 0L
        } else {
            val badLimit = if (manual != null) 5 else 4
            if (r != null && ++bad < badLimit) {
                if (bad >= 2) needsFullFrame = true
                return Event.Idle
            }
            val m = manual?.let { c ->
                c.takeIf { BoardLocator.isBoard(f, it, relaxed = true) }
                    ?: BoardLocator.snap(f, c)
            }
            val near = if (m == null) lastRect?.let { BoardLocator.snap(f, it) } else null
            r = m ?: near ?: if (autoLocate && now >= nextLocateAt) {
                nextLocateAt = now + LOCATE_INTERVAL_MS
                BoardLocator.locate(f)
            } else null

            if (r == null) {
                needsFullFrame = true
                val gap = now - lastSeen
                return if (gap > LOST_MS) Event.Lost else Event.Searching(clearUi = gap > CLEAR_UI_MS)
            }

            val wasGap = now - lastSeen > RESET_GAP_MS
            val moved = lastRect?.let {
                val tol = maxOf(28, it.size / 25)
                abs(r.x - it.x) > tol || abs(r.y - it.y) > tol || abs(r.size - it.size) > tol
            } ?: true
            if (wasGap || moved) {
                resetGame()
            } else {
                previous = null
                bad = 0
                nextLocateAt = 0L
            }
            rect = r; lastRect = r
            still = 0; bad = 0; retryCount = 0; retryAt = 0L; nextLocateAt = 0L
        }

        lastSeen = now
        val area: BoardRect = r ?: run {
            needsFullFrame = true
            return Event.Searching(clearUi = false)
        }
        needsFullFrame = false

        val cur = SquareAnalyzer.sample(f, area)
        val prev = previous
        previous = cur

        val acc = accepted
        val done = processed
        // Sıfır tahsisli erken çıkış: tahta son kabul edilen kare ile birebir aynı
        if (!forcedRead && acc != null && !SquareAnalyzer.hasAnyDiff(acc, cur) &&
            (done == null || !SquareAnalyzer.hasAnyDiff(done, cur))
        ) {
            return Event.Idle
        }

        val sameRaw = done != null && !SquareAnalyzer.hasAnyDiff(done, cur)
        if (!forcedRead && !sameRaw) { retryCount = 0; retryAt = 0L }
        val retrying = !forcedRead && sameRaw && retryAt != 0L && now >= retryAt
        if (!forcedRead && sameRaw && !retrying) return Event.Idle

        // 1) Tier-1: Kenar-enerjili hızlı optik yol (normal hamle, alış, rok — ~1 ms)
        val knownBlack = blackBottom
        val currentPlacement = tracker.placement
        if (!forcedRead && acc != null && knownBlack != null && currentPlacement != null && !retrying) {
            val rawDiff = SquareAnalyzer.pieceDiff(acc, cur)
            val fenDiff = if (knownBlack) rawDiff.reversed() else rawDiff
            when (val fast = tracker.tryFastMove(fenDiff)) {
                is GameTracker.Update.Position -> {
                    accepted = cur; processed = cur
                    retryCount = 0; retryAt = 0L; rejectStreak = 0
                    val dt = (android.os.SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                    return Event.Position(fast.fen, fast.posCmd, area, knownBlack, false, fast.source, dt)
                }
                GameTracker.Update.Unchanged -> {
                    processed = cur
                    retryCount = 0; retryAt = 0L; rejectStreak = 0
                    return Event.Idle
                }
                else -> Unit
            }

            // 2) Tier-2: Tema şablon önbelleği (terfi, geçerken alma, 2-ply çift hamle — ~1-2 ms)
            val tplProbs = templates.classifyChanged(cur, fenDiff, currentPlacement, knownBlack)
            if (tplProbs != null) {
                val changedMask = BooleanArray(64) { fenDiff.diffCount[it] >= 5 }
                when (val tpl = tracker.acceptMovesOnly(tplProbs, changedMask, "TPL")) {
                    is GameTracker.Update.Position -> {
                        accepted = cur; processed = cur
                        retryCount = 0; retryAt = 0L; rejectStreak = 0
                        val dt = (android.os.SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                        return Event.Position(tpl.fen, tpl.posCmd, area, knownBlack, false, tpl.source, dt)
                    }
                    GameTracker.Update.Unchanged -> {
                        processed = cur
                        retryCount = 0; retryAt = 0L; rejectStreak = 0
                        return Event.Idle
                    }
                    else -> Unit
                }
            }
        }

        // 3) Stabilite kapısı (sadece ağır ONNX'e düşerken)
        val isStable = prev != null && run {
            val pd = SquareAnalyzer.pieceDiff(prev, cur)
            pd.diffCount.none { it >= 5 }
        }
        still = if (isStable) still + 1 else 0
        if (!forcedRead && !retrying && still < requiredStill.coerceIn(1, 2)) {
            return Event.Idle
        }

        // 4) Tier-3: Tam ONNX ViT okuma + şablon öğrenme
        retryAt = 0L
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

        return when (val u = tracker.accept(probs, changed, marks, !black, retrying || forcedRead)) {
            is GameTracker.Update.Position -> {
                accepted = cur; retryCount = 0; retryAt = 0L; rejectStreak = 0
                templates.learn(cur, probs, marks, black)
                val dt = (android.os.SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
                Event.Position(u.fen, u.posCmd, area, black, u.sideGuessed, u.source, dt)
            }
            GameTracker.Update.Unchanged -> {
                if (seen == tracker.placement) {
                    accepted = cur
                    templates.learn(cur, probs, marks, black)
                }
                retryCount = 0; retryAt = 0L; rejectStreak = 0
                Event.Idle
            }
            is GameTracker.Update.Rejected -> {
                rejectStreak++
                val delay = if (retryCount < MAX_FAST_RETRIES) FAST_RETRY_MS else SLOW_RETRY_MS
                if (retryCount < MAX_FAST_RETRIES) retryCount++
                retryAt = now + delay
                Event.Rejected(u.reason, soft = rejectStreak < 2)
            }
        }
    }
}
