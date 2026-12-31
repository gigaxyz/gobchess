package com.gob.chess

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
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
import com.github.bhlangonijr.chesslib.Board
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.tanh

class GobService : AccessibilityService() {

    companion object {
        @Volatile var instance: GobService? = null
        private const val MIN_INTERVAL_MS = 350L
        private const val IDLE_LEGACY_MYTURN_MS = 750L
    }

    /** Yumuşak geçişli, merkez çizgili eval çubuğu. */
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
    private var captureFails = 0
    private var captureInFlight = false
    private var lastCaptureStart = 0L
    private var loopRunnable: Runnable? = null

    private var bubble: View? = null
    private var title: TextView? = null
    private var evalPill: TextView? = null
    private var subtitle: TextView? = null
    private var evalBar: EvalBar? = null
    private var arrows: ArrowOverlay? = null
    private var calibrationView: CalibrationOverlay? = null
    private var calFrame: Frame? = null

    @Volatile var isActive = false
        private set

    override fun onServiceConnected() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        settings = AppSettings(this)
        AppLog.init(this)
        recognizer = PieceRecognizer(this)
        detector = BoardDetector(recognizer, GameTracker())
        engine = Stockfish(applicationInfo.nativeLibraryDir + "/libstockfish.so")
        capture = ScreenCapture(this, visionThread) { hide -> hideOverlays(hide) }
        visionThread.execute { recognizer.warmup() }
        engine.warmup()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Android < 14'te kendi sıranda ok kırpışmasın diye 750ms bekliyoruz; ekranda hareket olursa öne çek
        if (Build.VERSION.SDK_INT >= 34) return
        if (!isActive || calibrating || !lastMyTurn || fen == null || captureInFlight) return
        if (SystemClock.elapsedRealtime() - lastCaptureStart >= 420L) {
            scheduleLoop(session, 20L)
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) {
            turnActive(false)
            instance = null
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
        calFrame = null
        if (on) {
            fen = null; boardRect = null; sideGuessed = false; lastMyTurn = false; captureFails = 0
            val saved = savedRect()
            visionThread.execute {
                recognizer.warmup()
                detector.setManualLocked(saved)
            }
            engine.warmup()
            addArrows(); addBubble()
            show("Tahta aranıyor…", "", null)
            scheduleLoop(session, 0L)
        } else {
            engine.cancel(); calibrating = false; sideGuessed = false; lastMyTurn = false
            removeView(calibrationView); calibrationView = null
            removeView(arrows); arrows = null
            removeView(bubble); bubble = null
        }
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
        var lastCode: Int? = null

        capture.capture(onFailure = { code -> lastCode = code }) { frame ->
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
                        scheduleLoop(s, 140L)
                        return@post
                    }
                    if (++captureFails >= 5) {
                        val hint = lastCode?.let { "kod $it" } ?: "izni kontrol et"
                        show("Ekran alınamıyor", hint, null)
                    }
                    scheduleLoop(s, (MIN_INTERVAL_MS - elapsed).coerceAtLeast(120L))
                } else if (error != null) {
                    captureFails = 0
                    show("Tanıma hatası", error, null)
                    scheduleLoop(s, 2500L)
                } else {
                    captureFails = 0
                    handle(event)
                    if (isActive && event !== BoardDetector.Event.Lost) {
                        val target = if (Build.VERSION.SDK_INT < 34 && lastMyTurn && fen != null) {
                            IDLE_LEGACY_MYTURN_MS
                        } else MIN_INTERVAL_MS
                        scheduleLoop(s, (target - elapsed).coerceAtLeast(30L))
                    }
                }
            }
        }
    }

    private fun handle(e: BoardDetector.Event) {
        when (e) {
            BoardDetector.Event.Idle -> Unit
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

    private fun clearSuggestion() {
        analysisSeq++
        fen = null; sideGuessed = false; lastMyTurn = false; engine.cancel(); arrows?.clear()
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
        fen = p.fen; boardRect = p.rect; sideGuessed = p.sideGuessed
        val board = Board().also { it.loadFromFen(p.fen) }
        val legal = board.legalMoves().map { it.toString().lowercase() }.toSet()
        if (legal.isEmpty()) {
            show(if (board.isMated) "Mat" else "Pat", "", null); return
        }
        val whiteToMove = p.fen.split(' ')[1] == "w"
        lastMyTurn = whiteToMove != p.blackAtBottom
        show(if (lastMyTurn) "Hesaplanıyor…" else "Rakip…", "", null)
        val s = session
        engine.analyze(
            p.fen,
            settings.thinkTimeMs,
            settings.multiPv,
            onProgress = { lines, depth ->
                main.post {
                    if (s != session || reqSeq != analysisSeq || fen != p.fen) return@post
                    val valid = lines.filter { it.move in legal }
                    if (valid.isNotEmpty()) present(p, valid, depth, isFinal = false)
                }
            },
            onResult = { lines, depth ->
                main.post {
                    if (s != session || reqSeq != analysisSeq || fen != p.fen) return@post
                    val valid = lines?.filter { it.move in legal }.orEmpty()
                    if (valid.isEmpty()) show("Motor hatası", "libstockfish.so var mı? Logu kontrol et", null)
                    else present(p, valid, depth, isFinal = true)
                }
            }
        )
    }

    private fun present(p: BoardDetector.Event.Position, lines: List<EngineLine>, depth: Int, isFinal: Boolean) {
        val whiteToMove = p.fen.split(' ')[1] == "w"
        val myTurn = whiteToMove != p.blackAtBottom
        lastMyTurn = myTurn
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

        val startColors = intArrayOf(0xFF4ADE80.toInt(), 0xFF38BDF8.toInt(), 0xFFA78BFA.toInt(), 0xFFFB923C.toInt())
        val endColors = intArrayOf(0xFF16A34A.toInt(), 0xFF0284C7.toInt(), 0xFF7C3AED.toInt(), 0xFFEA580C.toInt())
        val alphas = intArrayOf(228, 165, 130, 110)
        val shown = if (settings.showSecondaryArrows) lines.take(4) else lines.take(1)
        val r = p.rect
        val sqSize = r.size / 8f
        fun point(square: String) = BoardGeometry.squareToScreen(
            square, r.x.toFloat(), r.y.toFloat(), r.size.toFloat(), r.size.toFloat(), p.blackAtBottom
        )
        arrows?.setArrows(shown.mapIndexed { i, line ->
            val fromSq = line.move.substring(0, 2)
            val toSq = line.move.substring(2, 4)
            val a = point(fromSq)
            val b = point(toSq)
            val adx = abs(toSq[0] - fromSq[0])
            val ady = abs(toSq[1] - fromSq[1])
            val isKnight = (adx == 2 && ady == 1) || (adx == 1 && ady == 2)
            val sCol = if (!myTurn && i == 0) 0xFFFDE047.toInt() else startColors[i]
            val eCol = if (!myTurn && i == 0) 0xFFF59E0B.toInt() else endColors[i]
            val alpha = if (myTurn) alphas[i] else if (i == 0) 195 else (alphas[i] * 0.72f).toInt()
            ArrowOverlay.Arrow(a.x, a.y, b.x, b.y, sqSize, sCol, eCol, alpha, isKnight, i)
        })

        val from = best.move.substring(0, 2)
        val index = ('8' - from[1]) * 8 + (from[0] - 'a')
        val glyph = "♙♘♗♖♕♔♟♞♝♜♛♚".getOrNull("PNBRQKpnbrqk".indexOf(PositionDecoder.expand(p.fen)[index]))
        val promo = if (best.move.length > 4) "=" + best.move[4].uppercaseChar() else ""
        val moveText = "${glyph ?: ""} $from→${best.move.substring(2, 4)}$promo"
        val depthText = if (depth > 0) "d$depth" else ""
        val turnTag = if (myTurn) (if (isFinal) depthText else "$depthText · …") else "Rakip · $depthText"
        val side = if (p.sideGuessed) " · sıra yanlışsa ⇄" else ""
        val pillTone = when {
            mate != null -> if (mate > 0) 1 else -1
            cp != null && cp >= 90 -> 1
            cp != null && cp <= -90 -> -1
            else -> 0
        }
        show(moveText, "$turnTag$side".trim(), eval to pillTone)
    }

    private fun savedRect(): BoardRect? {
        if (!prefs.contains("x1")) return null
        val dm = resources.displayMetrics
        val sw = prefs.getInt("sw", dm.widthPixels)
        val sh = prefs.getInt("sh", dm.heightPixels)
        if (sw != dm.widthPixels || sh != dm.heightPixels) return null
        val x = prefs.getFloat("x1", 0f).toInt()
        val y = prefs.getFloat("y1", 0f).toInt()
        val size = prefs.getFloat("x2", 0f).toInt() - x
        return if (size >= 180) BoardRect(x, y, size) else null
    }

    private fun defaultRect(): BoardRect {
        val dm = resources.displayMetrics
        val side = (min(dm.widthPixels, dm.heightPixels) * 0.94f).toInt().coerceAtLeast(180)
        return BoardRect((dm.widthPixels - side) / 2, (dm.heightPixels - side) / 2, side)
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
        capture.capture(keepOverlaysHidden = true) { frame ->
            val guessed = if (frame != null) BoardLocator.locateInitial(frame, hint) else null
            main.post {
                if (s != session || !isActive || !calibrating) return@post
                calFrame = frame
                showCalibrationOverlay(guessed ?: hint ?: defaultRect())
            }
        }
    }

    private fun showCalibrationOverlay(initial: BoardRect) {
        removeView(calibrationView)
        val overlay = CalibrationOverlay(
            ctx = this,
            initial = initial,
            onAutoSnap = { current ->
                val f = calFrame ?: return@CalibrationOverlay
                visionThread.execute {
                    val snapped = BoardLocator.snap(f, current) ?: BoardLocator.locate(f)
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
        hideOverlays(false)

        val dm = resources.displayMetrics
        prefs.edit()
            .putFloat("x1", rect.x.toFloat())
            .putFloat("y1", rect.y.toFloat())
            .putFloat("x2", (rect.x + rect.size).toFloat())
            .putInt("sw", dm.widthPixels)
            .putInt("sh", dm.heightPixels)
            .apply()
        boardRect = rect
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
        calFrame = null
        removeView(calibrationView); calibrationView = null; calibrating = false
        hideOverlays(false)
        prefs.edit().remove("x1").remove("y1").remove("x2").remove("sw").remove("sh").apply()
        visionThread.execute { detector.setManualLocked(null) }
        show("Otomatik algılama", "Tahta aranıyor…", null)
        if (isActive) scheduleLoop(session, 0L)
    }

    private fun cancelCalibration() {
        calFrame = null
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
            val overlaps = r == null || (at[1] < r.y + r.size && at[1] + b.height > r.y &&
                at[0] < r.x + r.size && at[0] + b.width > r.x)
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
            setPadding(px(14), px(10), px(12), px(11))
            background = GradientDrawable().apply {
                setColor(0xEC0D1218.toInt())
                cornerRadius = 18f * dp
                setStroke(px(1).coerceAtLeast(1), 0xFF2B3543.toInt())
            }
        }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val t = label("gobchess", 17f, Color.WHITE, bold = true)
        val pill = label("", 11.5f, 0xFFD2DCE8.toInt(), bold = true).apply {
            setPadding(px(7), px(2), px(7), px(2))
            visibility = View.GONE
        }
        val flip = label("⇄", 16f, 0xFF9FB0C2.toInt()).apply {
            setPadding(px(7), 0, px(5), 0)
            setOnClickListener { flipTurnNow() }
        }
        val gear = label("⚙", 16f, 0xFF9FB0C2.toInt()).apply {
            setPadding(px(5), 0, px(7), 0)
            setOnClickListener { startCalibration() }
            setOnLongClickListener {
                startActivity(Intent(this@GobService, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }
        }
        val close = label("✕", 15f, 0xFF9FB0C2.toInt()).apply { setOnClickListener { turnActive(false) } }
        head.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(pill, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = px(4) })
        head.addView(flip); head.addView(gear); head.addView(close)

        val sub = label("", 11.5f, 0xFF8B98A8.toInt()).apply {
            setPadding(0, px(2), 0, 0)
            setOnClickListener { if (sideGuessed) flipTurnNow() }
        }
        val bar = EvalBar(this)

        root.addView(head, LinearLayout.LayoutParams(px(268), -2))
        root.addView(sub, LinearLayout.LayoutParams(px(268), -2))
        root.addView(bar, LinearLayout.LayoutParams(px(268), px(5)).apply { topMargin = px(7) })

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
        root.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { startX = e.rawX; startY = e.rawY; originX = lp.x; originY = lp.y }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = originX + (e.rawX - startX).toInt()
                    lp.y = originY + (e.rawY - startY).toInt()
                    wm.updateViewLayout(root, lp)
                }
                MotionEvent.ACTION_UP -> prefs.edit().putInt("bx", lp.x).putInt("by", lp.y).apply()
            }
            true
        }
        wm.addView(root, lp)
        bubble = root; title = t; evalPill = pill; subtitle = sub; evalBar = bar
    }
}
