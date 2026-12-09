package com.laserpolice.fokker

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Порт views.api_convert_bw / _dither — подготовка изображения к гравировке:
 * яркость/контраст/гамма/резкость/размытие/инверсия + дизеринг и режимы вывода.
 */
object BwConverter {

    enum class Method { FLOYD, ATKINSON, BAYER, THRESHOLD }
    enum class Mode { BW, TRANSPARENT_WHITE, TRANSPARENT_BLACK }

    fun convert(
        src: Bitmap,
        method: Method,
        threshold: Int = 128,
        brightness: Double = 1.0,
        contrast: Double = 1.0,
        gamma: Double = 1.0,
        blur: Double = 0.0,
        sharpen: Boolean = false,
        invert: Boolean = false,
        mode: Mode = Mode.BW
    ): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)

        // grayscale
        val g = IntArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            g[i] = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
        }

        if (brightness != 1.0) for (i in g.indices) g[i] = clamp((g[i] * brightness).roundToInt())
        if (contrast != 1.0) for (i in g.indices) g[i] = clamp(((g[i] - 128) * contrast + 128).roundToInt())
        if (blur > 0.0) boxBlur(g, w, h, blur.roundToInt().coerceIn(1, 20))
        if (sharpen) sharpen3x3(g, w, h)
        if (gamma != 1.0) {
            val lut = IntArray(256) { clamp(((it / 255.0).pow(1.0 / gamma) * 255).roundToInt()) }
            for (i in g.indices) g[i] = lut[g[i]]
        }

        val bin = dither(g, w, h, method, threshold)   // 0 или 255
        if (invert) for (i in bin.indices) bin[i] = 255 - bin[i]

        val out = IntArray(w * h)
        for (i in bin.indices) {
            val white = bin[i] >= 128
            out[i] = when (mode) {
                Mode.BW -> if (white) Color.WHITE else Color.BLACK
                Mode.TRANSPARENT_WHITE -> if (white) Color.TRANSPARENT else Color.BLACK
                Mode.TRANSPARENT_BLACK -> if (white) Color.WHITE else Color.TRANSPARENT
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun clamp(v: Int) = if (v < 0) 0 else if (v > 255) 255 else v

    private fun dither(g: IntArray, w: Int, h: Int, method: Method, threshold: Int): IntArray {
        return when (method) {
            Method.THRESHOLD -> IntArray(g.size) { if (g[it] >= threshold) 255 else 0 }
            Method.FLOYD -> {
                val f = DoubleArray(g.size) { g[it].toDouble() }
                for (y in 0 until h) for (x in 0 until w) {
                    val idx = y * w + x
                    val old = f[idx]; val new = if (old >= 128.0) 255.0 else 0.0
                    f[idx] = new; val err = old - new
                    if (x + 1 < w) f[idx + 1] += err * 7 / 16
                    if (y + 1 < h) {
                        if (x > 0) f[idx + w - 1] += err * 3 / 16
                        f[idx + w] += err * 5 / 16
                        if (x + 1 < w) f[idx + w + 1] += err * 1 / 16
                    }
                }
                IntArray(g.size) { if (f[it] >= 128.0) 255 else 0 }
            }
            Method.ATKINSON -> {
                val f = DoubleArray(g.size) { g[it].toDouble() }
                val off = arrayOf(intArrayOf(0, 1), intArrayOf(0, 2), intArrayOf(1, -1),
                    intArrayOf(1, 0), intArrayOf(1, 1), intArrayOf(2, 0))
                for (y in 0 until h) for (x in 0 until w) {
                    val idx = y * w + x
                    val old = f[idx]; val new = if (old >= 128.0) 255.0 else 0.0
                    f[idx] = new; val err = (old - new) / 8.0
                    for (d in off) {
                        val ny = y + d[0]; val nx = x + d[1]
                        if (ny in 0 until h && nx in 0 until w) f[ny * w + nx] += err
                    }
                }
                IntArray(g.size) { if (f[it] >= 128.0) 255 else 0 }
            }
            Method.BAYER -> {
                val m = bayer8()
                IntArray(g.size) { i ->
                    val x = i % w; val y = i / w
                    if (g[i].toDouble() > m[(y % 8) * 8 + (x % 8)]) 255 else 0
                }
            }
        }
    }

    private fun bayer8(): DoubleArray {
        var m = arrayOf(doubleArrayOf(0.0, 2.0), doubleArrayOf(3.0, 1.0))
        var cur = 2
        while (cur < 8) {
            val n = Array(cur * 2) { DoubleArray(cur * 2) }
            for (y in 0 until cur) for (x in 0 until cur) {
                n[y][x] = 4 * m[y][x]
                n[y][x + cur] = 4 * m[y][x] + 2
                n[y + cur][x] = 4 * m[y][x] + 3
                n[y + cur][x + cur] = 4 * m[y][x] + 1
            }
            m = n; cur *= 2
        }
        val out = DoubleArray(64)
        for (y in 0 until 8) for (x in 0 until 8) out[y * 8 + x] = (m[y][x] + 0.5) / 64.0 * 255.0
        return out
    }

    private fun boxBlur(g: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(g.size)
        // горизонтально
        for (y in 0 until h) for (x in 0 until w) {
            var sum = 0; var n = 0
            for (dx in -r..r) { val nx = x + dx; if (nx in 0 until w) { sum += g[y * w + nx]; n++ } }
            tmp[y * w + x] = sum / n
        }
        // вертикально
        for (y in 0 until h) for (x in 0 until w) {
            var sum = 0; var n = 0
            for (dy in -r..r) { val ny = y + dy; if (ny in 0 until h) { sum += tmp[ny * w + x]; n++ } }
            g[y * w + x] = sum / n
        }
    }

    /** PIL ImageFilter.SHARPEN: ядро 3x3, делитель 16. */
    private fun sharpen3x3(g: IntArray, w: Int, h: Int) {
        val k = intArrayOf(-2, -2, -2, -2, 32, -2, -2, -2, -2)
        val src = g.copyOf()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            var acc = 0; var ki = 0
            for (dy in -1..1) for (dx in -1..1) { acc += src[(y + dy) * w + (x + dx)] * k[ki++] }
            g[y * w + x] = clamp(acc / 16)
        }
    }
}
