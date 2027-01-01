package com.gob.chess.engine

import com.gob.chess.util.AppLog
import java.io.BufferedReader
import java.util.SortedMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class EngineLine(
    val move: String,
    val cp: Int?,
    val mate: Int?,
    val reply: String? = null
)

class Stockfish(private val path: String) : AutoCloseable {

    private companion object {
        val BEST_RX = Regex("""^bestmove\s+([a-h][1-8][a-h][1-8][qrbn]?)""")
        val DEPTH_RX = Regex("""\bdepth (\d+)""")
        val SCORE_RX = Regex("""\bscore (cp|mate) (-?\d+)""")
        val INDEX_RX = Regex("""\bmultipv (\d+)""")
        val PV_RX = Regex("""\spv ([a-h][1-8][a-h][1-8][qrbn]?)(?:\s+([a-h][1-8][a-h][1-8][qrbn]?))?""")
    }

    private val io = Executors.newSingleThreadExecutor()
    private val stopIo = Executors.newSingleThreadExecutor()
    private val watchdog = Executors.newSingleThreadScheduledExecutor()
    private val generation = AtomicInteger(0)
    private val activeId = AtomicInteger(-1)
    private val writeLock = Any()
    @Volatile private var process: Process? = null
    private var reader: BufferedReader? = null
    private var lastMultiPv = -1

    fun warmup() {
        io.execute {
            try {
                if (process?.isAlive != true) start()
            } catch (e: Exception) {
                AppLog.w("Stockfish ön ısıtma atlandı: ${e.message}")
            }
        }
    }

    fun analyze(
        posCmd: String,
        ms: Int,
        multiPv: Int,
        allowEarlyStop: Boolean = true,
        onProgress: ((List<EngineLine>, Int, Long) -> Unit)? = null,
        onResult: (List<EngineLine>?, Int, Long) -> Unit
    ) {
        val id = generation.incrementAndGet()
        stopIo.execute {
            synchronized(writeLock) {
                if (activeId.get() < id) sendUnlocked("stop")
            }
        }
        io.execute {
            if (id != generation.get()) return@execute
            val t0 = System.nanoTime() / 1_000_000L
            var finalDepth = 0
            val lines = try {
                search(id, posCmd, ms, multiPv, allowEarlyStop, onProgress) { d -> finalDepth = d }
            } catch (e: Exception) {
                AppLog.e("Stockfish", e)
                kill()
                null
            }
            val elapsed = (System.nanoTime() / 1_000_000L) - t0
            if (id == generation.get()) onResult(lines, finalDepth, elapsed)
        }
    }

    fun analyzeThreat(flippedFen: String, ms: Int, onResult: (String?) -> Unit) {
        val id = generation.incrementAndGet()
        stopIo.execute {
            synchronized(writeLock) {
                if (activeId.get() < id) sendUnlocked("stop")
            }
        }
        io.execute {
            if (id != generation.get()) return@execute
            val move = try {
                search(
                    id, "position fen $flippedFen", ms, 1,
                    allowEarlyStop = false, onProgress = null,
                    keepIfSmallMultiPv = true
                ) {}.firstOrNull()?.move
            } catch (e: Exception) {
                AppLog.w("Tehdit analizi atlandı: ${e.message}")
                null
            }
            if (id == generation.get()) onResult(move)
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
            ordered.add(bestDepths[bestMove]?.second ?: EngineLine(bestMove, null, null, null))
        }
        for (l in found.values) if (ordered.none { it.move == l.move }) ordered.add(l)
        return ordered
    }

    private fun search(
        id: Int,
        posCmd: String,
        ms: Int,
        multiPv: Int,
        allowEarlyStop: Boolean,
        onProgress: ((List<EngineLine>, Int, Long) -> Unit)?,
        keepIfSmallMultiPv: Boolean = false,
        setDepth: (Int) -> Unit
    ): List<EngineLine> {
        val p = process?.takeIf { it.isAlive } ?: start()
        if (id != generation.get()) return emptyList()
        val guard = watchdog.schedule(Runnable { p.destroyForcibly() }, ms + 8000L, TimeUnit.MILLISECONDS)
        try {
            val targetMultiPv = if (keepIfSmallMultiPv && lastMultiPv in 1..2) lastMultiPv else multiPv
            if (targetMultiPv != lastMultiPv) {
                send("setoption name MultiPV value $targetMultiPv")
                sync()
                lastMultiPv = targetMultiPv
            }
            if (id != generation.get()) return emptyList()
            val searchStartMs = System.nanoTime() / 1_000_000L
            send(posCmd)
            synchronized(writeLock) {
                if (id != generation.get()) return emptyList()
                activeId.set(id)
                sendUnlocked("go movetime $ms")
            }

            val found = sortedMapOf<Int, EngineLine>()
            val slotDepths = HashMap<Int, Int>()
            val bestDepths = HashMap<String, Pair<Int, EngineLine>>()
            var bestMove: String? = null
            var maxDepth = 0

            var emittedMove: String? = null
            var emittedDepth = 0
            var lastEmitMs = 0L
            var candidateMove: String? = null
            var candidateSinceMs = 0L
            var earlyStopped = false

            while (true) {
                val line = readLine()
                if (line.startsWith("bestmove")) {
                    bestMove = BEST_RX.find(line)?.groupValues?.get(1)
                    break
                }
                if (line.startsWith("info string")) continue
                // Aspiration fail-low / fail-high sınır satırlarını atla (eval sıçramasını ve yanlış erken durdurmayı önler)
                if (line.contains(" lowerbound") || line.contains(" upperbound")) continue

                val pvMatch = PV_RX.find(line) ?: continue
                val move = pvMatch.groupValues[1]
                val reply = pvMatch.groupValues.getOrNull(2)?.takeIf { it.isNotEmpty() }
                val d = DEPTH_RX.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val s = SCORE_RX.find(line)?.groupValues
                val v = s?.get(2)?.toIntOrNull()
                val i = INDEX_RX.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val entry = EngineLine(
                    move,
                    v.takeIf { s?.get(1) == "cp" },
                    v.takeIf { s?.get(1) == "mate" },
                    reply
                )

                if (d >= (slotDepths[i] ?: -1)) {
                    slotDepths[i] = d
                    found[i] = entry
                    if (i == 1 && d > maxDepth) maxDepth = d
                }
                val prev = bestDepths[move]
                if (prev == null || d >= prev.first) bestDepths[move] = d to entry

                val nowMs = System.nanoTime() / 1_000_000L
                val elapsed = nowMs - searchStartMs
                val primary = found[1]
                val pDepth = slotDepths[1] ?: d

                if (onProgress != null && id == generation.get() && maxDepth >= 6 && primary != null) {
                    if (emittedMove == null) {
                        val readyMulti = targetMultiPv <= 1 || found.size >= minOf(targetMultiPv, 2) || elapsed >= 75L
                        if (readyMulti) {
                            emittedMove = primary.move
                            emittedDepth = pDepth
                            lastEmitMs = nowMs
                            onProgress(buildOrdered(primary.move, found, bestDepths), pDepth, elapsed)
                        }
                    } else if (primary.move == emittedMove) {
                        candidateMove = null
                        if (nowMs - lastEmitMs >= 240L) {
                            emittedDepth = maxOf(emittedDepth, pDepth)
                            lastEmitMs = nowMs
                            onProgress(buildOrdered(emittedMove, found, bestDepths), pDepth, elapsed)
                        }
                    } else {
                        if (candidateMove != primary.move) {
                            candidateMove = primary.move
                            candidateSinceMs = nowMs
                        }
                        val oldEval = bestDepths[emittedMove]?.second
                        val bigGain = (primary.mate != null && (oldEval?.mate == null || primary.mate > oldEval.mate)) ||
                            (primary.cp != null && oldEval?.cp != null && primary.cp - oldEval.cp >= 25)
                        val heldLong = nowMs - candidateSinceMs >= 160L && pDepth >= emittedDepth
                        if ((pDepth >= emittedDepth + 1 && bigGain) || heldLong) {
                            emittedMove = primary.move
                            emittedDepth = pDepth
                            candidateMove = null
                            lastEmitMs = nowMs
                            onProgress(buildOrdered(primary.move, found, bestDepths), pDepth, elapsed)
                        }
                    }
                }

                // Adaptif erken durdurma (yalnızca kesin skorlarla ve her iki hattın yeterli derinliğinde)
                val minEarlyMs = minOf(ms.toLong(), maxOf(240L, (ms * 0.35).toLong()))
                if (allowEarlyStop && !earlyStopped && maxDepth >= 9 && elapsed >= minEarlyMs && primary != null) {
                    val mateQuick = primary.mate != null && primary.mate in 1..6 && pDepth >= 10
                    val p2 = found[2]
                    val d2 = slotDepths[2] ?: 0
                    val clearWin = targetMultiPv >= 2 && p2 != null && d2 >= 9 &&
                        primary.mate == null && p2.mate == null &&
                        primary.cp != null && p2.cp != null &&
                        (primary.cp - p2.cp) >= 220 &&
                        emittedMove == primary.move && pDepth >= 10 && pDepth >= emittedDepth + 1
                    if (mateQuick || clearWin) {
                        earlyStopped = true
                        synchronized(writeLock) {
                            if (activeId.get() == id && id == generation.get()) sendUnlocked("stop")
                        }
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
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val bootGuard = watchdog.schedule(Runnable { p.destroyForcibly() }, 10_000L, TimeUnit.MILLISECONDS)
        try {
            send("uci")
            while (readLine().trim() != "uciok") Unit
            send("setoption name Threads value $threads")
            send("setoption name Hash value 64")
            send("setoption name Move Overhead value 10")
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
