package com.example.videocam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Portrait from three frames: the person from the normal photo, the background from two real out-of-focus frames
 * (gently blurred next to the person, strongly blurred further out, so the change is gradual).
 */
object OpticalPortrait {
    private var plates = listOf<Bitmap>() // strong blur first, then medium
    private var at = 0L

    @Synchronized fun set(list: List<Bitmap>) { plates = list; at = System.currentTimeMillis() }
    @Synchronized fun take(): List<Bitmap>? =
        plates.takeIf { it.isNotEmpty() && System.currentTimeMillis() - at < 6000 }.also { plates = emptyList() }

    private class Pose(val turn: Int, val zoom: Float, val dx: Float, val dy: Float)

    /** [frame] turned, zoomed (focusing changes framing), shifted (hand shake) and cropped to w x h. */
    private fun fit(frame: Bitmap, p: Pose, w: Int, h: Int): Bitmap {
        val m = Matrix().apply { postTranslate(-frame.width / 2f, -frame.height / 2f); postRotate(p.turn.toFloat()) }
        val box = RectF(0f, 0f, frame.width.toFloat(), frame.height.toFloat()).also { m.mapRect(it) }
        val s = max(w / box.width(), h / box.height()) * p.zoom
        m.postScale(s, s)
        m.postTranslate(w / 2f + p.dx * w, h / 2f + p.dy * h)
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { Canvas(it).drawBitmap(frame, m, Paint(Paint.FILTER_BITMAP_FLAG)) }
    }

    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    /** Best turn, zoom and shift of [frame] against the background of the photo. */
    private fun align(frame: Bitmap, want: IntArray, person: FloatArray, w: Int, h: Int): Pose {
        fun score(p: Pose): Double {
            val got = pixels(fit(frame, p, w, h))
            var d = 0.0
            var n = 0.0
            for (i in got.indices) if (person[i] < 0.2f) { d += abs(Color.green(got[i]) - Color.green(want[i])); n++ }
            return d / max(1.0, n)
        }
        var best = Pose(0, 1f, 0f, 0f)
        var low = Double.MAX_VALUE
        fun consider(p: Pose) { val s = score(p); if (s < low) { low = s; best = p } }
        for (t in intArrayOf(0, 90, 180, 270)) for (z in floatArrayOf(1f, 1.04f, 1.08f)) consider(Pose(t, z, 0f, 0f))
        val base = best
        for (z in floatArrayOf(-0.02f, 0f, 0.02f)) for (dx in -2..2) for (dy in -2..2)
            consider(Pose(base.turn, base.zoom + z, dx * 0.012f, dy * 0.012f))
        return best
    }

    /** Sliding-window average, horizontally then vertically. */
    private fun soften(m: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        fun pass(src: FloatArray, count: Int, len: Int, stride: Int, step: Int): FloatArray {
            val out = FloatArray(src.size)
            for (l in 0 until count) {
                val start = l * stride
                var sum = 0f
                for (k in -r..r) sum += src[start + k.coerceIn(0, len - 1) * step]
                for (i in 0 until len) {
                    out[start + i * step] = sum / (2 * r + 1)
                    sum += src[start + min(i + r + 1, len - 1) * step] - src[start + max(i - r, 0) * step]
                }
            }
            return out
        }
        return pass(pass(m, h, w, w, 1), w, h, 1, w)
    }

    /**
     * Removes the blurred copy of the person from a background frame (the cause of halos) by
     * spreading the surrounding background inwards, coarse to fine.
     */
    private fun fill(c: FloatArray, weight: FloatArray, w: Int, h: Int) {
        if (w <= 2 || h <= 2) { // coarsest level: cells with no background take the average, never black
            for (k in 0..2) {
                var sum = 0f
                var n = 0f
                for (i in weight.indices) { sum += c[i * 3 + k] * weight[i]; n += weight[i] }
                if (n > 0f) for (i in weight.indices) if (weight[i] <= 0f) c[i * 3 + k] = sum / n
            }
            return
        }
        val hw = (w + 1) / 2
        val hh = (h + 1) / 2
        val small = FloatArray(hw * hh * 3)
        val sw = FloatArray(hw * hh)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val j = (y / 2) * hw + x / 2
            for (k in 0..2) small[j * 3 + k] += c[i * 3 + k] * weight[i]
            sw[j] += weight[i]
        }
        for (j in sw.indices) {
            if (sw[j] > 0f) for (k in 0..2) small[j * 3 + k] /= sw[j]
            sw[j] = min(1f, sw[j])
        }
        fill(small, sw, hw, hh)
        for (y in 0 until h) for (x in 0 until w) {
            val i = y * w + x
            val t = weight[i]
            if (t >= 1f) continue
            val fx = (x / 2f - 0.25f).coerceIn(0f, hw - 1f)
            val fy = (y / 2f - 0.25f).coerceIn(0f, hh - 1f)
            val x0 = fx.toInt()
            val y0 = fy.toInt()
            val x1 = min(x0 + 1, hw - 1)
            val y1 = min(y0 + 1, hh - 1)
            val ax = fx - x0
            val ay = fy - y0
            for (k in 0..2) {
                val v = (small[(y0 * hw + x0) * 3 + k] * (1 - ax) + small[(y0 * hw + x1) * 3 + k] * ax) * (1 - ay) +
                    (small[(y1 * hw + x0) * 3 + k] * (1 - ax) + small[(y1 * hw + x1) * 3 + k] * ax) * ay
                c[i * 3 + k] = c[i * 3 + k] * t + v * (1 - t)
            }
        }
    }

    private fun sample(m: FloatArray, w: Int, x0: Int, x1: Int, ax: Float, y0: Int, y1: Int, ay: Float) =
        (m[y0 * w + x0] * (1 - ax) + m[y0 * w + x1] * ax) * (1 - ay) + (m[y1 * w + x0] * (1 - ax) + m[y1 * w + x1] * ax) * ay

    fun composite(sharp: Bitmap, frames: List<Bitmap>, mask: FloatArray, mw: Int, mh: Int): Bitmap {
        val w = sharp.width
        val h = sharp.height
        val scale = min(1f, 720f / max(w, h))
        val lw = max(2, (w * scale).toInt())
        val lh = max(2, (h * scale).toInt())
        val person = FloatArray(lw * lh) { mask[(it / lw) * mh / lh * mw + (it % lw) * mw / lw] }
        val photo = pixels(Bitmap.createScaledBitmap(sharp, lw, lh, true))

        // everything near the person is rebuilt from true background
        val wide = soften(person, lw, lh, max(2, lw / 45))
        val keep = FloatArray(lw * lh) { if (wide[it] > 0.02f) 0f else 1f }

        val layers = frames.map { frame ->
            val pose = align(Bitmap.createScaledBitmap(frame, frame.width / 2, frame.height / 2, true),
                pixels(Bitmap.createScaledBitmap(sharp, lw / 6, lh / 6, true)),
                FloatArray((lw / 6) * (lh / 6)) { person[(it / (lw / 6)) * lh / (lh / 6) * lw + (it % (lw / 6)) * lw / (lw / 6)] },
                lw / 6, lh / 6)
            val got = pixels(fit(frame, pose, lw, lh))
            // match colour and brightness to the photo, judged on background only
            val want = DoubleArray(3)
            val have = DoubleArray(3)
            for (i in got.indices) if (keep[i] == 1f) for (k in 0..2) {
                val shift = 16 - 8 * k
                want[k] += (photo[i] shr shift and 255).toDouble()
                have[k] += (got[i] shr shift and 255).toDouble()
            }
            val gain = FloatArray(3) { (want[it] / max(1.0, have[it])).toFloat().coerceIn(0.6f, 1.7f) }
            val c = FloatArray(lw * lh * 3)
            for (i in got.indices) for (k in 0..2) c[i * 3 + k] = min(255f, (got[i] shr (16 - 8 * k) and 255) * gain[k])
            fill(c, keep, lw, lh)
            c
        }
        val strong = layers.first()
        val medium = layers.last()
        // 1 next to the person, fading smoothly to 0: medium blur hands over to strong blur
        val near = soften(soften(person, lw, lh, max(2, lw / 12)), lw, lh, max(2, lw / 20))
        val back = FloatArray(lw * lh * 3) { val t = min(1f, near[it / 3] * 2.5f); medium[it] * t + strong[it] * (1 - t) }
        val planes = Array(3) { k -> FloatArray(lw * lh) { back[it * 3 + k] } }
        // a soft outline, a couple of pixels wide
        val edge = soften(mask, mw, mh, max(1, max(mw, mh) / 600))

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        val random = java.util.Random(7)
        for (y in 0 until h) {
            sharp.getPixels(row, 0, w, 0, y, w, 1)
            val my = y * (mh - 1f) / max(1, h - 1)
            val by = y * (lh - 1f) / max(1, h - 1)
            val my0 = my.toInt()
            val by0 = by.toInt()
            val my1 = min(my0 + 1, mh - 1)
            val by1 = min(by0 + 1, lh - 1)
            for (x in 0 until w) {
                val mx = x * (mw - 1f) / max(1, w - 1)
                val mx0 = mx.toInt()
                val raw = sample(edge, mw, mx0, min(mx0 + 1, mw - 1), mx - mx0, my0, my1, my - my0).coerceIn(0f, 1f)
                if (raw >= 0.995f) continue
                val a = raw * raw * (3 - 2 * raw) // smooth step: no hard line, no grey veil
                val bx = x * (lw - 1f) / max(1, w - 1)
                val bx0 = bx.toInt()
                val bx1 = min(bx0 + 1, lw - 1)
                val grain = random.nextInt(5) - 2 // the photo has grain; a perfectly smooth background looks pasted
                val p = row[x]
                var mixed = -0x1000000
                for (k in 0..2) {
                    val shift = 16 - 8 * k
                    val b = sample(planes[k], lw, bx0, bx1, bx - bx0, by0, by1, by - by0) + grain
                    mixed = mixed or (((p shr shift and 255) * a + b * (1 - a)).toInt().coerceIn(0, 255) shl shift)
                }
                row[x] = mixed
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        return out
    }
}
