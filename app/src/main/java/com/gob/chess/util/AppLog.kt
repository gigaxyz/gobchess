package com.gob.chess.util

import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

object AppLog {
    private const val TAG = "GobChess"
    private const val MAX_BYTES = 512 * 1024
    private val io = Executors.newSingleThreadExecutor()
    private var logFile: File? = null
    private val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        logFile = File(dir, "gobchess.log")
        hookCrashes()
    }

    private var hooked = false

    /** Uygulama çökerse nedeni loga eşzamanlı yazılır. */
    private fun hookCrashes() {
        if (hooked) return
        hooked = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error ->
            try { logFile?.appendText("${Date()} CRASH ${error.stackTraceToString()}\n") } catch (_: Throwable) {}
            previous?.uncaughtException(Thread.currentThread(), error)
        }
    }

    fun i(msg: String) = write("I", msg)
    fun w(msg: String) = write("W", msg)
    fun e(msg: String, t: Throwable? = null) {
        write("E", msg + if (t != null) " | ${t.message}" else "")
        if (t != null) Log.e(TAG, msg, t)
    }

    private fun write(level: String, msg: String) {
        Log.println(
            when (level) { "E" -> Log.ERROR; "W" -> Log.WARN; else -> Log.INFO },
            TAG, msg
        )
        val file = logFile ?: return
        io.execute {
            try {
                if (file.exists() && file.length() > MAX_BYTES) {
                    val bak = File(file.parent, "gobchess.log.bak")
                    if (bak.exists()) bak.delete()
                    file.renameTo(bak)
                }
                FileWriter(file, true).use { w ->
                    w.append(sdf.format(Date())).append(" ").append(level).append("  ").append(msg).append('\n')
                }
            } catch (_: Exception) {}
        }
    }

    fun exportIntent(context: Context): Intent? {
        val file = logFile ?: return null
        if (!file.exists()) return null
        val text = try { file.readText() } catch (_: Exception) { return null }
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text.takeLast(30000))
            putExtra(Intent.EXTRA_SUBJECT, "gobchess log")
        }
    }

    fun clear() {
        io.execute { try { logFile?.delete() } catch (_: Exception) {} }
    }
}
