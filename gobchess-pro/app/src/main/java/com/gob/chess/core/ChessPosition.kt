package com.gob.chess.core

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Side

/**
 * Immutable snapshot of a recognized chess position with metadata.
 */
data class ChessPosition(
    val fen: String,
    val placement: String,
    val sideToMove: Side,
    val meanConfidence: Float,
    val minConfidence: Float,
    val directionDegrees: Float,
    val blackAtBottom: Boolean = false,
    val squareConfidences: FloatArray? = null,
    val timestamp: Long = System.currentTimeMillis()
) {
    val isHighConfidence: Boolean
        get() = meanConfidence >= 0.72f && minConfidence >= 0.45f

    val isAcceptable: Boolean
        get() = meanConfidence >= 0.55f && minConfidence >= 0.28f

    fun toBoard(): Board = Board().also { it.loadFromFen(fen) }

    companion object {
        const val START_PLACEMENT = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR"
        const val START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

        fun fromPlacement(
            placement: String,
            sideToMove: Side,
            meanConf: Float,
            minConf: Float,
            direction: Float,
            blackAtBottom: Boolean = false,
            squareConfidences: FloatArray? = null
        ): ChessPosition {
            val turn = if (sideToMove == Side.WHITE) "w" else "b"
            val fen = "$placement $turn - - 0 1"
            return ChessPosition(
                fen, placement, sideToMove, meanConf, minConf, direction,
                blackAtBottom, squareConfidences
            )
        }
    }
}
