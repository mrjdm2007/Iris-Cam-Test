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
 * Portrait from three frames: the person from the normal photo, and two real frames focused in front of the person.
 * The gentle one is used next to them and hands over smoothly to the stronger one further away.
 */
object OpticalPortrait {
    private var plates: List<Bitmap>? = null // gentle first, then strong
    private var at = 0L

    @Synchronized fun set(frames: List<Bitmap>) { plates = frames; at = System.currentTimeMillis() }
    @Synchronized fun take(): List<Bitmap>? =
        plates?.takeIf { System.currentTimeMillis() - at < 6000 }.also { plates = null }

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

    /**
     * Colour guided filter: the outline follows real colour edges (hair, fingers, shirt against cloth), even where
     * both sides are equally bright. Solved at half size and applied to the full-size guide to save memory and time.
     */
    private fun refine(mask: FloatArray, photo: IntArray, w: Int, h: Int): FloatArray {
        val sw = w / 2
        val sh = h / 2
        val n = sw * sh
        val r = max(3, sw / 110)
        fun at(i: Int) = (i / sw) * 2 * w + (i % sw) * 2
        val c = Array(3) { k -> FloatArray(n) { (photo[at(it)] shr (16 - 8 * k) and 255) / 255f } }
        val p = FloatArray(n) { mask[at(it)] }
        fun box(f: (Int) -> Float) = soften(FloatArray(n, f), sw, sh, r)
        val mc = Array(3) { k -> soften(c[k], sw, sh, r) }
        val mp = soften(p, sw, sh, r)
        val cp = Array(3) { k -> box { c[k][it] * p[it] } }
        // covariance of the guide: rr, rg, rb, gg, gb, bb
        val pairs = arrayOf(0 to 0, 0 to 1, 0 to 2, 1 to 1, 1 to 2, 2 to 2)
        val v = Array(6) { q -> val (x, y) = pairs[q]; box { c[x][it] * c[y][it] } }
        val a = Array(3) { FloatArray(n) }
        val b = FloatArray(n)
        val eps = 0.0004f
        for (i in 0 until n) {
            val rr = v[0][i] - mc[0][i] * mc[0][i] + eps
            val rg = v[1][i] - mc[0][i] * mc[1][i]
            val rb = v[2][i] - mc[0][i] * mc[2][i]
            val gg = v[3][i] - mc[1][i] * mc[1][i] + eps
            val gb = v[4][i] - mc[1][i] * mc[2][i]
            val bb = v[5][i] - mc[2][i] * mc[2][i] + eps
            val x = gg * bb - gb * gb
            val y = gb * rb - rg * bb
            val z = rg * gb - gg * rb
            val det = max(1e-12f, rr * x + rg * y + rb * z)
            val pr = cp[0][i] - mc[0][i] * mp[i]
            val pg = cp[1][i] - mc[1][i] * mp[i]
            val pb = cp[2][i] - mc[2][i] * mp[i]
            a[0][i] = (x * pr + y * pg + z * pb) / det
            a[1][i] = (y * pr + (rr * bb - rb * rb) * pg + (rb * rg - rr * gb) * pb) / det
            a[2][i] = (z * pr + (rb * rg - rr * gb) * pg + (rr * gg - rg * rg) * pb) / det
            b[i] = mp[i] - a[0][i] * mc[0][i] - a[1][i] * mc[1][i] - a[2][i] * mc[2][i]
        }
        val ma = Array(3) { soften(a[it], sw, sh, r) }
        val mb = soften(b, sw, sh, r)
        val out = FloatArray(w * h) {
            val i = min(sh - 1, it / w / 2) * sw + min(sw - 1, it % w / 2)
            // only the outline band changes, so patterns inside or outside never punch holes
            if (mp[i] < 0.02f || mp[i] > 0.98f) mask[it] else {
                val px = photo[it]
                val q = ma[0][i] * (px shr 16 and 255) / 255f + ma[1][i] * (px shr 8 and 255) / 255f + ma[2][i] * (px and 255) / 255f + mb[i]
                ((q - 0.1f) / 0.8f).coerceIn(0f, 1f)
            }
        }
        return soften(out, w, h, 1)
    }

    fun composite(sharp: Bitmap, frames: List<Bitmap>, mask: FloatArray, mw: Int, mh: Int): Bitmap {
        val w = sharp.width
        val h = sharp.height
        val scale = min(1f, min(1440, max(720, max(frames[0].width, frames[0].height))).toFloat() / max(w, h))
        val lw = max(2, (w * scale).toInt())
        val lh = max(2, (h * scale).toInt())
        val person = FloatArray(lw * lh) { mask[(it / lw) * mh / lh * mw + (it % lw) * mw / lw] }
        val photo = pixels(Bitmap.createScaledBitmap(sharp, lw, lh, true))

        // everything near the person is rebuilt from true background (a wider ring for the stronger blur)
        val layers = frames.mapIndexed { index, frame ->
            val wide = soften(person, lw, lh, max(2, lw / if (index == 0) 90 else 60))
            val keep = FloatArray(lw * lh) { if (wide[it] > 0.02f) 0f else 1f }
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
        // 1 next to the person, fading to 0 far away: gentle hands over to strong with no visible step
        val near = PortraitFalloff.nearness(mask, mw, mh)
        val t = FloatArray(lw * lh) {
            val nx = (it % lw) * (near.w - 1f) / max(1, lw - 1)
            val ny = (it / lw) * (near.h - 1f) / max(1, lh - 1)
            val x0 = nx.toInt(); val y0 = ny.toInt()
            sample(near.map, near.w, x0, min(x0 + 1, near.w - 1), nx - x0, y0, min(y0 + 1, near.h - 1), ny - y0)
        }
        val gentle = layers.first()
        val strong = layers.last()
        // depth ramp: touching the person the photo is barely softened (texture and true colour stay),
        // then the gentle frame, and only far away mostly the strong one
        val clear = FloatArray(lw * lh) { if (person[it] > 0.05f) 0f else 1f }
        val r = max(2, lw / 360)
        val den = soften(clear, lw, lh, r)
        val planes = Array(3) { k ->
            val num = soften(FloatArray(lw * lh) { (photo[it] shr (16 - 8 * k) and 255) * clear[it] }, lw, lh, r)
            FloatArray(lw * lh) {
                val mid = gentle[it * 3 + k]
                val near1 = if (den[it] > 0.05f) num[it] / den[it] else mid
                val far = (mid + strong[it * 3 + k]) / 2f
                val u = 1f - t[it]
                if (u < 0.5f) near1 + (mid - near1) * (u * 2f) else mid + (far - mid) * (u * 2f - 1f)
            }
        }
        // a soft outline, a couple of pixels wide
        val edge = refine(person, photo, lw, lh)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w)
        val random = java.util.Random(7)
        for (y in 0 until h) {
            sharp.getPixels(row, 0, w, 0, y, w, 1)
            val by = y * (lh - 1f) / max(1, h - 1)
            val by0 = by.toInt()
            val by1 = min(by0 + 1, lh - 1)
            for (x in 0 until w) {
                val bx = x * (lw - 1f) / max(1, w - 1)
                val bx0 = bx.toInt()
                val bx1 = min(bx0 + 1, lw - 1)
                val a = sample(edge, lw, bx0, bx1, bx - bx0, by0, by1, by - by0).coerceIn(0f, 1f)
                if (a >= 0.995f) continue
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
