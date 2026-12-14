package com.example.videocam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlin.math.abs
import kotlin.math.hypot

/** Smart focus pull: buttons beside the focus slider for up to 3 faces, or Subject / Landscape. */
class SmartFocus(
    context: Context, root: FrameLayout, private val tv: TextureView, private val slider: View,
    private val cam: CameraController, private val cfg: () -> Config
) {
    companion object {
        const val OFF = 0; const val FACES = 1; const val SUBJECT = 2; const val AUTO = 3
        val MODES = listOf("Off", "Face - Face", "Subject - Landscape", "Detect automatically")
        val TIMES = listOf(1, 2, 3, 5)
        private const val LANDSCAPE = -2
        private const val NONE = -1
    }

    /** id >= 0 is a tracked face or the subject; box is 0..1 across the preview. */
    private class Target(val id: Int, var label: String, var x: Float, var y: Float, var w: Float, var h: Float, val face: Boolean, var thumb: Bitmap? = null)

    private val ctx = context
    private val host = root
    private val handler = Handler(Looper.getMainLooper())
    private val faces = FaceDetection.getClient(FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST).setMinFaceSize(0.05f).build())
    private val person = Segmentation.getClient(SelfieSegmenterOptions.Builder()
        .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build())
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    private var targets = listOf<Target>()
    private var selected = NONE
    private var nextId = 0
    private var busy = false
    private var lastScan = 0L
    private var lastSeen = 0L
    private var pull: Runnable? = null
    private var pulling = false
    private var sent = -1f
    /** Remembers how far the user's slider correction was from the estimate, per target. */
    private val correction = HashMap<Int, Float>()
    private var estimate = 0f

    init { root.addView(column, FrameLayout.LayoutParams(dp(72), FrameLayout.LayoutParams.WRAP_CONTENT)) }

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    /** Called from the UI loop. */
    fun tick() {
        val mode = cfg().smartFocus
        if (mode == OFF || cam.minFocusDiopters <= 0f || !tv.isAvailable || tv.width <= 0) { reset(); return }
        // The person touched the slider or AF after a pull.
        if (selected != NONE && !pulling) {
            if (!cam.manualFocus) { selected = NONE; render() }
            else if (abs(cam.focusFraction - sent) > 0.002f && estimate > 0.05f && selected >= 0) {
                sent = cam.focusFraction
                correction[selected] = (sent * cam.focusRangeDiopters / estimate).coerceIn(0.4f, 2.5f)
            }
        }
        place()
        val now = SystemClock.elapsedRealtime()
        if (busy || pulling || now - lastScan < 500L) return
        lastScan = now
        val w = 480
        val bmp = try { tv.getBitmap(w, (w * tv.height / tv.width).coerceAtLeast(2)) } catch (_: Throwable) { null } ?: return
        busy = true
        faces.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { found ->
                val boxes = found.map { it.boundingBox }
                when {
                    mode == FACES -> { publishFaces(bmp, boxes); busy = false }
                    mode == AUTO && boxes.size >= 2 -> { publishFaces(bmp, boxes); busy = false }
                    else -> findSubject(bmp)
                }
            }
            .addOnFailureListener { busy = false }
    }

    private fun publishFaces(bmp: Bitmap, boxes: List<Rect>) {
        if (boxes.size > 3) { publish(emptyList()); return }
        val free = targets.filter { it.face }.toMutableList()
        val list = boxes.sortedBy { it.centerX() }.map { b ->
            val x = b.exactCenterX() / bmp.width
            val y = b.exactCenterY() / bmp.height
            val old = free.minByOrNull { hypot(it.x - x, it.y - y) }?.takeIf { hypot(it.x - x, it.y - y) < 0.2f }
            if (old != null) free.remove(old)
            Target(old?.id ?: nextId++, "", x, y, b.width().toFloat() / bmp.width, b.height().toFloat() / bmp.height, true, crop(bmp, b))
        }
        list.forEachIndexed { i, t -> t.label = "Face ${i + 1}" }
        publish(list)
    }

    private fun findSubject(bmp: Bitmap) {
        person.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { m ->
                val buf = m.buffer.apply { rewind() }.asFloatBuffer()
                var l = m.width; var t = m.height; var r = 0; var b = 0; var n = 0
                for (y in 0 until m.height step 4) for (x in 0 until m.width step 4) {
                    if (buf.get(y * m.width + x) > 0.7f) {
                        n++; l = minOf(l, x); r = maxOf(r, x); t = minOf(t, y); b = maxOf(b, y)
                    }
                }
                if (n < m.width * m.height / 16 / 50) publish(emptyList()) else {
                    val box = Rect(l * bmp.width / m.width, t * bmp.height / m.height, (r + 1) * bmp.width / m.width, (b + 1) * bmp.height / m.height)
                    publish(listOf(
                        Target(1_000_000, "Subject", box.exactCenterX() / bmp.width, box.exactCenterY() / bmp.height,
                            box.width().toFloat() / bmp.width, box.height().toFloat() / bmp.height, false, crop(bmp, box)),
                        Target(LANDSCAPE, "Landscape", 0.5f, 0.3f, 0f, 0f, false, bmp)
                    ))
                }
                busy = false
            }
            .addOnFailureListener { busy = false }
    }

    private fun crop(bmp: Bitmap, b: Rect): Bitmap? {
        val r = Rect(b)
        return if (r.intersect(0, 0, bmp.width, bmp.height)) Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height()) else null
    }

    private fun publish(list: List<Target>) {
        if (cfg().smartFocus == OFF) return
        val now = SystemClock.elapsedRealtime()
        if (list.isEmpty()) {
            // Hold the buttons through short dropouts, then hand focus back to autofocus.
            if (now - lastSeen > 3000L) reset()
            return
        }
        lastSeen = now
        targets = list
        render()
        // Focus the first choice automatically (largest face, or the subject).
        if (selected == NONE || list.none { it.id == selected }) {
            val first = list.filter { it.face }.maxByOrNull { it.w * it.h } ?: list.first()
            select(first)
        }
    }

    private fun render() {
        column.removeAllViews()
        targets.forEach { t ->
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = GradientDrawable().apply {
                    setColor(0xE6211F26.toInt()); cornerRadius = dp(10).toFloat()
                    setStroke(dp(if (t.id == selected) 3 else 1), if (t.id == selected) Color.GREEN else 0x66FFFFFF)
                }
                setOnClickListener { select(t) }
            }
            box.addView(ImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(t.thumb) }, LinearLayout.LayoutParams(dp(64), dp(44)))
            box.addView(TextView(ctx).apply { text = t.label; textSize = 10f; setTextColor(Color.WHITE); gravity = Gravity.CENTER })
            column.addView(box, LinearLayout.LayoutParams(dp(72), LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        }
        column.visibility = if (targets.isEmpty()) View.GONE else View.VISIBLE
        column.bringToFront()
    }

    /** Sit just left of the focus slider, wherever the layout has put it. */
    private fun place() {
        val s = IntArray(2); val h = IntArray(2)
        slider.getLocationInWindow(s); host.getLocationInWindow(h)
        column.x = (s[0] - h[0] - column.width - dp(6)).coerceAtLeast(0).toFloat()
        column.y = (s[1] - h[1] + (slider.height - column.height) / 2).coerceAtLeast(0).toFloat()
    }

    /** Estimated lens position in diopters from the size of the target in the picture. */
    private fun dioptersFor(t: Target): Float {
        if (t.id == LANDSCAPE) return 0f
        val f = cam.focalPerSensorWidth * cam.zoom.coerceAtLeast(1f)
        val aspect = tv.height.toFloat() / tv.width
        val d = when {
            t.face -> t.w / (f * 0.16f)                       // face box about 16 cm wide
            t.y + t.h / 2 > 0.96f -> t.w / (f * 0.48f)        // body cut off: shoulders about 48 cm
            else -> t.h * aspect / (f * 1.7f)                 // whole person about 1.7 m
        }
        return d.coerceIn(0f, cam.minFocusDiopters)
    }

    private fun select(t: Target) {
        stopPull()
        cam.cancelRack()
        selected = t.id
        render()
        val from = if (cam.manualFocus) cam.focusFraction * cam.focusRangeDiopters else cam.liveFocus.coerceAtLeast(0f)
        estimate = dioptersFor(t)
        val to = (estimate * (correction[t.id] ?: 1f)).coerceIn(0f, cam.minFocusDiopters)
        val ms = cfg().smartFocusSec * 1000f
        val start = SystemClock.elapsedRealtime()
        pulling = true
        cam.setFocus(from / cam.focusRangeDiopters)
        sent = cam.focusFraction
        pull = object : Runnable {
            override fun run() {
                if (!cam.manualFocus || abs(cam.focusFraction - sent) > 0.002f) { pulling = false; return } // taken over by hand
                val p = ((SystemClock.elapsedRealtime() - start) / ms).coerceIn(0f, 1f)
                cam.setFocus((from + (to - from) * p * p * (3 - 2 * p)) / cam.focusRangeDiopters)
                sent = cam.focusFraction
                if (p < 1f) handler.postDelayed(this, 33L)
                else if (t.id >= 0 && !cam.recording && correction[t.id] == null) refine(t) else pulling = false
            }
        }.also { handler.post(it) }
    }

    /** Not recording: let autofocus measure the target once, then keep that distance on the slider. */
    private fun refine(t: Target) {
        cam.focusAt(t.x, if (t.face) t.y else t.y - t.h * 0.2f, true)
        pull = Runnable {
            val d = cam.liveFocus
            if (d >= 0f) {
                if (estimate > 0.05f) correction[t.id] = (d / estimate).coerceIn(0.4f, 2.5f)
                cam.setFocus(d / cam.focusRangeDiopters)
            } else cam.setFocus(sent)
            sent = cam.focusFraction
            pulling = false
        }.also { handler.postDelayed(it, 900L) }
    }

    private fun stopPull() {
        pull?.let { handler.removeCallbacks(it) }
        pull = null
        pulling = false
    }

    fun reset() {
        if (targets.isEmpty() && selected == NONE) return
        stopPull()
        val wasSelected = selected != NONE
        selected = NONE
        targets = emptyList()
        correction.clear()
        render()
        if (wasSelected && cam.manualFocus) cam.setAutoFocus()
    }
}
