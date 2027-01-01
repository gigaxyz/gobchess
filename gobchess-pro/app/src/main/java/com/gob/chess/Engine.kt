package com.gob.chess

import java.io.BufferedReader
import java.io.BufferedWriter
import java.util.concurrent.TimeUnit

data class EngRes(
    val move: String,
    val cp: Int? = null,
    val mate: Int? = null,
    val multipv: Int = 1,
    val depth: Int = 0,
    val nodes: Long = 0
)

/**
 * Low-level Stockfish UCI wrapper with MultiPV support.
 */
class Engine(path: String) {

    private val process: Process = ProcessBuilder(path)
        .redirectErrorStream(true)
        .start()

    private val writer: BufferedWriter = process.outputStream.bufferedWriter()
    private val reader: BufferedReader = process.inputStream.bufferedReader()

    @Volatile private var multipvCount: Int = 1

    init {
        send("uci")
        waitFor("uciok")
        send("setoption name Threads value 2")
        send("setoption name Hash value 96")
        send("setoption name MultiPV value 1")
        send("isready")
        waitFor("readyok")
    }

    private fun send(cmd: String) {
        writer.write(cmd + "\n")
        writer.flush()
    }

    private fun waitFor(token: String, timeoutMs: Long = 8000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val line = reader.readLine() ?: throw IllegalStateException("Motor kapandı")
            if (line.startsWith(token)) return
        }
        throw IllegalStateException("Motor zaman aşımı: $token")
    }

    fun setMultiPV(n: Int) {
        val v = n.coerceIn(1, 5)
        if (v == multipvCount) return
        multipvCount = v
        send("setoption name MultiPV value $v")
        send("isready")
        waitFor("readyok")
    }

    /**
     * Analyze position. Returns up to multipvCount lines sorted best→worst.
     */
    fun analyze(fen: String, timeMs: Int): List<EngRes> {
        send("stop")
        drainQuick()

        send("position fen $fen")
        send("go movetime $timeMs")

        val results = mutableMapOf<Int, EngRes>()
        val scoreRegex = Regex("""score (cp|mate) (-?\d+)""")
        val multipvRegex = Regex("""multipv (\d+)""")
        val depthRegex = Regex("""depth (\d+)""")
        val nodesRegex = Regex("""nodes (\d+)""")
        val pvRegex = Regex("""\spv\s+([a-h][1-8][a-h][1-8][qrbn]?)""")

        val deadline = System.currentTimeMillis() + timeMs + 4500

        while (System.currentTimeMillis() < deadline) {
            val line = reader.readLine() ?: break

            if (line.startsWith("info") && " pv " in line) {
                val mp = multipvRegex.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val scoreMatch = scoreRegex.find(line)
                var cp: Int? = null
                var mate: Int? = null
                if (scoreMatch != null) {
                    val value = scoreMatch.groupValues[2].toInt()
                    if (scoreMatch.groupValues[1] == "cp") {
                        cp = value; mate = null
                    } else {
                        mate = value; cp = null
                    }
                }
                val depth = depthRegex.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val nodes = nodesRegex.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                val pvMove = pvRegex.find(line)?.groupValues?.get(1) ?: continue

                if (pvMove.matches(Regex("[a-h][1-8][a-h][1-8][qrbn]?"))) {
                    results[mp] = EngRes(pvMove, cp, mate, mp, depth, nodes)
                }
            } else if (line.startsWith("bestmove")) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 2 && parts[1] != "(none)") {
                    val move = parts[1]
                    if (move.matches(Regex("[a-h][1-8][a-h][1-8][qrbn]?")) && results.isEmpty()) {
                        results[1] = EngRes(move)
                    }
                }
                break
            }
        }

        return results.entries.sortedBy { it.key }.map { it.value }
    }

    fun best(fen: String, ms: Int): EngRes? = analyze(fen, ms).firstOrNull()

    private fun drainQuick() {
        try {
            while (reader.ready()) reader.readLine()
        } catch (_: Exception) {}
    }

    fun stop() {
        try { send("stop") } catch (_: Exception) {}
    }

    fun close() {
        try { send("quit") } catch (_: Exception) {}
        try {
            if (!process.waitFor(600, TimeUnit.MILLISECONDS)) {
                process.destroy()
                if (!process.waitFor(600, TimeUnit.MILLISECONDS)) process.destroyForcibly()
            }
        } catch (_: Exception) {
            process.destroyForcibly()
        }
    }
}
