package com.gob.chess.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp

class PieceRecognizer(private val context: Context) : AutoCloseable {

    class Reading(val probs: Array<FloatArray>, val blackAtBottom: Boolean?)

    private companion object {
        const val MODEL = "models/cq-vit-s-644-v5-seed1-onnx-int8-r1.onnx"
        const val SIZE = 644
        val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }

    private val env = OrtEnvironment.getEnvironment()
    private val session = lazy {
        val bytes = context.assets.open(MODEL).use { it.readBytes() }
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        env.createSession(bytes, options)
    }
    private val buffer = ByteBuffer.allocateDirect(3 * SIZE * SIZE * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val pixels = IntArray(SIZE * SIZE)

    fun recognize(f: Frame, r: BoardRect): Reading {
        val safeSize = minOf(r.size, f.width, f.height).coerceAtLeast(1)
        val x = (r.x - f.originX).coerceIn(0, (f.width - safeSize).coerceAtLeast(0))
        val y = (r.y - f.originY).coerceIn(0, (f.height - safeSize).coerceAtLeast(0))
        val crop = Bitmap.createBitmap(
            f.pixels, y * f.width + x, f.width, safeSize, safeSize, Bitmap.Config.ARGB_8888
        )
        val scaled = Bitmap.createScaledBitmap(crop, SIZE, SIZE, true)
        scaled.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        if (scaled !== crop) scaled.recycle()
        crop.recycle()

        val plane = SIZE * SIZE
        for (i in 0 until plane) {
            val p = pixels[i]
            buffer.put(i, (((p shr 16) and 255) / 255f - MEAN[0]) / STD[0])
            buffer.put(plane + i, (((p shr 8) and 255) / 255f - MEAN[1]) / STD[1])
            buffer.put(2 * plane + i, ((p and 255) / 255f - MEAN[2]) / STD[2])
        }
        buffer.rewind()

        OnnxTensor.createTensor(env, buffer, longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())).use { input ->
            session.value.run(mapOf("image" to input)).use { out ->
                @Suppress("UNCHECKED_CAST")
                val logits = (out.get("logits").get().value as Array<Array<FloatArray>>)[0]
                require(logits.size == 64 && logits[0].size == 13) { "Beklenmeyen model çıktısı" }
                @Suppress("UNCHECKED_CAST")
                val heading = out.get("direction")
                val dir = if (heading.isPresent) (heading.get().value as Array<FloatArray>)[0] else null
                val black = dir?.let { abs(Math.toDegrees(atan2(it[1], it[0]).toDouble())) > 100.0 }
                return Reading(Array(64) { softmax(logits[it]) }, black)
            }
        }
    }

    private fun softmax(v: FloatArray): FloatArray {
        require(v.all { it.isFinite() }) { "Model geçersiz sayı üretti" }
        if (v.all { it >= 0f } && abs(v.sum() - 1f) < 0.01f) return v.copyOf()
        val max = v.maxOf { it }
        val e = FloatArray(v.size) { exp(v[it] - max) }
        val sum = e.sum()
        return FloatArray(v.size) { e[it] / sum }
    }

    override fun close() {
        if (session.isInitialized()) session.value.close()
    }
}
