package com.example.videocam

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/** Small touch animations used across the app: toggle squash, hold to confirm, tap pill glide and velocity tilt. */
object Anim {
    /** Toggle squash: the control squeezes flat, stretches and settles back, like a physical key being pressed. */
    fun squash(v: View) {
        v.animate().cancel()
        v.scaleX = 1f
        v.scaleY = 1f
        v.animate().scaleX(1.16f).scaleY(0.84f).setDuration(70).withEndAction {
            v.animate().scaleX(0.95f).scaleY(1.05f).setDuration(90).withEndAction {
                v.animate().scaleX(1f).scaleY(1f).setDuration(140).setInterpolator(OvershootInterpolator(2.2f)).start()
            }.start()
        }.start()
    }

    private class HoldFill(private val density: Float) : Drawable() {
        var level = 0f
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66D0BCFF }
        override fun draw(c: Canvas) {
            val b = bounds
            val r = RectF(b.left.toFloat(), b.top.toFloat(), b.left + b.width() * level, b.bottom.toFloat())
            c.drawRoundRect(r, 18 * density, 18 * density, p)
        }
        override fun setAlpha(a: Int) {}
        override fun setColorFilter(f: ColorFilter?) {}
        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /**
     * Hold to confirm: pressing the control fills it from left to right; only when the fill completes does [onConfirm] run.
     * A quick tap does nothing here, so the caller's normal click listener can explain "press and hold".
     */
    fun holdToConfirm(v: View, holdMs: Long = 800, onConfirm: () -> Unit) {
        val fill = HoldFill(v.resources.displayMetrics.density)
        v.foreground = fill
        var anim: ValueAnimator? = null
        var fired = false
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    fired = false
                    anim?.cancel()
                    view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(120).start()
                    anim = ValueAnimator.ofFloat(fill.level, 1f).apply {
                        duration = ((1f - fill.level) * holdMs).toLong()
                        interpolator = android.view.animation.LinearInterpolator()
                        addUpdateListener { fill.level = it.animatedValue as Float; fill.invalidateSelf() }
                        addListener(object : android.animation.AnimatorListenerAdapter() {
                            private var cancelled = false
                            override fun onAnimationCancel(a: android.animation.Animator) { cancelled = true }
                            override fun onAnimationEnd(a: android.animation.Animator) {
                                if (cancelled) return
                                fired = true
                                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                squash(view)
                                fill.level = 0f
                                fill.invalidateSelf()
                                onConfirm()
                            }
                        })
                        start()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    anim?.cancel()
                    view.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
                    if (!fired) {
                        ValueAnimator.ofFloat(fill.level, 0f).apply {
                            duration = 160
                            addUpdateListener { fill.level = it.animatedValue as Float; fill.invalidateSelf() }
                            start()
                        }
                    }
                    // a completed hold must not also count as a tap
                    if (fired && e.actionMasked == MotionEvent.ACTION_UP) return@setOnTouchListener true
                }
            }
            false
        }
    }

    /** Tap pill glide: a segmented control whose highlight pill slides (with a little overshoot) to the tapped option. */
    class GlideSegment(ctx: Context, labels: List<String>, selected: Int, private val onSelect: (Int) -> Unit) : FrameLayout(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val pill = View(ctx)
        private val row = LinearLayout(ctx)
        private val tabs = ArrayList<TextView>()
        private var cur = selected
        private var anim: ValueAnimator? = null

        init {
            background = GradientDrawable().apply { cornerRadius = 22 * d; setColor(0xFF2B2930.toInt()) }
            pill.background = GradientDrawable().apply { cornerRadius = 20 * d; setColor(0xFFD0BCFF.toInt()) }
            addView(pill, LayoutParams(0, LayoutParams.MATCH_PARENT).apply { setMargins((2 * d).toInt(), (2 * d).toInt(), 0, (2 * d).toInt()) })
            row.orientation = LinearLayout.HORIZONTAL
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            labels.forEachIndexed { i, text ->
                val t = TextView(ctx).apply {
                    this.text = text
                    textSize = 13f
                    gravity = Gravity.CENTER
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
                    setOnClickListener { select(i, true) }
                }
                tabs.add(t)
                row.addView(t, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
            recolour()
        }

        private fun recolour() {
            tabs.forEachIndexed { i, t -> t.setTextColor(if (i == cur) 0xFF381E72.toInt() else 0xFFF3F0E8.toInt()) }
        }

        private fun place(i: Int) {
            val t = tabs[i]
            val lp = pill.layoutParams as LayoutParams
            lp.width = maxOf(0, t.width - (4 * d).toInt())
            lp.leftMargin = t.left + (2 * d).toInt()
            pill.layoutParams = lp
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            if (changed && anim?.isRunning != true) post { place(cur) }
        }

        fun select(i: Int, user: Boolean) {
            if (i == cur) return
            val from = tabs[cur]
            val to = tabs[i]
            val x0 = from.left + 2 * d
            val x1 = to.left + 2 * d
            val w0 = from.width - 4 * d
            val w1 = to.width - 4 * d
            cur = i
            recolour()
            anim?.cancel()
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280
                interpolator = OvershootInterpolator(0.9f)
                addUpdateListener {
                    val f = it.animatedValue as Float
                    val lp = pill.layoutParams as LayoutParams
                    lp.leftMargin = (x0 + (x1 - x0) * f).toInt()
                    lp.width = maxOf(0, (w0 + (w1 - w0) * f).toInt())
                    pill.layoutParams = lp
                }
                start()
            }
            if (user) onSelect(i)
        }
    }

    /** Velocity tilt: the touched control leans a few degrees in the direction it is dragged, faster drag = more lean, then settles. */
    class VelocityTilt(private val v: View, private val maxDeg: Float = 6f) {
        private var lastPos = 0f
        private var lastT = 0L
        private var ang = 0f

        fun move(pos: Float) {
            val now = System.nanoTime()
            if (lastT != 0L) {
                val dt = (now - lastT) / 1e9f
                if (dt > 0.001f) {
                    val vel = (pos - lastPos) / dt / v.resources.displayMetrics.density // dp per second
                    val target = (vel / 900f * maxDeg).coerceIn(-maxDeg, maxDeg)
                    ang += (target - ang) * 0.35f
                    v.rotation = ang
                }
            }
            lastPos = pos
            lastT = now
        }

        fun release() {
            lastT = 0L
            v.animate().rotation(0f).setDuration(260).setInterpolator(OvershootInterpolator(2.5f)).start()
            ang = 0f
        }
    }
}
