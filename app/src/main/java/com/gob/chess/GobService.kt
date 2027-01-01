package com.gob.chess

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import com.github.bhlangonijr.chesslib.Board
import com.gob.chess.core.AppSettings
import com.gob.chess.core.GameTracker
import com.gob.chess.core.PositionDecoder
import com.gob.chess.engine.EngineLine
import com.gob.chess.engine.Stockfish
import com.gob.chess.ui.ArrowOverlay
import com.gob.chess.ui.CalibrationOverlay
import com.gob.chess.util.AppLog
import com.gob.chess.util.BoardGeometry
import com.gob.chess.vision.BoardDetector
import com.gob.chess.vision.BoardLocator
import com.gob.chess.vision.BoardRect
import com.gob.chess.vision.Frame
import com.gob.chess.vision.PieceRecognizer
import com.gob.chess.vision.ScreenCapture
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tanh

class GobService : AccessibilityService() {

    companion object {
        @Volatile var instance: GobService? = null
        private const val MIN_INTERVAL_MS = 340L
        private const val IDLE_LEGACY_MYTURN_MS = 700L
    }

    private class EvalBar(ctx: Context) : View(ctx) {
        private var target = 0.5f
        private var current = 0.5f
        private val rect = RectF()
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF28313D.toInt() }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF22C55E.toInt() }
        private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99FFFFFF.toInt() }
        private val step = object : Runnable {
            override fun run() {
                val delta = target - current
                if (abs(delta) < 0.004f) {
                    current = target
                    invalidate()
                } else {
                    current += delta * 0.24f
                    invalidate()
                    postOnAnimation(this)
                }
            }
        }

        fun setFraction(f: Float) {
            target = f.coerceIn(0.03f, 0.97f)
            fillPaint.color = when {
                target >= 0.52f -> 0xFF22C55E.toInt()
                target <= 0.48f -> 0xFFEF4444.toInt()
                else -> 0xFF94A3B8.toInt()
            }
            removeCallbacks(step)
            postOnAnimation(step)
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(step)
            super.onDetachedFromWindow()
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            val r = h / 2f
            rect.set(0f, 0f, w, h)
            c.drawRoundRect(rect, r, r, trackPaint)
            rect.set(0f, 0f, (w * current).coerceAtLeast(h), h)
            c.drawRoundRect(rect, r, r, fillPaint)
            val cx = w / 2f
            c.drawRect(cx - 1f, 0f, cx + 1f, h, tickPaint)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val visionThread = Executors.newSingleThreadExecutor()

    private lateinit var wm: WindowManager
    private lateinit var settings: AppSettings
    private lateinit var capture: ScreenCapture
    private lateinit var recognizer: PieceRecognizer
    private lateinit var detector: BoardDetector
    private lateinit var engine: Stockfish
    private val prefs by lazy { getSharedPreferences("gob", MODE_PRIVATE) }

    @Volatile private var session = 0
    private var analysisSeq = 0
    private var fen: String? = null
    private var boardRect: BoardRect? = null
    private var calibrating = false
    private var sideGuessed = false
    private var lastMyTurn = false
    private var mainSearchActive = false
    private var threatPending = false
    private var captureFails = 0
    private var captureInFlight = false
    private var lastCaptureStart = 0L
    private var loopRunnable: Runnable? = null

    private var lastHapticKey: String? = null
    private var lastPosEvent: BoardDetector.Event.Position? = null
    private var lastLines: List<EngineLine> = emptyList()
    private var lastExpandedBoard: String? = null
    private var lastBaseArrows: List<ArrowOverlay.Arrow> = emptyList()
    private var currentThreatArrow: ArrowOverlay.Arrow? = null
    private var currentThreatMove: String? = null
    private var showHud = false
    private var threatMode = false
    private var miniMode = false

    private var bubble: View? = null
    private var bubbleLp: WindowManager.LayoutParams? = null
    private var headRow: LinearLayout? = null
    private var title: TextView? = null
    private var evalPill: TextView? = null
    private var threatBtn: TextView? = null
    private var flipBtn: TextView? = null
    private var gearBtn: TextView? = null
    private var subtitle: TextView? = null
    private var evalBar: EvalBar? = null
    private var arrows: ArrowOverlay? = null
    private var calibrationView: CalibrationOverlay? = null
    private var calFrame: Frame? = null
    private var calBitmap: Bitmap? = null

    @Volatile var isActive = false
        private set

    override fun onServiceConnected() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        settings = AppSettings(this)
        AppLog.init(this)
        showHud = prefs.getBoolean("hud", false)
        threatMode = prefs.getBoolean("threat", false)
        miniMode = prefs.getBoolean("mini", false)
        recognizer = PieceRecognizer(this)
        detector = BoardDetector(recognizer, GameTracker())
        engine = Stockfish(applicationInfo.nativeLibraryDir + "/libstockfish.so")
        capture = ScreenCapture(this, visionThread) { hide -> hideOverlays(hide) }
        visionThread.execute { recognizer.warmup() }
        engine.warmup()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (Build.VERSION.SDK_INT >= 34) return
        if (!isActive || calibrating || !lastMyTurn || fen == null || captureInFlight) return
        if (SystemClock.elapsedRealtime() - lastCaptureStart >= 380L) {
            scheduleLoop(session, 20L)
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) {
            turnActive(false)
            instance = null
            capture.release()
            engine.close()
            visionThread.execute { recognizer.close() }
            visionThread.shutdown()
        }
        super.onDestroy()
    }

    fun turnActive(on: Boolean) {
        if (on == isActive) return
        isActive = on
        session++
        analysisSeq++
        loopRunnable?.let { main.removeCallbacks(it) }
        loopRunnable = null
        main.removeCallbacksAndMessages(null)
        capture.cancel()
        captureInFlight = false
        releaseCalAssets()
        if (on) {
            fen = null; boardRect = null; sideGuessed = false; lastMyTurn = false
            mainSearchActive = false; threatPending = false
            captureFails = 0; lastHapticKey = null
            lastPosEvent = null; lastLines = emptyList(); lastExpandedBoard = null
            lastBaseArrows = emptyList(); currentThreatArrow = null; currentThreatMove = null
            val saved = savedRect()
            boardRect = saved
            visionThread.execute {
                recognizer.warmup()
                detector.setManualLocked(saved)
            }
            engine.warmup()
            addArrows(); addBubble()
            applyMiniMode()
            show("Tahta aranıyor…", "", null)
            scheduleLoop(session, 0L)
        } else {
            engine.cancel(); calibrating = false; sideGuessed = false; lastMyTurn = false
            mainSearchActive = false; threatPending = false
            removeView(calibrationView); calibrationView = null
            removeView(arrows); arrows = null
            removeView(bubble); bubble = null; bubbleLp = null
        }
    }

    private fun releaseCalAssets() {
        calFrame = null
        calBitmap?.takeIf { !it.isRecycled }?.recycle()
        calBitmap = null
    }

    private fun scheduleLoop(s: Int, delayMs: Long) {
        loopRunnable?.let { main.removeCallbacks(it) }
        if (s != session || !isActive || calibrating) {
            loopRunnable = null
            return
        }
        val task = Runnable {
            loopRunnable = null
            loop(s)
        }
        loopRunnable = task
        if (delayMs <= 0L) main.post(task) else main.postDelayed(task, delayMs)
    }

    private fun loop(s: Int) {
        if (s != session || !isActive || calibrating || captureInFlight) return
        captureInFlight = true
        val captureStart = SystemClock.elapsedRealtime()
        lastCaptureStart = captureStart
        val forced = when (settings.sideMode) { 1 -> false; 2 -> true; else -> null }
        val auto = settings.autoDetectBoard
        val wait = settings.stabilityLevel + 1
        val roi = if (!detector.needsFullFrame) boardRect else null
        var lastCode: Int? = null

        capture.capture(roi = roi, keepCopy = false, onFailure = { code -> lastCode = code }) { frame ->
            var event: BoardDetector.Event = BoardDetector.Event.Idle
            var error: String? = null
            if (frame != null && s == session) try {
                detector.forcedBlackBottom = forced
                detector.autoLocate = auto
                detector.requiredStill = wait
                event = detector.process(frame, SystemClock.elapsedRealtime())
            } catch (e: Throwable) {
                AppLog.e("Algılama", e)
                error = e.message ?: e.javaClass.simpleName
            }
            main.post {
                captureInFlight = false
                if (s != session || calibrating) return@post
                val elapsed = SystemClock.elapsedRealtime() - captureStart
                if (frame == null) {
                    if (lastCode == 3) {
                        scheduleLoop(s, 130L)
                        return@post
                    }
                    if (++captureFails >= 5) {
                        val hint = lastCode?.let { "kod $it" } ?: "izni kontrol et"
                        show("Ekran alınamıyor", hint, null)
                    }
                    scheduleLoop(s, (MIN_INTERVAL_MS - elapsed).coerceAtLeast(110L))
                } else if (error != null) {
                    captureFails = 0
                    show("Tanıma hatası", error, null)
                    scheduleLoop(s, 2200L)
                } else {
                    captureFails = 0
                    handle(event)
                    if (isActive && event !== BoardDetector.Event.Lost) {
                        val target = if (Build.VERSION.SDK_INT < 34 && lastMyTurn && fen != null) {
                            IDLE_LEGACY_MYTURN_MS
                        } else MIN_INTERVAL_MS
                        scheduleLoop(s, (target - elapsed).coerceAtLeast(25L))
                    }
                }
            }
        }
    }

    private fun handle(e: BoardDetector.Event) {
        when (e) {
            BoardDetector.Event.Idle -> Unit
            is BoardDetector.Event.Shifted -> applyShiftedRect(e.rect)
            is BoardDetector.Event.Searching -> {
                if (e.clearUi) {
                    clearSuggestion()
                    show("Tahta aranıyor…", "⚙ ile ızgarayı hizala", null)
                }
            }
            BoardDetector.Event.Lost -> {
                clearSuggestion(); show("Oyun bulunamadı", "Kapatılıyor…", null)
                val s = session
                main.postDelayed({ if (s == session && isActive) turnActive(false) }, 2500)
            }
            is BoardDetector.Event.Rejected -> {
                if (e.soft) {
                    subtitle?.text = "Doğrulanıyor…"
                } else {
                    clearSuggestion(); show("Okunuyor…", e.reason, null)
                }
            }
            is BoardDetector.Event.Position -> analyze(e)
        }
    }

    private fun applyShiftedRect(newRect: BoardRect) {
        boardRect = newRect
        val prev = lastPosEvent ?: return
        val updated = BoardDetector.Event.Position(
            prev.fen, prev.posCmd, newRect, prev.blackAtBottom, prev.sideGuessed,
            prev.source, prev.detectMs, newRect.rmsePx, newRect.isLightTheme
        )
        lastPosEvent = updated
        if (lastLines.isNotEmpty() && lastExpandedBoard != null) {
            val whiteToMove = updated.fen.split(' ')[1] == "w"
            val myTurn = whiteToMove != updated.blackAtBottom
            rebuildArrows(updated, lastLines, lastExpandedBoard!!, myTurn)
            currentThreatMove?.let { tm ->
                currentThreatArrow = buildThreatArrow(tm, newRect, updated.blackAtBottom)
            }
            redrawArrows()
        }
    }

    private fun clearSuggestion() {
        analysisSeq++
        fen = null; sideGuessed = false; lastMyTurn = false
        mainSearchActive = false; threatPending = false
        lastPosEvent = null; lastLines = emptyList(); lastExpandedBoard = null
        lastBaseArrows = emptyList(); currentThreatArrow = null; currentThreatMove = null
        engine.cancel(); arrows?.clear()
    }

    private fun flipTurnNow() {
        if (fen == null) return
        val s = session
        visionThread.execute {
            val event = detector.flipSideToMove()
            main.post { if (s == session && isActive) handle(event) }
        }
    }

    private fun analyze(p: BoardDetector.Event.Position) {
        clearSuggestion()
        val reqSeq = analysisSeq
        fen = p.fen; boardRect = p.rect; sideGuessed = p.sideGuessed; lastPosEvent = p
        val board = Board().also { it.loadFromFen(p.fen) }
        lastExpandedBoard = PositionDecoder.expand(p.fen)
        val legal = board.legalMoves().map { it.toString().lowercase() }.toSet()
        if (legal.isEmpty()) {
            show(if (board.isMated) "Mat" else "Pat", "", null); return
        }
        val whiteToMove = p.fen.split(' ')[1] == "w"
        lastMyTurn = whiteToMove != p.blackAtBottom

        if (legal.size == 1) {
            present(
                p, listOf(EngineLine(legal.first(), null, null)),
                depth = 0, isFinal = true, searchMs = 0L, isCritical = true
            )
            return
        }

        mainSearchActive = true
        show(if (lastMyTurn) "Hesaplanıyor…" else "Rakip…", "", null)
        val s = session
        val multiPv = if (settings.showSecondaryArrows) maxOf(settings.multiPv, 2) else settings.multiPv
        engine.analyze(
            p.posCmd,
            settings.thinkTimeMs,
            multiPv,
            allowEarlyStop = true,
            onProgress = { lines, depth, sfMs ->
                main.post {
                    if (s != session || reqSeq != analysisSeq || fen != p.fen) return@post
                    val valid = lines.filter { it.move in legal }
                    if (valid.isNotEmpty()) present(p, valid, depth, false, sfMs, false)
                }
            },
            onResult = { lines, depth, sfMs ->
                main.post {
                    if (s != session || reqSeq != analysisSeq || fen != p.fen) return@post
                    mainSearchActive = false
                    val valid = lines?.filter { it.move in legal }.orEmpty()
                    if (valid.isEmpty()) {
                        show("Motor hatası", "libstockfish.so var mı? Logu kontrol et", null)
                    } else {
                        val isCritical = lastMyTurn && valid.size >= 2 && (
                            (valid[0].mate != null && valid[0].mate!! > 0 && valid[1].mate == null) ||
                                (valid[0].cp != null && valid[1].cp != null && (valid[0].cp!! - valid[1].cp!!) >= 150)
                            )
                        present(p, valid, depth, true, sfMs, isCritical)
                        if ((threatMode || threatPending) && lastMyTurn && !board.isKingAttacked) {
                            threatPending = false
                            requestThreat(p, s, reqSeq)
                        }
                    }
                }
            }
        )
    }

    private fun buildThreatArrow(threatMove: String, r: BoardRect, blackAtBottom: Boolean): ArrowOverlay.Arrow? {
        if (threatMove.length < 4) return null
        val fSq = threatMove.substring(0, 2)
        val tSq = threatMove.substring(2, 4)
        val a = BoardGeometry.squareToScreen(fSq, r, blackAtBottom)
        val b = BoardGeometry.squareToScreen(tSq, r, blackAtBottom)
        val alpha = (200 * (settings.arrowOpacity / 100f)).roundToInt().coerceIn(80, 240)
        return ArrowOverlay.Arrow(
            a.x, a.y, b.x, b.y, r.sqW,
            color = 0xFFEF4444.toInt(), endColor = 0xFFDC2626.toInt(),
            alpha = alpha, isKnight = isKnightMove(fSq, tSq), rank = 98, dashed = true,
            moveKey = "threat:$threatMove"
        )
    }

    private fun requestThreat(p: BoardDetector.Event.Position, s: Int, reqSeq: Int) {
        val parts = p.fen.split(' ')
        if (parts.size < 4) return
        val oppSide = if (parts[1] == "w") "b" else "w"
        val flippedFen = "${parts[0]} $oppSide ${parts[2]} - 0 1"
        val oppBoard = runCatching { Board().also { it.loadFromFen(flippedFen) } }.getOrNull() ?: return
        if (oppBoard.isKingAttacked) return
        val oppLegal = oppBoard.legalMoves().map { it.toString().lowercase() }.toSet()
        if (oppLegal.isEmpty()) return

        engine.analyzeThreat(flippedFen, 220) { threatMove ->
            main.post {
                if (s != session || reqSeq != analysisSeq || fen != p.fen || !threatMode) return@post
                if (threatMove != null && threatMove in oppLegal && threatMove.length >= 4) {
                    currentThreatMove = threatMove
                    currentThreatArrow = buildThreatArrow(threatMove, p.rect, p.blackAtBottom)
                    redrawArrows()
                }
            }
        }
    }

    private fun sqIndex(sq: String): Int = ('8' - sq[1]) * 8 + (sq[0] - 'a')

    private fun isCaptureMove(expanded: String, move: String): Boolean {
        if (move.length < 4) return false
        val fromIdx = sqIndex(move.substring(0, 2))
        val toIdx = sqIndex(move.substring(2, 4))
        if (fromIdx !in 0..63 || toIdx !in 0..63) return false
        if (expanded[toIdx] != '.') return true
        val piece = expanded[fromIdx]
        return (piece == 'P' || piece == 'p') && move[0] != move[2]
    }

    private fun castlingRookPair(expanded: String, move: String): Pair<String, String>? {
        if (move.length != 4) return null
        val piece = expanded[sqIndex(move.substring(0, 2))]
        if (piece != 'K' && piece != 'k') return null
        return when (move) {
            "e1g1" -> "h1" to "f1"
            "e1c1" -> "a1" to "d1"
            "e8g8" -> "h8" to "f8"
            "e8c8" -> "a8" to "d8"
            else -> null
        }
    }

    private fun rebuildArrows(
        p: BoardDetector.Event.Position,
        lines: List<EngineLine>,
        expanded: String,
        myTurn: Boolean
    ) {
        val opScale = settings.arrowOpacity / 100f
        val startColors = intArrayOf(0xFF4ADE80.toInt(), 0xFF38BDF8.toInt(), 0xFFA78BFA.toInt(), 0xFFFB923C.toInt())
        val endColors = intArrayOf(0xFF16A34A.toInt(), 0xFF0284C7.toInt(), 0xFF7C3AED.toInt(), 0xFFEA580C.toInt())
        val baseAlphas = intArrayOf(232, 178, 146, 124)
        val shown = if (settings.showSecondaryArrows) lines.take(4) else lines.take(1)
        val r = p.rect
        val sqSize = (r.sqW + r.sqH) * 0.5f
        val dp = resources.displayMetrics.density
        val sign = if (myTurn) 1 else -1

        arrows?.setBoardTheme(if (settings.adaptiveHalo) p.isLightTheme else true)
        arrows?.setCaptureReticleEnabled(settings.showCaptureReticle)
        arrows?.setBoardBounds(r.fx, r.fy, r.right, r.bottom)

        fun point(square: String) = BoardGeometry.squareToScreen(square, r, p.blackAtBottom)

        val fromCounts = HashMap<String, Int>()
        val fromSeen = HashMap<String, Int>()
        for (l in shown) {
            val fs = l.move.substring(0, 2)
            fromCounts[fs] = (fromCounts[fs] ?: 0) + 1
        }

        val built = ArrayList<ArrowOverlay.Arrow>(shown.size + 2)
        shown.forEachIndexed { i, line ->
            val fromSq = line.move.substring(0, 2)
            val toSq = line.move.substring(2, 4)
            val a = point(fromSq)
            val b = point(toSq)
            val count = fromCounts[fromSq] ?: 1
            val idxInGroup = fromSeen[fromSq] ?: 0
            fromSeen[fromSq] = idxInGroup + 1
            val lane = if (count > 1 && i > 0) {
                val side = if (idxInGroup % 2 == 1) 1f else -1f
                side * (sqSize * 0.115f).coerceIn(5f * dp, 12f * dp)
            } else 0f

            val badgeText = if (i > 0) {
                val lm = line.mate?.times(sign)
                val lc = line.cp?.times(sign)
                when {
                    lm != null -> if (lm > 0) "M$lm" else "-M${abs(lm)}"
                    lc != null -> String.format("%+.1f", lc / 100.0)
                    else -> null
                }
            } else null

            val promoText = if (line.move.length > 4) "=${line.move[4].uppercaseChar()}" else null
            val sCol = if (!myTurn && i == 0) 0xFFFDE047.toInt() else startColors[i]
            val eCol = if (!myTurn && i == 0) 0xFFF59E0B.toInt() else endColors[i]
            val rawAlpha = if (myTurn) baseAlphas[i] else if (i == 0) 198 else (baseAlphas[i] * 0.72f).toInt()
            val alpha = (rawAlpha * opScale).roundToInt().coerceIn(75, 250)

            built.add(
                ArrowOverlay.Arrow(
                    a.x, a.y, b.x, b.y, sqSize, sCol, eCol, alpha,
                    isKnight = isKnightMove(fromSq, toSq), rank = i,
                    badge = badgeText, dashed = false, laneOffset = lane,
                    isCapture = isCaptureMove(expanded, line.move),
                    promotionLabel = promoText,
                    moveKey = line.move
                )
            )
        }

        // Rok hamlesinde yardımcı kale oku
        val bestMove = shown.firstOrNull()?.move
        if (bestMove != null) {
            castlingRookPair(expanded, bestMove)?.let { (rf, rt) ->
                val ra = point(rf)
                val rb = point(rt)
                val rCol = if (myTurn) 0xFF86EFAC.toInt() else 0xFFFDE68A.toInt()
                built.add(
                    ArrowOverlay.Arrow(
                        ra.x, ra.y, rb.x, rb.y, sqSize,
                        color = rCol, endColor = rCol,
                        alpha = (155 * opScale).roundToInt().coerceIn(60, 200),
                        isKnight = false, rank = 97, dashed = false
                    )
                )
            }
        }

        // Rakibin beklenen cevabı (hayalet kesik ok)
        val reply = lines.firstOrNull()?.reply
        if (settings.showExpectedReply && myTurn && reply != null && reply.length >= 4) {
            val rf = reply.substring(0, 2)
            val rt = reply.substring(2, 4)
            val ra = point(rf)
            val rb = point(rt)
            built.add(
                ArrowOverlay.Arrow(
                    ra.x, ra.y, rb.x, rb.y, sqSize,
                    color = 0xFFCBD5E1.toInt(), endColor = 0xFF94A3B8.toInt(),
                    alpha = (145 * opScale).roundToInt().coerceIn(60, 200),
                    isKnight = isKnightMove(rf, rt), rank = 99, dashed = true
                )
            )
        }

        lastBaseArrows = built
    }

    private fun present(
        p: BoardDetector.Event.Position,
        lines: List<EngineLine>,
        depth: Int,
        isFinal: Boolean,
        searchMs: Long,
        isCritical: Boolean
    ) {
        val whiteToMove = p.fen.split(' ')[1] == "w"
        val myTurn = whiteToMove != p.blackAtBottom
        lastMyTurn = myTurn
        lastPosEvent = p
        lastLines = lines
        val expanded = lastExpandedBoard ?: PositionDecoder.expand(p.fen).also { lastExpandedBoard = it }

        val sign = if (myTurn) 1 else -1
        val best = lines.first()
        val cp = best.cp?.times(sign)
        val mate = best.mate?.times(sign)
        val eval = when {
            mate != null -> if (mate > 0) "+M$mate" else "-M${abs(mate)}"
            cp != null -> String.format("%+.2f", cp / 100.0)
            else -> "—"
        }
        evalBar?.setFraction(when {
            mate != null -> if (mate > 0) 1f else 0f
            cp != null -> (0.5 + 0.5 * tanh(cp / 360.0)).toFloat()
            else -> 0.5f
        })

        rebuildArrows(p, lines, expanded, myTurn)
        if (!myTurn || !threatMode) {
            currentThreatArrow = null
            currentThreatMove = null
        }
        redrawArrows()

        val from = best.move.substring(0, 2)
        val index = sqIndex(from)
        val glyph = "♙♘♗♖♕♔♟♞♝♜♛♚".getOrNull("PNBRQKpnbrqk".indexOf(expanded[index]))
        val promo = if (best.move.length > 4) "=" + best.move[4].uppercaseChar() else ""
        val capMark = if (isCaptureMove(expanded, best.move)) "×" else "→"
        val bang = if (isCritical) " !" else ""
        val moveText = "${glyph ?: ""} $from$capMark${best.move.substring(2, 4)}$promo$bang"

        val subText = if (showHud) {
            val sfTag = if (depth > 0) "d$depth ${searchMs}ms" else "0ms"
            "${p.source} ${p.detectMs}ms · ±${"%.1f".format(p.rmsePx)}px · SF $sfTag"
        } else {
            val depthText = if (depth > 0) "d$depth" else "tek"
            val turnTag = if (myTurn) (if (isFinal) depthText else "$depthText · …") else "Rakip · $depthText"
            val side = if (p.sideGuessed) " · sıra yanlışsa ⇄" else ""
            "$turnTag$side".trim()
        }

        val pillTone = when {
            mate != null -> if (mate > 0) 1 else -1
            cp != null && cp >= 90 -> 1
            cp != null && cp <= -90 -> -1
            else -> 0
        }
        show(moveText, subText, eval to pillTone)

        val hKey = "${p.fen}:${best.move}"
        if (settings.hapticFeedback && myTurn && hKey != lastHapticKey) {
            lastHapticKey = hKey
            val code = if (mate != null && mate > 0) HapticFeedbackConstants.VIRTUAL_KEY else HapticFeedbackConstants.CLOCK_TICK
            bubble?.performHapticFeedback(code)
        }
    }

    private fun redrawArrows() {
        val threat = currentThreatArrow
        if (threat == null) {
            arrows?.setArrows(lastBaseArrows)
        } else {
            val list = ArrayList<ArrowOverlay.Arrow>(lastBaseArrows.size + 1)
            list.addAll(lastBaseArrows)
            list.add(threat)
            arrows?.setArrows(list)
        }
    }

    private fun isKnightMove(fromSq: String, toSq: String): Boolean {
        val adx = abs(toSq[0] - fromSq[0])
        val ady = abs(toSq[1] - fromSq[1])
        return (adx == 2 && ady == 1) || (adx == 1 && ady == 2)
    }

    private fun savedRect(): BoardRect? {
        if (!prefs.contains("x1")) return null
        val dm = resources.displayMetrics
        val sw = prefs.getInt("sw", dm.widthPixels)
        val sh = prefs.getInt("sh", dm.heightPixels)
        if (sw != dm.widthPixels || sh != dm.heightPixels) return null
        val fx = prefs.getFloat("fx", prefs.getFloat("x1", 0f))
        val fy = prefs.getFloat("fy", prefs.getFloat("y1", 0f))
        val fw = prefs.getFloat("fw", prefs.getFloat("x2", 0f) - fx)
        val fh = prefs.getFloat("fh", fw)
        val size = ((fw + fh) * 0.5f).roundToInt()
        return if (size >= 180) {
            BoardRect(fx.roundToInt(), fy.roundToInt(), size, fx, fy, fw, fh)
        } else null
    }

    private fun defaultRect(): BoardRect {
        val dm = resources.displayMetrics
        val side = (min(dm.widthPixels, dm.heightPixels) * 0.94f).toInt().coerceAtLeast(180)
        val x = (dm.widthPixels - side) / 2
        val y = (dm.heightPixels - side) / 2
        return BoardRect(x, y, side, x.toFloat(), y.toFloat(), side.toFloat(), side.toFloat())
    }

    private fun autoParkBubble(rect: BoardRect) {
        val b = bubble ?: return
        val lp = bubbleLp ?: return
        val dp = resources.displayMetrics.density
        val dm = resources.displayMetrics
        val bw = if (b.width > 0) b.width else (276 * dp).toInt()
        val bh = if (b.height > 0) b.height else (74 * dp).toInt()
        val gap = (10 * dp).toInt()
        val topSafe = (32 * dp).toInt()

        val targetX = (rect.fx + (rect.fWidth - bw) * 0.5f).roundToInt()
            .coerceIn((8 * dp).toInt(), (dm.widthPixels - bw - (8 * dp).toInt()).coerceAtLeast(0))
        val targetY = when {
            rect.fy - bh - gap >= topSafe -> (rect.fy - bh - gap).roundToInt()
            rect.bottom + bh + gap <= dm.heightPixels - (12 * dp).toInt() -> (rect.bottom + gap).roundToInt()
            else -> topSafe
        }
        lp.x = targetX
        lp.y = targetY
        try { wm.updateViewLayout(b, lp) } catch (_: Exception) {}
        prefs.edit().putInt("bx", lp.x).putInt("by", lp.y).apply()
    }

    private fun startCalibration() {
        if (calibrating) return
        calibrating = true
        clearSuggestion()
        loopRunnable?.let { main.removeCallbacks(it) }
        loopRunnable = null
        capture.cancel()
        captureInFlight = false
        val s = session
        val hint = boardRect ?: savedRect()
        capture.capture(roi = null, keepCopy = true, keepOverlaysHidden = true) { frame ->
            val guessed = if (frame != null) BoardLocator.locateInitial(frame, hint) else null
            main.post {
                if (s != session || !isActive || !calibrating) return@post
                releaseCalAssets()
                calFrame = frame
                if (frame != null) {
                    calBitmap = runCatching {
                        Bitmap.createBitmap(frame.pixels, frame.width, frame.height, Bitmap.Config.ARGB_8888)
                    }.getOrNull()
                }
                showCalibrationOverlay(guessed ?: hint ?: defaultRect())
            }
        }
    }

    private fun showCalibrationOverlay(initial: BoardRect) {
        removeView(calibrationView)
        val f = calFrame
        val overlay = CalibrationOverlay(
            ctx = this,
            initial = initial,
            calBitmap = calBitmap,
            bitmapOriginX = f?.originX ?: 0,
            bitmapOriginY = f?.originY ?: 0,
            onAutoSnap = { current ->
                val frame = calFrame ?: return@CalibrationOverlay
                visionThread.execute {
                    val snapped = BoardLocator.snap(frame, current) ?: BoardLocator.locate(frame)
                    main.post {
                        if (calibrating && snapped != null) calibrationView?.setBoardRect(snapped)
                    }
                }
            },
            onResetAuto = { finishCalibrationReset() },
            onConfirm = { r -> finishCalibration(r) },
            onCancel = { cancelCalibration() }
        )
        wm.addView(overlay, fullScreen(touchable = true))
        calibrationView = overlay
    }

    private fun finishCalibration(rect: BoardRect) {
        val frame = calFrame
        calFrame = null
        removeView(calibrationView); calibrationView = null; calibrating = false
        calBitmap?.takeIf { !it.isRecycled }?.recycle(); calBitmap = null
        hideOverlays(false)

        val dm = resources.displayMetrics
        prefs.edit()
            .putFloat("x1", rect.x.toFloat())
            .putFloat("y1", rect.y.toFloat())
            .putFloat("x2", (rect.x + rect.size).toFloat())
            .putFloat("fx", rect.fx)
            .putFloat("fy", rect.fy)
            .putFloat("fw", rect.fWidth)
            .putFloat("fh", rect.fHeight)
            .putInt("sw", dm.widthPixels)
            .putInt("sh", dm.heightPixels)
            .apply()
        boardRect = rect
        autoParkBubble(rect)
        show("Kalibrasyon tamam", "Tahta okunuyor…", null)

        val s = session
        if (frame != null) {
            captureInFlight = true
            visionThread.execute {
                detector.setManualLocked(rect)
                val event = runCatching {
                    detector.forcedBlackBottom = when (settings.sideMode) { 1 -> false; 2 -> true; else -> null }
                    detector.autoLocate = settings.autoDetectBoard
                    detector.requiredStill = settings.stabilityLevel + 1
                    detector.process(frame, SystemClock.elapsedRealtime())
                }.getOrElse {
                    AppLog.e("Kalibrasyon okuma", it)
                    BoardDetector.Event.Idle
                }
                main.post {
                    captureInFlight = false
                    if (s == session && isActive) {
                        handle(event)
                        scheduleLoop(s, MIN_INTERVAL_MS)
                    }
                }
            }
        } else {
            visionThread.execute { detector.setManualLocked(rect) }
            if (isActive) scheduleLoop(s, 0L)
        }
    }

    private fun finishCalibrationReset() {
        releaseCalAssets()
        removeView(calibrationView); calibrationView = null; calibrating = false
        hideOverlays(false)
        prefs.edit()
            .remove("x1").remove("y1").remove("x2")
            .remove("fx").remove("fy").remove("fw").remove("fh")
            .remove("sw").remove("sh").apply()
        visionThread.execute { detector.setManualLocked(null) }
        show("Otomatik algılama", "Tahta aranıyor…", null)
        if (isActive) scheduleLoop(session, 0L)
    }

    private fun cancelCalibration() {
        releaseCalAssets()
        removeView(calibrationView); calibrationView = null; calibrating = false
        hideOverlays(false)
        if (isActive) scheduleLoop(session, 0L)
    }

    private fun show(head: String, detail: String, evalBadge: Pair<String, Int>?) {
        title?.text = head
        subtitle?.text = detail
        val pill = evalPill ?: return
        if (evalBadge == null) {
            pill.visibility = View.GONE
        } else {
            val dp = resources.displayMetrics.density
            val (txt, tone) = evalBadge
            pill.visibility = View.VISIBLE
            pill.text = txt
            val (bg, fg) = when {
                tone > 0 -> 0xFF174F2E.toInt() to 0xFF7CF2A5.toInt()
                tone < 0 -> 0xFF5D1F24.toInt() to 0xFFFFA3A8.toInt()
                else -> 0xFF26303D.toInt() to 0xFFD2DCE8.toInt()
            }
            pill.setTextColor(fg)
            pill.background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = 7f * dp
            }
        }
    }

    private fun applyMiniMode() {
        val dp = resources.displayMetrics.density
        val widthPx = ((if (miniMode) 172 else 282) * dp).toInt()
        val vis = if (miniMode) View.GONE else View.VISIBLE
        subtitle?.visibility = vis
        evalBar?.visibility = vis
        threatBtn?.visibility = vis
        flipBtn?.visibility = vis
        gearBtn?.visibility = vis
        (headRow?.layoutParams as? LinearLayout.LayoutParams)?.width = widthPx
        headRow?.requestLayout()
    }

    private fun updateThreatBtnStyle() {
        threatBtn?.setTextColor(if (threatMode) 0xFFF87171.toInt() else 0xFF64748B.toInt())
    }

    private fun hideOverlays(hide: Boolean): Boolean {
        val v = if (hide) View.INVISIBLE else View.VISIBLE
        var changed = false
        arrows?.let { a ->
            if (a.visibility != v) {
                a.visibility = v
                if (hide) changed = true
            }
        }
        val b = bubble
        if (b != null) {
            val r = boardRect
            val at = IntArray(2).also { b.getLocationOnScreen(it) }
            val overlaps = r == null || (at[1] < r.bottom && at[1] + b.height > r.fy &&
                at[0] < r.right && at[0] + b.width > r.fx)
            val bv = if (hide && overlaps) View.INVISIBLE else View.VISIBLE
            if (b.visibility != bv) {
                b.visibility = bv
                if (hide && overlaps) changed = true
            }
        }
        return changed
    }

    private fun removeView(v: View?) {
        if (v != null) try { wm.removeView(v) } catch (_: Exception) {}
    }

    private fun fullScreen(touchable: Boolean): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touchable) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(
            -1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT
        ).also {
            it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            it.fitInsetsTypes = 0
        }
    }

    private fun addArrows() {
        val v = ArrowOverlay(this)
        wm.addView(v, fullScreen(touchable = false))
        arrows = v
    }

    private fun addBubble() {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            text = value; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(10), px(12), px(10))
            background = GradientDrawable().apply {
                setColor(0xEE0D1218.toInt())
                cornerRadius = 18f * dp
                setStroke(px(1).coerceAtLeast(1), 0xFF2B3543.toInt())
            }
        }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val t = label("gobchess", 16.5f, Color.WHITE, bold = true)
        val pill = label("", 11.5f, 0xFFD2DCE8.toInt(), bold = true).apply {
            setPadding(px(7), px(2), px(7), px(2))
            visibility = View.GONE
            setOnClickListener {
                showHud = !showHud
                prefs.edit().putBoolean("hud", showHud).apply()
            }
        }
        val threat = label("⚠", 14.5f, 0xFF64748B.toInt()).apply {
            setPadding(px(5), 0, px(5), 0)
            setOnClickListener {
                threatMode = !threatMode
                prefs.edit().putBoolean("threat", threatMode).apply()
                updateThreatBtnStyle()
                if (!threatMode) {
                    threatPending = false
                    currentThreatArrow = null
                    currentThreatMove = null
                    redrawArrows()
                } else {
                    val p = lastPosEvent
                    if (p != null && fen != null && lastMyTurn) {
                        if (mainSearchActive) threatPending = true
                        else requestThreat(p, session, analysisSeq)
                    }
                }
            }
        }
        val flip = label("⇄", 15.5f, 0xFF9FB0C2.toInt()).apply {
            setPadding(px(5), 0, px(5), 0)
            setOnClickListener { flipTurnNow() }
        }
        val gear = label("⚙", 15.5f, 0xFF9FB0C2.toInt()).apply {
            setPadding(px(5), 0, px(6), 0)
            setOnClickListener { startCalibration() }
            setOnLongClickListener {
                startActivity(Intent(this@GobService, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }
        }
        val close = label("✕", 14.5f, 0xFF9FB0C2.toInt()).apply { setOnClickListener { turnActive(false) } }

        head.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(pill, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = px(3) })
        head.addView(threat); head.addView(flip); head.addView(gear); head.addView(close)

        val sub = label("", 11f, 0xFF8B98A8.toInt()).apply {
            setPadding(0, px(2), 0, 0)
            setOnClickListener { if (sideGuessed) flipTurnNow() }
        }
        val bar = EvalBar(this)

        root.addView(head, LinearLayout.LayoutParams(px(282), -2))
        root.addView(sub, LinearLayout.LayoutParams(px(282), -2))
        root.addView(bar, LinearLayout.LayoutParams(px(282), px(5)).apply { topMargin = px(7) })

        val lp = WindowManager.LayoutParams(
            -2, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("bx", px(16))
            y = prefs.getInt("by", px(40))
        }
        var startX = 0f; var startY = 0f; var originX = 0; var originY = 0
        var dragged = false; var lastTapAt = 0L
        root.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = e.rawX; startY = e.rawY; originX = lp.x; originY = lp.y; dragged = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - startX
                    val dy = e.rawY - startY
                    if (abs(dx) > px(6) || abs(dy) > px(6)) dragged = true
                    lp.x = originX + dx.toInt()
                    lp.y = originY + dy.toInt()
                    wm.updateViewLayout(root, lp)
                }
                MotionEvent.ACTION_UP -> {
                    if (dragged) {
                        prefs.edit().putInt("bx", lp.x).putInt("by", lp.y).apply()
                    } else {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTapAt <= 320L) {
                            miniMode = !miniMode
                            prefs.edit().putBoolean("mini", miniMode).apply()
                            applyMiniMode()
                            lastTapAt = 0L
                        } else {
                            lastTapAt = now
                        }
                    }
                }
            }
            true
        }
        wm.addView(root, lp)
        bubble = root; bubbleLp = lp; headRow = head; title = t; evalPill = pill
        threatBtn = threat; flipBtn = flip; gearBtn = gear; subtitle = sub; evalBar = bar
        updateThreatBtnStyle()
    }
}
