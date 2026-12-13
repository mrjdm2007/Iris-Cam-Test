package com.example.videocam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/** Vertical slider. fraction 0 = top (far / infinity), 1 = bottom (nearest focus). */
class VerticalSlider(ctx: Context) : View(ctx) {

    var onChange: ((Float) -> Unit)? = null
    var fraction = 0f
        private set
    var markA: Float? = null
    var markB: Float? = null

    private val density = resources.displayMetrics.density
    private val pad = 40f * density

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD91C1F25.toInt() }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99D6D2C8.toInt()
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x88FFFFFF.toInt()
        strokeWidth = 1.5f * density
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color_WHITE
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFB300.toInt()
        strokeWidth = 2.5f * density
        textSize = 13f * density
        textAlign = Paint.Align.RIGHT
    }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tickText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xAAFFFFFF.toInt()
        textSize = 8.5f * density
        textAlign = Paint.Align.LEFT
    }
    private val thumbText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF3A2A00.toInt()
        textSize = 10f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    /** Distance in the slider's own scale (metres), "∞" at the far end. */
    private fun distanceText(f: Float): String {
        if (f <= 0.02f) return "\u221E"
        val m = CameraController.FOCUS_NEAR_M / f
        return if (m < 10f) "%.1fm".format(m) else "%.0fm".format(m)
    }

    private fun yFor(f: Float) = pad + f * (height - 2 * pad)

    fun setFraction(f: Float) {
        fraction = f.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 28 * density, 28 * density, bg)
        canvas.drawLine(cx, pad, cx, height - pad, track)
        // Distance based: far end = infinity, near end = 1.5 m. Position f is 1.5 / distance (diopters), so ticks sit at real distances.
        for (i in 0..10) {
            val y = yFor(i / 10f)
            canvas.drawLine(cx - 4 * density, y, cx + 4 * density, y, tick)
        }
        for ((m, f) in TICKS) {
            val y = yFor(f)
            canvas.drawLine(cx - 11 * density, y, cx + 11 * density, y, tick)
            canvas.drawText(m, cx + 13 * density, y + 3 * density, tickText)
        }
        canvas.drawText("\u221E", cx, pad - 14 * density, text)
        canvas.drawText("NEAR", cx, height - pad + 26 * density, text)

        markA?.let {
            val y = yFor(it)
            canvas.drawLine(cx - 20 * density, y, cx + 20 * density, y, markPaint)
            canvas.drawText("A", cx - 24 * density, y + 5 * density, markPaint)
        }
        markB?.let {
            val y = yFor(it)
            canvas.drawLine(cx - 20 * density, y, cx + 20 * density, y, markPaint)
            canvas.drawText("B", cx - 24 * density, y + 5 * density, markPaint)
        }

        thumb.color = if (isEnabled) 0xFFFFB300.toInt() else 0xFF777777.toInt()
        canvas.drawCircle(cx, yFor(fraction), 18 * density, thumb)
        if (isEnabled) canvas.drawText(distanceText(fraction), cx, yFor(fraction) + 3.5f * density, thumbText)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                fraction = ((e.y - pad) / (height - 2 * pad)).coerceIn(0f, 1f)
                invalidate()
                onChange?.invoke(fraction)
            }
        }
        return true
    }

    private companion object {
        const val Color_WHITE = -1 // 0xFFFFFFFF
        /** Labelled ticks: distance label and slider position (1.5 m / distance). */
        val TICKS = listOf("1.5" to 1f, "2" to 0.75f, "3" to 0.5f, "5" to 0.3f, "10" to 0.15f)
    }
}
