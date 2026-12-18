package com.example.videocam

import android.app.Activity
import android.content.ContentValues
import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.Executors

/** Depth-driven focus falloff, built from the blend pass the portrait photos already use (no new GPU shader). */
object DepthFx {
    class Cache { var amount = -1f; var mild: Bitmap? = null; var strong: Bitmap? = null; var hazed: Bitmap? = null
        var m1: FloatArray? = null; var m2: FloatArray? = null; var m3: FloatArray? = null
        fun clear() { mild?.recycle(); strong?.recycle(); hazed?.recycle(); mild = null; strong = null; hazed = null; m1 = null; m2 = null; m3 = null; amount = -1f } }

    private fun smooth(a: Float, b: Float, x: Float): Float { val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

    /** Blur on a down-scaled copy (cheap, and reaches radii the 18 px GPU limit can't) and scale back up. */
    private fun blurAt(src: Bitmap, down: Int, radius: Float): Bitmap? {
        val small = if (down > 1) Bitmap.createScaledBitmap(src, (src.width / down).coerceAtLeast(1), (src.height / down).coerceAtLeast(1), true) else src
        val b = PhotoGpuProcessor.gaussianBlur(small, radius)
        if (small !== src) small.recycle()
        if (b == null) return null
        if (down <= 1) return b
        val up = Bitmap.createScaledBitmap(b, src.width, src.height, true)
        b.recycle()
        return up
    }

    private val HAZE = ColorMatrix().apply {
        setSaturation(0.65f)
        postConcat(ColorMatrix(floatArrayOf(0.75f, 0f, 0f, 0f, 38f, 0f, 0.75f, 0f, 0f, 40f, 0f, 0f, 0.75f, 0f, 52f, 0f, 0f, 0f, 1f, 0f)))
    }

    /**
     * [depth] is dw x dw, near = 1. focus 0..1 (same scale), amount 0..1 blur, haze 0..1.
     * Near background stays semi-sharp, far background melts (two blur layers blended by distance from the focus plane);
     * haze lifts and cools only what is behind the focus plane. [scale] = work width / 1280 keeps radii the same size.
     */
    fun render(work: Bitmap, depth: FloatArray, dw: Int, focus: Float, amount: Float, haze: Float, scale: Float, cache: Cache): Bitmap? {
        if (cache.amount != amount || cache.mild == null || cache.strong == null) {
            cache.clear()
            cache.mild = blurAt(work, Math.round(scale).coerceAtLeast(1), 1.5f + 6f * amount)
            cache.strong = blurAt(work, Math.round(3f * scale).coerceAtLeast(3), 2f + 14f * amount)
            cache.amount = amount
        }
        val mild = cache.mild ?: return null
        val strong = cache.strong ?: return null
        val n = dw * dw
        if (cache.m1?.size != n) { cache.m1 = FloatArray(n); cache.m2 = FloatArray(n); cache.m3 = null }
        val m1 = cache.m1!!; val m2 = cache.m2!!
        if (haze > 0.01f && cache.m3?.size != n) cache.m3 = FloatArray(n)
        val m3 = if (haze > 0.01f) cache.m3 else null
        val fh = max(focus, 0.25f)
        Perf.parallelFor(dw) { y ->
            for (i in y * dw until (y + 1) * dw) {
                val d = depth[i]
                val coc = if (d > focus) (d - focus) * 0.8f else focus - d // things nearer than the focus plane blur a bit less
                m1[i] = 0.16f + 0.68f * (1f - smooth(0.04f, 0.45f, coc))
                m2[i] = 0.16f + 0.68f * (1f - smooth(0.30f, 0.80f, coc))
                if (m3 != null) m3[i] = 0.16f + 0.68f * (1f - haze * smooth(0.10f, 1f, ((focus - d) / fh).coerceIn(0f, 1f)))
            }
        }
        val p1 = PhotoGpuProcessor.blendPortrait(work, mild, m1, dw, dw) ?: return null
        val p2 = PhotoGpuProcessor.blendPortrait(p1, strong, m2, dw, dw)
        p1.recycle()
        if (p2 == null) return null
        if (m3 == null) return p2
        val hz = cache.hazed ?: PhotoGpuProcessor.applyColorMatrix(strong, HAZE.array)?.also { cache.hazed = it } ?: return p2 // built once per blur amount
        val p3 = PhotoGpuProcessor.blendPortrait(p2, hz, m3, dw, dw)
        if (p3 == null) return p2
        p2.recycle()
        return p3
    }

    private fun max(a: Float, b: Float) = if (a > b) a else b
}

/** Tools > Refocus last photo: slide or tap the focus plane after the shot, blur, haze; Save copy writes a new JPEG. */
object DepthRefocus {
    private class State { @Volatile var work: Bitmap? = null; @Volatile var workLo: Bitmap? = null; val cacheLo = DepthFx.Cache(); @Volatile var depth: FloatArray? = null; @Volatile var dw = DepthAnything.SIZE
        @Volatile var seq = 0; var shown: Bitmap? = null; val cache = DepthFx.Cache() }

    fun show(act: Activity, uri: android.net.Uri) {
        val depth0 = DepthAnything.load(act, uri)
        if (depth0 == null) { Toast.makeText(act, "No depth map for this photo", Toast.LENGTH_SHORT).show(); return }
        val dens = act.resources.displayMetrics.density
        fun dp(v: Int) = (v * dens).toInt()
        val ex = Executors.newSingleThreadExecutor()
        val ui = Handler(Looper.getMainLooper())
        val st = State()
        val iv = ImageView(act).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(0xFF101010.toInt()) }
        val root = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), 0) }
        root.addView(iv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        lateinit var render: () -> Unit
        fun bar(name: String, init: Int, fmt: (Int) -> String): SeekBar {
            val label = TextView(act).apply { setTextColor(0xFFF3F0E8.toInt()); textSize = 12f; setPadding(0, dp(6), 0, 0) }
            val sb = SeekBar(act).apply { max = 100; progress = init }
            fun upd() { label.text = name + " · " + fmt(sb.progress) }
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) { upd(); render() }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
            upd()
            root.addView(label); root.addView(sb)
            return sb
        }
        val sFocus = bar("FOCUS PLANE (tap the photo to pick)", 50) { if (it < 34) "near $it%" else if (it < 67) "mid $it%" else "far $it%" }
        val sBlur = bar("BLUR", 60) { "$it%" }
        val sHaze = bar("ATMOSPHERIC HAZE", 0) { "$it%" }
        fun renderNow(hi: Boolean) {
            val my = ++st.seq
            val focus = 1f - sFocus.progress / 100f; val amt = sBlur.progress / 100f; val haze = sHaze.progress / 100f
            ex.execute {
                val w = (if (hi) st.work else st.workLo) ?: st.work; val dep = st.depth
                val cache = if (hi) st.cache else st.cacheLo
                if (my == st.seq && w != null && dep != null) {
                    val out = runCatching { DepthFx.render(w, dep, st.dw, focus, amt, haze, w.width / 1280f, cache) }.getOrNull()
                    ui.post {
                        if (out != null && my == st.seq) { val old = st.shown; iv.setImageBitmap(out); st.shown = out; old?.recycle() } else out?.recycle()
                    }
                }
            }
        }
        val hiTask = Runnable { renderNow(true) }
        // dragging renders a quick 720 px preview; 0.3 s after the last change the full 1280 px version replaces it
        render = { renderNow(false); ui.removeCallbacks(hiTask); ui.postDelayed(hiTask, 300) }
        iv.setOnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_DOWN || e.action == MotionEvent.ACTION_MOVE) {
                val b = st.shown; val dep = st.depth
                if (b != null && dep != null && v.width > 0) {
                    val sc = minOf(v.width / b.width.toFloat(), v.height / b.height.toFloat())
                    val nx = ((e.x - (v.width - b.width * sc) / 2f) / (b.width * sc)).coerceIn(0f, 1f)
                    val ny = ((e.y - (v.height - b.height * sc) / 2f) / (b.height * sc)).coerceIn(0f, 1f)
                    val dv = dep[(ny * (st.dw - 1)).toInt() * st.dw + (nx * (st.dw - 1)).toInt()]
                    sFocus.progress = ((1f - dv) * 100f).toInt().coerceIn(0, 100)
                }
            }
            true
        }
        val dlg = MaterialAlertDialogBuilder(act).setTitle("Refocus").setView(root)
            .setPositiveButton("Save copy", null).setNegativeButton("Close", null).create()
        dlg.setOnDismissListener {
            ui.removeCallbacksAndMessages(null)
            ex.execute { st.workLo?.takeIf { it !== st.work }?.recycle(); st.work?.recycle(); st.shown?.recycle(); st.cache.clear(); st.cacheLo.clear() }
            ex.shutdown()
        }
        dlg.show()
        dlg.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val save = dlg.getButton(DialogInterface.BUTTON_POSITIVE)
        save.setOnClickListener {
            val dep = st.depth ?: return@setOnClickListener
            val focus = 1f - sFocus.progress / 100f; val amt = sBlur.progress / 100f; val haze = sHaze.progress / 100f
            save.isEnabled = false; save.text = "Saving…"
            Thread {
                var ok = false
                try {
                    val full = DepthAnything.decode(act, uri, 4096)
                    if (full != null) {
                        val cache = DepthFx.Cache()
                        val fx = DepthFx.render(full, dep, st.dw, focus, amt, haze, full.width / 1280f, cache)
                        cache.clear()
                        if (fx != null) { ok = saveCopy(act, uri, fx); fx.recycle() }
                        full.recycle()
                    }
                } catch (_: Throwable) {}
                ui.post { save.isEnabled = true; save.text = "Save copy"; Toast.makeText(act, if (ok) "Saved a refocused copy" else "Could not save", Toast.LENGTH_SHORT).show() }
            }.start()
        }
        ex.execute {
            val w = DepthAnything.decode(act, uri, 1280) ?: return@execute
            val g = 768
            val guide = Bitmap.createScaledBitmap(w, g, g, true) // stretched square, same as the depth map
            val refined = runCatching { GuidedMatte.refine(depth0, DepthAnything.SIZE, guide, g) }.getOrNull()
            guide.recycle()
            st.work = w
            val kLo = 720f / maxOf(w.width, w.height)
            st.workLo = if (kLo < 1f) Bitmap.createScaledBitmap(w, (w.width * kLo).toInt().coerceAtLeast(1), (w.height * kLo).toInt().coerceAtLeast(1), true) else w
            if (refined != null) { st.depth = refined; st.dw = g } else { st.depth = depth0; st.dw = DepthAnything.SIZE }
            val dep = st.depth!!; val dw = st.dw
            var sum = 0f; var cnt = 0
            for (yy in 0 until 9) for (xx in 0 until 9) { sum += dep[((0.4f + yy * 0.025f) * (dw - 1)).toInt() * dw + ((0.4f + xx * 0.025f) * (dw - 1)).toInt()]; cnt++ }
            val p = ((1f - sum / cnt) * 100f).toInt().coerceIn(0, 100)
            ui.post { sFocus.progress = p; render() }
        }
    }

    private fun saveCopy(act: Activity, uri: android.net.Uri, bmp: Bitmap): Boolean {
        val cr = act.contentResolver
        var base = "IMG"
        cr.query(uri, arrayOf(MediaStore.Images.Media.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) base = it.getString(0).substringBeforeLast('.') }
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, base + "_refocus.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Iris Cam/")
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val out = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return false
        return try {
            cr.openOutputStream(out)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            cr.update(out, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            true
        } catch (_: Throwable) { cr.delete(out, null, null); false }
    }
}
