package com.example.videocam

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * A subtle "crystal glass" surface: a translucent tinted body, a soft top-down sheen, a bright specular
 * edge that fades from the top-left to the bottom-right, and a hairline highlight just inside the top.
 * It is a glass *look* (translucency, sheen, edge light); it does not blur what is behind it.
 */
class GlassDrawable(
    tint: Int,
    private val radii: FloatArray,
    private val strokePx: Float
) : Drawable() {

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private val rect = RectF()
    private var alphaScale = 255

    init {
        val a = Color.alpha(tint)
        val light = (Color.red(tint) * 299 + Color.green(tint) * 587 + Color.blue(tint) * 114) / 1000 > 150
        // keep a little of the camera picture showing through, more so on dark panels
        val cap = if (light) 0xE6 else 0xC8
        bodyPaint.color = (minOf(a, cap) shl 24) or (tint and 0x00FFFFFF)
    }

    override fun onBoundsChange(b: android.graphics.Rect) {
        super.onBoundsChange(b)
        val half = strokePx / 2f
        rect.set(b.left + half, b.top + half, b.right - half, b.bottom - half)
        path.reset()
        path.addRoundRect(rect, radii, Path.Direction.CW)
        sheenPaint.shader = LinearGradient(
            0f, rect.top, 0f, rect.bottom,
            intArrayOf(0x38FFFFFF, 0x10FFFFFF, 0x00FFFFFF, 0x0AFFFFFF),
            floatArrayOf(0f, 0.30f, 0.65f, 1f),
            Shader.TileMode.CLAMP
        )
        edgePaint.strokeWidth = strokePx
        edgePaint.shader = LinearGradient(
            rect.left, rect.top, rect.right, rect.bottom,
            intArrayOf(0x88FFFFFF.toInt(), 0x30FFFFFF, 0x12FFFFFF, 0x38FFFFFF),
            floatArrayOf(0f, 0.35f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )
        linePaint.strokeWidth = strokePx
        linePaint.shader = LinearGradient(
            rect.left, 0f, rect.right, 0f,
            intArrayOf(0x00FFFFFF, 0x66FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        val save = if (alphaScale < 255) canvas.saveLayerAlpha(rect, alphaScale) else -1
        canvas.drawPath(path, bodyPaint)
        canvas.drawPath(path, sheenPaint)
        canvas.drawPath(path, edgePaint)
        // hairline specular highlight along the inside of the top edge
        val inset = strokePx * 2f
        canvas.drawLine(rect.left + radii[0] * 0.6f, rect.top + inset, rect.right - radii[0] * 0.6f, rect.top + inset, linePaint)
        if (save >= 0) canvas.restoreToCount(save)
    }

    override fun getOutline(outline: Outline) {
        val r = radii.maxOrNull() ?: 0f
        outline.setRoundRect(bounds, r)
        outline.alpha = 0.55f
    }

    override fun setAlpha(alpha: Int) {
        alphaScale = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bodyPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
