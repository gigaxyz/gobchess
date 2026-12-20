package com.gob.chess

import android.graphics.Bitmap
import java.io.*
import kotlin.math.abs

const val N = 24

class Feat(val mask: BooleanArray, val gray: FloatArray)
class Rect4(val x1: Float, val y1: Float, val x2: Float, val y2: Float)

object Vision {
    fun feat(bmp: Bitmap, r: Rect4, row: Int, col: Int): Feat {
        val w = (r.x2 - r.x1) / 8f
        val h = (r.y2 - r.y1) / 8f
        val x = (r.x1 + col * w).toInt().coerceIn(0, bmp.width - 4)
        val y = (r.y1 + row * h).toInt().coerceIn(0, bmp.height - 4)
        val cw = w.toInt().coerceIn(4, bmp.width - x)
        val ch = h.toInt().coerceIn(4, bmp.height - y)
        val mx = (cw * 0.12f).toInt()
        val my = (ch * 0.12f).toInt()
        val sq = Bitmap.createBitmap(bmp, x + mx, y + my, cw - 2 * mx, ch - 2 * my)
        val s = Bitmap.createScaledBitmap(sq, N, N, true)
        val px = IntArray(N * N)
        s.getPixels(px, 0, N, 0, 0, N, N)
        if (s !== sq) s.recycle()
        sq.recycle()
        val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
        for (cy in intArrayOf(0, N - 3)) for (cx in intArrayOf(0, N - 3)) for (j in 0..2) for (i in 0..2) {
            val p = px[(cy + j) * N + cx + i]
            rs.add((p shr 16) and 255); gs.add((p shr 8) and 255); bs.add(p and 255)
        }
        val br = rs.sorted()[18]; val bg = gs.sorted()[18]; val bb = bs.sorted()[18]
        val mask = BooleanArray(N * N)
        val gray = FloatArray(N * N)
        for (i in 0 until N * N) {
            val p = px[i]
            val rr = (p shr 16) and 255; val gg = (p shr 8) and 255; val b2 = p and 255
            mask[i] = abs(rr - br) + abs(gg - bg) + abs(b2 - bb) > 60
            gray[i] = (rr + gg + b2) / 3f
        }
        return Feat(mask, gray)
    }

    fun score(a: Feat, b: Feat): Float {
        var diff = 0; var ov = 0; var gsum = 0f
        for (i in 0 until N * N) {
            if (a.mask[i] != b.mask[i]) diff++
            if (a.mask[i] && b.mask[i]) { ov++; gsum += abs(a.gray[i] - b.gray[i]) }
        }
        var s = diff / (N * N).toFloat()
        if (ov > 0) s += gsum / ov / 255f
        return s
    }

    /** Baslangic pozisyonunda alt sira ile ust sira tas renginin parlakligini karsilastirir.
     *  Acik renkli (beyaz) taslar alt sirada ise true, koyu (siyah) taslar alt sirada ise false,
     *  fark belirsizse null doner. */
    fun detectWhite(bmp: Bitmap, r: Rect4): Boolean? {
        fun rowsBrightness(rows: IntArray): Float {
            var sum = 0f
            var cnt = 0
            for (row in rows) for (col in 0..7) {
                val f = feat(bmp, r, row, col)
                for (i in f.mask.indices) if (f.mask[i]) { sum += f.gray[i]; cnt++ }
            }
            return if (cnt > 0) sum / cnt else -1f
        }
        val bottom = rowsBrightness(intArrayOf(6, 7))
        val top = rowsBrightness(intArrayOf(0, 1))
        if (bottom < 0 || top < 0) return null
        val diff = bottom - top
        return when {
            diff > 15f -> true
            diff < -15f -> false
            else -> null
        }
    }

    fun learn(bmp: Bitmap, r: Rect4, white: Boolean): Map<Char, List<Feat>> {
        var dz = listOf("rnbqkbnr", "pppppppp", "........", "........", "........", "........", "PPPPPPPP", "RNBQKBNR")
        if (!white) dz = dz.reversed().map { it.reversed() }
        val m = HashMap<Char, MutableList<Feat>>()
        for (row in 0..7) for (col in 0..7) {
            m.getOrPut(dz[row][col]) { ArrayList() }.add(feat(bmp, r, row, col))
        }
        return m
    }

    /** Ekran goruntusunden yerlesim FEN'i (yalnizca ilk alan) ve taninmayan kare sayisini dondurur. */
    fun read(bmp: Bitmap, r: Rect4, white: Boolean, tpl: Map<Char, List<Feat>>): Pair<String, Int> {
        val g = Array(8) { CharArray(8) }
        var bad = 0
        for (row in 0..7) for (col in 0..7) {
            val f = feat(bmp, r, row, col)
            var best = 9f; var bc = '.'
            for ((c, l) in tpl) for (t in l) {
                val s = score(f, t)
                if (s < best) { best = s; bc = c }
            }
            if (best > 0.3f) bad++
            g[row][col] = bc
        }
        val sb = StringBuilder()
        for (i in 0..7) {
            val row = if (white) i else 7 - i
            var empty = 0
            for (j in 0..7) {
                val col = if (white) j else 7 - j
                val ch = g[row][col]
                if (ch == '.') empty++ else {
                    if (empty > 0) { sb.append(empty); empty = 0 }
                    sb.append(ch)
                }
            }
            if (empty > 0) sb.append(empty)
            if (i < 7) sb.append('/')
        }
        return sb.toString() to bad
    }

    fun sig(bmp: Bitmap, r: Rect4): FloatArray {
        val x = r.x1.toInt().coerceIn(0, bmp.width - 8)
        val y = r.y1.toInt().coerceIn(0, bmp.height - 8)
        val w = (r.x2 - r.x1).toInt().coerceIn(8, bmp.width - x)
        val h = (r.y2 - r.y1).toInt().coerceIn(8, bmp.height - y)
        val c = Bitmap.createBitmap(bmp, x, y, w, h)
        val s = Bitmap.createScaledBitmap(c, 32, 32, true)
        val px = IntArray(1024)
        s.getPixels(px, 0, 32, 0, 0, 32, 32)
        if (s !== c) s.recycle()
        c.recycle()
        return FloatArray(1024) { val p = px[it]; (((p shr 16) and 255) + ((p shr 8) and 255) + (p and 255)) / 3f }
    }

    fun diff(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += abs(a[i] - b[i])
        return s / a.size
    }

    fun save(f: File, t: Map<Char, List<Feat>>) {
        DataOutputStream(BufferedOutputStream(FileOutputStream(f))).use { o ->
            o.writeInt(t.values.sumOf { it.size })
            for ((c, l) in t) for (ft in l) {
                o.writeChar(c.code)
                for (b in ft.mask) o.writeBoolean(b)
                for (g in ft.gray) o.writeFloat(g)
            }
        }
    }

    fun load(f: File): Map<Char, List<Feat>>? {
        if (!f.exists()) return null
        return try {
            DataInputStream(BufferedInputStream(FileInputStream(f))).use { i ->
                val n = i.readInt()
                val m = HashMap<Char, MutableList<Feat>>()
                repeat(n) {
                    val c = i.readChar()
                    val mask = BooleanArray(N * N) { i.readBoolean() }
                    val gray = FloatArray(N * N) { i.readFloat() }
                    m.getOrPut(c) { ArrayList() }.add(Feat(mask, gray))
                }
                m
            }
        } catch (e: Exception) { null }
    }
}
