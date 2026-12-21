package com.gob.chess

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.*
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.github.bhlangonijr.chesslib.Side
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.tanh

class GobService : AccessibilityService() {
    companion object { @Volatile var instance: GobService? = null }

    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile var active = false
    @Volatile private var calibrating = false
    @Volatile private var closing = false
    private lateinit var wm: WindowManager
    private val prefs by lazy { getSharedPreferences("gob", MODE_PRIVATE) }

    private var bubble: View? = null
    private var lp: WindowManager.LayoutParams? = null
    private var title: TextView? = null
    private var sub: TextView? = null
    private var barOn: View? = null
    private var barOff: View? = null

    private var engine: Engine? = null
    @Volatile private var tracker: Tracker? = null
    @Volatile private var tpl: Map<Char, List<Feat>>? = null
    private var lastSig: FloatArray? = null
    private var doneSig: FloatArray? = null
    private var lastFen: String? = null
    private var failSince = 0L
    private var missing = 0

    override fun onServiceConnected() {
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        turnActive(false)
        engine?.close(); engine = null
        instance = null
        return super.onUnbind(intent)
    }

    fun turnActive(on: Boolean) {
        if (on == active) return
        active = on
        if (on) {
            closing = false; failSince = 0L; missing = 0
            tpl = Vision.load(File(filesDir, "sablon.bin"))
            tracker = null; lastSig = null; doneSig = null; lastFen = null
            buildBubble()
            main.post(tick)
        } else {
            main.removeCallbacks(tick)
            removeBubble()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!active) return
            try { step() } catch (e: Exception) {}
            main.postDelayed(this, 350)
        }
    }

    private fun step() {
        if (closing) return
        val pkg = rootInActiveWindow?.packageName?.toString()
        if (calibrating) return
        if (pkg != BuildConfig.BOT_PACKAGE) {
            missing++
            val goruntu = pkg ?: "yok"
            if (tpl == null || !prefs.contains("x1")) {
                ui("gobchess hazır", "Hedef: ${BuildConfig.BOT_PACKAGE}\nGörülen: $goruntu", 0.5f)
            } else if (missing >= 2) {
                ui("gobchess bekliyor", "Hedef: ${BuildConfig.BOT_PACKAGE}\nGörülen: $goruntu", 0.5f)
            }
            return
        }
        missing = 0
        if (tpl == null || !prefs.contains("x1")) {
            ui("Kalibre et", "Başlangıç pozisyonundayken ⚙ düğmesine bas", 0.5f)
            return
        }
        if (busy.get()) return
        capture { bmp -> if (bmp != null) process(bmp) }
    }

    private fun capture(done: (Bitmap?) -> Unit) {
        busy.set(true)
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, work, object : TakeScreenshotCallback {
                override fun onSuccess(r: ScreenshotResult) {
                    try {
                        val hb = r.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                        val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle(); hb.close()
                        done(bmp)
                    } catch (e: Exception) {
                        ui("Hata", e.message ?: "okuma hatası", 0.5f)
                    } finally { busy.set(false) }
                }
                override fun onFailure(code: Int) { busy.set(false) }
            })
        } catch (e: Exception) { busy.set(false) }
    }

    private fun rect() = Rect4(prefs.getFloat("x1", 0f), prefs.getFloat("y1", 0f), prefs.getFloat("x2", 1f), prefs.getFloat("y2", 1f))

    private fun process(bmp: Bitmap) {
        val t = tpl ?: return
        val white = prefs.getBoolean("white", true)
        if (tracker == null || tracker!!.white != white) {
            tracker = Tracker(white); lastSig = null; doneSig = null; lastFen = null
        }
        val r = rect()
        val sig = Vision.sig(bmp, r)
        val prev = lastSig
        lastSig = sig
        if (prev != null && Vision.diff(sig, prev) > 0.25f) return
        val d = doneSig
        if (d != null && Vision.diff(sig, d) < 0.25f) return
        val (pl, bad) = Vision.read(bmp, r, white, t)
        val ok = bad <= 12 && tracker!!.update(pl)
        if (!ok) { doneSig = null; fail(); return }
        failSince = 0L
        doneSig = sig
        val b = tracker!!.board!!
        if (b.fen == lastFen) return
        lastFen = b.fen
        if (b.legalMoves().isEmpty()) {
            ui("Oyun bitti", if (b.isMated) "Mat" else "Pat / berabere", 0.5f); return
        }
        try {
            val eng = engine ?: Engine(applicationInfo.nativeLibraryDir + "/libstockfish.so").also { engine = it }
            val res = eng.best(b.fen, 700) ?: return
            val my = if (white) Side.WHITE else Side.BLACK
            val myTurn = b.sideToMove == my
            val pov = if (myTurn) 1 else -1
            val cp = res.cp?.times(pov)
            val mate = res.mate?.times(pov)
            val frac = when {
                mate != null -> if (mate > 0) 1f else 0f
                cp != null -> (0.5 + 0.5 * tanh(cp / 400.0)).toFloat()
                else -> 0.5f
            }
            val ev = when {
                mate != null -> "M$mate"
                cp != null -> String.format("%+.1f", cp / 100f)
                else -> ""
            }
            val from = res.move.substring(0, 2)
            val to = res.move.substring(2, 4)
            val promo = if (res.move.length > 4) "=" + res.move[4].uppercaseChar() else ""
            val glyph = glyph(charAt(b.fen.substringBefore(' '), from))
            if (myTurn) ui("$glyph $from → $to$promo", "Sıra sende · değer $ev", frac)
            else ui("Rakip düşünüyor…", "Beklenen: $glyph $from → $to · değer $ev", frac)
        } catch (e: Exception) {
            engine?.close(); engine = null; lastFen = null
            ui("Motor hatası", e.message ?: "Stockfish başlatılamadı", 0.5f)
        }
    }

    private fun glyph(c: Char) = when (c) {
        'K' -> "♔"; 'Q' -> "♕"; 'R' -> "♖"; 'B' -> "♗"; 'N' -> "♘"; 'P' -> "♙"
        'k' -> "♚"; 'q' -> "♛"; 'r' -> "♜"; 'b' -> "♝"; 'n' -> "♞"; 'p' -> "♟"
        else -> ""
    }

    private fun fail() {
        val now = SystemClock.elapsedRealtime()
        if (failSince == 0L) failSince = now
        if (now - failSince > 10000 && !closing) {
            closing = true
            ui("Oyun bulunamadı", "Tahta görünmüyor, gobchess kapanıyor", 0.5f)
            main.postDelayed({ turnActive(false) }, 2500)
        }
    }

    private fun startCalibration() {
        if (calibrating) return
        calibrating = true
        val pts = ArrayList<Pair<Float, Float>>()
        val v = FrameLayout(this)
        v.setBackgroundColor(0x99000000.toInt())
        val tv = TextView(this).apply {
            text = "Tahtanın SOL ÜST köşesine dokun\n(sadece 64 kare, kenardaki harf/rakamlar dışarıda)"
            textSize = 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        v.addView(tv, FrameLayout.LayoutParams(-1, -1))
        v.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                pts.add(e.rawX to e.rawY)
                if (pts.size == 1) tv.text = "Şimdi tahtanın SAĞ ALT köşesine dokun"
                else {
                    try { wm.removeView(v) } catch (x: Exception) {}
                    finishCalibration(pts)
                }
            }
            true
        }
        val p = WindowManager.LayoutParams(
            -1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
        wm.addView(v, p)
    }

    private fun finishCalibration(pts: List<Pair<Float, Float>>) {
        val x1 = minOf(pts[0].first, pts[1].first); val x2 = maxOf(pts[0].first, pts[1].first)
        val y1 = minOf(pts[0].second, pts[1].second); val y2 = maxOf(pts[0].second, pts[1].second)
        if (x2 - x1 < 200 || y2 - y1 < 200) {
            calibrating = false
            ui("Kalibrasyon başarısız", "Köşeler çok yakın, tekrar dene", 0.5f); return
        }
        ui("Kalibre ediliyor…", "", 0.5f)
        main.postDelayed({
            capture { bmp ->
                if (bmp == null) { calibrating = false; return@capture }
                val displaySize = android.graphics.Point()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealSize(displaySize)

                val sx = bmp.width.toFloat() / displaySize.x.coerceAtLeast(1)
                val sy = bmp.height.toFloat() / displaySize.y.coerceAtLeast(1)

                val left = x1 * sx
                val top = y1 * sy
                val right = x2 * sx
                val bottom = y2 * sy

                val boardW = right - left
                val boardH = bottom - top
                val ratio = boardW / boardH.coerceAtLeast(1f)

                if (left < 0f || top < 0f || right > bmp.width ||
                    bottom > bmp.height || boardW < 200f || boardH < 200f ||
                    kotlin.math.abs(ratio - 1f) > 0.12f) {
                    calibrating = false
                    ui("Kalibrasyon başarısız", "Tahta sınırları veya ölçüleri geçersiz.", 0.5f)
                    return@capture
                }

                val r = Rect4(left, top, right, bottom)
                val detected = Vision.detectWhite(bmp, r)
                val white = detected ?: prefs.getBoolean("white", true)
                val m = Vision.learn(bmp, r, white)
                Vision.save(File(filesDir, "sablon.bin"), m)
                prefs.edit().putFloat("x1", left).putFloat("y1", top).putFloat("x2", right).putFloat("y2", bottom)
                    .putBoolean("white", white).apply()
                tpl = m; tracker = null; lastSig = null; doneSig = null; lastFen = null; failSince = 0L
                calibrating = false
                val taraf = if (white) "Beyaz" else "Siyah"
                val not = if (detected == null) " (emin olunamadı, ayarlardan düzelt)" else ""
                ui("Kalibrasyon tamam", "Taraf: $taraf$not · hamle bekleniyor…", 0.5f)
            }
        }, 450)
    }

    private fun ui(t: String, s: String, frac: Float) {
        main.post {
            title?.text = t; sub?.text = s
            (barOn?.layoutParams as? LinearLayout.LayoutParams)?.weight = frac.coerceIn(0.02f, 0.98f)
            (barOff?.layoutParams as? LinearLayout.LayoutParams)?.weight = 1f - frac.coerceIn(0.02f, 0.98f)
            (barOn?.parent as? View)?.requestLayout()
        }
    }

    private fun buildBubble() {
        removeBubble()
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(10), px(14), px(12))
            minimumWidth = px(230)
            background = GradientDrawable().apply {
                setColor(0xEE12161C.toInt()); cornerRadius = 18 * dp; setStroke(px(1), 0x33FFFFFF)
            }
        }
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val tt = TextView(this).apply { text = "gobchess"; textSize = 22f; setTextColor(Color.WHITE); typeface = android.graphics.Typeface.DEFAULT_BOLD }
        head.addView(tt, LinearLayout.LayoutParams(0, -2, 1f))
        val gear = TextView(this).apply { text = "⚙"; textSize = 20f; setTextColor(0xFFAAB4BE.toInt()); setPadding(px(10), 0, px(10), 0); setOnClickListener { startCalibration() } }
        val x = TextView(this).apply { text = "✕"; textSize = 18f; setTextColor(0xFFAAB4BE.toInt()); setPadding(px(10), 0, 0, 0); setOnClickListener { turnActive(false) } }
        head.addView(gear); head.addView(x)
        val ss = TextView(this).apply { text = "Hazır"; textSize = 12f; setTextColor(0xFF8D99A6.toInt()) }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; weightSum = 1f }
        val on = View(this).apply { background = GradientDrawable().apply { setColor(0xFF2ECC71.toInt()); cornerRadius = 3 * dp } }
        val off = View(this).apply { background = GradientDrawable().apply { setColor(0xFF39424D.toInt()); cornerRadius = 3 * dp } }
        bar.addView(on, LinearLayout.LayoutParams(0, px(5), 0.5f))
        bar.addView(off, LinearLayout.LayoutParams(0, px(5), 0.5f))
        root.addView(head)
        root.addView(ss, LinearLayout.LayoutParams(-2, -2).apply { topMargin = px(2) })
        root.addView(bar, LinearLayout.LayoutParams(-1, px(5)).apply { topMargin = px(8) })

        val p = WindowManager.LayoutParams(
            -2, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
        p.gravity = Gravity.TOP or Gravity.START
        p.x = prefs.getInt("bx", px(16)); p.y = prefs.getInt("by", px(60))
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0
        root.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = p.x; oy = p.y }
                MotionEvent.ACTION_MOVE -> {
                    p.x = ox + (e.rawX - sx).toInt(); p.y = oy + (e.rawY - sy).toInt()
                    try { wm.updateViewLayout(root, p) } catch (x: Exception) {}
                }
                MotionEvent.ACTION_UP -> prefs.edit().putInt("bx", p.x).putInt("by", p.y).apply()
            }
            true
        }
        wm.addView(root, p)
        bubble = root; lp = p; title = tt; sub = ss; barOn = on; barOff = off
    }

    private fun removeBubble() {
        bubble?.let { try { wm.removeView(it) } catch (e: Exception) {} }
        bubble = null; title = null; sub = null; barOn = null; barOff = null
    }
}
