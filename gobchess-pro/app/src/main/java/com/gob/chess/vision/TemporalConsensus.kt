package com.gob.chess.vision

import com.gob.chess.ChessRecognition
import java.util.ArrayDeque

/**
 * Temporal consensus over the last N recognitions.
 *
 * Single-frame ONNX output is noisy (highlights, partial animations,
 * compression artifacts). We keep a short ring buffer and produce a
 * confidence-weighted majority vote per square.
 *
 * This alone eliminates a large class of "random wrong piece" errors.
 */
class TemporalConsensus(private val windowSize: Int = 5) {

    data class ConsensusResult(
        val placement: String,
        val meanConfidence: Float,
        val minConfidence: Float,
        val squareConfidences: FloatArray,
        val agreement: Float,          // 0..1 how many frames agreed on average
        val framesUsed: Int,
        val blackAtBottom: Boolean,
        val directionDegrees: Float
    )

    private val buffer = ArrayDeque<ChessRecognition>(windowSize)

    fun reset() {
        buffer.clear()
    }

    fun push(r: ChessRecognition): ConsensusResult {
        buffer.addLast(r)
        while (buffer.size > windowSize) buffer.removeFirst()
        return vote()
    }

    val size: Int get() = buffer.size

    private fun vote(): ConsensusResult {
        val frames = buffer.toList()
        val n = frames.size
        require(n > 0)

        // Majority orientation
        val blackVotes = frames.count { it.blackAtBottom }
        val blackAtBottom = blackVotes * 2 >= n
        val avgDir = frames.map { it.directionDegrees }.average().toFloat()

        val symbols = CharArray(64)
        val confOut = FloatArray(64)
        var agreementSum = 0f

        for (sq in 0 until 64) {
            // weight = confidence of that square in that frame
            val scores = HashMap<Char, Float>()
            var totalW = 0f
            for (f in frames) {
                // Expand placement to 64 chars
                val ch = charAtPlacement(f.placement, sq)
                val w = f.squareConfidences.getOrElse(sq) { 0.5f }.coerceIn(0.05f, 1f)
                scores[ch] = (scores[ch] ?: 0f) + w
                totalW += w
            }

            var bestChar = '.'
            var bestScore = -1f
            for ((ch, sc) in scores) {
                if (sc > bestScore) {
                    bestScore = sc
                    bestChar = ch
                }
            }
            symbols[sq] = bestChar
            confOut[sq] = if (totalW > 0f) bestScore / totalW else 0f
            agreementSum += confOut[sq]
        }

        val placement = toFen(symbols)
        val mean = confOut.average().toFloat()
        val min = confOut.minOrNull() ?: 0f

        return ConsensusResult(
            placement = placement,
            meanConfidence = mean,
            minConfidence = min,
            squareConfidences = confOut,
            agreement = agreementSum / 64f,
            framesUsed = n,
            blackAtBottom = blackAtBottom,
            directionDegrees = avgDir
        )
    }

    private fun charAtPlacement(placement: String, index: Int): Char {
        // placement is FEN row string with numbers; expand to 64
        val rows = placement.split('/')
        if (rows.size != 8) return '.'
        val row = index / 8
        val col = index % 8
        var c = 0
        for (ch in rows[row]) {
            when {
                ch in '1'..'8' -> {
                    val empty = ch - '0'
                    if (col in c until c + empty) return '.'
                    c += empty
                }
                else -> {
                    if (c == col) return ch
                    c++
                }
            }
        }
        return '.'
    }

    private fun toFen(symbols: CharArray): String {
        val sb = StringBuilder()
        for (row in 0 until 8) {
            var empty = 0
            for (col in 0 until 8) {
                val p = symbols[row * 8 + col]
                if (p == '.') empty++
                else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(p)
                }
            }
            if (empty > 0) sb.append(empty)
            if (row < 7) sb.append('/')
        }
        return sb.toString()
    }
}
