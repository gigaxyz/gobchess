package com.gob.chess.vision

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.SystemClock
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

    private val scaleR = 1f / (255f * STD[0])
    private val scaleG = 1f / (255f * STD[1])
    private val scaleB = 1f / (255f * STD[2])
    private val biasR = -MEAN[0] / STD[0]
    private val biasG = -MEAN[1] / STD[1]
    private val biasB = -MEAN[2] / STD[2]

    private val env = OrtEnvironment.getEnvironment()
    private var loggedDir = false
    private var latencyLogs = 0
    private val session = lazy {
        val model = ensureModelFile()
        val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        env.createSession(model.absolutePath, options).also { s ->
            AppLog.i("ONNX hazır (${model.length() / 1024} KB, ${threads}T) girdi=${s.inputNames} çıktı=${s.outputNames}")
        }
    }

    private val tensorData = FloatArray(3 * SIZE * SIZE)
    private val buffer = ByteBuffer.allocateDirect(3 * SIZE * SIZE * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val x0Lut = IntArray(SIZE)
    private val x1Lut = IntArray(SIZE)
    private val wxLut = FloatArray(SIZE)

    private fun ensureModelFile(): File {
        val dst = File(context.cacheDir, CACHE_NAME)
        val marker = File(context.cacheDir, "$CACHE_NAME.ok")
        val expectedLen = try {
            context.assets.openFd(MODEL).use { it.length }
        } catch (_: Exception) { -1L }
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

    fun warmup() {
        if (session.isInitialized()) return
        try {
            val t0 = SystemClock.elapsedRealtime()
            val sess = session.value
            val inputName = sess.inputNames.firstOrNull() ?: "image"
            buffer.rewind()
            val input = OnnxTensor.createTensor(env, buffer, longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong()))
            try {
                sess.run(mapOf(inputName to input)).close()
            } finally {
                input.close()
            }
            AppLog.i("ONNX ön ısıtma tamam (${SystemClock.elapsedRealtime() - t0} ms)")
        } catch (e: Throwable) {
            AppLog.w("ONNX ön ısıtma atlandı: ${e.message}")
        }
    }

    /** Alt-piksel BoardRect üzerinden Bitmap kopyası olmadan doğrudan tensor buffer'a bilinear yazım. */
    private fun fillTensorBilinear(f: Frame, r: BoardRect) {
        val maxX = (f.width - 1).toFloat()
        val maxY = (f.height - 1).toFloat()
        val startX = r.fx - f.originX
        val startY = r.fy - f.originY
        val stepX = r.fWidth / SIZE
        val stepY = r.fHeight / SIZE

        for (dx in 0 until SIZE) {
            val sx = (startX + (dx + 0.5f) * stepX - 0.5f).coerceIn(0f, maxX)
            val ix = sx.toInt()
            x0Lut[dx] = ix
            x1Lut[dx] = if (ix + 1 < f.width) ix + 1 else ix
            wxLut[dx] = sx - ix
        }

        val plane = SIZE * SIZE
        val plane2 = plane * 2
        val pixels = f.pixels
        val fw = f.width

        for (dy in 0 until SIZE) {
            val sy = (startY + (dy + 0.5f) * stepY - 0.5f).coerceIn(0f, maxY)
            val y0 = sy.toInt()
            val y1 = if (y0 + 1 < f.height) y0 + 1 else y0
            val wy = sy - y0
            val iwy = 1f - wy
            val row0 = y0 * fw
            val row1 = y1 * fw
            val dstRow = dy * SIZE

            for (dx in 0 until SIZE) {
                val x0 = x0Lut[dx]
                val x1 = x1Lut[dx]
                val wx = wxLut[dx]
                val iwx = 1f - wx

                val w00 = iwx * iwy
                val w10 = wx * iwy
                val w01 = iwx * wy
                val w11 = wx * wy

                val p00 = pixels[row0 + x0]
                val p10 = pixels[row0 + x1]
                val p01 = pixels[row1 + x0]
                val p11 = pixels[row1 + x1]

                val rf = ((p00 shr 16) and 255) * w00 + ((p10 shr 16) and 255) * w10 +
                    ((p01 shr 16) and 255) * w01 + ((p11 shr 16) and 255) * w11
                val gf = ((p00 shr 8) and 255) * w00 + ((p10 shr 8) and 255) * w10 +
                    ((p01 shr 8) and 255) * w01 + ((p11 shr 8) and 255) * w11
                val bf = (p00 and 255) * w00 + (p10 and 255) * w10 +
                    (p01 and 255) * w01 + (p11 and 255) * w11

                val outIdx = dstRow + dx
                tensorData[outIdx] = rf * scaleR + biasR
                tensorData[plane + outIdx] = gf * scaleG + biasG
                tensorData[plane2 + outIdx] = bf * scaleB + biasB
            }
        }
        buffer.rewind()
        buffer.put(tensorData)
        buffer.rewind()
    }

    fun recognize(f: Frame, r: BoardRect): Reading {
        val t0 = SystemClock.elapsedRealtime()
        fillTensorBilinear(f, r)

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
                val dt = SystemClock.elapsedRealtime() - t0
                if (latencyLogs < 3 || dt > 1200L) {
                    latencyLogs++
                    AppLog.i("ONNX süre=${dt}ms")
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
            a >= 115.0 -> true
            a <= 65.0 -> false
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
    }
}
