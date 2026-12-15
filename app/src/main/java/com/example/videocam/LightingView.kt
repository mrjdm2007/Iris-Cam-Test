package com.example.videocam

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/** Full-screen live lighting: draws [LightingEngine] frames (coloured lights added together on a dark base). */
class LightingView(context: Context) : View(context) {
    private var engine: LightingEngine? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) }
    private val stops = floatArrayOf(0f, 0.35f, 0.7f, 1f)
    private val cols = IntArray(4)

    init {
        keepScreenOn = true
        // Software layers would be far too slow; additive blending needs the normal hardware path.
        setLayerType(LAYER_TYPE_NONE, null)
    }

    fun setMode(mode: Int) {
        engine = LightingEngine(mode)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val e = engine ?: return
        e.update(System.nanoTime() / 1e9)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawColor(Color.rgb(e.baseRgb[0].toInt(), e.baseRgb[1].toInt(), e.baseRgb[2].toInt()))
        val sc = Math.sqrt((w * h).toDouble()).toFloat()
        for (i in 0 until e.count) {
            val s = e.spots[i]
            val x = s.x * w
            val y = s.y * h
            if (s.dot) {
                paint.shader = null
                paint.color = Color.argb((s.a * 255).toInt(), s.cr, s.cg, s.cb)
                canvas.drawCircle(x, y, Math.max(1.5f, s.r * sc), paint)
            } else {
                val r = s.r * sc
                cols[0] = Color.argb((s.a * 255).toInt(), s.cr, s.cg, s.cb)
                cols[1] = Color.argb((s.a * 0.5f * 255).toInt(), s.cr, s.cg, s.cb)
                cols[2] = Color.argb((s.a * 0.15f * 255).toInt(), s.cr, s.cg, s.cb)
                cols[3] = Color.argb(0, s.cr, s.cg, s.cb)
                paint.shader = RadialGradient(x, y, r, cols, stops, Shader.TileMode.CLAMP)
                canvas.drawCircle(x, y, r, paint)
            }
        }
        paint.shader = null
        postInvalidateOnAnimation()
    }
}

/** Picker for the 15 lighting conditions: each row shows the photo of the light it produces. */
object LightingPicker {
    private var cache: List<Bitmap?>? = null

    private fun thumbs(ctx: Context): List<Bitmap?> {
        cache?.let { return it }
        val list = LightingModes.all.map { m ->
            try {
                val o = BitmapFactory.Options().apply { inSampleSize = 2 }
                ctx.assets.open(m.asset).use { BitmapFactory.decodeStream(it, null, o) }
            } catch (_: Exception) {
                null
            }
        }
        cache = list
        return list
    }

    fun show(activity: Activity, selected: Int, onPick: (Int) -> Unit) {
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val bmps = thumbs(activity)
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        var dialog: androidx.appcompat.app.AlertDialog? = null
        LightingModes.all.forEachIndexed { i, m ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(6), dp(8), dp(6))
                if (i == selected) setBackgroundColor(0x33D0BCFF)
                else {
                    val tv = android.util.TypedValue()
                    if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) setBackgroundResource(tv.resourceId)
                }
                isClickable = true
                setOnClickListener {
                    dialog?.dismiss()
                    onPick(i)
                }
            }
            val img = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                bmps[i]?.let { setImageBitmap(it) }
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat())
                }
            }
            row.addView(img, LinearLayout.LayoutParams(dp(120), dp(84)))
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
            texts.addView(TextView(activity).apply {
                text = "${i + 1}. ${m.name}"
                setTextColor(Color.WHITE)
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
            })
            texts.addView(TextView(activity).apply {
                text = m.desc
                setTextColor(0xFFCAC4D0.toInt())
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val scroll = ScrollView(activity).apply { addView(col) }
        dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Lighting conditions")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .show()
    }
}
