package com.gob.chess

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import com.gob.chess.core.AppSettings
import com.gob.chess.util.AppLog

class SettingsActivity : Activity() {

    private lateinit var settings: AppSettings

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = AppSettings(this)
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF0D1117.toInt())
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(40), px(20), px(40))
        }

        // Title
        root.addView(TextView(this).apply {
            text = "Ayarlar"
            textSize = 28f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, px(24))
        })

        // ── Player side ──────────────────────────────────────────────
        section(root, "Oyuncu tarafı")
        val sideGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val rbWhite = RadioButton(this).apply {
            text = "Beyaz"
            setTextColor(Color.WHITE)
            id = 1001
        }
        val rbBlack = RadioButton(this).apply {
            text = "Siyah"
            setTextColor(Color.WHITE)
            id = 1002
        }
        sideGroup.addView(rbWhite)
        sideGroup.addView(rbBlack)
        if (settings.playerIsWhite) rbWhite.isChecked = true else rbBlack.isChecked = true
        sideGroup.setOnCheckedChangeListener { _, id ->
            settings.playerIsWhite = id == 1001
            // also keep old key in sync
            getSharedPreferences("gob", MODE_PRIVATE)
                .edit().putBoolean("white", settings.playerIsWhite).apply()
        }
        root.addView(sideGroup)

        // ── Engine ───────────────────────────────────────────────────
        section(root, "Motor")
        root.addView(label("Düşünme süresi: ${settings.thinkTimeMs} ms"))
        val seekTime = SeekBar(this).apply {
            max = 23          // 250 + progress*250 ≈ 250..6000
            progress = ((settings.thinkTimeMs - 250) / 250).coerceIn(0, 23)
        }
        val timeLabel = TextView(this).apply {
            setTextColor(0xFF8B949E.toInt())
            textSize = 13f
            text = "${settings.thinkTimeMs} ms"
        }
        seekTime.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val ms = 250 + p * 250
                timeLabel.text = "$ms ms"
                if (fromUser) settings.thinkTimeMs = ms
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(seekTime)
        root.addView(timeLabel)

        root.addView(label("MultiPV (kaç ok): ${settings.multiPv}"))
        val seekPv = SeekBar(this).apply {
            max = 3
            progress = settings.multiPv - 1
        }
        val pvLabel = TextView(this).apply {
            setTextColor(0xFF8B949E.toInt())
            textSize = 13f
            text = "${settings.multiPv} hat"
        }
        seekPv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val v = p + 1
                pvLabel.text = "$v hat"
                if (fromUser) settings.multiPv = v
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(seekPv)
        root.addView(pvLabel)

        val ponderSwitch = switchRow(root, "Ponder (rakip düşünürken analiz)", settings.ponderEnabled) {
            settings.ponderEnabled = it
        }

        // ── Vision ───────────────────────────────────────────────────
        section(root, "Görüntü & Tanıma")
        root.addView(label("Stabilite filtresi"))
        val stabilityLabels = arrayOf("Hassas", "Dengeli", "Katı")
        val seekStab = SeekBar(this).apply {
            max = 2
            progress = settings.stabilityLevel
        }
        val stabLabel = TextView(this).apply {
            setTextColor(0xFF8B949E.toInt())
            textSize = 13f
            text = stabilityLabels[settings.stabilityLevel]
        }
        seekStab.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                stabLabel.text = stabilityLabels[p]
                if (fromUser) settings.stabilityLevel = p
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(seekStab)
        root.addView(stabLabel)

        switchRow(root, "Otomatik tahta bulma", settings.autoDetectBoard) {
            settings.autoDetectBoard = it
        }

        // ── UI ───────────────────────────────────────────────────────
        section(root, "Görünüm")
        switchRow(root, "İkincil okları göster (MultiPV)", settings.showSecondaryArrows) {
            settings.showSecondaryArrows = it
        }

        // ── Logs ─────────────────────────────────────────────────────
        section(root, "Geliştirici")
        val exportBtn = button("Log dosyasını paylaş") {
            val intent = AppLog.exportIntent(this)
            if (intent != null) {
                startActivity(Intent.createChooser(intent, "Log paylaş"))
            } else {
                Toast.makeText(this, "Log dosyası yok", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(exportBtn)

        val clearBtn = button("Logları temizle") {
            AppLog.clear()
            Toast.makeText(this, "Temizlendi", Toast.LENGTH_SHORT).show()
        }
        root.addView(clearBtn)

        val backBtn = button("Geri") { finish() }
        root.addView(backBtn, LinearLayout.LayoutParams(-1, px(52)).apply { topMargin = px(28) })

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun section(parent: LinearLayout, title: String) {
        val dp = resources.displayMetrics.density
        parent.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(0xFF58A6FF.toInt())
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(0, (22 * dp).toInt(), 0, (8 * dp).toInt())
        })
    }

    private fun label(text: String): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(0xFFC9D1D9.toInt())
            setPadding(0, 0, 0, 4)
        }
    }

    private fun switchRow(
        parent: LinearLayout,
        title: String,
        initial: Boolean,
        onChange: (Boolean) -> Unit
    ): Switch {
        val dp = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
        }
        row.addView(TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(0xFFC9D1D9.toInt())
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        val sw = Switch(this).apply {
            isChecked = initial
            setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }
        row.addView(sw)
        parent.addView(row)
        return sw
    }

    private fun button(text: String, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xFF21262D.toInt())
                cornerRadius = 12 * dp
            }
            setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(-1, (48 * dp).toInt())
            lp.topMargin = (8 * dp).toInt()
            layoutParams = lp
        }
    }
}
