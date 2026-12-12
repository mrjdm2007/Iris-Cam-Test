package com.example.videocam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.view.View

/**
 * RGB waveform: x = image column, y = level (bottom = 0, top = 255), one trace each for red, green and blue,
 * added together so neutral areas show white. No allocation while drawing; the point arrays are reused.
 */
class WaveformView(ctx: Context) : View(ctx) {

    private var px = IntArray(0)
    private var cols = 0
    private var rows = 0
    private var pts = FloatArray(0)

    private val density = resources.displayMetrics.density
    private val bg = Paint().apply { color = 0xD91C1F25.toInt() }
    private val guide = Paint().apply {
        color = 0x44FFFFFF
        strokeWidth = 1f * density
    }
    private val red = Paint().apply { color = 0xFFFF2020.toInt(); strokeWidth = 1.6f * density; xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) }
    private val green = Paint().apply { color = 0xFF20FF20.toInt(); strokeWidth = 1.6f * density; xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) }
    private val blue = Paint().apply { color = 0xFF3030FF.toInt(); strokeWidth = 1.6f * density; xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) }

    /** [pixels] ARGB, [w] x [h] (a small copy of the preview). */
    fun update(pixels: IntArray, w: Int, h: Int) {
        if (px.size != w * h) px = IntArray(w * h)
        System.arraycopy(pixels, 0, px, 0, w * h)
        cols = w
        rows = h
        invalidate()
    }

    private fun trace(c: Canvas, shift: Int, paint: Paint, w: Float, h: Float) {
        val sx = w / cols
        var n = 0
        for (x in 0 until cols) {
            val cx = x * sx + sx / 2f
            for (y in 0 until rows) {
                val v = (px[y * cols + x] shr shift) and 0xFF
                pts[n++] = cx
                pts[n++] = h - v / 255f * h
            }
        }
        c.drawPoints(pts, 0, n, paint)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bg)
        for (i in 0..4) {
            val y = h * i / 4f
            canvas.drawLine(0f, y, w, y, guide)
        }
        if (cols == 0 || rows == 0) return
        if (pts.size != cols * rows * 2) pts = FloatArray(cols * rows * 2)
        trace(canvas, 16, red, w, h)
        trace(canvas, 8, green, w, h)
        trace(canvas, 0, blue, w, h)
    }
}
