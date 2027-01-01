package com.gob.chess.util

import android.graphics.PointF
import com.gob.chess.vision.BoardRect
import kotlin.math.abs

object BoardGeometry {
    fun squareToScreen(
        square: String,
        boardLeft: Float,
        boardTop: Float,
        boardWidth: Float,
        boardHeight: Float,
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

    fun squareToScreen(
        square: String,
        rect: BoardRect,
        blackAtBottom: Boolean
    ): PointF = squareToScreen(square, rect.fx, rect.fy, rect.fWidth, rect.fHeight, blackAtBottom)

    fun directionToBlackAtBottom(directionDegrees: Float): Boolean? {
        val a = abs(directionDegrees)
        return when {
            a >= 115f -> true
            a <= 65f -> false
            else -> null
        }
    }

    fun isBlackAtBottom(directionDegrees: Float): Boolean = abs(directionDegrees) >= 115f
}
