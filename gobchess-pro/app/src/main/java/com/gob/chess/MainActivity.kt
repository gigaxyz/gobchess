package com.gob.chess

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.*
import com.gob.chess.core.AppSettings
import com.gob.chess.util.AppLog

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var btn: Button
    private lateinit var taraf: TextView
    private lateinit var settings: AppSettings

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        settings = AppSettings(this)
        AppLog.init(this)

        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xFF0D1117.toInt())
            setPadding(px(24), px(56), px(24), px(24))
        }

        root.addView(TextView(this).apply {
            text = "gobchess"
            textSize = 36f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })

        root.addView(TextView(this).apply {
            text = "v2.0-pro · Profesyonel satranç asistanı"
            textSize = 13f
            setTextColor(0xFF8B949E.toInt())
            setPadding(0, px(4), 0, px(24))
        })

        status = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFC9D1D9.toInt())
            setPadding(0, 0, 0, px(12))
            gravity = Gravity.CENTER
        }
        root.addView(status)

        taraf = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFF8B949E.toInt())
            setPadding(0, 0, 0, px(4))
        }
        refreshTaraf()
        root.addView(taraf)

        // Side flip
        root.addView(smallButton("Yanlışsa tarafı değiştir") {
            settings.playerIsWhite = !settings.playerIsWhite
            getSharedPreferences("gob", MODE_PRIVATE)
                .edit().putBoolean("white", settings.playerIsWhite).apply()
            refreshTaraf()
            Toast.makeText(this, "Taraf: ${if (settings.playerIsWhite) "Beyaz" else "Siyah"}", Toast.LENGTH_SHORT).show()
        })

        // Main start/stop
        btn = Button(this).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xFF238636.toInt())
                cornerRadius = 28 * dp
            }
            setOnClickListener { toggle() }
        }
        root.addView(btn, LinearLayout.LayoutParams(-1, px(68)).apply { topMargin = px(28) })

        // Settings button
        root.addView(smallButton("⚙  Ayarlar") {
            startActivity(Intent(this, SettingsActivity::class.java))
        }.also {
            (it.layoutParams as LinearLayout.LayoutParams).topMargin = px(12)
        })

        root.addView(TextView(this).apply {
            text = """
                Kullanım
                1) Erişilebilirlik ayarlarından gobchess’i aç
                2) BAŞLAT → balon gelir
                3) ⚙ kısa bas = manuel kalibrasyon
                   ⚙ uzun bas = ayarlar
                4) Otomatik tahta bulma açıksa çoğu sitede kalibrasyon gerekmez

                Yeni özellikler
                • MultiPV (birden fazla ok)
                • Ponder (rakip düşünürken analiz)
                • Otomatik tahta algılama
                • Gelişmiş stabilite filtresi
                • Log paylaşımı
            """.trimIndent()
            textSize = 12f
            setTextColor(0xFF8B949E.toInt())
            setPadding(0, px(28), 0, 0)
        })

        setContentView(ScrollView(this).apply {
            addView(root)
            setBackgroundColor(0xFF0D1117.toInt())
        })
    }

    private fun smallButton(text: String, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xFF21262D.toInt())
                cornerRadius = 16 * dp
            }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(-2, (44 * dp).toInt()).apply {
                topMargin = (4 * dp).toInt()
            }
        }
    }

    private fun refreshTaraf() {
        val w = settings.playerIsWhite
        val kaynak = if (getSharedPreferences("gob", MODE_PRIVATE).contains("x1"))
            "kalibre edildi" else "henüz kalibre edilmedi"
        taraf.text = "Oyuncu: ${if (w) "Beyaz" else "Siyah"} · $kaynak"
    }

    override fun onResume() {
        super.onResume()
        refresh()
        refreshTaraf()
    }

    private fun refresh() {
        val s = GobService.instance
        status.text = when {
            s == null -> "Erişilebilirlik servisi kapalı"
            s.isActive -> "Aktif · balon ekranda"
            else -> "Hazır"
        }
        btn.text = when {
            s == null -> "İZNİ AÇ"
            s.isActive -> "DURDUR"
            else -> "BAŞLAT"
        }
        btn.background = GradientDrawable().apply {
            setColor(if (s?.isActive == true) 0xFFDA3633.toInt() else 0xFF238636.toInt())
            cornerRadius = 28 * resources.displayMetrics.density
        }
    }

    private fun toggle() {
        val s = GobService.instance
        if (s == null) {
            Toast.makeText(this, "Listeden gobchess’i bulup aç", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        s.turnActive(!s.isActive)
        refresh()
        if (s.isActive) moveTaskToBack(true)
    }
}
