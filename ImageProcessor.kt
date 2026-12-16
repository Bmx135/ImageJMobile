package com.example.imagejmobile

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** تنسيق الأرقام بأرقام لاتينية دائمًا (حتى لو كان الهاتف بالعربية). */
fun fmt(d: Double, n: Int = 2): String = String.format(Locale.US, "%." + n + "f", d)

data class Particle(val id: Int, val area: Int, val perimeter: Int, val cx: Float, val cy: Float)

class Stats(
    val mean: Double, val std: Double,
    val min: Int, val max: Int, val mode: Int, val count: Long
)

object ImageProcessor {

    fun gray(c: Int): Int =
        (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000

    private fun pixels(b: Bitmap): IntArray {
        val a = IntArray(b.width * b.height)
        b.getPixels(a, 0, b.width, 0, 0, b.width, b.height)
        return a
    }

    private fun toBitmap(a: IntArray, w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        b.setPixels(a, 0, w, 0, 0, w, h)
        return b
    }

    private fun cl(v: Float): Int = (v + 0.5f).toInt().coerceIn(0, 255)

    private fun pack(a: Float, r: Float, g: Float, b: Float): Int =
        (cl(a) shl 24) or (cl(r) shl 16) or (cl(g) shl 8) or cl(b)

    // ---------- ColorMatrix based ----------

    fun applyColorMatrix(src: Bitmap, cm: ColorMatrix): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val p = Paint()
        p.colorFilter = ColorMatrixColorFilter(cm)
        Canvas(out).drawBitmap(src, 0f, 0f, p)
        return out
    }

    fun brightnessContrastMatrix(brightness: Int, contrast: Int): ColorMatrix {
        val s = 1f + contrast / 100f
        val t = brightness * 2.55f + 128f * (1f - s)
        return ColorMatrix(
            floatArrayOf(
                s, 0f, 0f, 0f, t,
                0f, s, 0f, 0f, t,
                0f, 0f, s, 0f, t,
                0f, 0f, 0f, 1f, 0f
            )
        )
    }

    /** مصفوفة معاينة العتبة (للعرض الحي فقط). */
    fun thresholdMatrix(thr: Int): ColorMatrix {
        val g = ColorMatrix()
        g.setSaturation(0f)
        val k = 255f
        val t = ColorMatrix(
            floatArrayOf(
                k, 0f, 0f, 0f, -k * thr,
                k, 0f, 0f, 0f, -k * thr,
                k, 0f, 0f, 0f, -k * thr,
                0f, 0f, 0f, 1f, 0f
            )
        )
        t.preConcat(g)
        return t
    }

    fun grayscale(src: Bitmap): Bitmap {
        val cm = ColorMatrix()
        cm.setSaturation(0f)
        return applyColorMatrix(src, cm)
    }

    // ---------- Geometry ----------

    fun transform(src: Bitmap, m: Matrix): Bitmap =
        Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)

    fun crop(src: Bitmap, r: Rect): Bitmap {
        val l = r.left.coerceIn(0, src.width - 1)
        val t = r.top.coerceIn(0, src.height - 1)
        val rr = r.right.coerceIn(l + 1, src.width)
        val bb = r.bottom.coerceIn(t + 1, src.height)
        return Bitmap.createBitmap(src, l, t, rr - l, bb - t)
    }

    // ---------- Filters ----------

    fun gaussianBlur(src: Bitmap, sigma: Float): Bitmap {
        val r = max(1, ceil(sigma * 3f).toInt())
        val k = FloatArray(2 * r + 1)
        var sum = 0f
        for (i in -r..r) {
            val v = exp(-(i * i) / (2f * sigma * sigma))
            k[i + r] = v
            sum += v
        }
        for (i in k.indices) k[i] = k[i] / sum

        val w = src.width
        val h = src.height
        val px = pixels(src)
        val tmp = IntArray(px.size)

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var a = 0f; var rr = 0f; var g = 0f; var b = 0f
                for (i in -r..r) {
                    val c = px[row + (x + i).coerceIn(0, w - 1)]
                    val kv = k[i + r]
                    a += kv * (c ushr 24)
                    rr += kv * ((c shr 16) and 255)
                    g += kv * ((c shr 8) and 255)
                    b += kv * (c and 255)
                }
                tmp[row + x] = pack(a, rr, g, b)
            }
        }
        val out = IntArray(px.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var a = 0f; var rr = 0f; var g = 0f; var b = 0f
                for (i in -r..r) {
                    val c = tmp[(y + i).coerceIn(0, h - 1) * w + x]
                    val kv = k[i + r]
                    a += kv * (c ushr 24)
                    rr += kv * ((c shr 16) and 255)
                    g += kv * ((c shr 8) and 255)
                    b += kv * (c and 255)
                }
                out[y * w + x] = pack(a, rr, g, b)
            }
        }
        return toBitmap(out, w, h)
    }

    private fun sharpCh(o: Int, bl: Int, shift: Int, amount: Float): Int {
        val ov = (o shr shift) and 255
        val bv = (bl shr shift) and 255
        return (ov + amount * (ov - bv)).toInt().coerceIn(0, 255)
    }

    /** شحذ بطريقة Unsharp Mask. */
    fun unsharp(src: Bitmap, sigma: Float, amount: Float): Bitmap {
        val blurred = gaussianBlur(src, sigma)
        val a = pixels(src)
        val b = pixels(blurred)
        val out = IntArray(a.size)
        for (i in a.indices) {
            val o = a[i]
            val bl = b[i]
            out[i] = (o and (0xFF shl 24)) or
                (sharpCh(o, bl, 16, amount) shl 16) or
                (sharpCh(o, bl, 8, amount) shl 8) or
                sharpCh(o, bl, 0, amount)
        }
        return toBitmap(out, src.width, src.height)
    }

    /** كشف الحواف (Sobel). */
    fun sobel(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = pixels(src)
        val g = IntArray(w * h) { gray(px[it]) }
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val y0 = max(y - 1, 0) * w
            val y1 = y * w
            val y2 = min(y + 1, h - 1) * w
            for (x in 0 until w) {
                val x0 = max(x - 1, 0)
                val x2 = min(x + 1, w - 1)
                val gx = -g[y0 + x0] + g[y0 + x2] - 2 * g[y1 + x0] + 2 * g[y1 + x2] - g[y2 + x0] + g[y2 + x2]
                val gy = -g[y0 + x0] - 2 * g[y0 + x] - g[y0 + x2] + g[y2 + x0] + 2 * g[y2 + x] + g[y2 + x2]
                val m = min(255, sqrt((gx * gx + gy * gy).toDouble()).toInt())
                out[y1 + x] = (0xFF shl 24) or (m shl 16) or (m shl 8) or m
            }
        }
        return toBitmap(out, w, h)
    }

    /** صورة ثنائية: أبيض إذا كان الرمادي أكبر من العتبة. */
    fun threshold(src: Bitmap, thr: Int): Bitmap {
        val w = src.width
        val h = src.height
        val px = pixels(src)
        val white = -1
        val black = 0xFF000000.toInt()
        for (i in px.indices) px[i] = if (gray(px[i]) > thr) white else black
        return toBitmap(px, w, h)
    }

    // ---------- Histogram / stats ----------

    fun histogram(src: Bitmap): IntArray {
        val px = pixels(src)
        val h = IntArray(256)
        for (c in px) h[gray(c)]++
        return h
    }

    fun otsu(h: IntArray): Int {
        var total = 0L
        var sum = 0L
        for (i in 0..255) {
            total += h[i]
            sum += i.toLong() * h[i]
        }
        var sumB = 0L
        var wB = 0L
        var best = -1.0
        var thr = 0
        for (t in 0..255) {
            wB += h[t]
            if (wB == 0L) continue
            val wF = total - wB
            if (wF == 0L) break
            sumB += t.toLong() * h[t]
            val mB = sumB.toDouble() / wB
            val mF = (sum - sumB).toDouble() / wF
            val between = wB.toDouble() * wF.toDouble() * (mB - mF) * (mB - mF)
            if (between > best) {
                best = between
                thr = t
            }
        }
        return thr
    }

    fun stats(h: IntArray): Stats {
        var n = 0L
        var s = 0.0
        var mn = 255
        var mx = 0
        var mode = 0
        for (i in 0..255) {
            if (h[i] > 0) {
                if (i < mn) mn = i
                if (i > mx) mx = i
            }
            if (h[i] > h[mode]) mode = i
            n += h[i]
            s += i.toDouble() * h[i]
        }
        val mean = if (n > 0) s / n else 0.0
        var v = 0.0
        for (i in 0..255) v += h[i] * (i - mean) * (i - mean)
        val std = if (n > 0) sqrt(v / n) else 0.0
        return Stats(mean, std, mn, mx, mode, n)
    }

    // ---------- Analyze particles ----------

    fun analyzeParticles(src: Bitmap, thr: Int, brightObjects: Boolean, minArea: Int): List<Particle> {
        val w = src.width
        val h = src.height
        val px = pixels(src)
        val fg = BooleanArray(w * h) {
            val g = gray(px[it])
            if (brightObjects) g > thr else g <= thr
        }
        val visited = BooleanArray(w * h)
        val stack = IntArray(w * h)
        val result = ArrayList<Particle>()
        var id = 0
        for (start in 0 until w * h) {
            if (!fg[start] || visited[start]) continue
            var sp = 0
            stack[sp++] = start
            visited[start] = true
            var area = 0
            var per = 0
            var sx = 0L
            var sy = 0L
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % w
                val y = p / w
                area++
                sx += x
                sy += y
                if (x == 0 || !fg[p - 1]) per++
                if (x == w - 1 || !fg[p + 1]) per++
                if (y == 0 || !fg[p - w]) per++
                if (y == h - 1 || !fg[p + w]) per++
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        val ny = y + dy
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue
                        val n = ny * w + nx
                        if (fg[n] && !visited[n]) {
                            visited[n] = true
                            stack[sp++] = n
                        }
                    }
                }
            }
            if (area >= minArea) {
                id++
                result.add(Particle(id, area, per, sx.toFloat() / area, sy.toFloat() / area))
            }
        }
        return result
    }
}
