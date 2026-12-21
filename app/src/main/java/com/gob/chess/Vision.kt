package com.gob.chess

import android.graphics.Bitmap
import kotlin.math.abs

class Rect4(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

object Vision {
    fun sig(bmp: Bitmap, r: Rect4): FloatArray {
        val x = r.x1.toInt().coerceIn(0, bmp.width - 8)
        val y = r.y1.toInt().coerceIn(0, bmp.height - 8)
        val w = (r.x2 - r.x1).toInt().coerceIn(8, bmp.width - x)
        val h = (r.y2 - r.y1).toInt().coerceIn(8, bmp.height - y)

        val c = Bitmap.createBitmap(bmp, x, y, w, h)
        val s = Bitmap.createScaledBitmap(c, 32, 32, true)
        val px = IntArray(1024)

        try {
            s.getPixels(px, 0, 32, 0, 0, 32, 32)
        } finally {
            if (s !== c) s.recycle()
            c.recycle()
        }

        return FloatArray(1024) {
            val p = px[it]
            (((p shr 16) and 255) +
                ((p shr 8) and 255) +
                (p and 255)) / 3f
        }
    }

    fun diff(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "Görüntü imzalarının boyutları eşleşmiyor." }
        var sum = 0f
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum / a.size
    }
}
