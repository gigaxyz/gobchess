package com.gob.chess.vision

import android.content.Context
import android.graphics.Bitmap
import com.gob.chess.ChessQueriesRecognizer
import com.gob.chess.core.ChessPosition
import com.github.bhlangonijr.chesslib.Side

/**
 * Full vision pipeline:
 * 1. Geometry checks
 * 2. Change detection (animation / highlight filter)
 * 3. ONNX recognition (orientation-corrected)
 * 4. Temporal consensus (multi-frame majority vote)
 * 5. Structural validation
 */
class VisionPipeline(context: Context) : AutoCloseable {

    private val recognizer = ChessQueriesRecognizer(context)
    private val changeDetector = ChangeDetector()
    private val consensus = TemporalConsensus(windowSize = 5)

    data class PipelineResult(
        val accepted: Boolean,
        val position: ChessPosition? = null,
        val reason: String = "",
        val rawConfidence: Float = 0f,
        val agreement: Float = 0f,
        val framesUsed: Int = 0
    )

    fun reset() {
        changeDetector.reset()
        consensus.reset()
    }

    fun setStabilityLevel(level: Int) {
        changeDetector.stabilityLevel = level
    }

    /**
     * @param knownSideToMove  if non-null, use this instead of assuming player's turn
     *                         (BoardTracker supplies the correct turn after lock-on)
     */
    fun process(
        fullScreenshot: Bitmap,
        left: Int, top: Int, width: Int, height: Int,
        playerIsWhite: Boolean,
        knownSideToMove: Side? = null,
        force: Boolean = false
    ): PipelineResult {

        if (width < 180 || height < 180) {
            return PipelineResult(false, reason = "board_too_small")
        }
        val aspect = width.toFloat() / height
        if (aspect < 0.82f || aspect > 1.22f) {
            return PipelineResult(false, reason = "board_not_square")
        }

        val sig = changeDetector.compute(fullScreenshot, left, top, width, height)
        if (!force && !changeDetector.shouldProcess(sig)) {
            return PipelineResult(false, reason = "not_stable_or_unchanged")
        }
        if (force) changeDetector.forceAccept(sig)

        val crop = Bitmap.createBitmap(fullScreenshot, left, top, width, height)
        val recognition = try {
            recognizer.recognize(crop)
        } catch (e: Exception) {
            return PipelineResult(false, reason = "model_error: ${e.message}")
        } finally {
            crop.recycle()
        }

        // Always push into temporal buffer; only emit when we have enough agreement
        val voted = consensus.push(recognition)

        // Need at least 2 frames for consensus (or 1 if force / first lock)
        if (!force && voted.framesUsed < 2) {
            return PipelineResult(
                false,
                reason = "warming_up",
                rawConfidence = voted.meanConfidence,
                agreement = voted.agreement,
                framesUsed = voted.framesUsed
            )
        }

        if (!isValidPlacement(voted.placement)) {
            return PipelineResult(
                false,
                reason = "invalid_fen_structure",
                rawConfidence = voted.meanConfidence,
                agreement = voted.agreement,
                framesUsed = voted.framesUsed
            )
        }

        // Confidence gate – slightly stricter when we have few frames
        val minMean = if (voted.framesUsed >= 3) 0.50f else 0.58f
        val minMin = if (voted.framesUsed >= 3) 0.25f else 0.32f
        if (voted.meanConfidence < minMean || voted.minConfidence < minMin) {
            return PipelineResult(
                false,
                reason = "low_confidence",
                rawConfidence = voted.meanConfidence,
                agreement = voted.agreement,
                framesUsed = voted.framesUsed
            )
        }

        val side = knownSideToMove
            ?: if (playerIsWhite) Side.WHITE else Side.BLACK

        val pos = ChessPosition.fromPlacement(
            placement = voted.placement,
            sideToMove = side,
            meanConf = voted.meanConfidence,
            minConf = voted.minConfidence,
            direction = voted.directionDegrees,
            blackAtBottom = voted.blackAtBottom,
            squareConfidences = voted.squareConfidences
        )

        return PipelineResult(
            accepted = true,
            position = pos,
            reason = "ok",
            rawConfidence = voted.meanConfidence,
            agreement = voted.agreement,
            framesUsed = voted.framesUsed
        )
    }

    private fun isValidPlacement(p: String): Boolean {
        val rows = p.split('/')
        if (rows.size != 8) return false
        if (p.count { it == 'K' } != 1 || p.count { it == 'k' } != 1) return false
        for (row in rows) {
            var count = 0
            for (ch in row) {
                when {
                    ch in '1'..'8' -> count += ch - '0'
                    ch in "PNBRQKpnbrqk" -> count++
                    else -> return false
                }
            }
            if (count != 8) return false
        }
        return true
    }

    override fun close() {
        recognizer.close()
    }
}
