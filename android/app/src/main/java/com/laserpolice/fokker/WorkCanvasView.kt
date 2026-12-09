package com.laserpolice.fokker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** Порт холста из index.html: сетка 10/50 мм, объекты, ручки, рамка разметки. */
class WorkCanvasView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var workW = 300.0
    var workH = 300.0

    val objects = ArrayList<LayoutItem>()
    var selIdx = -1
    var markRect: RectF? = null   // мм: left, top, right, bottom (top>bottom)

    var onChanged: (() -> Unit)? = null   // выделение/геометрия изменились

    private var canvasPx = 0f
    private var scaleX = 1f
    private var scaleY = 1f
    private val handleR = 22f

    private val pGrid = Paint().apply { color = Color.parseColor("#1A1A1A"); strokeWidth = 1f }
    private val pGrid2 = Paint().apply { color = Color.parseColor("#252525"); strokeWidth = 1.5f }
    private val pBorder = Paint().apply { color = Color.parseColor("#333333"); strokeWidth = 2f; style = Paint.Style.STROKE }
    private val pText = Paint().apply { color = Color.parseColor("#383838"); textSize = 20f; isAntiAlias = true }
    private val pSel = Paint().apply { color = Color.parseColor("#9900DDFF"); strokeWidth = 3f; style = Paint.Style.STROKE; isAntiAlias = true }
    private val pHandle = Paint().apply { color = Color.parseColor("#00DDFF"); isAntiAlias = true }
    private val pRot = Paint().apply { color = Color.parseColor("#FFDD00"); isAntiAlias = true }
    private val pMark = Paint().apply { color = Color.parseColor("#FFDD00"); strokeWidth = 3f; style = Paint.Style.STROKE; isAntiAlias = true }
    private val pMarkText = Paint().apply { color = Color.parseColor("#FFDD00"); textSize = 24f; isAntiAlias = true }
    private val pImg = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        canvasPx = min(w, h).toFloat()
        scaleX = (canvasPx / workW).toFloat()
        scaleY = (canvasPx / workH).toFloat()
    }

    private fun pxX(xMm: Double) = (xMm * scaleX).toFloat()
    private fun pxY(yMm: Double) = canvasPx - (yMm * scaleY).toFloat()
    private fun mmX(px: Float) = px / scaleX
    private fun mmY(px: Float) = (canvasPx - px) / scaleY

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.parseColor("#0D0D0D"))
        var x = 0.0
        while (x <= workW) { c.drawLine(pxX(x), 0f, pxX(x), canvasPx, pGrid); x += 10 }
        var y = 0.0
        while (y <= workH) { c.drawLine(0f, pxY(y), canvasPx, pxY(y), pGrid); y += 10 }
        x = 0.0
        while (x <= workW) { c.drawLine(pxX(x), 0f, pxX(x), canvasPx, pGrid2); c.drawText(x.toInt().toString(), pxX(x) + 3, canvasPx - 5, pText); x += 50 }
        y = 0.0
        while (y <= workH) { c.drawLine(0f, pxY(y), canvasPx, pxY(y), pGrid2); if (y >= 50) c.drawText(y.toInt().toString(), 3f, pxY(y) - 4, pText); y += 50 }
        c.drawRect(0f, 0f, canvasPx, canvasPx, pBorder)

        markRect?.let { r ->
            val l = pxX(r.left.toDouble()); val t = pxY(r.top.toDouble())
            val rr = pxX(r.right.toDouble()); val b = pxY(r.bottom.toDouble())
            c.drawRect(l, t, rr, b, pMark)
            c.drawText("${(r.right - r.left).toInt()}×${(r.top - r.bottom).toInt()} мм", l + 4, t - 6, pMarkText)
        }

        for (i in objects.indices) {
            val o = objects[i]
            val cx = pxX(o.x + o.w / 2); val cy = pxY(o.y + o.h / 2)
            val hw = (o.w / 2 * scaleX).toFloat(); val hh = (o.h / 2 * scaleY).toFloat()
            o.bitmap?.let { bmp ->
                c.save()
                c.translate(cx, cy)
                c.rotate(-o.rot.toFloat())
                pImg.alpha = if (i == selIdx) 255 else 217
                c.drawBitmap(bmp, null, RectF(-hw, -hh, hw, hh), pImg)
                c.restore()
            }
            if (i == selIdx) {
                val corners = cornersPx(o)
                for (k in 0 until 4) c.drawLine(corners[k].first, corners[k].second,
                    corners[(k + 1) % 4].first, corners[(k + 1) % 4].second, pSel)
                for (cc in corners) c.drawCircle(cc.first, cc.second, 10f, pHandle)
                val rh = rotHandlePx(o)
                c.drawLine(rh.third.first, rh.third.second, rh.first, rh.second, pRot)
                c.drawCircle(rh.first, rh.second, 11f, pRot)
            }
        }
    }

    // углы (px) с учётом поворота
    private fun cornersPx(o: LayoutItem): List<Pair<Float, Float>> {
        val cx = pxX(o.x + o.w / 2); val cy = pxY(o.y + o.h / 2)
        val hw = (o.w / 2 * scaleX).toFloat(); val hh = (o.h / 2 * scaleY).toFloat()
        val raw = listOf(-hw to -hh, hw to -hh, hw to hh, -hw to hh)
        val a = -Math.toRadians(o.rot)
        return raw.map { (dx, dy) ->
            (cx + dx * cos(a) - dy * sin(a)).toFloat() to (cy + dx * sin(a) + dy * cos(a)).toFloat()
        }
    }

    private fun rotHandlePx(o: LayoutItem): Triple<Float, Float, Pair<Float, Float>> {
        val cx = pxX(o.x + o.w / 2); val cy = pxY(o.y + o.h / 2)
        val hh = (o.h / 2 * scaleY).toFloat()
        val a = -Math.toRadians(o.rot)
        fun rot(px: Float, py: Float): Pair<Float, Float> {
            val dx = px - cx; val dy = py - cy
            return (cx + dx * cos(a) - dy * sin(a)).toFloat() to (cy + dx * sin(a) + dy * cos(a)).toFloat()
        }
        val handle = rot(cx, cy - hh - 55f)
        val top = rot(cx, cy - hh)
        return Triple(handle.first, handle.second, top)
    }

    // ── Жесты ──
    private var mode = 0  // 0 none,1 move,2 resize,3 rotate
    private var startMx = 0f; private var startMy = 0f
    private var snapX = 0.0; private var snapY = 0.0; private var snapW = 0.0; private var snapH = 0.0; private var snapRot = 0.0
    private var snapAngle = 0.0

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val mx = e.x; val my = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (selIdx in objects.indices) {
                    val o = objects[selIdx]
                    val rh = rotHandlePx(o)
                    if (hypot((mx - rh.first).toDouble(), (my - rh.second).toDouble()) <= handleR) {
                        mode = 3; snapRot = o.rot
                        val cx = pxX(o.x + o.w / 2); val cy = pxY(o.y + o.h / 2)
                        snapAngle = atan2((my - cy).toDouble(), (mx - cx).toDouble()); return true
                    }
                    val corners = cornersPx(o)
                    for (cc in corners) if (hypot((mx - cc.first).toDouble(), (my - cc.second).toDouble()) <= handleR) {
                        mode = 2; snapW = o.w; snapH = o.h; snapX = o.x; snapY = o.y
                        startMx = mx; startMy = my; return true
                    }
                    if (hitBody(o, mx, my)) { mode = 1; snapX = o.x; snapY = o.y; startMx = mx; startMy = my; return true }
                }
                for (i in objects.indices.reversed()) {
                    if (i == selIdx) continue
                    if (hitBody(objects[i], mx, my)) {
                        selIdx = i; onChanged?.invoke(); invalidate()
                        mode = 1; snapX = objects[i].x; snapY = objects[i].y; startMx = mx; startMy = my; return true
                    }
                }
                selIdx = -1; mode = 0; onChanged?.invoke(); invalidate(); return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == 0 || selIdx !in objects.indices) return true
                val o = objects[selIdx]
                when (mode) {
                    1 -> {
                        o.x = (snapX + mmX(mx) - mmX(startMx)).coerceAtLeast(0.0)
                        o.y = (snapY + mmY(my) - mmY(startMy)).coerceAtLeast(0.0)
                    }
                    2 -> {
                        val cxPx = pxX(snapX + snapW / 2); val cyPx = pxY(snapY + snapH / 2)
                        val d0 = hypot((startMx - cxPx).toDouble(), (startMy - cyPx).toDouble())
                        val d1 = hypot((mx - cxPx).toDouble(), (my - cyPx).toDouble())
                        val ratio = if (d0 > 1) (d1 / d0).coerceIn(0.1, 20.0) else 1.0
                        val cxMm = snapX + snapW / 2; val cyMm = snapY + snapH / 2
                        o.w = (snapW * ratio).coerceAtLeast(2.0)
                        o.h = (snapH * ratio).coerceAtLeast(2.0)
                        o.x = cxMm - o.w / 2; o.y = cyMm - o.h / 2
                    }
                    3 -> {
                        val cx = pxX(o.x + o.w / 2); val cy = pxY(o.y + o.h / 2)
                        val now = atan2((my - cy).toDouble(), (mx - cx).toDouble())
                        val delta = Math.toDegrees(now - snapAngle)
                        o.rot = ((snapRot - delta) % 360 + 360) % 360
                    }
                }
                onChanged?.invoke(); invalidate(); return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { mode = 0; return true }
        }
        return super.onTouchEvent(e)
    }

    private fun hitBody(o: LayoutItem, mx: Float, my: Float): Boolean {
        val cx = pxX(o.x + o.w / 2); val cy = pxY(o.y + o.h / 2)
        val a = Math.toRadians(o.rot)
        val dx = mx - cx; val dy = my - cy
        val lx = dx * cos(a) - dy * sin(a)
        val ly = dx * sin(a) + dy * cos(a)
        val hw = (o.w / 2 * scaleX); val hh = (o.h / 2 * scaleY)
        return Math.abs(lx) <= hw && Math.abs(ly) <= hh
    }

    @Suppress("unused")
    private fun unusedRect() = Rect()
    @Suppress("unused")
    private fun unusedBmp(): Bitmap? = null
}
