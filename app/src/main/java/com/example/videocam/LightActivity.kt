package com.example.videocam

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.ln
import kotlin.math.pow

/** Screen Light: the whole display as a soft light. The camera is released while this is open. */
class LightActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (android.os.Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val prefs = getSharedPreferences("iris_ui", MODE_PRIVATE)
        var kelvin = prefs.getInt("light_k", 5600)
        var level = prefs.getInt("light_level", 100)
        val dp = resources.displayMetrics.density

        val root = FrameLayout(this)
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC211F26.toInt())
            val p = (16 * dp).toInt()
            setPadding(p, p, p, p)
        }
        val label = TextView(this).apply { setTextColor(Color.WHITE); gravity = Gravity.CENTER }

        fun apply() {
            root.setBackgroundColor(colorFor(kelvin))
            window.attributes = window.attributes.apply { screenBrightness = level / 100f }
            label.text = "$kelvin K · $level%   (tap the screen to hide)"
        }
        fun slider(max: Int, value: Int, onChange: (Int) -> Unit) = SeekBar(this).apply {
            this.max = max
            progress = value
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, byUser: Boolean) { onChange(v); apply() }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {
                    prefs.edit().putInt("light_k", kelvin).putInt("light_level", level).apply()
                }
            })
        }
        fun title(t: String) = TextView(this).apply { text = t; setTextColor(Color.LTGRAY) }

        panel.addView(label)
        panel.addView(title("Temperature (warm to cool)"))
        panel.addView(slider(65, (kelvin - 2500) / 100) { kelvin = 2500 + it * 100 })
        panel.addView(title("Brightness"))
        panel.addView(slider(95, level - 5) { level = it + 5 })
        root.addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            val m = (24 * dp).toInt()
            setMargins(m, m, m, m * 2)
        })
        root.setOnClickListener { panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        setContentView(root)
        apply()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        @Suppress("DEPRECATION")
        if (hasFocus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    /** Approximate colour of white light at a given temperature. */
    private fun colorFor(k: Int): Int {
        val t = k / 100.0
        val r = if (t <= 66) 255.0 else 329.7 * (t - 60).pow(-0.1332)
        val g = if (t <= 66) 99.47 * ln(t) - 161.12 else 288.12 * (t - 60).pow(-0.0755)
        val b = if (t >= 66) 255.0 else 138.52 * ln(t - 10) - 305.04
        fun c(v: Double) = v.toInt().coerceIn(0, 255)
        return Color.rgb(c(r), c(g), c(b))
    }
}
