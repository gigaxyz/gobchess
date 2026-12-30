package com.gob.chess.engine

import com.gob.chess.util.AppLog
import java.io.BufferedReader
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class EngineLine(val move: String, val cp: Int?, val mate: Int?)

class Stockfish(private val path: String) : AutoCloseable {

    private val io = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private val generation = AtomicInteger()
    private val writeLock = Any()
    @Volatile private var process: Process? = null
    private var reader: BufferedReader? = null

    fun analyze(fen: String, ms: Int, multiPv: Int, onResult: (List<EngineLine>?) -> Unit) {
        val id = generation.incrementAndGet()
        send("stop")
        io.execute {
            if (id != generation.get()) return@execute
            val lines = try {
                search(fen, ms, multiPv)
            } catch (e: Exception) {
                AppLog.e("Stockfish", e)
                kill()
                null
            }
            if (id == generation.get()) onResult(lines)
        }
    }

    fun cancel() {
        generation.incrementAndGet()
        send("stop")
    }

    private fun search(fen: String, ms: Int, multiPv: Int): List<EngineLine> {
        val p = process?.takeIf { it.isAlive } ?: start()
        val guard = watchdog.schedule(Runnable { p.destroyForcibly() }, ms + 8000L, TimeUnit.MILLISECONDS)
        try {
            send("setoption name MultiPV value $multiPv")
            sync()
            send("position fen $fen")
            send("go movetime $ms")
            val score = Regex("""score (cp|mate) (-?\d+)""")
            val index = Regex("""multipv (\d+)""")
            val pv = Regex("""\spv ([a-h][1-8][a-h][1-8][qrbn]?)""")
            val found = sortedMapOf<Int, EngineLine>()
            while (true) {
                val line = readLine()
                if (line.startsWith("bestmove")) break
                val move = pv.find(line)?.groupValues?.get(1) ?: continue
                val s = score.find(line)?.groupValues
                val v = s?.get(2)?.toIntOrNull()
                val i = index.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                found[i] = EngineLine(move, v.takeIf { s?.get(1) == "cp" }, v.takeIf { s?.get(1) == "mate" })
            }
            return found.values.toList()
        } finally {
            guard.cancel(false)
        }
    }

    private fun start(): Process {
        val p = ProcessBuilder(path).redirectErrorStream(true).start()
        process = p
        reader = p.inputStream.bufferedReader()
        send("uci")
        while (readLine() != "uciok") Unit
        send("setoption name Threads value 2")
        send("setoption name Hash value 64")
        sync()
        return p
    }

    private fun sync() {
        send("isready")
        while (readLine() != "readyok") Unit
    }

    private fun readLine(): String = reader?.readLine() ?: throw IllegalStateException("Motor kapandı")

    private fun send(command: String) {
        val p = process ?: return
        synchronized(writeLock) {
            try {
                p.outputStream.write((command + "\n").toByteArray())
                p.outputStream.flush()
            } catch (_: Exception) {
            }
        }
    }

    private fun kill() {
        process?.destroyForcibly()
        process = null
        reader = null
    }

    override fun close() {
        cancel()
        io.execute { send("quit"); kill() }
        io.shutdown()
        watchdog.shutdown()
    }
}
