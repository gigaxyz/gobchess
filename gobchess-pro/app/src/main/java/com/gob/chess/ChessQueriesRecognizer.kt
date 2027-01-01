package com.gob.chess

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot

/**
 * ONNX ViT chessboard recognizer with proper orientation handling.
 *
 * The model outputs 64 square logits in *image* order (top-left of the
 * cropped board image = index 0). The direction head tells us how the
 * physical board is rotated relative to the camera/screen.
 *
 * We always convert to standard FEN placement (rank 8 at top of the
 * string, file a on the left) so the rest of the pipeline never has to
 * care about screen orientation.
 */
data class ChessRecognition(
    val placement: String,           // standard FEN placement (orientation-corrected)
    val meanConfidence: Float,
    val minConfidence: Float,
    val squareConfidences: FloatArray, // 64 values in standard board order (a8..h1)
    val directionCos: Float,
    val directionSin: Float,
    val directionDegrees: Float,
    val blackAtBottom: Boolean
)

class ChessQueriesRecognizer(private val context: Context) : AutoCloseable {

    companion object {
        private const val MODEL_PATH =
            "models/cq-vit-s-644-v5-seed1-onnx-int8-r1.onnx"
        private const val INPUT_SIZE = 644
        private const val SQUARE_COUNT = 64
        private const val PIECES = ".PNBRQKpnbrqk"

        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }

    private val env = OrtEnvironment.getEnvironment()

    private val sessionLazy = lazy {
        val modelBytes = context.assets.open(MODEL_PATH).use { it.readBytes() }
        env.createSession(modelBytes)
    }

    private val session: OrtSession get() = sessionLazy.value

    fun recognize(boardBitmap: Bitmap): ChessRecognition {
        require(!boardBitmap.isRecycled) { "Görüntü geçersiz." }

        val input = preprocess(boardBitmap)
        val shape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())

        val inputBuffer = ByteBuffer.allocateDirect(input.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        inputBuffer.put(input)
        inputBuffer.rewind()

        OnnxTensor.createTensor(env, inputBuffer, shape).use { tensor ->
            session.run(mapOf("image" to tensor)).use { results ->

                @Suppress("UNCHECKED_CAST")
                val logits = results.get("logits").get().value as Array<Array<FloatArray>>
                @Suppress("UNCHECKED_CAST")
                val direction = results.get("direction").get().value as Array<FloatArray>

                require(logits.size == 1 && logits[0].size == SQUARE_COUNT) {
                    "Beklenmeyen logits boyutu."
                }
                require(direction.size == 1 && direction[0].size == 2) {
                    "Beklenmeyen direction boyutu."
                }

                // --- per-square argmax + softmax confidence (image order) ---
                val imgSymbols = CharArray(SQUARE_COUNT)
                val imgConf = FloatArray(SQUARE_COUNT)

                for (i in 0 until SQUARE_COUNT) {
                    val row = logits[0][i]
                    require(row.size == PIECES.length) { "Beklenmeyen taş sınıfı sayısı." }
                    require(row.all { it.isFinite() }) { "Model geçersiz logit üretti." }

                    var best = 0
                    var maxLogit = row[0]
                    for (j in 1 until row.size) {
                        if (row[j] > maxLogit) {
                            maxLogit = row[j]
                            best = j
                        }
                    }
                    imgSymbols[i] = PIECES[best]

                    var sum = 0.0
                    for (v in row) sum += exp((v - maxLogit).toDouble())
                    imgConf[i] = (1.0 / sum).toFloat()
                }

                val cos = direction[0][0]
                val sin = direction[0][1]
                require(cos.isFinite() && sin.isFinite()) { "Geçersiz yön vektörü." }
                require(hypot(cos.toDouble(), sin.toDouble()) > 1e-6) { "Yön vektörü sıfır." }

                val degrees = Math.toDegrees(atan2(sin.toDouble(), cos.toDouble())).toFloat()
                val blackAtBottom = kotlin.math.abs(degrees) > 100f

                // --- map image-order → standard board order ---
                // Image index 0 = top-left of the *screenshot crop*.
                // Standard FEN order: a8, b8, … h8, a7, … h1
                //
                // White at bottom (normal): image top ≈ rank 8 → identity
                // Black at bottom (flipped): image top ≈ rank 1 → rotate 180°
                val symbols = CharArray(SQUARE_COUNT)
                val confidences = FloatArray(SQUARE_COUNT)

                if (blackAtBottom) {
                    for (i in 0 until SQUARE_COUNT) {
                        val src = 63 - i
                        symbols[i] = imgSymbols[src]
                        confidences[i] = imgConf[src]
                    }
                } else {
                    for (i in 0 until SQUARE_COUNT) {
                        symbols[i] = imgSymbols[i]
                        confidences[i] = imgConf[i]
                    }
                }

                return ChessRecognition(
                    placement = toFenPlacement(symbols),
                    meanConfidence = confidences.average().toFloat(),
                    minConfidence = confidences.minOrNull() ?: 0f,
                    squareConfidences = confidences,
                    directionCos = cos,
                    directionSin = sin,
                    directionDegrees = degrees,
                    blackAtBottom = blackAtBottom
                )
            }
        }
    }

    private fun preprocess(bitmap: Bitmap): FloatArray {
        val resized = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, true)
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        resized.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        if (resized !== bitmap) resized.recycle()

        val plane = INPUT_SIZE * INPUT_SIZE
        val output = FloatArray(3 * plane)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = Color.red(p) / 255f
            val g = Color.green(p) / 255f
            val b = Color.blue(p) / 255f
            output[i] = (r - MEAN[0]) / STD[0]
            output[plane + i] = (g - MEAN[1]) / STD[1]
            output[2 * plane + i] = (b - MEAN[2]) / STD[2]
        }
        return output
    }

    private fun toFenPlacement(symbols: CharArray): String {
        val sb = StringBuilder()
        for (row in 0 until 8) {
            var empty = 0
            for (col in 0 until 8) {
                val piece = symbols[row * 8 + col]
                if (piece == '.') {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(piece)
                }
            }
            if (empty > 0) sb.append(empty)
            if (row < 7) sb.append('/')
        }
        return sb.toString()
    }

    override fun close() {
        if (sessionLazy.isInitialized()) sessionLazy.value.close()
    }
}
