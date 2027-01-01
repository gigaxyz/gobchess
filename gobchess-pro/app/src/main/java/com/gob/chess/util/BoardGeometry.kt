package com.gob.chess.util

import android.graphics.PointF

/**
 * Converts chess square names (e.g. "e2") to screen coordinates
 * taking board orientation into account.
 */
object BoardGeometry {

    /**
     * @param blackAtBottom  true when the board is shown with Black's pieces at the bottom
     *                       (i.e. the board is flipped from the standard White-at-bottom view)
     */
    fun squareToScreen(
        square: String,
        boardLeft: Float, boardTop: Float,
        boardWidth: Float, boardHeight: Float,
        blackAtBottom: Boolean
    ): PointF {
        require(square.length >= 2)
        val file = square[0] - 'a'          // 0..7
        val rank = square[1] - '1'          // 0..7

        val col = if (blackAtBottom) 7 - file else file
        val row = if (blackAtBottom) rank else 7 - rank

        val sqW = boardWidth / 8f
        val sqH = boardHeight / 8f

        val cx = boardLeft + (col + 0.5f) * sqW
        val cy = boardTop + (row + 0.5f) * sqH
        return PointF(cx, cy)
    }

    fun isBlackAtBottom(directionDegrees: Float): Boolean {
        // Model returns roughly 0° when White is at bottom, ~180° when Black is at bottom
        return kotlin.math.abs(directionDegrees) > 100f
    }
}
