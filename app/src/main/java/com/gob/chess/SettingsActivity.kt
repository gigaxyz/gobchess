package com.gob.chess

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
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

        val scroll = ScrollView(this).apply { setBackgroundColor(0xFF0D1117.toInt()) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(40), px(20), px(40))
        }
        root.addView(TextView(this).apply {
            text = "Ayarlar"; textSize = 28f; setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, px(24))
        })

        section(root, "Oyuncu tarafı")
        val sideGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        listOf("Otomatik", "Beyaz", "Siyah").forEachIndexed { i, name ->
            sideGroup.addView(RadioButton(this).apply {
                text = name; setTextColor(Color.WHITE); id = 1001 + i
            })
        }
        sideGroup.check(1001 + settings.sideMode)
        sideGroup.setOnCheckedChangeListener { _, id -> settings.sideMode = id - 1001 }
        root.addView(sideGroup)

        section(root, "Motor")
        root.addView(label("Düşünme süresi"))
        val seekTime = SeekBar(this).apply {
            max = 23; progress = ((settings.thinkTimeMs - 250) / 250).coerceIn(0, 23)
        }
        val timeLabel = TextView(this).apply {
            setTextColor(0xFF8B949E.toInt()); textSize = 13f; text = "${settings.thinkTimeMs} ms"
        }
        seekTime.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val ms = 250 + p * 250; timeLabel.text = "$ms ms"; if (fromUser) settings.thinkTimeMs = ms
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(seekTime); root.addView(timeLabel)

        root.addView(label("MultiPV (kaç ok)"))
        val seekPv = SeekBar(this).apply { max = 3; progress = settings.multiPv - 1 }
        val pvLabel = TextView(this).apply {
            setTextColor(0xFF8B949E.toInt()); textSize = 13f; text = "${settings.multiPv} hat"
        }
        seekPv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val v = p + 1; pvLabel.text = "$v hat"; if (fromUser) settings.multiPv = v
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(seekPv); root.addView(pvLabel)

        section(root, "Görüntü & Tanıma")
        root.addView(label("Animasyon bekleme"))
        val stabilityLabels = arrayOf("Hızlı", "Dengeli", "Katı")
        val seekStab = SeekBar(this).apply { max = 2; progress = settings.stabilityLevel }
        val stabLabel = TextView(this).apply {
            setTextColor(0xFF8B949E.toInt()); textSize = 13f; text = stabilityLabels[settings.stabilityLevel]
        }
        seekStab.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                stabLabel.text = stabilityLabels[p]; if (fromUser) settings.stabilityLevel = p
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(seekStab); root.addView(stabLabel)
        switchRow(root, "Otomatik tahta bulma", settings.autoDetectBoard) { settings.autoDetectBoard = it }

        section(root, "Görünüm & Oklar")
        switchRow(root, "İkincil okları göster (MultiPV)", settings.showSecondaryArrows) {
            settings.showSecondaryArrows = it
        }
        switchRow(root, "Rakibin beklenen cevabını göster", settings.showExpectedReply) {
            settings.showExpectedReply = it
        }
        switchRow(root, "Alış hedef çerçevesi", settings.showCaptureReticle) {
            settings.showCaptureReticle = it
        }
        switchRow(root, "Tema uyumlu ok konturu (adaptif halo)", settings.adaptiveHalo) {
            settings.adaptiveHalo = it
        }
        root.addView(label("Ok opaklığı"))
        val seekOp = SeekBar(this).apply { max = 50; progress = (settings.arrowOpacity - 50).coerceIn(0, 50) }
        val opLabel = TextView(this).apply {
            setTextColor(0xFF8B949E.toInt()); textSize = 13f; text = "%${settings.arrowOpacity}"
        }
        seekOp.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                val v = 50 + p; opLabel.text = "%$v"; if (fromUser) settings.arrowOpacity = v
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(seekOp); root.addView(opLabel)
        switchRow(root, "Dokunsal geri bildirim (titreşim)", settings.hapticFeedback) {
            settings.hapticFeedback = it
        }

        section(root, "Geliştirici")
        root.addView(button("Log dosyasını paylaş") {
            val intent = AppLog.exportIntent(this)
            if (intent != null) startActivity(Intent.createChooser(intent, "Log paylaş"))
            else Toast.makeText(this, "Log dosyası yok", Toast.LENGTH_SHORT).show()
        })
        root.addView(button("Logları temizle") {
            AppLog.clear(); Toast.makeText(this, "Temizlendi", Toast.LENGTH_SHORT).show()
        })
        root.addView(button("Geri") { finish() }, LinearLayout.LayoutParams(-1, px(52)).apply { topMargin = px(28) })

        scroll.addView(root); setContentView(scroll)
    }

    private fun section(parent: LinearLayout, title: String) {
        val dp = resources.displayMetrics.density
        parent.addView(TextView(this).apply {
            text = title; textSize = 16f; setTextColor(0xFF58A6FF.toInt())
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, (22 * dp).toInt(), 0, (8 * dp).toInt())
        })
    }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 14f; setTextColor(0xFFC9D1D9.toInt()); setPadding(0, 0, 0, 4)
    }

    private fun switchRow(parent: LinearLayout, title: String, initial: Boolean, onChange: (Boolean) -> Unit): Switch {
        val dp = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
        }
        row.addView(TextView(this).apply {
            text = title; textSize = 14f; setTextColor(0xFFC9D1D9.toInt())
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        val sw = Switch(this).apply {
            isChecked = initial; setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
        }
        row.addView(sw); parent.addView(row); return sw
    }

    private fun button(text: String, onClick: () -> Unit): Button {
        val dp = resources.displayMetrics.density
        return Button(this).apply {
            this.text = text; textSize = 14f; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { setColor(0xFF21262D.toInt()); cornerRadius = 12 * dp }
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(-1, (48 * dp).toInt()).apply { topMargin = (8 * dp).toInt() }
        }
    }
}
