package com.gob.chess.core

/**
 * Explicit finite-state machine for the assistant.
 * Prevents the previous "flag soup" problems.
 */
enum class GamePhase {
    IDLE,               // Service running but not yet calibrated
    CALIBRATING,        // User is selecting board corners
    WAITING_STABLE,     // Board area known, waiting for a stable recognition
    TRACKING,           // Continuously tracking position
    ANALYZING,          // Stockfish is thinking
    SUGGESTING,         // Best move ready, arrow shown
    RECOVERING,         // Temporary loss of track, trying to recover
    ERROR               // Hard error (engine crash etc.)
}

data class GameState(
    val phase: GamePhase = GamePhase.IDLE,
    val message: String = "",
    val detail: String = "",
    val evaluationFraction: Float = 0.5f,   // 0..1 for the green bar
    val lastFen: String? = null,
    val suggestedMove: String? = null,      // UCI
    val evaluationText: String = "",
    val orientationText: String = "",
    val confidenceText: String = "",
    val isMyTurn: Boolean = false,
    val playerIsWhite: Boolean = true
) {
    fun withPhase(p: GamePhase, msg: String = message, det: String = detail) =
        copy(phase = p, message = msg, detail = det)

    fun withSuggestion(
        move: String,
        evalText: String,
        frac: Float,
        myTurn: Boolean,
        orient: String,
        conf: String
    ) = copy(
        phase = GamePhase.SUGGESTING,
        suggestedMove = move,
        evaluationText = evalText,
        evaluationFraction = frac,
        isMyTurn = myTurn,
        orientationText = orient,
        confidenceText = conf,
        message = if (myTurn) "Sıra sende" else "Rakip düşünüyor",
        detail = evalText
    )
}
