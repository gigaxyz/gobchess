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

data class ChessRecognition(
    val placement: String,
    val meanConfidence: Float,
    val minConfidence: Float,
    val squareConfidences: FloatArray,
    val directionCos: Float,
    val directionSin: Float,
    val directionDegrees: Float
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
        val modelBytes = context.assets.open(MODEL_PATH).use {
            it.readBytes()
        }
        env.createSession(modelBytes)
    }

    private val session: OrtSession
        get() = sessionLazy.value

    fun recognize(boardBitmap: Bitmap): ChessRecognition {
        require(!boardBitmap.isRecycled) {
            "Görüntü geçersiz."
        }

        val input = preprocess(boardBitmap)
        val shape = longArrayOf(
            1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong()
        )

        val inputBuffer = ByteBuffer.allocateDirect(input.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        inputBuffer.put(input)
        inputBuffer.rewind()

        OnnxTensor.createTensor(
            env,
            inputBuffer,
            shape
        ).use { tensor ->

            session.run(mapOf("image" to tensor)).use { results ->

                val logitsValue = results.get("logits").get()
                val directionValue = results.get("direction").get()

                @Suppress("UNCHECKED_CAST")
                val logits = logitsValue.value as Array<Array<FloatArray>>

                @Suppress("UNCHECKED_CAST")
                val direction = directionValue.value as Array<FloatArray>

                require(logits.size == 1 && logits[0].size == SQUARE_COUNT) {
                    "Beklenmeyen logits boyutu."
                }

                require(direction.size == 1 && direction[0].size == 2) {
                    "Beklenmeyen direction boyutu."
                }

                val symbols = CharArray(SQUARE_COUNT)
                val confidences = FloatArray(SQUARE_COUNT)

                for (i in 0 until SQUARE_COUNT) {
                    val row = logits[0][i]

                    require(row.size == PIECES.length) {
                        "Beklenmeyen taş sınıfı sayısı."
                    }

                    require(row.all { it.isFinite() }) {
                        "Model geçersiz logit değeri üretti."
                    }

                    var bestIndex = 0
                    var maxLogit = row[0]

                    for (j in 1 until row.size) {
                        if (row[j] > maxLogit) {
                            maxLogit = row[j]
                            bestIndex = j
                        }
                    }

                    symbols[i] = PIECES[bestIndex]

                    var sum = 0.0
                    for (value in row) {
                        sum += exp((value - maxLogit).toDouble())
                    }

                    confidences[i] = (1.0 / sum).toFloat()
                }

                val cos = direction[0][0]
                val sin = direction[0][1]
                require(cos.isFinite() && sin.isFinite()) {
                    "Model geçersiz yön vektörü üretti."
                }
                require(kotlin.math.hypot(cos.toDouble(), sin.toDouble()) > 1e-6) {
                    "Model yön vektörü belirleyemedi."
                }

                val degrees = Math.toDegrees(
                    atan2(sin.toDouble(), cos.toDouble())
                ).toFloat()

                return ChessRecognition(
                    placement = toFenPlacement(symbols),
                    meanConfidence = confidences.average().toFloat(),
                    minConfidence = confidences.minOrNull() ?: 0f,
                    squareConfidences = confidences,
                    directionCos = cos,
                    directionSin = sin,
                    directionDegrees = degrees
                )
            }
        }
    }

    private fun preprocess(bitmap: Bitmap): FloatArray {
        val resized = Bitmap.createScaledBitmap(
            bitmap, INPUT_SIZE, INPUT_SIZE, true
        )

        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)

        resized.getPixels(
            pixels, 0, INPUT_SIZE,
            0, 0, INPUT_SIZE, INPUT_SIZE
        )

        if (resized !== bitmap) resized.recycle()

        val plane = INPUT_SIZE * INPUT_SIZE
        val output = FloatArray(3 * plane)

        for (i in pixels.indices) {
            val pixel = pixels[i]

            val red = Color.red(pixel) / 255f
            val green = Color.green(pixel) / 255f
            val blue = Color.blue(pixel) / 255f

            output[i] = (red - MEAN[0]) / STD[0]
            output[plane + i] = (green - MEAN[1]) / STD[1]
            output[2 * plane + i] = (blue - MEAN[2]) / STD[2]
        }

        return output
    }

    private fun toFenPlacement(symbols: CharArray): String {
        val result = StringBuilder()

        for (row in 0 until 8) {
            var empty = 0

            for (col in 0 until 8) {
                val piece = symbols[row * 8 + col]

                if (piece == '.') {
                    empty++
                } else {
                    if (empty > 0) {
                        result.append(empty)
                        empty = 0
                    }
                    result.append(piece)
                }
            }

            if (empty > 0) result.append(empty)
            if (row < 7) result.append('/')
        }

        return result.toString()
    }

    override fun close() {
        if (sessionLazy.isInitialized()) {
            sessionLazy.value.close()
        }
    }
}
