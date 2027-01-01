package com.gob.chess

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.gob.chess.core.AppSettings
import com.gob.chess.core.BoardTracker
import com.gob.chess.core.ChessPosition
import com.gob.chess.core.GamePhase
import com.gob.chess.core.GameState
import com.gob.chess.engine.EngineManager
import com.gob.chess.ui.ArrowOverlay
import com.gob.chess.util.AppLog
import com.gob.chess.util.BoardGeometry
import com.gob.chess.vision.BoardFinder
import com.gob.chess.vision.VisionPipeline
import com.github.bhlangonijr.chesslib.Side
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.tanh

/**
 * Fully featured chess assistant service.
 *
 * Features:
 * - Robust board tracking (3-ply legal graph + recovery)
 * - Multi-metric change detection
 * - MultiPV arrows
 * - Background ponder
 * - Optional automatic board detection
 * - Typed settings + logging
 */
class GobService : AccessibilityService() {

    companion object {
        @Volatile var instance: GobService? = null
        private const val TICK_MS = 300L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workExecutor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    private lateinit var windowManager: WindowManager
    private lateinit var settings: AppSettings
    private val calPrefs by lazy { getSharedPreferences("gob", MODE_PRIVATE) }

    private var vision: VisionPipeline? = null
    private var engineManager: EngineManager? = null
    private val tracker = BoardTracker()

    @Volatile private var active = false
    @Volatile private var calibrating = false
    @Volatile private var state = GameState()

    private var bubbleRoot: View? = null
    private var titleView: TextView? = null
    private var subtitleView: TextView? = null
    private var barOn: View? = null
    private var barOff: View? = null
    private var arrowOverlay: ArrowOverlay? = null

    private var lastSuccessfulFen: String? = null
    private var autoDetectCooldownUntil = 0L

    // ── Lifecycle ────────────────────────────────────────────────────

    override fun onServiceConnected() {
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        settings = AppSettings(this)
        AppLog.init(this)
        AppLog.i("Service connected")
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        shutdown()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    private fun shutdown() {
        turnActive(false)
        mainHandler.removeCallbacksAndMessages(null)
        try { vision?.close() } catch (_: Exception) {}
        vision = null
        try { engineManager?.close() } catch (_: Exception) {}
        engineManager = null
        instance = null
        workExecutor.shutdownNow()
        AppLog.i("Service shutdown")
    }

    // ── Public API ───────────────────────────────────────────────────

    fun turnActive(on: Boolean) {
        if (on == active) return
        active = on
        if (on) {
            if (vision == null) vision = VisionPipeline(this)
            if (engineManager == null) {
                val path = applicationInfo.nativeLibraryDir + "/libstockfish.so"
                engineManager = EngineManager(path).also {
                    it.thinkTimeMs = settings.thinkTimeMs
                    it.multiPv = settings.multiPv
                    it.ponderEnabled = settings.ponderEnabled
                }
            }
            applySettingsToEngine()
            tracker.reset()
            vision?.reset()
            lastSuccessfulFen = null
            state = GameState(
                phase = if (hasCalibration()) GamePhase.WAITING_STABLE else GamePhase.IDLE,
                playerIsWhite = settings.playerIsWhite
            )
            buildArrowOverlay()
            buildBubble()
            publishState()
            mainHandler.post(tickRunnable)
            AppLog.i("Activated")
        } else {
            mainHandler.removeCallbacks(tickRunnable)
            engineManager?.stopPonder()
            removeArrowOverlay()
            removeBubble()
            state = GameState(phase = GamePhase.IDLE)
            AppLog.i("Deactivated")
        }
    }

    val isActive: Boolean get() = active

    private fun applySettingsToEngine() {
        engineManager?.let {
            it.thinkTimeMs = settings.thinkTimeMs
            it.multiPv = settings.multiPv
            it.ponderEnabled = settings.ponderEnabled
        }
    }

    private fun hasCalibration(): Boolean = calPrefs.contains("x1")

    // ── Main loop ────────────────────────────────────────────────────

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            try {
                tick()
            } catch (e: Exception) {
                AppLog.e("Tick error", e)
                updateState(state.withPhase(GamePhase.ERROR, "İşlem hatası", e.message ?: ""))
            }
            mainHandler.postDelayed(this, TICK_MS)
        }
    }

    private fun tick() {
        if (calibrating) return

        // Refresh engine settings periodically (user may change them)
        applySettingsToEngine()

        if (!hasCalibration() && settings.autoDetectBoard) {
            // Try auto-detect occasionally
            if (System.currentTimeMillis() > autoDetectCooldownUntil) {
                attemptAutoDetect()
            } else {
                updateState(state.withPhase(GamePhase.IDLE, "Tahta aranıyor…", "veya ⚙ ile manuel seç"))
            }
            return
        }

        if (!hasCalibration()) {
            updateState(state.withPhase(GamePhase.IDLE, "Kalibre et", "⚙ → iki köşe seç"))
            return
        }

        if (busy.get()) return
        captureScreenshot { bmp ->
            if (bmp != null) {
                try {
                    processFrame(bmp)
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
        }
    }

    // ── Auto board detection ─────────────────────────────────────────

    private fun attemptAutoDetect() {
        if (busy.get()) return
        captureScreenshot { bmp ->
            if (bmp == null) return@captureScreenshot
            try {
                val found = BoardFinder.find(bmp)
                if (found != null && found.isValid) {
                    calPrefs.edit()
                        .putFloat("x1", found.left.toFloat())
                        .putFloat("y1", found.top.toFloat())
                        .putFloat("x2", found.right.toFloat())
                        .putFloat("y2", found.bottom.toFloat())
                        .apply()
                    tracker.reset()
                    vision?.reset()
                    lastSuccessfulFen = null
                    AppLog.i("Auto-detect success: ${found.left},${found.top} → ${found.right},${found.bottom} score=${found.score}")
                    updateState(
                        state.withPhase(
                            GamePhase.WAITING_STABLE,
                            "Tahta bulundu",
                            "Otomatik kalibrasyon · skor ${"%.2f".format(found.score)}"
                        )
                    )
                } else {
                    autoDetectCooldownUntil = System.currentTimeMillis() + 2500
                    AppLog.i("Auto-detect: no reliable board")
                }
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    // ── Screenshot ───────────────────────────────────────────────────

    private fun captureScreenshot(callback: (Bitmap?) -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, workExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    var bmp: Bitmap? = null
                    try {
                        val hb = result.hardwareBuffer
                        try {
                            val wrapped = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                            if (wrapped != null) {
                                try {
                                    bmp = wrapped.copy(Bitmap.Config.ARGB_8888, false)
                                } finally {
                                    wrapped.recycle()
                                }
                            }
                        } finally {
                            hb.close()
                        }
                        callback(bmp)
                    } catch (e: Exception) {
                        AppLog.e("Screenshot conversion", e)
                        callback(null)
                    } finally {
                        busy.set(false)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    busy.set(false)
                    AppLog.w("Screenshot failed code=$errorCode")
                    callback(null)
                }
            })
        } catch (e: Exception) {
            busy.set(false)
            AppLog.e("Screenshot start", e)
            callback(null)
        }
    }

    // ── Core processing ──────────────────────────────────────────────

    private fun processFrame(bmp: Bitmap) {
        val left = calPrefs.getFloat("x1", 0f).toInt()
        val top = calPrefs.getFloat("y1", 0f).toInt()
        val right = calPrefs.getFloat("x2", 1f).toInt()
        val bottom = calPrefs.getFloat("y2", 1f).toInt()
        val width = right - left
        val height = bottom - top

        if (width < 180 || height < 180 ||
            left < 0 || top < 0 || right > bmp.width || bottom > bmp.height
        ) {
            updateState(state.withPhase(GamePhase.IDLE, "Tahta alanı geçersiz", "Yeniden kalibre et"))
            return
        }

        val playerIsWhite = settings.playerIsWhite
        val pipeline = vision ?: return

        pipeline.setStabilityLevel(settings.stabilityLevel)

        // After we have a locked board, feed the true side-to-move into the pipeline
        // so recovered positions get the correct turn.
        val knownSide: Side? = tracker.board?.sideToMove

        val force = state.phase == GamePhase.WAITING_STABLE ||
            state.phase == GamePhase.RECOVERING

        val result = pipeline.process(
            fullScreenshot = bmp,
            left = left, top = top, width = width, height = height,
            playerIsWhite = playerIsWhite,
            knownSideToMove = knownSide,
            force = force
        )

        if (!result.accepted || result.position == null) {
            if (tracker.failCount > 5) {
                updateState(
                    state.withPhase(
                        GamePhase.RECOVERING,
                        "Tahta algılanamıyor",
                        "${result.reason} · agr=${"%.0f".format(result.agreement * 100)}%"
                    )
                )
            }
            return
        }

        val pos = result.position
        val trackResult = tracker.update(pos, if (playerIsWhite) Side.WHITE else Side.BLACK)

        if (!trackResult.success || trackResult.board == null) {
            if (trackResult.reason.contains("lost") || trackResult.reason.contains("reset")) {
                updateState(state.withPhase(GamePhase.RECOVERING, "Takip kaybedildi", "Yeniden algılanıyor…"))
                AppLog.w("Track lost: ${trackResult.reason}")
            }
            return
        }

        if (trackResult.recovered) {
            AppLog.i("Track recovered")
        }

        val board = trackResult.board
        val fen = board.fen

        if (fen == lastSuccessfulFen) {
            // Still the same position – keep pondering if opponent to move
            val mySide = if (playerIsWhite) Side.WHITE else Side.BLACK
            if (board.sideToMove != mySide && settings.ponderEnabled) {
                engineManager?.startPonder(fen)
            }
            if (state.phase != GamePhase.SUGGESTING && state.phase != GamePhase.ANALYZING) {
                updateState(state.withPhase(GamePhase.TRACKING, "Takip ediliyor", "Pozisyon stabil"))
            }
            return
        }

        // New position
        lastSuccessfulFen = fen
        engineManager?.stopPonder()

        if (board.legalMoves().isEmpty()) {
            clearArrow()
            val endMsg = when {
                board.isMated -> "Mat"
                board.isDraw -> "Berabere / Pat"
                else -> "Oyun bitti"
            }
            updateState(state.withPhase(GamePhase.TRACKING, endMsg, ""))
            return
        }

        updateState(state.withPhase(GamePhase.ANALYZING, "Motor düşünüyor…", ""))
        clearArrow()

        workExecutor.execute {
            val eng = engineManager ?: return@execute

            // Try to reuse ponder result if we were pondering this exact position
            var lines = eng.takePonderResult(fen)
            if (lines.isNullOrEmpty()) {
                lines = eng.analyze(fen, settings.thinkTimeMs)
            } else {
                AppLog.i("Ponder hit!")
            }

            if (lines.isEmpty()) {
                mainHandler.post {
                    updateState(state.withPhase(GamePhase.ERROR, "Motor hatası", "Sonuç yok"))
                }
                return@execute
            }

            // Filter illegal
            val legalMoves = board.legalMoves().map { it.toString().lowercase() }.toSet()
            val valid = lines.filter { it.move.lowercase() in legalMoves }
            if (valid.isEmpty()) {
                AppLog.w("All engine moves illegal")
                mainHandler.post {
                    updateState(state.withPhase(GamePhase.ERROR, "Geçersiz motor hamlesi", lines.first().move))
                }
                return@execute
            }

            mainHandler.post {
                presentSuggestion(board, valid, pos, playerIsWhite, left, top, width, height)
            }
        }
    }

    private fun presentSuggestion(
        board: com.github.bhlangonijr.chesslib.Board,
        lines: List<EngRes>,
        pos: ChessPosition,
        playerIsWhite: Boolean,
        left: Int, top: Int, width: Int, height: Int
    ) {
        val best = lines.first()
        val mySide = if (playerIsWhite) Side.WHITE else Side.BLACK
        val myTurn = board.sideToMove == mySide
        val pov = if (myTurn) 1 else -1

        val cp = best.cp?.times(pov)
        val mate = best.mate?.times(pov)

        val frac = when {
            mate != null -> if (mate > 0) 0.97f else 0.03f
            cp != null -> (0.5 + 0.5 * tanh(cp / 380.0)).toFloat()
            else -> 0.5f
        }

        val evalText = when {
            mate != null -> "M$mate"
            cp != null -> String.format("%+.2f", cp / 100.0)
            else -> "—"
        }

        val blackAtBottom = pos.blackAtBottom || BoardGeometry.isBlackAtBottom(pos.directionDegrees)
        val orientation = if (blackAtBottom) "Siyah altta" else "Beyaz altta"
        val conf = "ort.%${(pos.meanConfidence * 100).toInt()} min.%${(pos.minConfidence * 100).toInt()}"

        // Build arrows
        val arrows = mutableListOf<ArrowOverlay.Arrow>()
        val colors = intArrayOf(0xFF2ECC71.toInt(), 0xFF3498DB.toInt(), 0xFF9B59B6.toInt(), 0xFFE67E22.toInt())
        val alphas = intArrayOf(230, 160, 120, 100)

        val maxArrows = if (settings.showSecondaryArrows) settings.multiPv else 1
        for ((idx, line) in lines.take(maxArrows).withIndex()) {
            val from = line.move.substring(0, 2)
            val to = line.move.substring(2, 4)
            val fromPt = BoardGeometry.squareToScreen(
                from, left.toFloat(), top.toFloat(),
                width.toFloat(), height.toFloat(), blackAtBottom
            )
            val toPt = BoardGeometry.squareToScreen(
                to, left.toFloat(), top.toFloat(),
                width.toFloat(), height.toFloat(), blackAtBottom
            )
            val color = if (myTurn) colors[idx % colors.size] else 0xFFF1C40F.toInt()
            arrows.add(
                ArrowOverlay.Arrow(
                    fromPt.x, fromPt.y, toPt.x, toPt.y,
                    color = color,
                    alpha = alphas.getOrElse(idx) { 100 }
                )
            )
        }
        arrowOverlay?.setArrows(arrows)

        val from = best.move.substring(0, 2)
        val to = best.move.substring(2, 4)
        val promo = if (best.move.length > 4) "=${best.move[4].uppercaseChar()}" else ""
        val moveLabel = "${pieceGlyph(board, from)} $from→$to$promo"

        val extra = if (lines.size > 1 && settings.showSecondaryArrows) {
            " · +${lines.size - 1} alternatif"
        } else ""

        val newState = state.withSuggestion(
            move = best.move,
            evalText = "$moveLabel  $evalText",
            frac = frac,
            myTurn = myTurn,
            orient = orientation,
            conf = conf
        ).copy(
            message = if (myTurn) moveLabel else "Rakip · $moveLabel",
            detail = "$evalText · $orientation · $conf$extra",
            lastFen = board.fen
        )
        updateState(newState)

        // Start ponder for the opponent if it's now their turn after our suggestion
        // (actually after we move it will be detected on next frame)
        if (!myTurn && settings.ponderEnabled) {
            // We just showed what we expect the opponent to play; we can still ponder the current fen
            engineManager?.startPonder(board.fen)
        }

        AppLog.i("Suggestion: ${best.move} eval=$evalText multipv=${lines.size}")
    }

    private fun pieceGlyph(
        board: com.github.bhlangonijr.chesslib.Board,
        square: String
    ): String {
        val p = board.getPiece(
            com.github.bhlangonijr.chesslib.Square.valueOf(square.uppercase())
        )
        return when (p?.fenChar) {
            'K' -> "♔"; 'Q' -> "♕"; 'R' -> "♖"; 'B' -> "♗"; 'N' -> "♘"; 'P' -> "♙"
            'k' -> "♚"; 'q' -> "♛"; 'r' -> "♜"; 'b' -> "♝"; 'n' -> "♞"; 'p' -> "♟"
            else -> ""
        }
    }

    // ── State ────────────────────────────────────────────────────────

    private fun updateState(newState: GameState) {
        state = newState
        publishState()
    }

    private fun publishState() {
        mainHandler.post {
            titleView?.text = state.message.ifEmpty { "gobchess" }
            subtitleView?.text = state.detail
            val frac = state.evaluationFraction.coerceIn(0.02f, 0.98f)
            (barOn?.layoutParams as? LinearLayout.LayoutParams)?.weight = frac
            (barOff?.layoutParams as? LinearLayout.LayoutParams)?.weight = 1f - frac
            (barOn?.parent as? View)?.requestLayout()
        }
    }

    private fun clearArrow() {
        mainHandler.post { arrowOverlay?.clear() }
    }

    // ── Calibration (manual) ─────────────────────────────────────────

    private fun startCalibration() {
        if (calibrating) return
        calibrating = true
        updateState(state.withPhase(GamePhase.CALIBRATING, "Kalibrasyon", "Sol üst köşeye dokun"))

        val points = ArrayList<Pair<Float, Float>>()
        val overlay = FrameLayout(this).apply { setBackgroundColor(0x99000000.toInt()) }
        val tv = TextView(this).apply {
            text = "Tahtanın SOL ÜST köşesine dokun\n(sadece 64 kare)"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        overlay.addView(tv, FrameLayout.LayoutParams(-1, -1))
        overlay.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                points.add(e.rawX to e.rawY)
                if (points.size == 1) {
                    tv.text = "Şimdi SAĞ ALT köşeye dokun"
                } else {
                    try { windowManager.removeView(overlay) } catch (_: Exception) {}
                    finishCalibration(points)
                }
            }
            true
        }
        val lp = WindowManager.LayoutParams(
            -1, -1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(overlay, lp)
    }

    private fun finishCalibration(pts: List<Pair<Float, Float>>) {
        val x1 = minOf(pts[0].first, pts[1].first)
        val x2 = maxOf(pts[0].first, pts[1].first)
        val y1 = minOf(pts[0].second, pts[1].second)
        val y2 = maxOf(pts[0].second, pts[1].second)

        if (x2 - x1 < 200 || y2 - y1 < 200) {
            calibrating = false
            updateState(state.withPhase(GamePhase.IDLE, "Kalibrasyon başarısız", "Köşeler çok yakın"))
            return
        }

        updateState(state.withPhase(GamePhase.CALIBRATING, "Kaydediliyor…", ""))
        mainHandler.postDelayed({
            captureScreenshot { bmp ->
                if (bmp == null) {
                    calibrating = false
                    return@captureScreenshot
                }
                try {
                    val displaySize = Point()
                    @Suppress("DEPRECATION")
                    windowManager.defaultDisplay.getRealSize(displaySize)
                    val sx = bmp.width.toFloat() / displaySize.x.coerceAtLeast(1)
                    val sy = bmp.height.toFloat() / displaySize.y.coerceAtLeast(1)

                    val left = x1 * sx
                    val top = y1 * sy
                    val right = x2 * sx
                    val bottom = y2 * sy
                    val boardW = right - left
                    val boardH = bottom - top
                    val ratio = boardW / boardH.coerceAtLeast(1f)

                    if (left < 0 || top < 0 || right > bmp.width || bottom > bmp.height ||
                        boardW < 200 || boardH < 200 || kotlin.math.abs(ratio - 1f) > 0.15f
                    ) {
                        calibrating = false
                        updateState(state.withPhase(GamePhase.IDLE, "Kalibrasyon başarısız", "Ölçüler geçersiz"))
                        return@captureScreenshot
                    }

                    calPrefs.edit()
                        .putFloat("x1", left).putFloat("y1", top)
                        .putFloat("x2", right).putFloat("y2", bottom)
                        .apply()

                    tracker.reset()
                    vision?.reset()
                    lastSuccessfulFen = null
                    calibrating = false

                    val side = if (settings.playerIsWhite) "Beyaz" else "Siyah"
                    updateState(
                        state.withPhase(
                            GamePhase.WAITING_STABLE,
                            "Kalibrasyon tamam",
                            "Taraf: $side"
                        )
                    )
                    AppLog.i("Manual calibration saved")
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
            }
        }, 400)
    }

    // ── Bubble ───────────────────────────────────────────────────────

    private fun buildBubble() {
        removeBubble()
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(12), px(16), px(14))
            minimumWidth = px(260)
            background = GradientDrawable().apply {
                setColor(0xF012161C.toInt())
                cornerRadius = 20 * dp
                setStroke(px(1), 0x33FFFFFF)
            }
            elevation = 14 * dp
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "gobchess"
            textSize = 19f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        head.addView(title, LinearLayout.LayoutParams(0, -2, 1f))

        // Settings shortcut
        val gear = TextView(this).apply {
            text = "⚙"
            textSize = 19f
            setTextColor(0xFFAAB4BE.toInt())
            setPadding(px(10), 0, px(6), 0)
            setOnClickListener { startCalibration() }
            setOnLongClickListener {
                // Long-press opens settings
                val i = android.content.Intent(this@GobService, SettingsActivity::class.java)
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                true
            }
        }
        val close = TextView(this).apply {
            text = "✕"
            textSize = 17f
            setTextColor(0xFFAAB4BE.toInt())
            setPadding(px(6), 0, 0, 0)
            setOnClickListener { turnActive(false) }
        }
        head.addView(gear)
        head.addView(close)

        val sub = TextView(this).apply {
            text = "Hazır"
            textSize = 12f
            setTextColor(0xFF8D99A6.toInt())
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 1f
        }
        val on = View(this).apply {
            background = GradientDrawable().apply {
                setColor(0xFF2ECC71.toInt())
                cornerRadius = 4 * dp
            }
        }
        val off = View(this).apply {
            background = GradientDrawable().apply {
                setColor(0xFF39424D.toInt())
                cornerRadius = 4 * dp
            }
        }
        bar.addView(on, LinearLayout.LayoutParams(0, px(6), 0.5f))
        bar.addView(off, LinearLayout.LayoutParams(0, px(6), 0.5f))

        root.addView(head)
        root.addView(sub, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(3) })
        root.addView(bar, LinearLayout.LayoutParams(-1, px(6)).apply { topMargin = px(10) })

        val lp = WindowManager.LayoutParams(
            -2, -2,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = calPrefs.getInt("bx", px(16))
        lp.y = calPrefs.getInt("by", px(60))

        var startX = 0f; var startY = 0f; var originX = 0; var originY = 0
        root.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = e.rawX; startY = e.rawY
                    originX = lp.x; originY = lp.y
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = originX + (e.rawX - startX).toInt()
                    lp.y = originY + (e.rawY - startY).toInt()
                    try { windowManager.updateViewLayout(root, lp) } catch (_: Exception) {}
                }
                MotionEvent.ACTION_UP -> {
                    calPrefs.edit().putInt("bx", lp.x).putInt("by", lp.y).apply()
                }
            }
            true
        }

        windowManager.addView(root, lp)
        bubbleRoot = root
        titleView = title
        subtitleView = sub
        barOn = on
        barOff = off
    }

    private fun removeBubble() {
        bubbleRoot?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        bubbleRoot = null
        titleView = null
        subtitleView = null
        barOn = null
        barOff = null
    }

    private fun buildArrowOverlay() {
        removeArrowOverlay()
        val overlay = ArrowOverlay(this)
        val lp = WindowManager.LayoutParams(
            -1, -1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(overlay, lp)
        arrowOverlay = overlay
    }

    private fun removeArrowOverlay() {
        arrowOverlay?.let { try { windowManager.removeView(it) } catch (_: Exception) {} }
        arrowOverlay = null
    }
}
