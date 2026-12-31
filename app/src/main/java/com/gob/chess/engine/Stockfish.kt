package com.gob.chess.engine

import com.gob.chess.util.AppLog
import java.io.BufferedReader
import java.util.SortedMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class EngineLine(val move: String, val cp: Int?, val mate: Int?)

class Stockfish(private val path: String) : AutoCloseable {

    private val io = Executors.newSingleThreadExecutor()
    private val stopIo = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private val generation = AtomicInteger(0)
    private val activeId = AtomicInteger(-1)
    private val writeLock = Any()
    @Volatile private var process: Process? = null
    private var reader: BufferedReader? = null
    private var lastMultiPv = -1

    fun analyze(
        fen: String,
        ms: Int,
        multiPv: Int,
        onProgress: ((List<EngineLine>, Int) -> Unit)? = null,
        onResult: (List<EngineLine>?, Int) -> Unit
    ) {
        val id = generation.incrementAndGet()
        stopIo.execute {
            synchronized(writeLock) {
                if (activeId.get() < id) sendUnlocked("stop")
            }
        }
        io.execute {
            if (id != generation.get()) return@execute
            var finalDepth = 0
            val lines = try {
                search(id, fen, ms, multiPv, onProgress) { d -> finalDepth = d }
            } catch (e: Exception) {
                AppLog.e("Stockfish", e)
                kill()
                null
            }
            if (id == generation.get()) onResult(lines, finalDepth)
        }
    }

    fun cancel() {
        val id = generation.incrementAndGet()
        stopIo.execute {
            synchronized(writeLock) {
                if (activeId.get() < id) sendUnlocked("stop")
            }
        }
    }

    private fun buildOrdered(
        bestMove: String?,
        found: SortedMap<Int, EngineLine>,
        bestDepths: Map<String, Pair<Int, EngineLine>>
    ): List<EngineLine> {
        val ordered = ArrayList<EngineLine>(found.size + 1)
        if (bestMove != null) {
            ordered.add(bestDepths[bestMove]?.second ?: EngineLine(bestMove, null, null))
        }
        for (l in found.values) if (ordered.none { it.move == l.move }) ordered.add(l)
        return ordered
    }

    private fun search(
        id: Int,
        fen: String,
        ms: Int,
        multiPv: Int,
        onProgress: ((List<EngineLine>, Int) -> Unit)?,
        setDepth: (Int) -> Unit
    ): List<EngineLine> {
        val p = process?.takeIf { it.isAlive } ?: start()
        if (id != generation.get()) return emptyList()
        val guard = watchdog.schedule(Runnable { p.destroyForcibly() }, ms + 8000L, TimeUnit.MILLISECONDS)
        try {
            if (multiPv != lastMultiPv) {
                send("setoption name MultiPV value $multiPv")
                sync()
                lastMultiPv = multiPv
            }
            if (id != generation.get()) return emptyList()
            send("position fen $fen")
            synchronized(writeLock) {
                if (id != generation.get()) return emptyList()
                activeId.set(id)
                sendUnlocked("go movetime $ms")
            }

            val bestRx = Regex("""^bestmove\s+([a-h][1-8][a-h][1-8][qrbn]?)""")
            val depthRx = Regex("""\bdepth (\d+)""")
            val scoreRx = Regex("""\bscore (cp|mate) (-?\d+)""")
            val indexRx = Regex("""\bmultipv (\d+)""")
            val pvRx = Regex("""\spv ([a-h][1-8][a-h][1-8][qrbn]?)""")
            val found = sortedMapOf<Int, EngineLine>()
            val slotDepths = HashMap<Int, Int>()
            val bestDepths = HashMap<String, Pair<Int, EngineLine>>()
            var bestMove: String? = null
            var lastEmitMs = 0L
            var lastEmittedMove: String? = null
            var maxDepth = 0

            while (true) {
                val line = readLine()
                if (line.startsWith("bestmove")) {
                    bestMove = bestRx.find(line)?.groupValues?.get(1)
                    break
                }
                if (line.startsWith("info string")) continue
                val move = pvRx.find(line)?.groupValues?.get(1) ?: continue
                val d = depthRx.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val s = scoreRx.find(line)?.groupValues
                val v = s?.get(2)?.toIntOrNull()
                val i = indexRx.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val entry = EngineLine(move, v.takeIf { s?.get(1) == "cp" }, v.takeIf { s?.get(1) == "mate" })
                if (d >= (slotDepths[i] ?: -1)) {
                    slotDepths[i] = d
                    found[i] = entry
                    if (i == 1 && d > maxDepth) maxDepth = d
                }
                val prev = bestDepths[move]
                if (prev == null || d >= prev.first) bestDepths[move] = d to entry

                // Canlı ara sonuç: derinlik 7'ye ulaştığı anda ilk oku hemen göster
                if (onProgress != null && id == generation.get() && maxDepth >= 7) {
                    val primary = found[1]?.move
                    val nowMs = System.nanoTime() / 1_000_000L
                    val shouldEmit = primary != null && (
                        lastEmittedMove == null ||
                            (primary != lastEmittedMove && nowMs - lastEmitMs >= 110L) ||
                            nowMs - lastEmitMs >= 260L
                        )
                    if (shouldEmit) {
                        lastEmittedMove = primary
                        lastEmitMs = nowMs
                        onProgress(buildOrdered(primary, found, bestDepths), maxDepth)
                    }
                }
            }
            setDepth(maxDepth)
            return buildOrdered(bestMove, found, bestDepths)
        } finally {
            guard.cancel(false)
        }
    }

    private fun start(): Process {
        val p = ProcessBuilder(path).redirectErrorStream(true).start()
        process = p
        reader = p.inputStream.bufferedReader()
        lastMultiPv = -1
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 3)
        val bootGuard = watchdog.schedule(Runnable { p.destroyForcibly() }, 10_000L, TimeUnit.MILLISECONDS)
        try {
            send("uci")
            while (readLine().trim() != "uciok") Unit
            send("setoption name Threads value $threads")
            send("setoption name Hash value 64")
            sync()
        } finally {
            bootGuard.cancel(false)
        }
        AppLog.i("Stockfish hazır (${threads}T)")
        return p
    }

    private fun sync() {
        send("isready")
        while (readLine().trim() != "readyok") Unit
    }

    private fun readLine(): String = reader?.readLine() ?: throw IllegalStateException("Motor kapandı")

    private fun sendUnlocked(command: String) {
        val p = process ?: return
        try {
            p.outputStream.write((command + "\n").toByteArray())
            p.outputStream.flush()
        } catch (_: Exception) {}
    }

    private fun send(command: String) = synchronized(writeLock) { sendUnlocked(command) }

    private fun kill() {
        process?.destroyForcibly()
        process = null
        reader = null
        lastMultiPv = -1
    }

    override fun close() {
        val id = generation.incrementAndGet()
        stopIo.execute {
            synchronized(writeLock) {
                if (activeId.get() < id) sendUnlocked("stop")
                sendUnlocked("quit")
            }
        }
        io.execute { kill() }
        stopIo.shutdown()
        io.shutdown()
        watchdog.shutdownNow()
    }
}
