package com.gob.chess

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var btn: Button
    private lateinit var taraf: TextView
    private val prefs by lazy { getSharedPreferences("gob", MODE_PRIVATE) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(0xFF12161C.toInt()); setPadding(px(24), px(64), px(24), px(24))
        }
        root.addView(TextView(this).apply { text = "gobchess"; textSize = 34f; setTextColor(Color.WHITE); typeface = android.graphics.Typeface.DEFAULT_BOLD })
        root.addView(TextView(this).apply {
            text = "Farklı satranç uygulamaları ve tarayıcılarla kullanım"; textSize = 12f; setTextColor(0xFF8D99A6.toInt()); setPadding(0, px(4), 0, px(24))
        })
        status = TextView(this).apply { textSize = 14f; setTextColor(0xFFC8D0D8.toInt()); setPadding(0, 0, 0, px(16)); gravity = Gravity.CENTER }
        root.addView(status)

        taraf = TextView(this).apply {
            textSize = 13f; setTextColor(0xFF8D99A6.toInt()); setPadding(0, 0, 0, px(4))
        }
        refreshTaraf()
        val flip = Button(this).apply {
            text = "Yanlışsa tarafı değiştir"
            textSize = 12f; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { setColor(0xFF2A313B.toInt()); cornerRadius = 20 * dp }
            setOnClickListener {
                prefs.edit().putBoolean("white", !prefs.getBoolean("white", true)).apply()
                refreshTaraf()
                Toast.makeText(this@MainActivity, "Oyuncu tarafı değiştirildi.", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(taraf)
        root.addView(flip, LinearLayout.LayoutParams(-2, px(44)).apply { topMargin = px(2) })

        btn = Button(this).apply {
            textSize = 20f; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { setColor(0xFF2ECC71.toInt()); cornerRadius = 28 * dp }
            setOnClickListener { toggle() }
        }
        root.addView(btn, LinearLayout.LayoutParams(-1, px(72)).apply { topMargin = px(32) })

        root.addView(TextView(this).apply {
            text = "1) Erişilebilirlik ayarlarında gobchess'i aç (bir kere).\n" +
                "2) BAŞLAT'a bas, balon ekrana gelir.\n" +
                "3) Oyunun herhangi bir aşamasında balondaki ⚙ ile tahtanın iki köşesini seç. Oyuncu rengini doğru belirle; ilk algılamada sıra sende olmalı.\n" +
                "4) Tahta yönü model tarafından tahmin edilir. Hamle takibi yapılır ve öneri balonda güncellenir. Tanıma doğruluğu kullanılan siteye ve tahta görünümüne göre değişebilir."
            textSize = 12f; setTextColor(0xFF8D99A6.toInt()); setPadding(0, px(28), 0, 0)
        })
        setContentView(ScrollView(this).apply { addView(root); setBackgroundColor(0xFF12161C.toInt()) })
    }

    private fun refreshTaraf() {
        val w = prefs.getBoolean("white", true)
        val kaynak = if (prefs.contains("x1")) "manuel seçim" else "henüz kalibre edilmedi"
        taraf.text = "Oyuncu tarafı: ${if (w) "Beyaz" else "Siyah"} ($kaynak)"
    }

    override fun onResume() { super.onResume(); refresh(); refreshTaraf() }

    private fun refresh() {
        val s = GobService.instance
        status.text = when {
            s == null -> "Erişilebilirlik servisi kapalı"
            s.active -> "Aktif · balon ekranda"
            else -> "Hazır"
        }
        btn.text = when {
            s == null -> "İZNİ AÇ"
            s.active -> "DURDUR"
            else -> "BAŞLAT"
        }
    }

    private fun toggle() {
        val s = GobService.instance
        if (s == null) {
            Toast.makeText(this, "Listeden gobchess'i bulup aç", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        s.turnActive(!s.active)
        refresh()
        if (s.active) moveTaskToBack(true)
    }
}
