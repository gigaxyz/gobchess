package com.gob.chess.core

import com.github.bhlangonijr.chesslib.Board
import com.github.bhlangonijr.chesslib.Side
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * Production-grade board tracker.
 *
 * Pipeline when a new observation arrives:
 * 1. Exact placement match → keep current board (preserves castling/EP)
 * 2. PositionRefiner constrained search (1–3 legal plies, confidence-weighted)
 * 3. Soft recovery from high-confidence observation
 * 4. Hard reset only after prolonged failure
 *
 * Castling rights, en-passant and clocks are preserved because we always
 * advance the previous Board via doMove() instead of reloading bare placement.
 */
class BoardTracker {

    data class TrackResult(
        val success: Boolean,
        val board: Board? = null,
        val reason: String = "",
        val pliesMatched: Int = 0,
        val recovered: Boolean = false,
        val matchScore: Float = 0f
    )

    private var current: Board? = null
    private var initialized = false
    private var lastAcceptedPlacement: String? = null
    private var consecutiveFails = 0
    private val history = ConcurrentLinkedDeque<String>()
    private val maxHistory = 16

    val board: Board? get() = current
    val isTracking: Boolean get() = current != null && initialized
    val failCount: Int get() = consecutiveFails

    fun reset() {
        current = null
        initialized = false
        lastAcceptedPlacement = null
        consecutiveFails = 0
        history.clear()
    }

    fun update(pos: ChessPosition, playerSide: Side): TrackResult {
        val placement = pos.placement
        val conf = pos.squareConfidences

        if (placement == lastAcceptedPlacement && current != null) {
            consecutiveFails = 0
            return TrackResult(true, current, "unchanged", 0, matchScore = 1f)
        }

        if (!initialized || current == null) {
            return initialize(pos, playerSide)
        }

        val b = current!!
        val currentPlacement = fenPlacement(b)

        if (placement == currentPlacement) {
            consecutiveFails = 0
            lastAcceptedPlacement = placement
            pushHistory(placement)
            return TrackResult(true, b, "same", 0, matchScore = 1f)
        }

        // Constrained legal-path search (preserves castling / EP / clocks)
        val refined = PositionRefiner.refine(
            previous = b,
            observedPlacement = placement,
            squareConf = conf,
            maxPlies = 3
        )

        if (refined != null && refined.matchScore >= 0.85f) {
            consecutiveFails = 0
            current = refined.board
            lastAcceptedPlacement = fenPlacement(refined.board)
            pushHistory(lastAcceptedPlacement!!)
            return TrackResult(
                true, refined.board, "refined",
                refined.plies, matchScore = refined.matchScore
            )
        }

        consecutiveFails++

        // Soft recovery: high-confidence observation after several fails
        if (consecutiveFails >= 4 && pos.isHighConfidence) {
            val recovery = tryRecover(pos, playerSide)
            if (recovery.success) return recovery
        }

        if (consecutiveFails >= 12) {
            reset()
            return TrackResult(false, null, "lost_tracking_reset")
        }

        return TrackResult(false, current, "no_legal_path", matchScore = refined?.matchScore ?: 0f)
    }

    private fun initialize(pos: ChessPosition, playerSide: Side): TrackResult {
        return try {
            val board = if (pos.placement == ChessPosition.START_PLACEMENT) {
                Board()
            } else {
                Board().also { it.loadFromFen(pos.fen) }
            }
            if (!hasBothKings(board)) {
                return TrackResult(false, null, "missing_kings")
            }
            // Reject obviously illegal material (e.g. 3 kings already checked)
            current = board
            initialized = true
            lastAcceptedPlacement = pos.placement
            consecutiveFails = 0
            pushHistory(pos.placement)
            TrackResult(true, board, "initialized", 0, matchScore = 1f)
        } catch (e: Exception) {
            TrackResult(false, null, "init_failed: ${e.message}")
        }
    }

    private fun tryRecover(pos: ChessPosition, playerSide: Side): TrackResult {
        return try {
            val board = Board().also { it.loadFromFen(pos.fen) }
            if (!hasBothKings(board)) {
                return TrackResult(false, null, "recover_missing_kings")
            }
            current = board
            initialized = true
            lastAcceptedPlacement = pos.placement
            consecutiveFails = 0
            pushHistory(pos.placement)
            TrackResult(true, board, "recovered", 0, recovered = true, matchScore = pos.meanConfidence)
        } catch (e: Exception) {
            TrackResult(false, null, "recover_failed")
        }
    }

    private fun fenPlacement(b: Board): String = b.fen.substringBefore(' ')

    private fun hasBothKings(b: Board): Boolean {
        val p = fenPlacement(b)
        return p.count { it == 'K' } == 1 && p.count { it == 'k' } == 1
    }

    private fun pushHistory(placement: String) {
        history.addLast(placement)
        while (history.size > maxHistory) history.removeFirst()
    }

    fun recentHistory(): List<String> = history.toList()
}
