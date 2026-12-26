package com.example.videocam

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.view.View
import android.view.WindowManager

/** A full-screen colour checker at maximum brightness, for calibrating another camera. Tap to close. */
class ColourCheckerActivity : Activity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = 1f }
        setContentView(Chart(this).apply { alpha = 0f; setOnClickListener { finish() }; animate().alpha(1f).setDuration(250).start() })
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        Ui.immersive(this, hasFocus)
    }

    private class Chart(c: Context) : View(c) {
        // the classic 24 reference colours, then pure primaries and secondaries
        private val colours = ("735244 C29682 627A9D 576C43 8580B1 67BDAA D67E2C 505BA6 C15A63 5E3C6C 9DBC40 E0A32E " +
            "383D96 469449 AF363C E7C71F BB5695 0885A1 FF0000 00FF00 0000FF 00FFFF FF00FF FFFF00 " +
            "F6D7C3 E8B89A D29B7A B97C5C 9A6246 7C4A33 5C3524 3D2218 FF8000 80FF00 00FF80 0080FF 8000FF FF0080 800000 008000 " +
            "000080 808000 800080 008080 F4B6C2 B6E3F4 C6EFC0 FFF1A8")
            .split(" ").map { Color.parseColor("#$it") }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var shown = 0f
        init {
            android.animation.ValueAnimator.ofFloat(0f, 1f).apply { duration = 700; addUpdateListener { shown = it.animatedValue as Float; invalidate() } }.start()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.rgb(12, 12, 12))
            val wide = width > height
            val m = minOf(width, height) * 0.03f
            val case = android.graphics.RectF(m, m * 2.6f, width - m, height - m * 2.6f)
            fun box(r: android.graphics.RectF, colour: Int, radius: Float) { paint.style = Paint.Style.FILL; paint.color = colour; canvas.drawRoundRect(r, radius, radius, paint) }
            box(case, Color.rgb(30, 30, 32), m * 1.5f)
            // white-balance leaf and patch leaf, joined by a hinge
            val split = if (wide) case.left + case.width() * 0.36f else case.top + case.height() * 0.30f
            val white = android.graphics.RectF(case.left + m, case.top + m, if (wide) split - m else case.right - m, if (wide) case.bottom - m else split - m)
            val panel = android.graphics.RectF(if (wide) split + m else case.left + m, if (wide) case.top + m else split + m, case.right - m, case.bottom - m)
            paint.color = Color.rgb(55, 55, 58)
            paint.strokeWidth = m * 0.4f
            if (wide) canvas.drawLine(split, case.top, split, case.bottom, paint) else canvas.drawLine(case.left, split, case.right, split, paint)

            box(white, Color.BLACK, m * 0.6f)
            val field = android.graphics.RectF(white).apply { inset(m * 1.2f, m * 1.2f) }
            box(field, Color.WHITE, m * 0.2f)
            box(android.graphics.RectF(field.left, field.bottom - field.height() * 0.28f, field.right, field.bottom), Color.rgb(128, 128, 128), 0f)
            paint.color = Color.WHITE // corner marks
            paint.strokeWidth = m * 0.14f
            val k = m * 0.8f
            for (x in listOf(white.left + m * 0.5f, white.right - m * 0.5f)) for (y in listOf(white.top + m * 0.5f, white.bottom - m * 0.5f)) {
                canvas.drawLine(x, y, x + if (x < white.centerX()) k else -k, y, paint)
                canvas.drawLine(x, y, x, y + if (y < white.centerY()) k else -k, paint)
            }

            box(panel, Color.BLACK, m * 0.6f)
            paint.textSize = m * 0.85f
            paint.textAlign = Paint.Align.CENTER
            paint.color = Color.WHITE
            canvas.drawText("IRIS CAM · colour checker", panel.centerX(), panel.top + m * 1.2f, paint)
            val cols = if (wide) 8 else 6
            val rows = (colours.size + cols - 1) / cols
            val grid = android.graphics.RectF(panel.left + m * 0.6f, panel.top + m * 1.9f, panel.right - m * 0.6f, panel.bottom - m * 0.6f)
            val cw = grid.width() / cols
            val ch = grid.height() / (rows + 1) // the last row is the grey steps
            val gap = minOf(cw, ch) * 0.09f
            fun patch(col: Float, row: Int, w: Float, colour: Int, order: Float) {
                val p = (shown * 2 - order).coerceIn(0f, 1f) // one after another
                val cx = grid.left + col * cw + w / 2
                val cy = grid.top + row * ch + ch / 2
                val hw = (w - gap) / 2 * p
                val hh = (ch - gap) / 2 * p
                box(android.graphics.RectF(cx - hw, cy - hh, cx + hw, cy + hh), colour, gap)
            }
            colours.forEachIndexed { i, c -> patch((i % cols).toFloat() , i / cols, cw, c, i.toFloat() / colours.size) }
            val steps = 12
            val sw = grid.width() / steps
            for (i in 0 until steps) {
                val v = 255 - i * 255 / (steps - 1)
                patch(i * sw / cw, rows, sw, Color.rgb(v, v, v), i.toFloat() / steps)
            }
            paint.color = Color.GRAY
            paint.textSize = m * 0.8f
            canvas.drawText("Turn off night light · tap to close", width / 2f, height - m, paint)
        }
    }
}
