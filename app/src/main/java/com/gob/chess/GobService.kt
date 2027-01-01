package com.gob.chess

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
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
import kotlin.math.roundToInt

class GobService : AccessibilityService() {

    companion object {
        @Volatile var instance: GobService? = null
        private val LINE_COLORS = intArrayOf(
            0xFF4ADE80.toInt(),
            0xFF38BDF8.toInt(),
            0xFFA78BFA.toInt(),
            0xFFFB923C.toInt()
        )
        private const val PRIMARY_BEST_END = 0xFF16A34A.toInt()
        private const val PRIMARY_PROMO_START = 0xFFFDE047.toInt()
        private const val PRIMARY_PROMO_END = 0xFFF59E0B.toInt()
        private const val THREAT_COLOR = 0xFFF43F5E.toInt()
        private const val IDLE_GAP_MS = 280L
        private const val TRACKED_GAP_MS = 340L
        private const val LOST_GAP_MS = 700L
        private const val BURST_INTERVAL_MS = 160L
        private const val EVENT_DEBOUNCE_MS = 110L
        private const val BURST_WINDOW_MS = 1_100L
    }

    var isActive = false; private set

    private val main = Handler(Looper.getMainLooper())
    private val visionThread = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("gob", MODE_PRIVATE) }
    private lateinit var settings: AppSettings
    private lateinit var wm: WindowManager
    private lateinit var recognizer: PieceRecognizer
    private lateinit var detector: BoardDetector
    private lateinit var capture: ScreenCapture
    private lateinit var engine: Stockfish

    private var arrowView: ArrowOverlay? = null
    private var arrowLp: WindowManager.LayoutParams? = null
    private var bubble: LinearLayout? = null
    private var evalPill: TextView? = null
    private var title: TextView? = null
    private var subtitle: TextView? = null
    private var threatBtn: TextView? = null
    private var flipBtn: TextView? = null
    private var calib: CalibrationOverlay? = null
    private var calibLp: WindowManager.LayoutParams? = null

    private var busy = false
    private var calibrating = false
    private var session = 0
    private var showHud = false
    private var miniMode = false
    private var forceThreatOnce = false
    private var lastTapMs = 0L
    private var burstUntilMs = 0L
    private var lastCaptureMs = 0L
    private var lastAppliedRect: BoardRect? = null
    private var lastBlackBottom = false
    private var lastExpandedBoard = ""
    private var lastPosEvent: BoardDetector.Event.Position? = null
    private var lastLines: List<EngineLine> = emptyList()
    private var lastMyTurn = true
    private var lastDepth = 0
    private var lastIsFinal = false
    private var lastSearchMs = 0L
    private var lastThreatMove: String? = null
    private var lastEventTime = 0L
    private var lastEventPkg: String? = null
    private var lastEngineKey: String? = null
    private var lastStatus = ""

    private val loop = Runnable { if (isActive && !calibrating) requestCapture() }
    private val stopMissing = Runnable { if (isActive) { toast("Oyun bulunamadı"); turnActive(false) } }
    private val hideOverlays: (Boolean) -> Boolean = { hide ->
        val av = arrowView
        if (av != null) {
            av.visibility = if (hide) View.INVISIBLE else View.VISIBLE
            true
        } else false
    }

    override fun onServiceConnected() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        settings = AppSettings(this)
        AppLog.init(this)
        recognizer = PieceRecognizer(this)
        detector = BoardDetector(recognizer, GameTracker())
        capture = ScreenCapture(this, visionThread, hideOverlays)
        engine = Stockfish(applicationInfo.nativeLibraryDir + "/libstockfish.so")
        showHud = prefs.getBoolean("hud", false)
        instance = this
        AppLog.i("Servis bağlandı")
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        if (!isActive || calibrating) return
        val type = e?.eventType ?: return
        if (type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) return
        val pkg = e.packageName?.toString()
        if (pkg == packageName) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastEventTime < EVENT_DEBOUNCE_MS) return
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != null && pkg != lastEventPkg) {
            lastEventPkg = pkg
            AppLog.i("Ön plan uygulama: $pkg")
        }
        lastEventTime = now
        burstUntilMs = now + BURST_WINDOW_MS
        if (!busy) {
            val wait = (BURST_INTERVAL_MS - (now - lastCaptureMs)).coerceAtLeast(0L)
            main.removeCallbacks(loop)
            if (wait == 0L) requestCapture() else main.postDelayed(loop, wait)
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) {
            turnActive(false)
            instance = null
            capture.cancel()
            engine.close()
            visionThread.execute {
                capture.releaseBitmaps()
                recognizer.close()
            }
            visionThread.shutdown()
        }
        super.onDestroy()
    }

    fun turnActive(on: Boolean) {
        if (isActive == on) return
        isActive = on
        session++
        main.removeCallbacks(loop)
        main.removeCallbacks(stopMissing)
        capture.cancel()
        engine.cancel()
        busy = false
        clearSuggestion()
        lastEventPkg = null
        lastAppliedRect = null
        burstUntilMs = SystemClock.elapsedRealtime() + 2_000L
        if (on) {
            applySettings()
            detector.setManualLocked(savedRect())
            addArrow()
            addBubble()
            setText("—", "Hazırlanıyor…", "")
            // İlk kareyi geciktirmeden başlat; motor ve ONNX paralel ısınsın.
            engine.warmup()
            visionThread.execute { recognizer.warmup() }
            schedule(60L)
            AppLog.i("Başlatıldı · taraf=${settings.sideName} süre=${settings.thinkTimeMs}ms hat=${settings.multiPv}")
        } else {
            cancelCalibration()
            removeOverlays()
            AppLog.i("Durduruldu")
        }
    }

    private fun applySettings() {
        detector.autoLocate = settings.autoDetectBoard
        detector.requiredStill = settings.stabilityLevel + 1
        detector.forcedBlackBottom = when (settings.sideMode) { 1 -> false; 2 -> true; else -> null }
    }

    private fun schedule(ms: Long) {
        main.removeCallbacks(loop)
        if (isActive && !calibrating) main.postDelayed(loop, ms)
    }

    private fun nextGapMs(): Long {
        val now = SystemClock.elapsedRealtime()
        return when {
            now < burstUntilMs -> BURST_INTERVAL_MS
            !detector.needsFullFrame -> TRACKED_GAP_MS
            lastStatus == "Kayıp" -> LOST_GAP_MS
            else -> IDLE_GAP_MS
        }
    }

    private fun clearSuggestion() {
        lastEngineKey = null
        lastThreatMove = null
        lastLines = emptyList()
        lastPosEvent = null
        lastDepth = 0
        lastIsFinal = false
        lastSearchMs = 0L
        lastExpandedBoard = ""
        arrowView?.clear()
        updateFlipBtn(false)
        updateThreatBtn(false)
    }

    private fun requestCapture() {
        if (!isActive || calibrating || busy) return
        busy = true
        lastCaptureMs = SystemClock.elapsedRealtime()
        val id = session
        val roi = if (detector.needsFullFrame) null else lastAppliedRect
        capture.capture(
            roi = roi,
            onFailure = { code -> if (id == session && code == 3) main.post { schedule(900L) } }
        ) { frame ->
            if (id != session) return@capture
            if (frame == null) {
                main.post { if (id == session) { busy = false; schedule(nextGapMs()) } }
                return@capture
            }
            val event = try {
                detector.process(frame, SystemClock.elapsedRealtime())
            } catch (e: Throwable) {
                AppLog.e("Algılama", e)
                BoardDetector.Event.Rejected("Algılama hatası")
            }
            main.post {
                if (id == session) {
                    busy = false
                    handle(event)
                    schedule(nextGapMs())
                }
            }
        }
    }

    private fun handle(e: BoardDetector.Event) {
        if (e !is BoardDetector.Event.Lost) main.removeCallbacks(stopMissing)
        when (e) {
            BoardDetector.Event.Idle -> Unit
            is BoardDetector.Event.Shifted -> applyShiftedRect(e.rect)
            is BoardDetector.Event.Searching -> {
                if (e.clearUi) {
                    engine.cancel()
                    clearSuggestion()
                    lastAppliedRect = null
                }
                setText("?", "Tahta aranıyor…", if (lastStatus == "Kayıp") "Kayıp" else "")
                lastStatus = "Ara"
            }
            BoardDetector.Event.Lost -> {
                if (lastStatus != "Kayıp") {
                    lastStatus = "Kayıp"
                    engine.cancel()
                    clearSuggestion()
                    lastAppliedRect = null
                    setText("×", "Tahta görünmüyor…", "")
                    main.postDelayed(stopMissing, 2500L)
                }
            }
            is BoardDetector.Event.Rejected -> {
                if (e.soft) {
                    AppLog.w("Kısa doğrulama tekrarı: ${e.reason}")
                } else {
                    engine.cancel()
                    clearSuggestion()
                    setText("!", e.reason, "")
                }
            }
            is BoardDetector.Event.Position -> {
                lastStatus = ""
                lastAppliedRect = e.rect
                lastBlackBottom = e.blackAtBottom
                lastPosEvent = e
                lastExpandedBoard = PositionDecoder.expand(e.fen.substringBefore(' '))
                updateArrowRect(e.rect)
                updateFlipBtn(true)
                updateThreatBtn(settings.showThreatArrow)
                val myTurn = e.fen.split(' ')[1] == if (e.blackAtBottom) "b" else "w"
                lastMyTurn = myTurn
                val key = e.posCmd
                if (key != lastEngineKey) {
                    lastEngineKey = key
                    lastThreatMove = null
                    lastLines = emptyList()
                    if (!myTurn && !settings.showOpponentMoves) {
                        engine.cancel()
                        arrowView?.clear()
                        setText("…", "Rakip oynuyor", e.fen)
                    } else {
                        analyze(e, myTurn)
                    }
                }
            }
        }
    }

    private fun applyShiftedRect(newRect: BoardRect) {
        val old = lastAppliedRect
        lastAppliedRect = newRect
        updateArrowRect(newRect)
        if (old != null) {
            val dx = newRect.fx - old.fx
            val dy = newRect.fy - old.fy
            val scaleDiff = abs(newRect.fWidth - old.fWidth) + abs(newRect.fHeight - old.fHeight)
            if (scaleDiff < 0.9f && lastLines.isNotEmpty()) {
                arrowView?.shiftArrows(dx, dy, (newRect.sqW + newRect.sqH) * 0.5f)
            } else if (lastLines.isNotEmpty()) {
                val p = lastPosEvent
                if (p != null) {
                    arrowView?.setArrows(
                        rebuildArrows(lastLines, p.rect.copy(
                            x = newRect.x, y = newRect.y, size = newRect.size,
                            fx = newRect.fx, fy = newRect.fy,
                            fWidth = newRect.fWidth, fHeight = newRect.fHeight,
                            rmsePx = newRect.rmsePx, isLightTheme = newRect.isLightTheme
                        ), p.blackAtBottom, lastMyTurn, lastThreatMove),
                        newRect.isLightTheme
                    )
                }
            }
            lastPosEvent = lastPosEvent?.let {
                BoardDetector.Event.Position(
                    it.fen, it.posCmd, newRect, it.blackAtBottom,
                    it.sideGuessed, it.source, it.detectMs, newRect.rmsePx, newRect.isLightTheme
                )
            }
        }
    }

    private fun analyze(p: BoardDetector.Event.Position, myTurn: Boolean) {
        val id = session
        val key = p.posCmd
        val multiPv = if (settings.showSecondaryArrows) settings.multiPv else 1
        engine.analyze(
            p.posCmd,
            settings.thinkTimeMs,
            multiPv,
            allowEarlyStop = settings.thinkTimeMs <= 2000,
            onProgress = { lines, depth, elapsed ->
                main.post {
                    if (id == session && key == lastEngineKey && isActive && !calibrating) {
                        present(p, myTurn, lines, depth, elapsed, isFinal = false)
                    }
                }
            }
        ) { lines, depth, elapsed ->
            main.post {
                if (id != session || key != lastEngineKey || !isActive || calibrating) return@post
                if (lines.isNullOrEmpty()) {
                    setText("!", "Motor yanıt vermedi", "")
                    lastEngineKey = null
                    return@post
                }
                present(p, myTurn, lines, depth, elapsed, isFinal = true)
                val shouldThreat = (myTurn && (settings.showThreatArrow || forceThreatOnce))
                if (shouldThreat) {
                    forceThreatOnce = false
                    requestThreat(id, key, p.fen, p.rect, p.blackAtBottom, myTurn, lines)
                }
            }
        }
    }

    private fun requestThreat(
        id: Int,
        key: String,
        fen: String,
        rect: BoardRect,
        black: Boolean,
        myTurn: Boolean,
        lines: List<EngineLine>
    ) {
        val parts = fen.split(' ').toMutableList()
        if (parts.size < 2) return
        parts[1] = if (parts[1] == "w") "b" else "w"
        if (parts.size >= 4) parts[3] = "-"
        val flipped = parts.joinToString(" ")
        engine.analyzeThreat(flipped, 220) { threat ->
            main.post {
                if (id != session || key != lastEngineKey || !isActive || calibrating) return@post
                if (threat != null) {
                    lastThreatMove = threat
                    val list = rebuildArrows(lines, rect, black, myTurn, threat)
                    arrowView?.setArrows(list, rect.isLightTheme)
                }
            }
        }
    }

    private fun buildThreatArrow(uci: String, r: BoardRect, black: Boolean): ArrowOverlay.Arrow? {
        if (uci.length < 4) return null
        val a = BoardGeometry.squareToScreen(uci.substring(0, 2), r, black)
        val b = BoardGeometry.squareToScreen(uci.substring(2, 4), r, black)
        val sqSize = (r.sqW + r.sqH) * 0.5f
        return ArrowOverlay.Arrow(
            a.x, a.y, b.x, b.y, sqSize,
            color = THREAT_COLOR, endColor = THREAT_COLOR,
            widthFactor = 0.86f, opacity = 0.82f, dashed = true, rank = 2
        )
    }

    private fun isCaptureMove(uci: String): Boolean {
        if (lastExpandedBoard.length != 64 || uci.length < 4) return false
        val fromFile = uci[0] - 'a'
        val fromRank = uci[1] - '1'
        val toFile = uci[2] - 'a'
        val toRank = uci[3] - '1'
        if (toFile !in 0..7 || toRank !in 0..7) return false
        val dst = lastExpandedBoard[(7 - toRank) * 8 + toFile]
        if (dst != '.') return true
        // Geçerken alma (en passant)
        val src = if (fromFile in 0..7 && fromRank in 0..7) lastExpandedBoard[(7 - fromRank) * 8 + fromFile] else '.'
        return (src == 'P' || src == 'p') && fromFile != toFile
    }

    private fun rebuildArrows(
        lines: List<EngineLine>,
        r: BoardRect,
        black: Boolean,
        myTurn: Boolean,
        threatMove: String?
    ): List<ArrowOverlay.Arrow> {
        val visible = if (settings.showSecondaryArrows) lines.take(settings.multiPv) else lines.take(1)
        val count = visible.size
        val dp = resources.displayMetrics.density
        val out = ArrayList<ArrowOverlay.Arrow>(count + 2)
        val fromCounts = HashMap<String, Int>(4)
        val sqSize = (r.sqW + r.sqH) * 0.5f

        for (i in visible.indices) {
            val l = visible[i]
            if (l.move.length < 4) continue
            val fromSq = l.move.substring(0, 2)
            val toSq = l.move.substring(2, 4)
            val idxInGroup = fromCounts[fromSq] ?: 0
            fromCounts[fromSq] = idxInGroup + 1

            val maxLane = (sqSize * 0.18f).coerceAtLeast(3f * dp)
            val baseLane = (sqSize * 0.095f).coerceIn(minOf(4f * dp, maxLane * 0.56f), 10f * dp)
            val lane = if (count > 1 && i > 0) {
                val tier = (idxInGroup + 1) / 2
                val side = if (idxInGroup % 2 == 1) 1f else -1f
                val mult = when (tier) {
                    0 -> 0f
                    1 -> 1f
                    else -> 1.78f
                }
                (side * mult * baseLane).coerceIn(-maxLane, maxLane)
            } else 0f

            val a = BoardGeometry.squareToScreen(fromSq, r, black)
            val b = BoardGeometry.squareToScreen(toSq, r, black)
            val promo = if (l.move.length >= 5) l.move[4].uppercaseChar().toString() else null
            val captureMove = isCaptureMove(l.move)

            val startColor = when {
                !myTurn -> 0xFFF59E0B.toInt()
                i == 0 && promo != null -> PRIMARY_PROMO_START
                i < LINE_COLORS.size -> LINE_COLORS[i]
                else -> LINE_COLORS.last()
            }
            val endColor = when {
                !myTurn -> 0xFFD97706.toInt()
                i == 0 && promo != null -> PRIMARY_PROMO_END
                i == 0 -> PRIMARY_BEST_END
                else -> startColor
            }
            val widthFactor = when {
                i == 0 -> 1.00f
                i == 1 -> 0.80f
                else -> 0.72f
            }
            val baseAlpha = settings.arrowOpacity / 100f
            val opacity = when {
                !myTurn -> (baseAlpha * 0.82f).coerceAtLeast(0.45f)
                i == 0 -> baseAlpha
                i == 1 -> (baseAlpha * 0.72f).coerceAtLeast(0.32f)
                else -> (baseAlpha * 0.58f).coerceAtLeast(0.24f)
            }
            // Temiz görünüm: ok sırası yerine yalnızca terfi (=Q/=N) varsa rozet göster
            val badge = promo
            out.add(
                ArrowOverlay.Arrow(
                    a.x, a.y, b.x, b.y, sqSize,
                    color = startColor, endColor = endColor,
                    widthFactor = widthFactor, opacity = opacity,
                    laneOffset = lane, badge = badge,
                    rank = i + 1, isCapture = captureMove && i == 0,
                    isPromotion = promo != null
                )
            )
        }

        // Birinci hamle için beklenen rakip cevabı (kesikli yardımcı ok)
        val best = visible.firstOrNull()
        if (myTurn && settings.showExpectedReply && best?.reply != null && best.reply.length >= 4) {
            val ra = BoardGeometry.squareToScreen(best.reply.substring(0, 2), r, black)
            val rb = BoardGeometry.squareToScreen(best.reply.substring(2, 4), r, black)
            out.add(
                ArrowOverlay.Arrow(
                    ra.x, ra.y, rb.x, rb.y, sqSize,
                    color = 0xFFFDE68A.toInt(), endColor = 0xFFF59E0B.toInt(),
                    widthFactor = 0.72f, opacity = 0.78f, dashed = true, rank = 3
                )
            )
        }

        // Rakip tehdit oku
        if (myTurn && threatMove != null) {
            buildThreatArrow(threatMove, r, black)?.let { out.add(it) }
        }
        return out
    }

    private fun buildSubtitle(
        p: BoardDetector.Event.Position,
        myTurn: Boolean,
        depth: Int,
        isFinal: Boolean,
        searchMs: Long
    ): String = if (showHud) {
        val sfTag = if (depth > 0) "d$depth ${searchMs}ms" else "0ms"
        "${p.source} ${p.detectMs}ms · ±${"%.1f".format(p.rmsePx)}px · SF $sfTag"
    } else {
        val depthText = if (depth > 0) "d$depth" else "tek"
        val turnTag = if (myTurn) (if (isFinal) depthText else "$depthText · …") else "Rakip · $depthText"
        val side = if (p.sideGuessed) " · sıra yanlışsa ⇄" else ""
        "$turnTag$side".trim()
    }

    private fun refreshSubtitle() {
        val p = lastPosEvent ?: return
        subtitle?.text = buildSubtitle(p, lastMyTurn, lastDepth, lastIsFinal, lastSearchMs)
    }

    private fun present(
        p: BoardDetector.Event.Position,
        myTurn: Boolean,
        lines: List<EngineLine>,
        depth: Int,
        searchMs: Long,
        isFinal: Boolean
    ) {
        lastLines = lines
        lastDepth = depth
        lastIsFinal = isFinal
        lastSearchMs = searchMs
        val list = rebuildArrows(lines, p.rect, p.blackAtBottom, myTurn, if (isFinal) lastThreatMove else null)
        arrowView?.setArrows(list, p.rect.isLightTheme)
        val best = lines.first()
        val moveStr = prettyMove(best.move)
        val subText = buildSubtitle(p, myTurn, depth, isFinal, searchMs)
        setText(evalText(best), moveStr, subText)
        updateEvalPillColor(best)
    }

    private fun updateEvalPillColor(l: EngineLine) {
        val pill = evalPill ?: return
        val bgColor = when {
            l.mate != null && l.mate > 0 -> 0xFF15803D.toInt()
            l.mate != null && l.mate < 0 -> 0xFFB91C1C.toInt()
            l.cp != null && l.cp >= 150 -> 0xFF166534.toInt()
            l.cp != null && l.cp <= -150 -> 0xFF991B1B.toInt()
            else -> 0xFF1F2937.toInt()
        }
        (pill.background as? GradientDrawable)?.setColor(bgColor)
    }

    private fun prettyMove(uci: String): String {
        if (uci.length < 4) return uci
        val promo = if (uci.length >= 5) "=${uci[4].uppercaseChar()}" else ""
        return "${uci.substring(0, 2)}→${uci.substring(2, 4)}$promo"
    }

    private fun evalText(l: EngineLine) = when {
        l.mate != null -> (if (l.mate > 0) "+M" else "-M") + abs(l.mate)
        l.cp != null -> "%+.1f".format(l.cp / 100f)
        else -> "—"
    }

    private fun updateFlipBtn(visible: Boolean) {
        flipBtn?.visibility = if (visible && !miniMode) View.VISIBLE else View.GONE
    }

    private fun updateThreatBtn(active: Boolean) {
        val btn = threatBtn ?: return
        btn.visibility = if (lastPosEvent != null && !miniMode) View.VISIBLE else View.GONE
        btn.setTextColor(if (active) 0xFFF43F5E.toInt() else 0xFF9CA3AF.toInt())
    }

    private fun setText(score: String, best: String, sub: String) {
        evalPill?.text = score
        title?.text = best
        subtitle?.text = sub
        subtitle?.visibility = if (sub.isEmpty() || miniMode) View.GONE else View.VISIBLE
    }

    private fun updateArrowRect(r: BoardRect) {
        arrowView?.setBoardRect(RectF(r.fx, r.fy, r.right, r.bottom))
    }

    private fun overlayType() = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY

    private fun addArrow() {
        val av = ArrowOverlay(this)
        val lp = WindowManager.LayoutParams(
            -1, -1, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        wm.addView(av, lp)
        arrowView = av
        arrowLp = lp
    }

    private fun addBubble() {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(0xE80D1117.toInt())
                cornerRadius = 24 * dp
                setStroke(px(1), 0x44FFFFFF)
            }
            setPadding(px(8), px(6), px(10), px(6))
            elevation = 8 * dp
        }
        val pill = TextView(this).apply {
            text = "—"; textSize = 14f; setTextColor(Color.WHITE)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { setColor(0xFF1F2937.toInt()); cornerRadius = 15 * dp }
            setPadding(px(9), px(4), px(9), px(4))
            setOnClickListener {
                showHud = !showHud
                prefs.edit().putBoolean("hud", showHud).apply()
                refreshSubtitle()
            }
        }
        val t = TextView(this).apply {
            text = "Hazır"; textSize = 13.5f; setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        }
        val s = TextView(this).apply {
            textSize = 10f; setTextColor(0xFF9CA3AF.toInt()); maxLines = 1
            visibility = View.GONE
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(9), 0, px(6), 0)
            addView(t); addView(s)
        }
        fun icon(label: String, color: Int, desc: String) = TextView(this).apply {
            text = label; textSize = 16f; setTextColor(color)
            contentDescription = desc
            setPadding(px(6), px(2), px(6), px(2))
        }
        val threat = icon("⚠", 0xFF9CA3AF.toInt(), "Rakip tehdit oku").apply {
            visibility = View.GONE
            setOnClickListener {
                val p = lastPosEvent ?: return@setOnClickListener
                if (lastThreatMove != null && !settings.showThreatArrow) {
                    lastThreatMove = null
                    updateThreatBtn(false)
                    arrowView?.setArrows(rebuildArrows(lastLines, p.rect, p.blackAtBottom, lastMyTurn, null), p.rect.isLightTheme)
                } else {
                    settings.showThreatArrow = !settings.showThreatArrow
                    updateThreatBtn(settings.showThreatArrow)
                    if (settings.showThreatArrow && lastMyTurn && lastLines.isNotEmpty()) {
                        requestThreat(session, p.posCmd, p.fen, p.rect, p.blackAtBottom, lastMyTurn, lastLines)
                    } else if (!settings.showThreatArrow) {
                        lastThreatMove = null
                        arrowView?.setArrows(rebuildArrows(lastLines, p.rect, p.blackAtBottom, lastMyTurn, null), p.rect.isLightTheme)
                    }
                }
            }
        }
        val flip = icon("⇄", 0xFF58A6FF.toInt(), "Sırayı çevir").apply {
            visibility = View.GONE
            setOnClickListener {
                val ev = detector.flipSideToMove()
                if (ev is BoardDetector.Event.Position) handle(ev)
            }
        }
        val gear = icon("⚙", 0xFF9CA3AF.toInt(), "Kalibre et").apply {
            setOnClickListener { startCalibration() }
            setOnLongClickListener {
                startActivity(Intent(this@GobService, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }
        }
        val close = icon("✕", 0xFFFF6B6B.toInt(), "Durdur").apply { setOnClickListener { turnActive(false) } }

        root.addView(pill); root.addView(textCol); root.addView(threat); root.addView(flip); root.addView(gear); root.addView(close)

        val lp = WindowManager.LayoutParams(
            -2, -2, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = px(12); y = px(74)
        }
        var startX = 0f; var startY = 0f; var originX = 0; var originY = 0; var dragged = false
        root.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = e.rawX; startY = e.rawY; originX = lp.x; originY = lp.y; dragged = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - startX
                    val dy = e.rawY - startY
                    if (abs(dx) > px(6) || abs(dy) > px(6)) dragged = true
                    val dm = resources.displayMetrics
                    val bw = if (root.width > 0) root.width else px(282)
                    val bh = if (root.height > 0) root.height else px(74)
                    lp.x = (originX + dx.toInt()).coerceIn(0, (dm.widthPixels - bw).coerceAtLeast(0))
                    lp.y = (originY + dy.toInt()).coerceIn(0, (dm.heightPixels - bh).coerceAtLeast(0))
                    wm.updateViewLayout(root, lp)
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastTapMs < 320L) {
                            miniMode = !miniMode
                            textCol.visibility = if (miniMode) View.GONE else View.VISIBLE
                            updateThreatBtn(settings.showThreatArrow)
                            updateFlipBtn(lastPosEvent != null)
                        }
                        lastTapMs = now
                    }
                }
            }
            true
        }
        wm.addView(root, lp)
        bubble = root; evalPill = pill; title = t; subtitle = s; threatBtn = threat; flipBtn = flip
    }

    private fun startCalibration() {
        if (calibrating) return
        calibrating = true
        main.removeCallbacks(loop)
        main.removeCallbacks(stopMissing)
        session++
        capture.cancel()
        engine.cancel()
        busy = false
        clearSuggestion()
        setText("…", "Tahta bulunuyor…", "")
        val id = session
        capture.capture(roi = null, keepCopy = true, keepOverlaysHidden = true) { frame ->
            val found = frame?.let { BoardLocator.locateInitial(it, lastAppliedRect ?: savedRect()) }
            main.post {
                arrowView?.visibility = View.VISIBLE
                if (id != session || !isActive) return@post
                if (frame == null) {
                    toast("Ekran görüntüsü alınamadı")
                    calibrating = false; schedule(300L); return@post
                }
                val initial = found ?: lastAppliedRect ?: savedRect() ?: defaultRect(frame)
                showCalibrationOverlay(frame, initial)
            }
        }
    }

    private fun showCalibrationOverlay(frame: Frame, initial: BoardRect) {
        val ov = CalibrationOverlay(
            this, initial,
            onConfirm = { rect -> finishCalibration(frame, rect) },
            onCancel = { cancelCalibration(); schedule(250L) },
            onAuto = {
                val found = BoardLocator.locate(frame)
                if (found != null) calib?.setBoardRect(found)
                else toast("Tahta otomatik bulunamadı, köşelerden sürükle")
            }
        )
        val lp = WindowManager.LayoutParams(
            -1, -1, overlayType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        wm.addView(ov, lp)
        calib = ov; calibLp = lp
        bubble?.visibility = View.GONE
    }

    private fun finishCalibration(frame: Frame, rect: BoardRect) {
        cancelCalibration()
        prefs.edit()
            .putFloat("x1", rect.x.toFloat())
            .putFloat("y1", rect.y.toFloat())
            .putFloat("x2", (rect.x + rect.size).toFloat())
            .putFloat("fx", rect.fx)
            .putFloat("fy", rect.fy)
            .putFloat("fw", rect.fWidth)
            .putFloat("fh", rect.fHeight)
            .apply()
        lastAppliedRect = rect
        detector.setManualLocked(rect)
        setText("…", "Tahta okunuyor…", "")
        // Onay karesini bekletmeden doğrudan visionThread'e ver -> sıfır gecikmeli okuma!
        val id = session
        visionThread.execute {
            val event = try {
                detector.process(frame, SystemClock.elapsedRealtime())
            } catch (e: Throwable) {
                AppLog.e("Kalibrasyon okuma", e)
                BoardDetector.Event.Rejected("Algılama hatası")
            }
            main.post {
                if (id == session && isActive) {
                    handle(event)
                    schedule(nextGapMs())
                }
            }
        }
    }

    private fun cancelCalibration() {
        calib?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        calib = null; calibLp = null
        calibrating = false
        bubble?.visibility = View.VISIBLE
    }

    private fun savedRect(): BoardRect? {
        if (!prefs.contains("x1")) return null
        val x1 = prefs.getFloat("x1", 0f)
        val y1 = prefs.getFloat("y1", 0f)
        val x2 = prefs.getFloat("x2", 0f)
        val size = (x2 - x1).roundToInt()
        if (size < 160) return null
        val fx = prefs.getFloat("fx", x1)
        val fy = prefs.getFloat("fy", y1)
        val fw = prefs.getFloat("fw", size.toFloat()).takeIf { it >= 160f } ?: size.toFloat()
        val fh = prefs.getFloat("fh", size.toFloat()).takeIf { it >= 160f } ?: size.toFloat()
        return BoardRect(x1.roundToInt(), y1.roundToInt(), size, fx, fy, fw, fh)
    }

    private fun defaultRect(f: Frame): BoardRect {
        val s = (minOf(f.width, f.height) * 0.90f).roundToInt().coerceAtLeast(180)
        val x = f.originX + (f.width - s) / 2
        val y = f.originY + (f.height - s) / 2
        return BoardRect(x, y, s)
    }

    private fun removeOverlays() {
        arrowView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        arrowView = null; arrowLp = null; bubble = null; evalPill = null; title = null; subtitle = null; threatBtn = null; flipBtn = null
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
