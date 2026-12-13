package com.example.videocam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Reads horizontal strips of a JPEG as seen after shifting it by (dx, dy) pixels: only one strip of the picture is
 * ever in memory, so big photos can be combined without holding every full-size frame.
 */
internal class ShiftedReader(bytes: ByteArray, val w: Int, val h: Int, val dx: Int, val dy: Int) {
    @Suppress("DEPRECATION")
    private val dec: BitmapRegionDecoder? = try {
        BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
    } catch (_: Throwable) {
        null
    }
    private var scratch = IntArray(0)
    private val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }

    /** Fills [out] (rows * w pixels) with rows y0 until y0+rows of the shifted frame. */
    fun read(y0: Int, rows: Int, out: IntArray): Boolean {
        val d = dec ?: return false
        val top = (y0 + dy).coerceIn(0, h - 1)
        val bottom = ((y0 + rows - 1 + dy).coerceIn(0, h - 1)) + 1
        val left = max(0, dx)
        val right = min(w, w + dx)
        if (right - left < 1 || bottom - top < 1) return false
        val bmp = try {
            d.decodeRegion(Rect(left, top, right, bottom), opts)
        } catch (_: Throwable) {
            null
        } ?: return false
        val bw = bmp.width
        val bh = bmp.height
        if (scratch.size < bw * bh) scratch = IntArray(bw * bh)
        bmp.getPixels(scratch, 0, bw, 0, 0, bw, bh)
        bmp.recycle()
        for (r in 0 until rows) {
            val sy = ((y0 + r + dy).coerceIn(0, h - 1) - top).coerceIn(0, bh - 1)
            val srow = sy * bw
            val orow = r * w
            for (x in 0 until w) {
                val sx = ((x + dx).coerceIn(0, w - 1) - left).coerceIn(0, bw - 1)
                out[orow + x] = scratch[srow + sx]
            }
        }
        return true
    }

    fun close() {
        try {
            dec?.recycle()
        } catch (_: Throwable) {
        }
    }
}

private fun lumaOf(p: Int): Int = (77 * ((p shr 16) and 255) + 150 * ((p shr 8) and 255) + 29 * (p and 255)) shr 8

/** Decodes [bytes] at 1/[sample] size into luma values. Returns (luma, width, height) or null. */
private fun smallLuma(bytes: ByteArray, sample: Int): Triple<IntArray, Int, Int>? {
    val o = BitmapFactory.Options().apply { inSampleSize = sample }
    val b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: return null
    val w = b.width
    val h = b.height
    val px = IntArray(w * h)
    b.getPixels(px, 0, w, 0, 0, w, h)
    b.recycle()
    for (i in px.indices) px[i] = lumaOf(px[i])
    return Triple(px, w, h)
}

private fun sampleFor(w: Int, h: Int, target: Int): Int {
    var s = 1
    while (max(w, h) / s > target) s *= 2
    return s
}

private fun boundsOf(bytes: ByteArray): IntArray {
    val bo = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bo)
    return intArrayOf(bo.outWidth, bo.outHeight)
}

/**
 * Focus stacking: frames taken at different focus distances are aligned, the sharpest source is found for every
 * part of the picture and the frames are blended with smooth weights (extended depth of field).
 */
object FocusStack {
    private const val STRIP_ROWS = 96

    /** [frames] are JPEGs of the same size, ordered by focus distance. Returns a bitmap in sensor orientation. */
    fun merge(frames: List<ByteArray>): Bitmap? {
        val n = frames.size
        if (n < 2) return null
        val (fw, fh) = boundsOf(frames[0]).let { it[0] to it[1] }
        if (fw <= 0 || fh <= 0) return null
        val sample = sampleFor(fw, fh, 800)
        var sw = 0
        var sh = 0
        val lum = ArrayList<IntArray>(n)
        for (f in frames) {
            val t = smallLuma(f, sample) ?: return null
            if (sw == 0) { sw = t.second; sh = t.third }
            if (t.second != sw || t.third != sh) return null
            lum.add(t.first)
        }
        // align every frame to the middle one (focus changes slightly change the framing too)
        val ref = n / 2
        val refGrad = HdrFusion.grad(lum[ref], sw, sh)
        val shifts = IntArray(n * 2)
        for (i in 0 until n) {
            if (i == ref) continue
            val s = HdrFusion.align(refGrad, HdrFusion.grad(lum[i], sw, sh), sw, sh)
            shifts[i * 2] = s[0]
            shifts[i * 2 + 1] = s[1]
        }
        // local sharpness (absolute Laplacian, smoothed), moved into the reference frame, then normalised to weights
        val weights = Array(n) { FloatArray(sw * sh) }
        for (i in 0 until n) {
            val sharp = sharpness(lum[i], sw, sh)
            val dx = shifts[i * 2]
            val dy = shifts[i * 2 + 1]
            val wi = weights[i]
            for (y in 0 until sh) {
                val sy = (y + dy).coerceIn(0, sh - 1)
                for (x in 0 until sw) {
                    val s = sharp[sy * sw + (x + dx).coerceIn(0, sw - 1)] + 1f
                    val s2 = s * s
                    wi[y * sw + x] = s2 * s2
                }
            }
        }
        for (k in 0 until sw * sh) {
            var sum = 0f
            for (i in 0 until n) sum += weights[i][k]
            val inv = 1f / sum
            for (i in 0 until n) weights[i][k] *= inv
        }
        lum.clear()
        val readers = Array(n) { ShiftedReader(frames[it], fw, fh, shifts[it * 2] * sample, shifts[it * 2 + 1] * sample) }
        val out = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        try {
            val strip = IntArray(STRIP_ROWS * fw)
            val frame = IntArray(STRIP_ROWS * fw)
            val acc = FloatArray(STRIP_ROWS * fw * 3)
            var y0 = 0
            while (y0 < fh) {
                val rows = min(STRIP_ROWS, fh - y0)
                java.util.Arrays.fill(acc, 0, rows * fw * 3, 0f)
                for (i in 0 until n) {
                    if (!readers[i].read(y0, rows, frame)) return null
                    val wi = weights[i]
                    for (r in 0 until rows) {
                        val fy = ((y0 + r + 0.5f) / sample - 0.5f).coerceIn(0f, sh - 1f)
                        val ya = fy.toInt()
                        val yb = min(sh - 1, ya + 1)
                        val wy = fy - ya
                        for (x in 0 until fw) {
                            val fx = ((x + 0.5f) / sample - 0.5f).coerceIn(0f, sw - 1f)
                            val xa = fx.toInt()
                            val xb = min(sw - 1, xa + 1)
                            val wx = fx - xa
                            val top = wi[ya * sw + xa] + (wi[ya * sw + xb] - wi[ya * sw + xa]) * wx
                            val bot = wi[yb * sw + xa] + (wi[yb * sw + xb] - wi[yb * sw + xa]) * wx
                            val wgt = top + (bot - top) * wy
                            val p = frame[r * fw + x]
                            val k = (r * fw + x) * 3
                            acc[k] += ((p shr 16) and 255) * wgt
                            acc[k + 1] += ((p shr 8) and 255) * wgt
                            acc[k + 2] += (p and 255) * wgt
                        }
                    }
                }
                for (k in 0 until rows * fw) {
                    strip[k] = (0xFF shl 24) or
                        ((acc[k * 3] + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                        ((acc[k * 3 + 1] + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                        (acc[k * 3 + 2] + 0.5f).toInt().coerceIn(0, 255)
                }
                out.setPixels(strip, 0, fw, 0, y0, fw, rows)
                y0 += rows
            }
        } finally {
            readers.forEach { it.close() }
        }
        return out
    }

    /** |Laplacian| smoothed with a 7x7 box (two running-sum passes). */
    private fun sharpness(y: IntArray, w: Int, h: Int): FloatArray {
        val lap = FloatArray(w * h)
        for (j in 1 until h - 1) for (i in 1 until w - 1) {
            val k = j * w + i
            lap[k] = Math.abs(4 * y[k] - y[k - 1] - y[k + 1] - y[k - w] - y[k + w]).toFloat()
        }
        val r = 3
        val t = FloatArray(w * h)
        for (j in 0 until h) {
            var s = 0f
            for (i in -r..r) s += lap[j * w + i.coerceIn(0, w - 1)]
            for (i in 0 until w) {
                t[j * w + i] = s
                s += lap[j * w + (i + r + 1).coerceIn(0, w - 1)] - lap[j * w + (i - r).coerceIn(0, w - 1)]
            }
        }
        val o = FloatArray(w * h)
        for (i in 0 until w) {
            var s = 0f
            for (j in -r..r) s += t[j.coerceIn(0, h - 1) * w + i]
            for (j in 0 until h) {
                o[j * w + i] = s / 49f
                s += t[(j + r + 1).coerceIn(0, h - 1) * w + i] - t[(j - r).coerceIn(0, h - 1) * w + i]
            }
        }
        return o
    }
}

/**
 * Astro stacking: frames are aligned on their stars (the sky turns during a long exposure), then averaged with
 * bright-outlier rejection (satellites, planes, hot pixels are not at the same place in every aligned frame), and the
 * result is lifted to the brightness of the whole exposure with a soft shoulder so stars do not clip.
 */
object AstroStack {
    private val LIN = FloatArray(256) { i ->
        val v = i / 255f
        if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    }
    private const val STEPS = 4096
    private val SRGB = IntArray(STEPS + 1) { i ->
        val l = i / STEPS.toFloat()
        val v = if (l <= 0.0031308f) l * 12.92f else 1.055f * l.pow(1f / 2.4f) - 0.055f
        (v * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    fun stack(frames: List<ByteArray>): Bitmap? {
        val n = frames.size
        if (n < 2) return null
        val (fw, fh) = boundsOf(frames[0]).let { it[0] to it[1] }
        if (fw <= 0 || fh <= 0) return null
        val sample = sampleFor(fw, fh, 1000)
        var sw = 0
        var sh = 0
        val stars = ArrayList<IntArray>(n)
        for (f in frames) {
            val t = smallLuma(f, sample) ?: return null
            if (sw == 0) { sw = t.second; sh = t.third }
            if (t.second != sw || t.third != sh) return null
            stars.add(starMap(t.first, sw, sh))
        }
        // alignment against the first frame, coarse (1/4 size, max-pooled so stars survive) then fine
        val cw = sw / 4
        val ch = sh / 4
        val refCoarse = pool4(stars[0], sw, sh, cw, ch)
        val shifts = IntArray(n * 2)
        for (i in 1 until n) {
            val oc = pool4(stars[i], sw, sh, cw, ch)
            val rc = min(12, min(cw, ch) / 4)
            var bx = 0
            var by = 0
            var best = -1L
            for (dy in -rc..rc) for (dx in -rc..rc) {
                val c = corr(refCoarse, oc, cw, ch, dx, dy, 1)
                if (c > best) { best = c; bx = dx; by = dy }
            }
            var fx = bx * 4
            var fy = by * 4
            var bestF = -1L
            var ox = fx
            var oy = fy
            for (dy in -3..3) for (dx in -3..3) {
                val c = corr(stars[0], stars[i], sw, sh, fx + dx, fy + dy, 2)
                if (c > bestF) { bestF = c; ox = fx + dx; oy = fy + dy }
            }
            shifts[i * 2] = ox * sample
            shifts[i * 2 + 1] = oy * sample
        }
        stars.clear()

        val readers = Array(n) { ShiftedReader(frames[it], fw, fh, shifts[it * 2], shifts[it * 2 + 1]) }
        val out = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        try {
            // strip height from a ~64 MB budget: per sub-pixel an int sum, an int clipped sum and a byte count
            val rowsBudget = (64L * 1024 * 1024 / (fw.toLong() * 3 * 9)).toInt().coerceIn(16, fh)
            val frame = IntArray(rowsBudget * fw)
            val sum = IntArray(rowsBudget * fw * 3)
            val sumC = IntArray(rowsBudget * fw * 3)
            val cnt = ByteArray(rowsBudget * fw * 3)
            val line = IntArray(rowsBudget * fw)
            val gain = min(8f, Math.sqrt(n.toDouble()).toFloat())
            var y0 = 0
            while (y0 < fh) {
                val rows = min(rowsBudget, fh - y0)
                val m = rows * fw * 3
                java.util.Arrays.fill(sum, 0, m, 0)
                java.util.Arrays.fill(sumC, 0, m, 0)
                java.util.Arrays.fill(cnt, 0, m, 0)
                // pass 1: plain mean
                for (i in 0 until n) {
                    if (!readers[i].read(y0, rows, frame)) return null
                    for (k in 0 until rows * fw) {
                        val p = frame[k]
                        val b = k * 3
                        sum[b] += (p shr 16) and 255
                        sum[b + 1] += (p shr 8) and 255
                        sum[b + 2] += p and 255
                    }
                }
                // pass 2: mean without the bright outliers (value above mean + 18 + 25% of the mean)
                for (i in 0 until n) {
                    if (!readers[i].read(y0, rows, frame)) return null
                    for (k in 0 until rows * fw) {
                        val p = frame[k]
                        val b = k * 3
                        for (c in 0 until 3) {
                            val v = (p shr (16 - 8 * c)) and 255
                            val mean = sum[b + c] / n
                            if (v <= mean + 18 + (mean shr 2)) {
                                sumC[b + c] += v
                                cnt[b + c]++
                            }
                        }
                    }
                }
                for (k in 0 until rows * fw) {
                    var argb = 0xFF shl 24
                    for (c in 0 until 3) {
                        val b = k * 3 + c
                        val cc = cnt[b].toInt()
                        val v = if (cc > 0) sumC[b] / cc else sum[b] / n
                        val lin = LIN[v.coerceIn(0, 255)] * gain
                        // soft shoulder: faint stars are lifted, bright ones do not clip
                        val shoulder = 1f - exp(-2f * lin)
                        argb = argb or (SRGB[(shoulder * STEPS).toInt().coerceIn(0, STEPS)] shl (16 - 8 * c))
                    }
                    line[k] = argb
                }
                out.setPixels(line, 0, fw, 0, y0, fw, rows)
                y0 += rows
            }
        } finally {
            readers.forEach { it.close() }
        }
        return out
    }

    /**
     * Removes light-pollution gradients: the sky background is estimated on a coarse grid (the dark 20% of every cell, so
     * stars and the Milky Way do not count), smoothed, and the part above the darkest cell is subtracted. Edited in place.
     */
    fun flatten(bmp: Bitmap) {
        val w = bmp.width
        val h = bmp.height
        val gx = 24
        val gy = 18
        val bg = Array(3) { FloatArray(gx * gy) }
        val row = IntArray(w)
        // sample every 6th pixel of every 6th row
        val cellW = w / gx.toFloat()
        val cellH = h / gy.toFloat()
        val cap = ((cellW / 6f).toInt() + 1) * ((cellH / 6f).toInt() + 1) + 4
        val buf = Array(3) { Array(gx * gy) { IntArray(cap) } }
        val cnt = IntArray(gx * gy)
        var y = 0
        while (y < h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            val cy = min(gy - 1, (y / cellH).toInt())
            var x = 0
            while (x < w) {
                val cx = min(gx - 1, (x / cellW).toInt())
                val ci = cy * gx + cx
                val n = cnt[ci]
                if (n < cap) {
                    val p = row[x]
                    buf[0][ci][n] = (p shr 16) and 255
                    buf[1][ci][n] = (p shr 8) and 255
                    buf[2][ci][n] = p and 255
                    cnt[ci] = n + 1
                }
                x += 6
            }
            y += 6
        }
        for (ci in 0 until gx * gy) {
            val n = cnt[ci]
            for (c in 0 until 3) {
                if (n == 0) { bg[c][ci] = 0f; continue }
                java.util.Arrays.sort(buf[c][ci], 0, n)
                bg[c][ci] = buf[c][ci][(n * 0.2f).toInt().coerceIn(0, n - 1)].toFloat()
            }
        }
        // smooth the grid, then keep the darkest value as the black level
        val sm = Array(3) { FloatArray(gx * gy) }
        var floor = 255f
        for (c in 0 until 3) {
            for (j in 0 until gy) for (i in 0 until gx) {
                var s = 0f
                var k = 0
                for (dj in -1..1) for (di in -1..1) {
                    val jj = j + dj
                    val ii = i + di
                    if (jj in 0 until gy && ii in 0 until gx) { s += bg[c][jj * gx + ii]; k++ }
                }
                sm[c][j * gx + i] = s / k
            }
            for (v in sm[c]) if (v < floor) floor = v
        }
        for (yy in 0 until h) {
            bmp.getPixels(row, 0, w, 0, yy, w, 1)
            val fy = ((yy + 0.5f) / cellH - 0.5f).coerceIn(0f, gy - 1f)
            val ja = fy.toInt()
            val jb = min(gy - 1, ja + 1)
            val wy = fy - ja
            for (xx in 0 until w) {
                val fx = ((xx + 0.5f) / cellW - 0.5f).coerceIn(0f, gx - 1f)
                val ia = fx.toInt()
                val ib = min(gx - 1, ia + 1)
                val wx = fx - ia
                val p = row[xx]
                var out = 0xFF shl 24
                for (c in 0 until 3) {
                    val t = sm[c][ja * gx + ia] + (sm[c][ja * gx + ib] - sm[c][ja * gx + ia]) * wx
                    val b = sm[c][jb * gx + ia] + (sm[c][jb * gx + ib] - sm[c][jb * gx + ia]) * wx
                    val local = t + (b - t) * wy
                    val v = (((p shr (16 - 8 * c)) and 255) - (local - floor) * 0.9f + 0.5f).toInt().coerceIn(0, 255)
                    out = out or (v shl (16 - 8 * c))
                }
                row[xx] = out
            }
            bmp.setPixels(row, 0, w, 0, yy, w, 1)
        }
    }

    /** Star-ish pixels: brightness above a local background, others zero. */
    private fun starMap(y: IntArray, w: Int, h: Int): IntArray {
        val o = IntArray(w * h)
        val bg = IntArray(w * h)
        // background = 9x9 box average using running sums over rows
        val r = 4
        val t = IntArray(w * h)
        for (j in 0 until h) {
            var s = 0
            for (i in -r..r) s += y[j * w + i.coerceIn(0, w - 1)]
            for (i in 0 until w) {
                t[j * w + i] = s
                s += y[j * w + (i + r + 1).coerceIn(0, w - 1)] - y[j * w + (i - r).coerceIn(0, w - 1)]
            }
        }
        for (i in 0 until w) {
            var s = 0
            for (j in -r..r) s += t[j.coerceIn(0, h - 1) * w + i]
            for (j in 0 until h) {
                bg[j * w + i] = s / 81
                s += t[(j + r + 1).coerceIn(0, h - 1) * w + i] - t[(j - r).coerceIn(0, h - 1) * w + i]
            }
        }
        for (k in 0 until w * h) {
            val d = y[k] - bg[k] - 12
            o[k] = if (d > 0) d else 0
        }
        return o
    }

    private fun pool4(a: IntArray, w: Int, h: Int, cw: Int, ch: Int): IntArray {
        val o = IntArray(cw * ch)
        for (j in 0 until ch) for (i in 0 until cw) {
            var m = 0
            for (dy in 0 until 4) for (dx in 0 until 4) {
                val v = a[min(h - 1, j * 4 + dy) * w + min(w - 1, i * 4 + dx)]
                if (v > m) m = v
            }
            o[j * cw + i] = m
        }
        return o
    }

    /** Sum of ref * other(shifted by dx, dy) over the picture, stepping [step] pixels. */
    private fun corr(ref: IntArray, other: IntArray, w: Int, h: Int, dx: Int, dy: Int, step: Int): Long {
        var s = 0L
        var y = 0
        while (y < h) {
            val oy = y + dy
            if (oy in 0 until h) {
                var x = 0
                while (x < w) {
                    val ox = x + dx
                    if (ox in 0 until w) {
                        val a = ref[y * w + x]
                        if (a != 0) s += a.toLong() * other[oy * w + ox]
                    }
                    x += step
                }
            }
            y += step
        }
        return s
    }
}

/**
 * Night mode merge for hand-held bursts: the frames are aligned to the middle one, then averaged with ghost rejection:
 * a pixel that differs a lot from the reference (something moved) gets little or no weight, so people and leaves do not
 * leave ghosts while the noise still drops by about the square root of the frame count.
 */
object NightStack {
    private const val STRIP_ROWS = 128

    fun merge(frames: List<ByteArray>): Bitmap? {
        val n = frames.size
        if (n < 2) return null
        val (fw, fh) = boundsOf(frames[0]).let { it[0] to it[1] }
        if (fw <= 0 || fh <= 0) return null
        val sample = sampleFor(fw, fh, 800)
        var sw = 0
        var sh = 0
        val grads = ArrayList<IntArray>(n)
        for (f in frames) {
            val t = smallLuma(f, sample) ?: return null
            if (sw == 0) { sw = t.second; sh = t.third }
            if (t.second != sw || t.third != sh) return null
            grads.add(HdrFusion.grad(t.first, sw, sh))
        }
        val ref = n / 2
        val shifts = IntArray(n * 2)
        for (i in 0 until n) {
            if (i == ref) continue
            val s = HdrFusion.align(grads[ref], grads[i], sw, sh)
            shifts[i * 2] = s[0] * sample
            shifts[i * 2 + 1] = s[1] * sample
        }
        grads.clear()
        val readers = Array(n) { ShiftedReader(frames[it], fw, fh, shifts[it * 2], shifts[it * 2 + 1]) }
        val out = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        try {
            val refPx = IntArray(STRIP_ROWS * fw)
            val cur = IntArray(STRIP_ROWS * fw)
            val acc = FloatArray(STRIP_ROWS * fw * 3)
            val wsum = FloatArray(STRIP_ROWS * fw)
            val line = IntArray(STRIP_ROWS * fw)
            var y0 = 0
            while (y0 < fh) {
                val rows = min(STRIP_ROWS, fh - y0)
                val m = rows * fw
                if (!readers[ref].read(y0, rows, refPx)) return null
                for (k in 0 until m) {
                    val p = refPx[k]
                    acc[k * 3] = ((p shr 16) and 255).toFloat()
                    acc[k * 3 + 1] = ((p shr 8) and 255).toFloat()
                    acc[k * 3 + 2] = (p and 255).toFloat()
                    wsum[k] = 1f
                }
                for (i in 0 until n) {
                    if (i == ref) continue
                    if (!readers[i].read(y0, rows, cur)) continue
                    for (k in 0 until m) {
                        val p = cur[k]
                        val r = (p shr 16) and 255
                        val g = (p shr 8) and 255
                        val b = p and 255
                        val q = refPx[k]
                        val d = (Math.abs(r - ((q shr 16) and 255)) + Math.abs(g - ((q shr 8) and 255)) + Math.abs(b - (q and 255))) / 3
                        // full weight for noise-sized differences, fading to none for real changes (movement)
                        val wgt = if (d <= 14) 1f else if (d >= 48) 0f else (48 - d) / 34f
                        if (wgt > 0f) {
                            acc[k * 3] += r * wgt
                            acc[k * 3 + 1] += g * wgt
                            acc[k * 3 + 2] += b * wgt
                            wsum[k] += wgt
                        }
                    }
                }
                for (k in 0 until m) {
                    val inv = 1f / wsum[k]
                    line[k] = (0xFF shl 24) or
                        ((acc[k * 3] * inv + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                        ((acc[k * 3 + 1] * inv + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                        (acc[k * 3 + 2] * inv + 0.5f).toInt().coerceIn(0, 255)
                }
                out.setPixels(line, 0, fw, 0, y0, fw, rows)
                y0 += rows
            }
        } finally {
            readers.forEach { it.close() }
        }
        return out
    }
}
