package com.gob.chess

import java.io.BufferedReader
import java.io.BufferedWriter

class EngRes(val move: String, val cp: Int?, val mate: Int?)

class Engine(path: String) {
    private val p: Process = ProcessBuilder(path).redirectErrorStream(true).start()
    private val w: BufferedWriter = p.outputStream.bufferedWriter()
    private val r: BufferedReader = p.inputStream.bufferedReader()

    init {
        send("uci"); waitFor("uciok")
        send("setoption name Threads value 2")
        send("setoption name Hash value 64")
        send("isready"); waitFor("readyok")
    }

    private fun send(s: String) { w.write(s + "\n"); w.flush() }

    private fun waitFor(tok: String) {
        while (true) {
            val l = r.readLine() ?: throw IllegalStateException("Motor kapandi")
            if (l.startsWith(tok)) return
        }
    }

    private val sc = Regex("score (cp|mate) (-?\\d+)")

    fun best(fen: String, ms: Int): EngRes? {
        send("position fen $fen")
        send("go movetime $ms")
        var cp: Int? = null
        var mate: Int? = null
        while (true) {
            val l = r.readLine() ?: throw IllegalStateException("Motor kapandi")
            if (l.startsWith("info")) {
                sc.find(l)?.let {
                    val v = it.groupValues[2].toInt()
                    if (it.groupValues[1] == "cp") { cp = v; mate = null } else { mate = v; cp = null }
                }
            } else if (l.startsWith("bestmove")) {
                val parts = l.trim().split(Regex("\\s+"))
                if (parts.size < 2 || parts[1] == "(none)") return null
                val move = parts[1]
                if (!move.matches(Regex("[a-h][1-8][a-h][1-8][qrbn]?"))) {
                    throw IllegalStateException("Stockfish geçersiz hamle döndürdü: $move")
                }
                return EngRes(move, cp, mate)
            }
        }
    }

    fun close() {
        try { send("quit") } catch (_: Exception) {}
        try {
            if (!p.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                p.destroy()
                if (!p.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly()
                }
            }
        } catch (_: Exception) {
            p.destroyForcibly()
        }
    }
}
