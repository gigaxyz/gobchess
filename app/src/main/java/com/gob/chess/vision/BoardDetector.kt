package com.gob.chess.vision

import com.gob.chess.core.GameTracker
import com.gob.chess.core.PositionDecoder
import com.gob.chess.util.AppLog
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class BoardDetector(private val recognizer: PieceRecognizer, private val tracker: GameTracker) {

    sealed class Event {
        object Idle : Event()
        class Searching(val clearUi: Boolean) : Event()
        object Lost : Event()
        class Shifted(val rect: BoardRect) : Event()
        class Rejected(val reason: String, val soft: Boolean = false) : Event()
        class Position(
            val fen: String,
            val posCmd: String,
            val rect: BoardRect,
            val blackAtBottom: Boolean,
            val sideGuessed: Boolean,
            val source: String = "ONNX",
            val detectMs: Long = 0L,
            val rmsePx: Float = 0f,
            val isLightTheme: Boolean = true
        ) : Event()
    }

    private companion object {
        const val LOST_MS = 10_000L
        const val CLEAR_UI_MS = 2_400L
        const val RESET_GAP_MS = 9_000L
        const val FAST_RETRY_MS = 700L
        const val SLOW_RETRY_MS = 3_200L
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
    private val filterX = OneEuroFilter(minCutoff = 0.70, beta = 0.16)
    private val filterY = OneEuroFilter(minCutoff = 0.70, beta = 0.16)
    private val filterW = OneEuroFilter(minCutoff = 0.65, beta = 0.12)
    private val filterH = OneEuroFilter(minCutoff = 0.65, beta = 0.12)

    private var rect: BoardRect? = null
    private var lastRect: BoardRect? = null
    private var emittedRect: BoardRect? = null
    private var previous: IntArray? = null
    private var processed: IntArray? = null
    private var accepted: IntArray? = null
    private var acceptedRect: BoardRect? = null
    private var still = 0
    private var bad = 0
    private var retryCount = 0
    private var rejectStreak = 0
    private var lastSeen = 0L
    private var searchStartAt = 0L
    private var retryAt = 0L
    private var nextLocateAt = 0L
    private var blackBottom: Boolean? = null
    private var outputIsScreenOrder: Boolean? = null
    private var loggedBoard = false
    private var forceReadNext = false

    private fun elapsedNow(): Long = try {
        android.os.SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.currentTimeMillis()
    }

    fun reset() {
        rect = null; lastRect = null; emittedRect = null
        lastSeen = 0L; searchStartAt = 0L; nextLocateAt = 0L; forceReadNext = false
        needsFullFrame = true
        resetFilters()
        resetGame()
    }

    fun setManualLocked(r: BoardRect?) {
        manual = r; rect = r; lastRect = r; emittedRect = r
        lastSeen = 0L; searchStartAt = 0L; nextLocateAt = 0L
        forceReadNext = (r != null)
        needsFullFrame = (r == null)
        resetFilters()
        resetGame()
    }

    private fun resetFilters() {
        filterX.reset(); filterY.reset(); filterW.reset(); filterH.reset()
    }

    private fun resetGame() {
        previous = null; processed = null; accepted = null; acceptedRect = null
        still = 0; bad = 0; retryCount = 0; retryAt = 0L; rejectStreak = 0
        blackBottom = null; loggedBoard = false
        templates.clear()
        tracker.reset()
    }

    fun flipSideToMove(): Event {
        val r = rect ?: return Event.Idle
        val pos = tracker.flipSide() ?: return Event.Idle
        emittedRect = r
        return Event.Position(pos.fen, pos.posCmd, r, blackBottom ?: false, false, "FLIP", 0L, r.rmsePx, r.isLightTheme)
    }

    private fun smoothRect(raw: BoardRect, now: Long): BoardRect {
        val fx = filterX.filter(raw.fx.toDouble(), now).toFloat()
        val fy = filterY.filter(raw.fy.toDouble(), now).toFloat()
        val fw = filterW.filter(raw.fWidth.toDouble(), now).toFloat()
        val fh = filterH.filter(raw.fHeight.toDouble(), now).toFloat()
        val size = ((fw + fh) * 0.5f).roundToInt().coerceAtLeast(1)
        return raw.copy(
            x = fx.roundToInt(),
            y = fy.roundToInt(),
            size = size,
            fx = fx,
            fy = fy,
            fWidth = fw,
            fHeight = fh
        )
    }

    private fun hamming(a: String, b: String): Int {
        var d = 0
        for (i in 0 until min(a.length, b.length)) if (a[i] != b[i]) d++
        return d + abs(a.length - b.length)
    }

    private fun adaptiveLocateGapMs(now: Long): Long {
        if (searchStartAt == 0L) searchStartAt = now
        val elapsed = now - searchStartAt
        return when {
            elapsed < 3_000L -> 350L
            elapsed < 10_000L -> 750L
            else -> 1_200L
        }
    }

    private fun inferScreenOrderMidGame(rawSeen: String, black: Boolean): Boolean? {
        if (!black) return null
        var wCount = 0; var bCount = 0
        var wRowSum = 0f; var bRowSum = 0f
        for (i in 0 until 64) {
            val ch = rawSeen[i]
            if (ch == '.') continue
            val row = (i / 8).toFloat()
            if (ch.isUpperCase()) { wRowSum += row; wCount++ }
            else { bRowSum += row; bCount++ }
        }
        if (wCount < 4 || bCount < 4) return null
        val diff = (wRowSum / wCount) - (bRowSum / bCount)
        return when {
            diff < -2.2f -> true  // Beyazlar üstte, siyahlar altta -> ekran sırası!
            diff > 2.2f -> false  // Siyahlar üstte, beyazlar altta -> FEN sırası!
            else -> null
        }
    }

    fun process(f: Frame, now: Long): Event {
        val t0 = now
        if (lastSeen == 0L) lastSeen = now
        val forcedRead = forceReadNext && manual != null
        var r = rect
        var shiftedEvent: Event.Shifted? = null
        val micro = if (!forcedRead && r != null) BoardLocator.microSnap(f, r) else null
        val keptExisting = !forcedRead && r != null && (micro != null || BoardLocator.isBoard(f, r, relaxed = true))

        if (forcedRead) {
            val snapped = manual?.let { BoardLocator.microSnap(f, it) ?: it }
            r = snapped
            if (r != null) {
                resetFilters()
                r = smoothRect(r, now)
                rect = r; lastRect = r
            }
            forceReadNext = false
            bad = 0; nextLocateAt = 0L; searchStartAt = 0L
        } else if (keptExisting && r != null) {
            bad = 0; nextLocateAt = 0L; searchStartAt = 0L
            // Her karede ultra-hızlı mikro-snap: periyodik duraklama olmadan <0.5px kilit!
            if (micro != null) {
                val smooth = smoothRect(micro, now)
                val jump = max(abs(smooth.fx - r.fx), abs(smooth.fy - r.fy))
                val scaleDiff = max(abs(smooth.fWidth - r.fWidth), abs(smooth.fHeight - r.fHeight))
                if (jump > 0.25f || scaleDiff > 0.25f) {
                    r = smooth
                    rect = smooth
                    lastRect = smooth
                    val prevEm = emittedRect
                    if (prevEm != null && (
                            max(abs(smooth.fx - prevEm.fx), abs(smooth.fy - prevEm.fy)) >= 1.4f ||
                                max(abs(smooth.fWidth - prevEm.fWidth), abs(smooth.fHeight - prevEm.fHeight)) >= 1.4f
                            )
                    ) {
                        emittedRect = smooth
                        shiftedEvent = Event.Shifted(smooth)
                    }
                }
            }
        } else {
            val badLimit = if (manual != null) 6 else 5
            if (r != null && ++bad < badLimit) {
                if (bad >= 2) needsFullFrame = true
                return Event.Idle
            }
            val near = lastRect?.let { BoardLocator.snap(f, it) }
            val m = if (near == null) manual?.let { c ->
                c.takeIf { BoardLocator.isBoard(f, it, relaxed = true) } ?: BoardLocator.snap(f, c)
            } else null
            r = near ?: m ?: if (autoLocate && now >= nextLocateAt) {
                nextLocateAt = now + adaptiveLocateGapMs(now)
                BoardLocator.locate(f)
            } else null

            if (r == null) {
                needsFullFrame = true
                val gap = now - lastSeen
                return if (gap > LOST_MS) Event.Lost else Event.Searching(clearUi = gap > CLEAR_UI_MS)
            }

            val found = r
            val wasGap = now - lastSeen > RESET_GAP_MS
            val largeJump = lastRect?.let {
                val posTol = max(44f, it.fWidth * 0.14f)
                val sizeTol = max(24f, it.fWidth * 0.10f)
                abs(found.fx - it.fx) > posTol || abs(found.fy - it.fy) > posTol ||
                    abs(found.fWidth - it.fWidth) > sizeTol || abs(found.fHeight - it.fHeight) > sizeTol
            } ?: true

            resetFilters()
            r = smoothRect(found, now)
            if (wasGap || largeJump) {
                resetGame()
            } else {
                // Küçük kayma/bildirim sonrası oyun zincirini ve şablonları KORU!
                previous = null; bad = 0; nextLocateAt = 0L; searchStartAt = 0L
                emittedRect = r
                shiftedEvent = Event.Shifted(r)
            }
            rect = r; lastRect = r
            still = 0; bad = 0; retryCount = 0; retryAt = 0L; nextLocateAt = 0L; searchStartAt = 0L
        }

        lastSeen = now
        val area: BoardRect = r ?: run {
            needsFullFrame = true
            return Event.Searching(clearUi = false)
        }
        needsFullFrame = false

        val accR = acceptedRect
        if (!forcedRead && accR != null && (
                max(abs(area.fx - accR.fx), abs(area.fy - accR.fy)) >= 3.0f ||
                    max(abs(area.fWidth - accR.fWidth), abs(area.fHeight - accR.fHeight)) >= 3.0f
                )
        ) {
            accepted = null
            acceptedRect = null
            processed = null
        }

        val cur = SquareAnalyzer.sample(f, area)
        val prev = previous
        previous = cur

        val acc = accepted
        val done = processed
        if (!forcedRead && acc != null && !SquareAnalyzer.hasAnyDiff(acc, cur) &&
            (done == null || !SquareAnalyzer.hasAnyDiff(done, cur))
        ) {
            return shiftedEvent ?: Event.Idle
        }

        val sameRaw = done != null && !SquareAnalyzer.hasAnyDiff(done, cur)
        if (!forcedRead && !sameRaw) { retryCount = 0; retryAt = 0L }
        val retrying = !forcedRead && sameRaw && retryAt != 0L && now >= retryAt
        if (!forcedRead && sameRaw && !retrying) return shiftedEvent ?: Event.Idle

        // 1) Tier-1: Kenar-enerjili + kütle merkezi korumalı hızlı optik yol (~1 ms)
        var rawDiff: SquareAnalyzer.PieceDiff? = null
        val knownBlack = blackBottom
        val currentPlacement = tracker.placement
        if (!forcedRead && acc != null && knownBlack != null && currentPlacement != null && !retrying) {
            val rd = SquareAnalyzer.pieceDiff(acc, cur)
            rawDiff = rd
            val fenDiff = if (knownBlack) rd.reversed() else rd
            when (val fast = tracker.tryFastMove(fenDiff)) {
                is GameTracker.Update.Position -> {
                    accepted = cur; acceptedRect = area; processed = cur; emittedRect = area
                    retryCount = 0; retryAt = 0L; rejectStreak = 0
                    val dt = (elapsedNow() - t0).coerceAtLeast(1L)
                    return Event.Position(fast.fen, fast.posCmd, area, knownBlack, false, fast.source, dt, area.rmsePx, area.isLightTheme)
                }
                GameTracker.Update.Unchanged -> {
                    processed = cur; retryCount = 0; retryAt = 0L; rejectStreak = 0
                    return shiftedEvent ?: Event.Idle
                }
                else -> Unit
            }

            // 2) Tier-2: Tema şablon önbelleği (geçerken alma, 2-ply dahil ~1-2 ms)
            val tplProbs = templates.classifyChanged(cur, fenDiff, currentPlacement, knownBlack)
            if (tplProbs != null) {
                val changedMask = BooleanArray(64) { fenDiff.diffCount[it] >= 5 }
                when (val tpl = tracker.acceptMovesOnly(tplProbs, changedMask, "TPL")) {
                    is GameTracker.Update.Position -> {
                        accepted = cur; acceptedRect = area; processed = cur; emittedRect = area
                        retryCount = 0; retryAt = 0L; rejectStreak = 0
                        val dt = (elapsedNow() - t0).coerceAtLeast(1L)
                        return Event.Position(tpl.fen, tpl.posCmd, area, knownBlack, false, tpl.source, dt, area.rmsePx, area.isLightTheme)
                    }
                    GameTracker.Update.Unchanged -> {
                        processed = cur; retryCount = 0; retryAt = 0L; rejectStreak = 0
                        return shiftedEvent ?: Event.Idle
                    }
                    else -> Unit
                }
            }
        }

        // 3) Stabilite kapısı (prev === acc iken mevcut rawDiff'i tekrar kullan)
        val isStable = when {
            prev == null -> false
            rawDiff != null && prev === acc -> rawDiff.diffCount.none { it >= 5 }
            else -> SquareAnalyzer.pieceDiff(prev, cur).diffCount.none { it >= 5 }
        }
        still = if (isStable) still + 1 else 0
        if (!forcedRead && !retrying && still < requiredStill.coerceIn(1, 2)) {
            return shiftedEvent ?: Event.Idle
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
                AppLog.i("Model çıktı sırası kilitlendi: EKRAN sırası (hata=$rawDistRev)")
            } else if (rawDistStart <= 4 && (forcedBlackBottom == true || reading.blackAtBottom == true)) {
                outputIsScreenOrder = false
                AppLog.i("Model çıktı sırası kilitlendi: FEN sırası (hata=$rawDistStart)")
            }
        }

        val black = forcedBlackBottom
            ?: if (blackBottom == null || rawDistStart <= 4 || rawDistRev <= 4) {
                reading.blackAtBottom ?: blackBottom ?: (rawDistRev <= 4 && rawDistRev + 8 < rawDistStart)
            } else blackBottom!!
        blackBottom = black

        val effectiveScreenOrder = outputIsScreenOrder ?: inferScreenOrderMidGame(rawSeen, black) ?: false
        val probs = if (effectiveScreenOrder && black) reading.probs.reversedArray() else reading.probs
        val seen = PositionDecoder.argmax(probs)
        if (!loggedBoard) {
            loggedBoard = true
            AppLog.i("İlk okuma (black=$black, screenOrder=$effectiveScreenOrder, rmse=${"%.2f".format(area.rmsePx)}px, light=${area.isLightTheme}):\n${seen.chunked(8).joinToString("\n")}")
        }

        fun toFenOrder(a: BooleanArray) = BooleanArray(64) { a[if (black) 63 - it else it] }
        val changed = accepted?.let { toFenOrder(SquareAnalyzer.changed(it, cur)) }
        val marks = toFenOrder(SquareAnalyzer.highlighted(f, area))

        return when (val u = tracker.accept(probs, changed, marks, !black, retrying || forcedRead)) {
            is GameTracker.Update.Position -> {
                accepted = cur; acceptedRect = area; emittedRect = area
                retryCount = 0; retryAt = 0L; rejectStreak = 0
                templates.learn(cur, probs, marks, black)
                val dt = (elapsedNow() - t0).coerceAtLeast(1L)
                Event.Position(u.fen, u.posCmd, area, black, u.sideGuessed, u.source, dt, area.rmsePx, area.isLightTheme)
            }
            GameTracker.Update.Unchanged -> {
                if (seen == tracker.placement) {
                    accepted = cur
                    acceptedRect = area
                    templates.learn(cur, probs, marks, black)
                }
                retryCount = 0; retryAt = 0L; rejectStreak = 0
                shiftedEvent ?: Event.Idle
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
