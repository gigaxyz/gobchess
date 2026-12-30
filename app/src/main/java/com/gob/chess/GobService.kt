package com.gob.chess

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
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
import com.gob.chess.util.AppLog
import com.gob.chess.util.BoardGeometry
import com.gob.chess.vision.BoardDetector
import com.gob.chess.vision.BoardRect
import com.gob.chess.vision.PieceRecognizer
import com.gob.chess.vision.ScreenCapture
import com.github.bhlangonijr.chesslib.Board
import java.util.concurrent.Executors
import kotlin.math.tanh

class GobService : AccessibilityService() {

    companion object {
        @Volatile var instance: GobService? = null
        private const val INTERVAL_MS = 450L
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
    private var fen: String? = null
    private var boardRect: BoardRect? = null
    private var calibrating = false
    private var sideGuessed = false
    private var captureFails = 0

    private var bubble: View? = null
    private var title: TextView? = null
    private var subtitle: TextView? = null
    private var barOn: View? = null
    private var barOff: View? = null
    private var arrows: ArrowOverlay? = null
    private var calibrationView: View? = null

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
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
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
        main.removeCallbacksAndMessages(null)
        capture.cancel()
        if (on) {
            fen = null; boardRect = null; sideGuessed = false; captureFails = 0
            val saved = savedRect()
            visionThread.execute { detector.reset(); detector.manual = saved }
            addArrows(); addBubble()
            show("Tahta aranıyor…", "")
            loop(session)
        } else {
            engine.cancel(); calibrating = false; sideGuessed = false
            removeView(calibrationView); calibrationView = null
            removeView(arrows); arrows = null
            removeView(bubble); bubble = null
        }
    }

    private fun loop(s: Int) {
        if (s != session || !isActive || calibrating) return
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
                if (s != session || calibrating) return@post
                if (frame == null) {
                    if (++captureFails >= 5) {
                        val hint = lastCode?.let { "kod $it" } ?: "izni kontrol et"
                        show("Ekran alınamıyor", hint)
                    }
                    main.postDelayed({ loop(s) }, INTERVAL_MS)
                } else if (error != null) {
                    captureFails = 0
                    show("Tanıma hatası", error)
                    main.postDelayed({ loop(s) }, 3000)
                } else {
                    captureFails = 0
                    handle(event)
                    if (isActive && event !== BoardDetector.Event.Lost) {
                        main.postDelayed({ loop(s) }, INTERVAL_MS)
                    }
                }
            }
        }
    }

    private fun handle(e: BoardDetector.Event) {
        when (e) {
            BoardDetector.Event.Idle -> Unit
            BoardDetector.Event.Searching -> {
                clearSuggestion(); show("Tahta aranıyor…", "⚙ ile elle seçebilirsin")
            }
            BoardDetector.Event.Lost -> {
                clearSuggestion(); show("Oyun bulunamadı", "Kapatılıyor…")
                val s = session
                main.postDelayed({ if (s == session && isActive) turnActive(false) }, 2500)
            }
            is BoardDetector.Event.Rejected -> {
                clearSuggestion(); show("Okunuyor…", e.reason)
            }
            is BoardDetector.Event.Position -> analyze(e)
        }
    }

    private fun clearSuggestion() {
        fen = null; sideGuessed = false; engine.cancel(); arrows?.clear()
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
        clearSuggestion(); fen = p.fen; boardRect = p.rect; sideGuessed = p.sideGuessed
        val board = Board().also { it.loadFromFen(p.fen) }
        val legal = board.legalMoves().map { it.toString().lowercase() }.toSet()
        if (legal.isEmpty()) {
            show(if (board.isMated) "Mat" else "Pat", ""); return
        }
        show("Motor düşünüyor…", "")
        val s = session
        engine.analyze(p.fen, settings.thinkTimeMs, settings.multiPv) { lines ->
            main.post {
                if (s != session || fen != p.fen) return@post
                val valid = lines?.filter { it.move in legal }.orEmpty()
                if (valid.isEmpty()) show("Motor hatası", "libstockfish.so var mı? Logu kontrol et")
                else present(p, valid)
            }
        }
    }

    private fun present(p: BoardDetector.Event.Position, lines: List<EngineLine>) {
        // UCI standardı: score cp/mate her zaman sırası gelen taraf lehinedir (beyaz değil)
        val whiteToMove = p.fen.split(' ')[1] == "w"
        val myTurn = whiteToMove != p.blackAtBottom
        val sign = if (myTurn) 1 else -1
        val best = lines.first()
        val cp = best.cp?.times(sign)
        val mate = best.mate?.times(sign)
        val eval = when {
            mate != null -> "M$mate"
            cp != null -> String.format("%+.2f", cp / 100.0)
            else -> "—"
        }
        setBar(when {
            mate != null -> if (mate > 0) 1f else 0f
            cp != null -> (0.5 + 0.5 * tanh(cp / 380.0)).toFloat()
            else -> 0.5f
        })

        val colors = intArrayOf(0xFF2ECC71.toInt(), 0xFF3498DB.toInt(), 0xFF9B59B6.toInt(), 0xFFE67E22.toInt())
        val alphas = intArrayOf(230, 160, 120, 100)
        val shown = if (settings.showSecondaryArrows) lines.take(4) else lines.take(1)
        val r = p.rect
        fun point(square: String) = BoardGeometry.squareToScreen(
            square, r.x.toFloat(), r.y.toFloat(), r.size.toFloat(), r.size.toFloat(), p.blackAtBottom
        )
        arrows?.setArrows(shown.mapIndexed { i, line ->
            val a = point(line.move.substring(0, 2))
            val b = point(line.move.substring(2, 4))
            ArrowOverlay.Arrow(a.x, a.y, b.x, b.y, if (myTurn) colors[i] else 0xFFF1C40F.toInt(), alphas[i])
        })

        val from = best.move.substring(0, 2)
        val index = ('8' - from[1]) * 8 + (from[0] - 'a')
        val glyph = "♙♘♗♖♕♔♟♞♝♜♛♚".getOrNull("PNBRQKpnbrqk".indexOf(PositionDecoder.expand(p.fen)[index]))
        val promo = if (best.move.length > 4) "=" + best.move[4].uppercaseChar() else ""
        val label = "${glyph ?: ""} $from→${best.move.substring(2, 4)}$promo"
        val side = if (p.sideGuessed) " · sıra tahmini, yanlışsa ⇄ veya buraya dokun" else ""
        show(if (myTurn) label else "Rakip · $label", "$eval$side")
    }

    private fun savedRect(): BoardRect? {
        if (!prefs.contains("x1")) return null
        val x = prefs.getFloat("x1", 0f).toInt()
        val y = prefs.getFloat("y1", 0f).toInt()
        val size = prefs.getFloat("x2", 0f).toInt() - x
        return if (size >= 180) BoardRect(x, y, size) else null
    }

    private fun startCalibration() {
        if (calibrating) return
        calibrating = true
        clearSuggestion()
        main.removeCallbacksAndMessages(null)
        capture.cancel()
        val points = ArrayList<Pair<Float, Float>>()
        val view = TextView(this).apply {
            text = "Tahtanın SOL ÜST köşesine dokun"
            textSize = 18f; gravity = Gravity.CENTER
            setTextColor(Color.WHITE); setBackgroundColor(0x99000000.toInt())
        }
        view.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                points.add(e.rawX to e.rawY)
                if (points.size == 1) view.text = "Şimdi SAĞ ALT köşeye dokun"
                else finishCalibration(points)
            }
            true
        }
        wm.addView(view, fullScreen(touchable = true)); calibrationView = view
    }

    private fun finishCalibration(p: List<Pair<Float, Float>>) {
        removeView(calibrationView); calibrationView = null; calibrating = false
        val x = minOf(p[0].first, p[1].first); val y = minOf(p[0].second, p[1].second)
        val w = maxOf(p[0].first, p[1].first) - x; val h = maxOf(p[0].second, p[1].second) - y
        val size = (w + h) / 2f
        if (size < 200 || kotlin.math.abs(w - h) > size * 0.15f) {
            show("Kalibrasyon başarısız", "Köşeleri daha dikkatli seç")
        } else {
            prefs.edit().putFloat("x1", x).putFloat("y1", y).putFloat("x2", x + size).apply()
            val rect = BoardRect(x.toInt(), y.toInt(), size.toInt())
            visionThread.execute { detector.reset(); detector.manual = rect }
            show("Kalibrasyon tamam", "")
        }
        if (isActive) loop(session)
    }

    private fun show(head: String, detail: String) {
        title?.text = head; subtitle?.text = detail
    }

    private fun setBar(fraction: Float) {
        val f = fraction.coerceIn(0.02f, 0.98f)
        (barOn?.layoutParams as? LinearLayout.LayoutParams)?.weight = f
        (barOff?.layoutParams as? LinearLayout.LayoutParams)?.weight = 1f - f
        barOn?.requestLayout()
    }

    private fun hideOverlays(hide: Boolean) {
        val v = if (hide) View.INVISIBLE else View.VISIBLE
        arrows?.visibility = v
        val b = bubble ?: return
        val r = boardRect
        val at = IntArray(2).also { b.getLocationOnScreen(it) }
        val overlaps = r == null || (at[1] < r.y + r.size && at[1] + b.height > r.y &&
            at[0] < r.x + r.size && at[0] + b.width > r.x)
        b.visibility = if (hide && overlaps) View.INVISIBLE else View.VISIBLE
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
        fun shape(color: Int, radius: Int) = GradientDrawable().apply {
            setColor(color); cornerRadius = radius * dp
        }
        fun label(value: String, size: Float, color: Int) = TextView(this).apply {
            text = value; textSize = size; setTextColor(color)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(12), px(16), px(14))
            background = shape(0xF012161C.toInt(), 20)
        }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val t = label("gobchess", 19f, Color.WHITE)
        val flip = label("⇄", 18f, 0xFFAAB4BE.toInt()).apply {
            setPadding(px(8), 0, px(8), 0)
            setOnClickListener { flipTurnNow() }
        }
        val gear = label("⚙", 19f, 0xFFAAB4BE.toInt()).apply {
            setPadding(px(8), 0, px(10), 0)
            setOnClickListener { startCalibration() }
            setOnLongClickListener {
                startActivity(Intent(this@GobService, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }
        }
        val close = label("✕", 17f, 0xFFAAB4BE.toInt()).apply { setOnClickListener { turnActive(false) } }
        head.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(flip); head.addView(gear); head.addView(close)

        val sub = label("", 12f, 0xFF8D99A6.toInt()).apply {
            setOnClickListener { if (sideGuessed) flipTurnNow() }
        }
        val bar = LinearLayout(this)
        val on = View(this).apply { background = shape(0xFF2ECC71.toInt(), 4) }
        val off = View(this).apply { background = shape(0xFF39424D.toInt(), 4) }
        bar.addView(on, LinearLayout.LayoutParams(0, px(6), 0.5f))
        bar.addView(off, LinearLayout.LayoutParams(0, px(6), 0.5f))

        root.addView(head, LinearLayout.LayoutParams(px(250), -2))
        root.addView(sub, LinearLayout.LayoutParams(px(250), -2))
        root.addView(bar, LinearLayout.LayoutParams(px(250), px(6)).apply { topMargin = px(8) })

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
        bubble = root; title = t; subtitle = sub; barOn = on; barOff = off
    }
}
