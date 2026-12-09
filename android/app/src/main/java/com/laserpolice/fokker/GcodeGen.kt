package com.laserpolice.fokker

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Порт laser/engraver.py — генерация GRBL G-кода из растрового изображения.
 * Чёрные пиксели (яркость < 128) превращаются в сегменты лазер-он построчно,
 * чётные строки слева-направо, нечётные справа-налево.
 */
object GcodeGen {

    const val DARK = 128

    /** Соотношение яркости как в PIL .convert('L'): L = R*299 + G*587 + B*114 /1000 */
    private fun lum(c: Int): Int {
        val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
        return (r * 299 + g * 587 + b * 114) / 1000
    }

    /** Повернуть bitmap на угол (градусы, CCW+) с расширением и белым фоном. */
    private fun rotateWhite(src: Bitmap, deg: Float): Bitmap {
        if (deg == 0f) return src
        val m = Matrix()
        m.postRotate(-deg) // PIL крутит против часовой при положительном угле
        val w = src.width; val h = src.height
        val pts = floatArrayOf(0f, 0f, w.toFloat(), 0f, w.toFloat(), h.toFloat(), 0f, h.toFloat())
        m.mapPoints(pts)
        var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        for (i in pts.indices step 2) {
            minX = minOf(minX, pts[i]); maxX = maxOf(maxX, pts[i])
            minY = minOf(minY, pts[i + 1]); maxY = maxOf(maxY, pts[i + 1])
        }
        val nw = max(1, (maxX - minX).roundToInt())
        val nh = max(1, (maxY - minY).roundToInt())
        val out = Bitmap.createBitmap(nw, nh, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        val draw = Matrix()
        draw.postRotate(-deg)
        draw.postTranslate(-minX, -minY)
        canvas.drawBitmap(src, draw, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** G-код для одного объекта макета. */
    fun forItem(
        bitmap: Bitmap,
        xOff: Double, yOff: Double, widthMm: Double, heightMm: Double, rot: Double,
        power: Int, speed: Int, spacing: Double
    ): List<String> {
        val pxPerMm = 1.0 / spacing
        val tw: Int; val th: Int
        if (widthMm > 0 && heightMm > 0) {
            tw = (widthMm * pxPerMm).toInt(); th = (heightMm * pxPerMm).toInt()
        } else if (widthMm > 0) {
            tw = (widthMm * pxPerMm).toInt(); th = (tw * bitmap.height / bitmap.width)
        } else { tw = bitmap.width; th = bitmap.height }

        var img = Bitmap.createScaledBitmap(bitmap, max(1, tw), max(1, th), true)
        if (rot != 0.0) img = rotateWhite(img, rot.toFloat())

        val w = img.width; val h = img.height
        val row = IntArray(w)
        val cmds = ArrayList<String>()

        for (r in 0 until h) {
            img.getPixels(row, 0, w, 0, r, w, 1)
            val y = yOff + r * spacing
            val segs = ArrayList<IntArray>()
            var inSeg = false; var x0 = 0
            for (x in 0 until w) {
                val dark = lum(row[x]) < DARK
                if (dark && !inSeg) { x0 = x; inSeg = true }
                else if (!dark && inSeg) { segs.add(intArrayOf(x0, x - 1)); inSeg = false }
            }
            if (inSeg) segs.add(intArrayOf(x0, w - 1))
            if (segs.isEmpty()) continue

            if (r % 2 == 0) {
                for (s in segs) {
                    cmds.add("G0 X%.3f Y%.3f".fmt(xOff + s[0] * spacing, y))
                    cmds.add("M3 S$power")
                    cmds.add("G1 F$speed X%.3f".fmt(xOff + s[1] * spacing))
                    cmds.add("M5")
                }
            } else {
                for (i in segs.indices.reversed()) {
                    val s = segs[i]
                    cmds.add("G0 X%.3f Y%.3f".fmt(xOff + s[1] * spacing, y))
                    cmds.add("M3 S$power")
                    cmds.add("G1 F$speed X%.3f".fmt(xOff + s[0] * spacing))
                    cmds.add("M5")
                }
            }
        }
        return cmds
    }

    /** G-код всего макета: префикс/суффикс как в десктоп-версии. */
    fun forLayout(items: List<Pair<Bitmap, LayoutItem>>, power: Int, speed: Int, spacing: Double): List<String> {
        val cmds = ArrayList<String>()
        cmds.add("\$32=1"); cmds.add("G21"); cmds.add("G90"); cmds.add("M5")
        for ((bmp, it) in items) {
            cmds.addAll(forItem(bmp, it.x, it.y, it.w, it.h, it.rot, power, speed, spacing))
        }
        cmds.add("M5"); cmds.add("G0 X0 Y0")
        return cmds
    }

    private fun String.fmt(vararg a: Any): String = String.format(java.util.Locale.US, this, *a)
}
