# gobchess v2.3-pro

Advanced on-device chess assistant (Accessibility Service + ONNX ViT + Stockfish).

## Core technology stack

1. **Orientation-corrected recognition** – model image-order → standard FEN (180° when Black at bottom)
2. **Temporal consensus** – confidence-weighted majority vote over last 5 frames
3. **Constrained decoding (PositionRefiner)** – projects noisy vision onto nearest legal successor; preserves castling, en-passant, clocks
4. **Multi-metric change detection** – luminance + histogram + edge energy, 3 sensitivity levels
5. **Automatic board finder** – variance map + border refinement (no OpenCV)
6. **MultiPV + Ponder** – multiple arrows, background analysis on opponent time
7. **Explicit state machine** – IDLE → CALIBRATING → WAITING_STABLE → TRACKING → ANALYZING → SUGGESTING → RECOVERING

## Termux build

```bash
tar -xzf gobchess-source.tar.gz
cd gobchess-pro
# copy your ONNX model into app/src/main/assets/models/
# optional: libstockfish.so into app/src/main/jniLibs/arm64-v8a/
./gradlew assembleDebug
```

GitHub Actions workflow downloads Stockfish automatically.

## Files of interest

- `vision/TemporalConsensus.kt` – multi-frame vote
- `core/PositionRefiner.kt` – constrained legal projection
- `core/BoardTracker.kt` – full FEN continuity
- `ChessQueriesRecognizer.kt` – orientation fix
- `engine/EngineManager.kt` – MultiPV + ponder lifecycle
