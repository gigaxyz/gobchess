package com.gob.chess.core

import android.content.Context

class AppSettings(context: Context) {
    private val prefs = context.getSharedPreferences("gob_settings", Context.MODE_PRIVATE)

    var sideMode: Int
        get() = prefs.getInt("side_mode", 0).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("side_mode", v.coerceIn(0, 2)).apply()

    val sideName: String get() = arrayOf("Otomatik", "Beyaz", "Siyah")[sideMode]

    var thinkTimeMs: Int
        get() = prefs.getInt("think_ms", 900).coerceIn(250, 6000)
        set(v) = prefs.edit().putInt("think_ms", v.coerceIn(250, 6000)).apply()

    var multiPv: Int
        get() = prefs.getInt("multipv", 2).coerceIn(1, 4)
        set(v) = prefs.edit().putInt("multipv", v.coerceIn(1, 4)).apply()

    var stabilityLevel: Int
        get() = prefs.getInt("stability", 0).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("stability", v.coerceIn(0, 2)).apply()

    var autoDetectBoard: Boolean
        get() = prefs.getBoolean("auto_detect", true)
        set(v) = prefs.edit().putBoolean("auto_detect", v).apply()

    var showSecondaryArrows: Boolean
        get() = prefs.getBoolean("secondary_arrows", true)
        set(v) = prefs.edit().putBoolean("secondary_arrows", v).apply()

    var showExpectedReply: Boolean
        get() = prefs.getBoolean("expected_reply", true)
        set(v) = prefs.edit().putBoolean("expected_reply", v).apply()

    var showCaptureReticle: Boolean
        get() = prefs.getBoolean("capture_reticle", true)
        set(v) = prefs.edit().putBoolean("capture_reticle", v).apply()

    var adaptiveHalo: Boolean
        get() = prefs.getBoolean("adaptive_halo", true)
        set(v) = prefs.edit().putBoolean("adaptive_halo", v).apply()

    var arrowOpacity: Int
        get() = prefs.getInt("arrow_opacity", 92).coerceIn(50, 100)
        set(v) = prefs.edit().putInt("arrow_opacity", v.coerceIn(50, 100)).apply()

    var hapticFeedback: Boolean
        get() = prefs.getBoolean("haptic_feedback", true)
        set(v) = prefs.edit().putBoolean("haptic_feedback", v).apply()

    var showThreatArrow: Boolean
        get() = prefs.getBoolean("threat_arrow", false)
        set(v) = prefs.edit().putBoolean("threat_arrow", v).apply()

    var showOpponentMoves: Boolean
        get() = prefs.getBoolean("opponent_moves", true)
        set(v) = prefs.edit().putBoolean("opponent_moves", v).apply()
}
