package com.gob.chess.engine

import android.util.Log
import com.gob.chess.EngRes
import com.gob.chess.Engine
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Advanced Stockfish manager:
 * - MultiPV
 * - Configurable think time
 * - Background ponder while opponent thinks
 * - Automatic restart on crash
 * - Thread-safe
 */
class EngineManager(private val nativeLibPath: String) : AutoCloseable {

    companion object {
        private const val TAG = "GobChess.Engine"
    }

    private val lock = ReentrantLock()
    private var engine: Engine? = null
    private val closed = AtomicBoolean(false)

    private val ponderExecutor = Executors.newSingleThreadExecutor()
    private val ponderFuture = AtomicReference<Future<*>?>(null)
    private val ponderFen = AtomicReference<String?>(null)
    private val ponderResult = AtomicReference<List<EngRes>?>(null)

    @Volatile var thinkTimeMs: Int = 900
        set(value) { field = value.coerceIn(250, 6000) }

    @Volatile var multiPv: Int = 2
        set(value) {
            field = value.coerceIn(1, 4)
            lock.withLock {
                try { engine?.setMultiPV(field) } catch (_: Exception) {}
            }
        }

    @Volatile var ponderEnabled: Boolean = true

    private fun ensureEngine(): Engine {
        lock.withLock {
            if (closed.get()) throw IllegalStateException("EngineManager closed")
            if (engine == null) {
                Log.i(TAG, "Starting Stockfish…")
                val e = Engine(nativeLibPath)
                e.setMultiPV(multiPv)
                engine = e
            }
            return engine!!
        }
    }

    /**
     * Main analysis (blocks the calling worker thread).
     * Cancels any ongoing ponder first.
     */
    fun analyze(fen: String, timeMs: Int = thinkTimeMs): List<EngRes> {
        if (closed.get()) return emptyList()
        stopPonder()
        return try {
            val eng = ensureEngine()
            eng.setMultiPV(multiPv)
            eng.analyze(fen, timeMs)
        } catch (e: Exception) {
            Log.e(TAG, "Analyze failed, restarting", e)
            restart()
            try {
                ensureEngine().analyze(fen, timeMs)
            } catch (e2: Exception) {
                Log.e(TAG, "Analyze failed after restart", e2)
                emptyList()
            }
        }
    }

    /**
     * Start background ponder on the current position (opponent to move).
     * When the opponent finally moves we can use the result if still relevant.
     */
    fun startPonder(fen: String) {
        if (!ponderEnabled || closed.get()) return
        stopPonder()
        ponderFen.set(fen)
        ponderResult.set(null)

        val future = ponderExecutor.submit {
            try {
                val eng = ensureEngine()
                // Longer think while we wait
                val res = eng.analyze(fen, (thinkTimeMs * 2.5).toInt().coerceAtMost(4000))
                if (ponderFen.get() == fen) {
                    ponderResult.set(res)
                    Log.i(TAG, "Ponder finished for $fen → ${res.firstOrNull()?.move}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Ponder error", e)
            }
        }
        ponderFuture.set(future)
    }

    fun stopPonder() {
        ponderFuture.getAndSet(null)?.cancel(true)
        lock.withLock {
            try { engine?.stop() } catch (_: Exception) {}
        }
        ponderFen.set(null)
    }

    /**
     * If we were pondering the exact same FEN, return the cached result.
     */
    fun takePonderResult(fen: String): List<EngRes>? {
        if (ponderFen.get() != fen) return null
        val res = ponderResult.getAndSet(null)
        ponderFen.set(null)
        return res
    }

    fun restart() {
        stopPonder()
        lock.withLock {
            try { engine?.close() } catch (_: Exception) {}
            engine = null
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            stopPonder()
            ponderExecutor.shutdownNow()
            lock.withLock {
                try { engine?.close() } catch (_: Exception) {}
                engine = null
            }
        }
    }
}
