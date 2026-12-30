package com.gob.chess.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import com.gob.chess.util.AppLog
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.hypot

class PieceRecognizer(private val context: Context) : AutoCloseable {

    class Reading(val probs: Array<FloatArray>, val blackAtBottom: Boolean?)

    private companion object {
        const val MODEL = "models/cq-vit-s-644-v5-seed1-onnx-int8-r1.onnx"
        const val CACHE_NAME = "cq_model_v5_int8.onnx"
        const val SIZE = 644
        val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        val STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }

    private val env = OrtEnvironment.getEnvironment()
    private var loggedDir = false
    private val session = lazy {
        val model = ensureModelFile()
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(4)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        env.createSession(model.absolutePath, options).also { s ->
            AppLog.i("ONNX hazır (${model.length() / 1024} KB) girdi=${s.inputNames} çıktı=${s.outputNames}")
        }
    }

    private val buffer = ByteBuffer.allocateDirect(3 * SIZE * SIZE * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val pixels = IntArray(SIZE * SIZE)
    private val scaledBmp = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
    private val scaledCanvas = Canvas(scaledBmp)
    private val blitPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
    }
    private val srcRect = Rect()
    private val dstRect = Rect(0, 0, SIZE, SIZE)

    private fun ensureModelFile(): File {
        val dst = File(context.cacheDir, CACHE_NAME)
        val marker = File(context.cacheDir, "$CACHE_NAME.ok")
        val expectedLen = try {
            context.assets.openFd(MODEL).use { it.length }
        } catch (_: Exception) {
            -1L
        }
        val ready = dst.exists() && dst.length() > 1024L &&
            if (expectedLen > 0L) dst.length() == expectedLen else marker.exists()
        if (ready) return dst

        val tmp = File(context.cacheDir, "$CACHE_NAME.tmp")
        context.assets.open(MODEL).use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output, 64 * 1024) }
        }
        check(tmp.length() > 1024L && (expectedLen <= 0L || tmp.length() == expectedLen)) {
            "Model kopyası eksik (${tmp.length()} / $expectedLen)"
        }
        if (dst.exists()) dst.delete()
        if (tmp.renameTo(dst)) {
            try { marker.writeText("${dst.length()}") } catch (_: Exception) {}
            return dst
        }
        return tmp
    }

    fun recognize(f: Frame, r: BoardRect): Reading {
        val safeSize = minOf(r.size, f.width, f.height).coerceAtLeast(1)
        val x = (r.x - f.originX).coerceIn(0, (f.width - safeSize).coerceAtLeast(0))
        val y = (r.y - f.originY).coerceIn(0, (f.height - safeSize).coerceAtLeast(0))
        val crop = Bitmap.createBitmap(
            f.pixels, y * f.width + x, f.width, safeSize, safeSize, Bitmap.Config.ARGB_8888
        )
        try {
            srcRect.set(0, 0, safeSize, safeSize)
            scaledCanvas.drawBitmap(crop, srcRect, dstRect, blitPaint)
        } finally {
            crop.recycle()
        }
        scaledBmp.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)

        val plane = SIZE * SIZE
        for (i in 0 until plane) {
            val p = pixels[i]
            buffer.put(i, (((p shr 16) and 255) / 255f - MEAN[0]) / STD[0])
            buffer.put(plane + i, (((p shr 8) and 255) / 255f - MEAN[1]) / STD[1])
            buffer.put(2 * plane + i, ((p and 255) / 255f - MEAN[2]) / STD[2])
        }
        buffer.rewind()

        val sess = session.value
        val inputName = sess.inputNames.firstOrNull() ?: "image"
        val input = OnnxTensor.createTensor(env, buffer, longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong()))
        try {
            val out = sess.run(mapOf(inputName to input))
            try {
                val logitsOpt = out.get("logits")
                require(logitsOpt.isPresent) { "Modelde 'logits' yok: ${sess.outputNames}" }
                @Suppress("UNCHECKED_CAST")
                val logits = (logitsOpt.get().value as Array<Array<FloatArray>>)[0]
                require(logits.size == 64 && logits[0].size == 13) {
                    "Beklenmeyen logits boyutu: ${logits.size}x${logits.firstOrNull()?.size}"
                }
                return Reading(Array(64) { softmax(logits[it]) }, parseDirection(out))
            } finally {
                out.close()
            }
        } finally {
            input.close()
        }
    }

    private fun parseDirection(out: OrtSession.Result): Boolean? = runCatching {
        val opt = out.get("direction")
        if (!opt.isPresent) return@runCatching null
        val raw = opt.get().value
        val dir = when (raw) {
            is Array<*> -> raw.firstOrNull() as? FloatArray
            is FloatArray -> raw
            else -> null
        }
        if (dir == null || dir.size < 2 || !dir[0].isFinite() || !dir[1].isFinite()) return@runCatching null
        val norm = hypot(dir[0].toDouble(), dir[1].toDouble())
        val deg = Math.toDegrees(atan2(dir[1].toDouble(), dir[0].toDouble()))
        if (!loggedDir) {
            loggedDir = true
            AppLog.i("ONNX direction ham=${dir.joinToString(",")} norm=${"%.3f".format(norm)} açı=${deg.toInt()}°")
        }
        if (norm < 1e-3) return@runCatching null
        val a = abs(deg)
        when {
            a >= 120.0 -> true
            a <= 60.0 -> false
            else -> null
        }
    }.onFailure {
        if (!loggedDir) {
            loggedDir = true
            AppLog.w("ONNX direction okunamadı: ${it.message}")
        }
    }.getOrNull()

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
        if (!scaledBmp.isRecycled) scaledBmp.recycle()
    }
}
