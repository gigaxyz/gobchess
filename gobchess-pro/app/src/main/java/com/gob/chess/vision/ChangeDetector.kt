package com.gob.chess.vision

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Multi-metric change detector with configurable sensitivity.
 *
 * Level 0 (Hassas)  – accept small changes quickly
 * Level 1 (Dengeli) – default
 * Level 2 (Katı)    – require longer stability, ignore minor UI flicker
 */
class ChangeDetector {

    data class Signature(
        val luminance: FloatArray,   // 16×16
        val histogram: FloatArray,   // 32-bin
        val edgeEnergy: Float,
        val mean: Float
    )

    private var lastStable: Signature? = null
    private var lastRaw: Signature? = null
    private var stableCount = 0

    /** 0 = sensitive, 1 = balanced, 2 = strict */
    var stabilityLevel: Int = 1
        set(value) { field = value.coerceIn(0, 2) }

    private val stableDiffThreshold: Float
        get() = when (stabilityLevel) {
            0 -> 0.028f
            2 -> 0.012f
            else -> 0.018f
        }

    private val changeDiffThreshold: Float
        get() = when (stabilityLevel) {
            0 -> 0.030f
            2 -> 0.060f
            else -> 0.045f
        }

    private val requiredStableFrames: Int
        get() = when (stabilityLevel) {
            0 -> 1
            2 -> 3
            else -> 2
        }

    fun reset() {
        lastStable = null
        lastRaw = null
        stableCount = 0
    }

    fun compute(bmp: Bitmap, left: Int, top: Int, width: Int, height: Int): Signature {
        val safeW = width.coerceAtLeast(16)
        val safeH = height.coerceAtLeast(16)
        val crop = Bitmap.createBitmap(bmp, left, top, safeW, safeH)
        val small = Bitmap.createScaledBitmap(crop, 16, 16, true)
        val pixels = IntArray(256)
        small.getPixels(pixels, 0, 16, 0, 0, 16, 16)

        val lum = FloatArray(256)
        val hist = FloatArray(32)
        var sum = 0f
        var edge = 0f

        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            val y = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
            lum[i] = y
            sum += y
            hist[(y * 31.999f).toInt().coerceIn(0, 31)] += 1f
        }

        for (y in 0 until 16) {
            for (x in 0 until 15) edge += abs(lum[y * 16 + x] - lum[y * 16 + x + 1])
        }
        for (y in 0 until 15) {
            for (x in 0 until 16) edge += abs(lum[y * 16 + x] - lum[(y + 1) * 16 + x])
        }

        val inv = 1f / 256f
        for (i in hist.indices) hist[i] *= inv

        if (small !== crop) small.recycle()
        crop.recycle()

        return Signature(lum, hist, edge, sum / 256f)
    }

    /**
     * True when the board has been stable for enough frames AND is
     * different enough from the last accepted stable signature.
     */
    fun shouldProcess(sig: Signature): Boolean {
        val prev = lastRaw
        lastRaw = sig

        if (prev == null) {
            stableCount = 1
            return false
        }

        val d = distance(sig, prev)
        if (d < stableDiffThreshold) stableCount++ else stableCount = 0

        if (stableCount < requiredStableFrames) return false

        val stable = lastStable
        if (stable == null) {
            lastStable = sig
            return true
        }

        if (distance(sig, stable) > changeDiffThreshold) {
            lastStable = sig
            stableCount = 0
            return true
        }
        return false
    }

    fun forceAccept(sig: Signature) {
        lastStable = sig
        lastRaw = sig
        stableCount = requiredStableFrames
    }

    private fun distance(a: Signature, b: Signature): Float {
        var lumDiff = 0f
        for (i in a.luminance.indices) lumDiff += abs(a.luminance[i] - b.luminance[i])
        lumDiff /= a.luminance.size

        var histDiff = 0f
        for (i in a.histogram.indices) histDiff += abs(a.histogram[i] - b.histogram[i])
        histDiff /= 2f

        val edgeDiff = abs(a.edgeEnergy - b.edgeEnergy) /
            (a.edgeEnergy + b.edgeEnergy + 1e-3f)

        return 0.55f * lumDiff + 0.30f * histDiff + 0.15f * edgeDiff
    }
}
