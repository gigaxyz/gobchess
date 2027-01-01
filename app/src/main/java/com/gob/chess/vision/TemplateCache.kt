package com.gob.chess.vision

import com.gob.chess.core.PositionDecoder
import com.gob.chess.util.AppLog
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sqrt

class TemplateCache {

    private companion object {
        const val DIM = 300
        const val SLOTS = 26
        const val MIN_LEARN_PROB = 0.85f
        const val MIN_COS_CLEAN = 0.87f
        const val MIN_COS_TINTED = 0.84f
        const val MIN_GAP_CLEAN = 0.06f
        const val MIN_GAP_TINTED = 0.08f
        const val MIN_NORM_RATIO = 0.62f
        const val MIN_PROB_WIN = 0.60f
        const val SOFTMAX_SCALE = 24f
    }

    private val prototypes = Array(SLOTS) { FloatArray(DIM) }
    private val norms = FloatArray(SLOTS)
    private val counts = IntArray(SLOTS)
    private val charIdx = IntArray(128) { -1 }.also { a ->
        PositionDecoder.CLASSES.forEachIndexed { i, c -> a[c.code] = i }
    }
    private val rBuf = IntArray(8)
    private val gBuf = IntArray(8)
    private val bBuf = IntArray(8)
    private val scratchVec = FloatArray(DIM)

    private fun safeLog(msg: String) {
        try { AppLog.i(msg) } catch (_: Throwable) {}
    }

    fun clear() {
        for (s in 0 until SLOTS) {
            counts[s] = 0
            norms[s] = 0f
            prototypes[s].fill(0f)
        }
    }

    fun learnedCount(): Int = counts.count { it > 0 }

    fun learn(
        screenSample: IntArray,
        probs: Array<FloatArray>,
        marks: BooleanArray,
        blackAtBottom: Boolean
    ) {
        val sqStride = SquareAnalyzer.SAMPLE_N * SquareAnalyzer.SAMPLE_N

        var conflicts = 0
        var checked = 0
        for (fenSq in 0 until 64) {
            val bestCls = argmaxClass(probs[fenSq])
            if (bestCls == 0 || probs[fenSq][bestCls] < 0.90f || marks[fenSq]) continue
            val slot = bestCls * 2 + parityOf(fenSq)
            if (counts[slot] == 0) continue
            val screenSq = if (blackAtBottom) 63 - fenSq else fenSq
            val norm = extractDescriptor(screenSample, screenSq * sqStride, scratchVec)
            if (norm < 40f) continue
            checked++
            if (cosine(scratchVec, norm, prototypes[slot], norms[slot]) < 0.48f) conflicts++
        }
        // Tekil bildirim/şah örtülmesinde önbelleği silme; gerçek tema değişiminde sıfırla.
        val wipeThreshold = maxOf(4, checked / 4)
        if (conflicts >= wipeThreshold) {
            clear()
            safeLog("Şablon önbelleği sıfırlandı (tema değişimi: $conflicts/$checked)")
        }

        var added = 0
        for (fenSq in 0 until 64) {
            val bestCls = argmaxClass(probs[fenSq])
            if (bestCls == 0 || probs[fenSq][bestCls] < MIN_LEARN_PROB) continue
            val slot = bestCls * 2 + parityOf(fenSq)
            if (marks[fenSq] && counts[slot] > 0) continue

            val screenSq = if (blackAtBottom) 63 - fenSq else fenSq
            val norm = extractDescriptor(screenSample, screenSq * sqStride, scratchVec)
            if (norm < 35f) continue

            val proto = prototypes[slot]
            if (counts[slot] == 0) {
                scratchVec.copyInto(proto)
                norms[slot] = norm
                counts[slot] = 1
                added++
            } else if (!marks[fenSq]) {
                val sim = cosine(scratchVec, norm, proto, norms[slot])
                if (sim >= 0.78f) {
                    val alpha = if (counts[slot] < 4) 0.32f else 0.10f
                    var sqSum = 0.0
                    for (k in 0 until DIM) {
                        val nv = proto[k] * (1f - alpha) + scratchVec[k] * alpha
                        proto[k] = nv
                        sqSum += nv * nv
                    }
                    norms[slot] = sqrt(sqSum).toFloat()
                    counts[slot]++
                }
            }
        }
        if (added > 0) safeLog("Şablon öğrenildi: +$added (toplam ${learnedCount()}/24)")
    }

    fun classifyChanged(
        screenSample: IntArray,
        fenDiff: SquareAnalyzer.PieceDiff,
        currentPlacement: String,
        blackAtBottom: Boolean
    ): Array<FloatArray>? {
        val changed = ArrayList<Int>(6)
        for (s in 0 until 64) {
            if (fenDiff.diffCount[s] >= 5) {
                changed.add(s)
                if (changed.size > 6) return null
            }
        }
        if (changed.isEmpty()) return null

        // Terfi hamlelerinde eksik parite şablonu yüzünden yanlış taş (=B/=R) onaylamamak için ONNX'e bırak.
        val whitePawnLeft = changed.any {
            it in 8..15 && currentPlacement[it] == 'P' && fenDiff.edgeSumB[it] <= 4 && fenDiff.occB[it] <= 0.09f
        }
        val blackPawnLeft = changed.any {
            it in 48..55 && currentPlacement[it] == 'p' && fenDiff.edgeSumB[it] <= 4 && fenDiff.occB[it] <= 0.09f
        }
        if ((whitePawnLeft && changed.any { it in 0..7 }) ||
            (blackPawnLeft && changed.any { it in 56..63 })
        ) return null

        val sqStride = SquareAnalyzer.SAMPLE_N * SquareAnalyzer.SAMPLE_N
        val out = Array(64) { fenSq ->
            val cls = charIdx[currentPlacement[fenSq].code]
            if (cls < 0) return null
            FloatArray(13) { i -> if (i == cls) 0.985f else 0.015f / 12f }
        }

        for (fenSq in changed) {
            val edge = fenDiff.edgeSumB[fenSq]
            val occ = fenDiff.occB[fenSq]
            if (edge <= 4 && occ <= 0.09f) {
                out[fenSq] = FloatArray(13) { i -> if (i == 0) 0.96f else 0.04f / 12f }
                continue
            }
            if (edge < 7 && occ < 0.13f) return null

            // Kayma (animasyon) ortasında kare kenarına taşmış taşı sınıflandırma -> sonraki kareyi bekle.
            val cxOff = fenDiff.centroidXB[fenSq] - 6.5f
            val cyOff = fenDiff.centroidYB[fenSq] - 6.5f
            if (hypot(cxOff, cyOff) > 2.8f) return null

            val parity = parityOf(fenSq)
            var learnedOnParity = 0
            for (c in 1..12) if (counts[c * 2 + parity] > 0) learnedOnParity++
            if (learnedOnParity < 3) return null

            val screenSq = if (blackAtBottom) 63 - fenSq else fenSq
            val norm = extractDescriptor(screenSample, screenSq * sqStride, scratchVec)
            if (norm < 35f) return null

            val tinted = fenDiff.bgShift[fenSq] > 20f
            val minCos = if (tinted) MIN_COS_TINTED else MIN_COS_CLEAN
            val minGap = if (tinted) MIN_GAP_TINTED else MIN_GAP_CLEAN

            val scores = FloatArray(13) { -2f }
            var bestCls = -1
            var bestCos = -2f
            var secondCos = -2f
            var bestRatio = 0f

            for (c in 1..12) {
                val slot = c * 2 + parity
                if (counts[slot] == 0) continue
                val pNorm = norms[slot]
                if (pNorm < 1e-3f) continue
                val cos = cosine(scratchVec, norm, prototypes[slot], pNorm)
                val ratio = minOf(norm, pNorm) / maxOf(norm, pNorm)
                scores[c] = cos
                if (cos > bestCos) {
                    secondCos = bestCos
                    bestCos = cos
                    bestCls = c
                    bestRatio = ratio
                } else if (cos > secondCos) {
                    secondCos = cos
                }
            }

            if (bestCls < 1 || bestCos < minCos || bestRatio < MIN_NORM_RATIO) return null
            if (secondCos > -1f && bestCos - secondCos < minGap) return null

            val row = FloatArray(13)
            var expSum = 0.0
            for (c in 1..12) {
                if (scores[c] > -1.5f) {
                    val e = exp(((scores[c] - bestCos) * SOFTMAX_SCALE).toDouble())
                    row[c] = e.toFloat()
                    expSum += e
                }
            }
            val inv = if (expSum > 0.0) (0.985 / expSum).toFloat() else 0f
            for (c in 1..12) {
                row[c] = if (scores[c] > -1.5f) row[c] * inv else 0.001f
            }
            row[0] = 0.003f
            val rowSum = row.sum()
            if (rowSum <= 0f) return null
            for (c in 0..12) row[c] /= rowSum
            if (row[bestCls] < MIN_PROB_WIN) return null
            out[fenSq] = row
        }
        return out
    }

    private fun extractDescriptor(arr: IntArray, base: Int, out: FloatArray): Float {
        val bg = SquareAnalyzer.medianEdgeColor(arr, base, rBuf, gBuf, bBuf)
        val br = ((bg shr 16) and 255).toFloat()
        val bgG = ((bg shr 8) and 255).toFloat()
        val bb = (bg and 255).toFloat()
        var k = 0
        var sqSum = 0.0
        for (j in 2..11) {
            val row = base + j * SquareAnalyzer.SAMPLE_N
            for (i in 2..11) {
                val p = arr[row + i]
                val dr = ((p shr 16) and 255) - br
                val dg = ((p shr 8) and 255) - bgG
                val db = (p and 255) - bb
                out[k++] = dr; out[k++] = dg; out[k++] = db
                sqSum += dr * dr + dg * dg + db * db
            }
        }
        return sqrt(sqSum).toFloat()
    }

    private fun cosine(a: FloatArray, aNorm: Float, b: FloatArray, bNorm: Float): Float {
        val denom = aNorm * bNorm
        if (denom < 1e-4f) return 0f
        var dot = 0.0
        for (i in 0 until DIM) dot += a[i] * b[i]
        return (dot / denom).toFloat()
    }

    private fun argmaxClass(p: FloatArray): Int {
        var best = 0
        for (i in 1 until 13) if (p[i] > p[best]) best = i
        return best
    }

    private fun parityOf(fenSq: Int): Int = ((fenSq / 8) + (fenSq % 8)) and 1
}
