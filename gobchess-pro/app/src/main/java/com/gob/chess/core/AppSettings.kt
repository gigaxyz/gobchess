package com.gob.chess.core

import android.content.Context
import android.content.SharedPreferences

/**
 * Central typed settings. All UI and services read from here.
 */
class AppSettings(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("gob_settings", Context.MODE_PRIVATE)

    // ── Player ──────────────────────────────────────────────────────
    var playerIsWhite: Boolean
        get() = prefs.getBoolean("player_white", true)
        set(v) = prefs.edit().putBoolean("player_white", v).apply()

    // ── Engine ──────────────────────────────────────────────────────
    var thinkTimeMs: Int
        get() = prefs.getInt("think_ms", 900).coerceIn(250, 6000)
        set(v) = prefs.edit().putInt("think_ms", v.coerceIn(250, 6000)).apply()

    var multiPv: Int
        get() = prefs.getInt("multipv", 2).coerceIn(1, 4)
        set(v) = prefs.edit().putInt("multipv", v.coerceIn(1, 4)).apply()

    var ponderEnabled: Boolean
        get() = prefs.getBoolean("ponder", true)
        set(v) = prefs.edit().putBoolean("ponder", v).apply()

    // ── Vision ──────────────────────────────────────────────────────
    /** 0 = very sensitive (more updates), 2 = strict (more filtering) */
    var stabilityLevel: Int
        get() = prefs.getInt("stability", 1).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("stability", v.coerceIn(0, 2)).apply()

    var autoDetectBoard: Boolean
        get() = prefs.getBoolean("auto_detect", true)
        set(v) = prefs.edit().putBoolean("auto_detect", v).apply()

    // ── UI ──────────────────────────────────────────────────────────
    var showSecondaryArrows: Boolean
        get() = prefs.getBoolean("secondary_arrows", true)
        set(v) = prefs.edit().putBoolean("secondary_arrows", v).apply()

    var arrowStyle: Int          // 0 = classic, 1 = glow, 2 = minimal
        get() = prefs.getInt("arrow_style", 1).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("arrow_style", v.coerceIn(0, 2)).apply()

    // ── Calibration (kept in the old "gob" prefs for compatibility) ─
    // x1,y1,x2,y2 stay in the original SharedPreferences named "gob"
}
