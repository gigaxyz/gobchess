package com.gob.chess.util

import android.graphics.PointF

object BoardGeometry {
    fun squareToScreen(
        square: String,
        boardLeft: Float, boardTop: Float,
        boardWidth: Float, boardHeight: Float,
        blackAtBottom: Boolean
    ): PointF {
        require(square.length >= 2)
        val file = square[0] - 'a'
        val rank = square[1] - '1'
        val col = if (blackAtBottom) 7 - file else file
        val row = if (blackAtBottom) rank else 7 - rank
        val sqW = boardWidth / 8f
        val sqH = boardHeight / 8f
        return PointF(boardLeft + (col + 0.5f) * sqW, boardTop + (row + 0.5f) * sqH)
    }

    fun isBlackAtBottom(directionDegrees: Float): Boolean {
        return kotlin.math.abs(directionDegrees) > 100f
    }
}
