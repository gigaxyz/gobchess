package com.gob.chess.vision

import kotlin.math.sqrt

class Frame(
    val pixels: IntArray, val width: Int, val height: Int,
    val originX: Int = 0, val originY: Int = 0
) {
    fun at(x: Int, y: Int): Int =
        pixels[y.coerceIn(0, height - 1) * width + x.coerceIn(0, width - 1)]
}

data class BoardRect(val x: Int, val y: Int, val size: Int)

internal fun colorDistSq(a: Int, b: Int): Int {
    val r = ((a shr 16) and 255) - ((b shr 16) and 255)
    val g = ((a shr 8) and 255) - ((b shr 8) and 255)
    val bl = (a and 255) - (b and 255)
    return r * r + g * g + bl * bl
}

internal fun colorDist(a: Int, b: Int): Float = sqrt(colorDistSq(a, b).toFloat())

internal fun median4(a: Int, b: Int, c: Int, d: Int): Int {
    fun ch(s: Int): Int {
        val p = (a shr s) and 255; val q = (b shr s) and 255
        val r = (c shr s) and 255; val t = (d shr s) and 255
        return (p + q + r + t - minOf(p, q, minOf(r, t)) - maxOf(p, q, maxOf(r, t))) / 2
    }
    return (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
}
