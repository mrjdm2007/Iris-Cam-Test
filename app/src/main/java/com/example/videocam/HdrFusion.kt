package com.example.videocam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Mertens exposure fusion (Mertens, Kautz, Van Reeth 2007) for bracketed photos.
 *
 * Every frame gets a per-pixel weight = contrast x saturation x well-exposedness. The weights are normalised and the
 * frames are blended in the Laplacian-pyramid domain with Gaussian-pyramid weights, so each spatial frequency band is
 * mixed over its own scale. That is what keeps the result free of halos and visible seams: coarse brightness
 * changes are blended over large areas, fine texture over small ones.
 *
 * Memory: the pyramid blend runs on a reduced copy (about 1 MP). The finest pyramid level(s) are then rebuilt at full
 * resolution, band by band, from the same smoothly-upsampled weights, so the saved photo keeps the full detail of
 * the best-exposed frame at every pixel (dark frame in the sky, bright frame in the shadows).
 *
 * Frames are expected upright and in the order dark ... bright. Returns null if the frames are unusable.
 */
object HdrFusion {
    private const val SIGMA = 0.2f
    private const val BAND = 128

    private class Img(val w: Int, val h: Int, val c: Array<FloatArray>) {
        constructor(w: Int, h: Int) : this(w, h, Array(3) { FloatArray(w * h) })
    }

    fun merge(jpegs: List<ByteArray>): Bitmap? {
        val n = jpegs.size
        if (n < 2) return null
        return try { fuse(jpegs) } catch (_: OutOfMemoryError) { null } catch (_: Exception) { null }
    }

    private fun fuse(jpegs: List<ByteArray>): Bitmap? {
        val n = jpegs.size
        val dec = Array(n) { BitmapRegionDecoder.newInstance(jpegs[it], 0, jpegs[it].size, false) ?: return null }
        try {
            val fw = dec[0].width
            val fh = dec[0].height
            if (fw < 64 || fh < 64 || dec.any { it.width != fw || it.height != fh }) return null

            // ---- 1. hand-shake alignment on small copies (reference = the second frame, the metered exposure) ----
            val ref = min(1, n - 1)
            var sample = 1
            while (max(fw, fh) / sample > 640) sample *= 2
            val lums = ArrayList<IntArray>()
            var sw = 0; var sh = 0
            for (j in jpegs) {
                val o = BitmapFactory.Options().apply { inSampleSize = sample }
                val b = BitmapFactory.decodeByteArray(j, 0, j.size, o) ?: return null
                sw = b.width; sh = b.height
                val px = IntArray(sw * sh); b.getPixels(px, 0, sw, 0, 0, sw, sh); b.recycle()
                lums.add(IntArray(px.size) { i -> val p = px[i]; (77 * ((p shr 16) and 255) + 150 * ((p shr 8) and 255) + 29 * (p and 255)) shr 8 })
            }
            val gRef = grad(lums[ref], sw, sh)
            val ox = IntArray(n); val oy = IntArray(n)
            for (k in 0 until n) if (k != ref) {
                val s = align(gRef, grad(lums[k], sw, sh), sw, sh)
                ox[k] = s[0] * (fw / sw.toFloat()).let { Math.round(it) }
                oy[k] = s[1] * (fh / sh.toFloat()).let { Math.round(it) }
            }

            // ---- 2. reduced copies (box average, aligned) ----
            var f = 1
            while ((fw / f) * (fh / f) > 1_100_000) f++
            val lw = (fw + f - 1) / f
            val lh = (fh + f - 1) / f
            val low = Array(n) { Img(lw, lh) }
            val rows = IntArray(fw)
            val acc = Array(3) { FloatArray(lw) }
            for (k in 0 until n) {
                val reader = BandReader(dec[k], fw, fh, oy[k])
                for (ly in 0 until lh) {
                    for (a in acc) a.fill(0f)
                    var cnt = 0
                    for (sy in ly * f until min(fh, (ly + 1) * f)) {
                        reader.row(sy, rows)
                        for (x in 0 until fw) {
                            val p = rows[(x + ox[k]).coerceIn(0, fw - 1)]
                            val lx = x / f
                            acc[0][lx] += ((p shr 16) and 255).toFloat()
                            acc[1][lx] += ((p shr 8) and 255).toFloat()
                            acc[2][lx] += (p and 255).toFloat()
                        }
                        cnt++
                    }
                    for (lx in 0 until lw) {
                        val wpx = min(f, fw - lx * f) * cnt
                        for (ch in 0..2) low[k].c[ch][ly * lw + lx] = acc[ch][lx] / (255f * wpx)
                    }
                }
                reader.close()
            }

            // ---- 3. Mertens weights on the reduced copies ----
            val wts = Array(n) { weights(low[it]) }
            normalise(wts)

            // ---- 4. pyramid blend (low res) ----
            val fusedLow = pyramidBlend(low, wts)

            // ---- 5. full resolution: coarse result from the pyramid, finest band re-blended per pixel ----
            // smooth the finest weights a little so no pixel-level weight noise reaches the full-res detail band
            val wSmooth = Array(n) { blur5(blur5(wts[it].c[0], lw, lh), lw, lh) }
            val out = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
            val readers = Array(n) { BandReader(dec[it], fw, fh, oy[it]) }
            val frame = Array(n) { IntArray(fw) }
            val wk = FloatArray(n)
            val outRow = IntArray(fw)
            val xi = IntArray(fw); val xf = FloatArray(fw)
            for (x in 0 until fw) {
                val fx = ((x + 0.5f) / f - 0.5f).coerceIn(0f, lw - 1.0001f)
                xi[x] = fx.toInt(); xf[x] = fx - xi[x]
            }
            for (y in 0 until fh) {
                val fy = ((y + 0.5f) / f - 0.5f).coerceIn(0f, lh - 1.0001f)
                val yi = fy.toInt(); val yf = fy - yi
                for (k in 0 until n) readers[k].row(y, frame[k])
                for (x in 0 until fw) {
                    val a = yi * lw + xi[x]
                    val fxx = xf[x]
                    val w00 = (1f - fxx) * (1f - yf); val w10 = fxx * (1f - yf); val w01 = (1f - fxx) * yf; val w11 = fxx * yf
                    var r = bil(fusedLow.c[0], a, lw, w00, w10, w01, w11)
                    var g = bil(fusedLow.c[1], a, lw, w00, w10, w01, w11)
                    var b = bil(fusedLow.c[2], a, lw, w00, w10, w01, w11)
                    var wsum = 0f
                    for (k in 0 until n) { wk[k] = bil(wSmooth[k], a, lw, w00, w10, w01, w11); wsum += wk[k] }
                    if (wsum < 1e-6f) wsum = 1f
                    for (k in 0 until n) {
                        val p = frame[k][(x + ox[k]).coerceIn(0, fw - 1)]
                        val d = wk[k] / wsum
                        r += d * (((p shr 16) and 255) / 255f - bil(low[k].c[0], a, lw, w00, w10, w01, w11))
                        g += d * (((p shr 8) and 255) / 255f - bil(low[k].c[1], a, lw, w00, w10, w01, w11))
                        b += d * ((p and 255) / 255f - bil(low[k].c[2], a, lw, w00, w10, w01, w11))
                    }
                    outRow[x] = finish(r, g, b)
                }
                out.setPixels(outRow, 0, fw, 0, y, fw, 1)
            }
            readers.forEach { it.close() }
            return out
        } finally {
            dec.forEach { runCatching { it.recycle() } }
        }
    }

    /** Gentle finishing: Mertens output is flat by nature, so add a soft S-curve and a touch of colour. Mid-grey stays put. */
    private fun finish(r0: Float, g0: Float, b0: Float): Int {
        var r = r0.coerceIn(0f, 1f); var g = g0.coerceIn(0f, 1f); var b = b0.coerceIn(0f, 1f)
        val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val s = l * l * (3f - 2f * l)
        val l2 = l * 0.7f + s * 0.3f
        val k = if (l > 0.002f) l2 / l else 1f
        r *= k; g *= k; b *= k
        val l3 = 0.2126f * r + 0.7152f * g + 0.0722f * b
        r = l3 + (r - l3) * 1.06f; g = l3 + (g - l3) * 1.06f; b = l3 + (b - l3) * 1.06f
        return (0xFF shl 24) or ((r.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 16) or
            ((g.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 8) or (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    }

    private fun bil(a: FloatArray, i: Int, w: Int, w00: Float, w10: Float, w01: Float, w11: Float): Float =
        a[i] * w00 + a[i + 1] * w10 + a[i + w] * w01 + a[i + w + 1] * w11

    /** Reads full-resolution rows of one frame through a small band cache, with the vertical alignment shift applied. */
    private class BandReader(val dec: BitmapRegionDecoder, val w: Int, val h: Int, val dy: Int) {
        private var top = -1
        private var bottom = -1
        private var buf: IntArray? = null
        fun row(y: Int, out: IntArray) {
            val yy = (y + dy).coerceIn(0, h - 1)
            if (buf == null || yy < top || yy >= bottom) {
                top = (yy / BAND) * BAND
                bottom = min(h, top + BAND)
                val bmp = dec.decodeRegion(Rect(0, top, w, bottom), BitmapFactory.Options()) ?: throw IllegalStateException("band decode failed")
                val b = buf?.takeIf { it.size >= w * (bottom - top) } ?: IntArray(w * BAND)
                bmp.getPixels(b, 0, w, 0, 0, w, bottom - top)
                bmp.recycle()
                buf = b
            }
            System.arraycopy(buf!!, (yy - top) * w, out, 0, w)
        }
        fun close() { buf = null }
    }

    /** contrast x saturation x well-exposedness, all exponents 1 as in the paper. */
    private fun weights(im: Img): Img {
        val w = im.w; val h = im.h
        val out = FloatArray(w * h)
        val gray = FloatArray(w * h) { 0.299f * im.c[0][it] + 0.587f * im.c[1][it] + 0.114f * im.c[2][it] }
        val inv = 1f / (2f * SIGMA * SIGMA)
        for (y in 0 until h) {
            val yu = max(0, y - 1); val yd = min(h - 1, y + 1)
            for (x in 0 until w) {
                val i = y * w + x
                val xl = max(0, x - 1); val xr = min(w - 1, x + 1)
                val con = abs(4f * gray[i] - gray[y * w + xl] - gray[y * w + xr] - gray[yu * w + x] - gray[yd * w + x])
                val r = im.c[0][i]; val g = im.c[1][i]; val b = im.c[2][i]
                val mu = (r + g + b) / 3f
                val sat = sqrt(((r - mu) * (r - mu) + (g - mu) * (g - mu) + (b - mu) * (b - mu)) / 3f)
                val we = exp(-(r - .5f) * (r - .5f) * inv) * exp(-(g - .5f) * (g - .5f) * inv) * exp(-(b - .5f) * (b - .5f) * inv)
                // the small floors let flat areas follow exposure alone instead of amplifying noise
                out[i] = (con + 0.02f) * (sat + 0.05f) * we + 1e-9f
            }
        }
        return Img(w, h, arrayOf(out, out, out))
    }

    private fun normalise(w: Array<Img>) {
        val n = w[0].w * w[0].h
        for (i in 0 until n) {
            var s = 0f
            for (k in w.indices) s += w[k].c[0][i]
            for (k in w.indices) w[k].c[0][i] /= s
        }
    }

    private fun pyramidBlend(imgs: Array<Img>, wts: Array<Img>): Img {
        val w0 = imgs[0].w; val h0 = imgs[0].h
        var levels = 1
        run { var m = min(w0, h0); while (m > 24 && levels < 8) { m = (m + 1) / 2; levels++ } }
        val acc = ArrayList<Img>()
        for (k in imgs.indices) {
            val gi = gaussian(imgs[k], levels)
            val gw = gaussian1(wts[k].c[0], w0, h0, levels)
            for (l in 0 until levels) {
                val g = gi[l]
                val lap = if (l == levels - 1) g else {
                    val up = Array(3) { ch -> upsample(gi[l + 1].c[ch], gi[l + 1].w, gi[l + 1].h, g.w, g.h) }
                    Img(g.w, g.h, Array(3) { ch -> FloatArray(g.w * g.h) { g.c[ch][it] - up[ch][it] } })
                }
                if (acc.size <= l) acc.add(Img(g.w, g.h))
                val a = acc[l]
                val wl = gw[l]
                for (ch in 0..2) { val ac = a.c[ch]; val lc = lap.c[ch]; for (i in ac.indices) ac[i] += wl[i] * lc[i] }
            }
        }
        var cur = acc[levels - 1]
        for (l in levels - 2 downTo 0) {
            val t = acc[l]
            val up = Array(3) { ch -> upsample(cur.c[ch], cur.w, cur.h, t.w, t.h) }
            cur = Img(t.w, t.h, Array(3) { ch -> FloatArray(t.w * t.h) { t.c[ch][it] + up[ch][it] } })
        }
        return cur
    }

    private fun gaussian(im: Img, levels: Int): List<Img> {
        val out = ArrayList<Img>(); out.add(im)
        for (l in 1 until levels) {
            val p = out.last()
            val dw = (p.w + 1) / 2; val dh = (p.h + 1) / 2
            out.add(Img(dw, dh, Array(3) { down(p.c[it], p.w, p.h) }))
        }
        return out
    }

    private fun gaussian1(a: FloatArray, w: Int, h: Int, levels: Int): List<FloatArray> {
        val out = ArrayList<FloatArray>(); out.add(a)
        var cw = w; var ch = h
        for (l in 1 until levels) { out.add(down(out.last(), cw, ch)); cw = (cw + 1) / 2; ch = (ch + 1) / 2 }
        return out
    }

    private val K = floatArrayOf(1f / 16, 4f / 16, 6f / 16, 4f / 16, 1f / 16)

    private fun blur5(a: FloatArray, w: Int, h: Int): FloatArray {
        val t = FloatArray(w * h); val o = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (k in -2..2) s += K[k + 2] * a[y * w + (x + k).coerceIn(0, w - 1)]
            t[y * w + x] = s
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (k in -2..2) s += K[k + 2] * t[(y + k).coerceIn(0, h - 1) * w + x]
            o[y * w + x] = s
        }
        return o
    }

    private fun down(a: FloatArray, w: Int, h: Int): FloatArray {
        val b = blur5(a, w, h)
        val dw = (w + 1) / 2; val dh = (h + 1) / 2
        val o = FloatArray(dw * dh)
        for (y in 0 until dh) for (x in 0 until dw) o[y * dw + x] = b[min(h - 1, y * 2) * w + min(w - 1, x * 2)]
        return o
    }

    private fun upsample(a: FloatArray, w: Int, h: Int, tw: Int, th: Int): FloatArray {
        val o = FloatArray(tw * th)
        val sx = w.toFloat() / tw; val sy = h.toFloat() / th
        for (y in 0 until th) {
            val fy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, h - 1f); val y0 = fy.toInt(); val y1 = min(h - 1, y0 + 1); val wy = fy - y0
            for (x in 0 until tw) {
                val fx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, w - 1f); val x0 = fx.toInt(); val x1 = min(w - 1, x0 + 1); val wx = fx - x0
                o[y * tw + x] = (a[y0 * w + x0] * (1 - wx) + a[y0 * w + x1] * wx) * (1 - wy) + (a[y1 * w + x0] * (1 - wx) + a[y1 * w + x1] * wx) * wy
            }
        }
        return o
    }

    internal fun grad(y: IntArray, w: Int, h: Int): IntArray {
        val g = IntArray(w * h)
        for (j in 1 until h - 1) for (i in 1 until w - 1) {
            val k = j * w + i
            g[k] = abs(y[k + 1] - y[k - 1]) + abs(y[k + w] - y[k - w])
        }
        return g
    }

    /** Shift (in small-image pixels) to read [other] at so it lines up with [ref]. Brightness-normalised gradient SAD. */
    internal fun align(ref: IntArray, other: IntArray, w: Int, h: Int): IntArray {
        var sr = 1L; var so = 1L
        for (i in ref.indices) { sr += ref[i]; so += other[i] }
        val norm = sr.toFloat() / so.toFloat()
        val r = min(8, min(w, h) / 8)
        var bx = 0; var by = 0; var best = Long.MAX_VALUE
        for (dy in -r..r) for (dx in -r..r) {
            var sad = 0L
            var y = r
            while (y < h - r) {
                var x = r
                val row = y * w
                val rowO = (y + dy) * w + dx
                while (x < w - r) { sad += abs(ref[row + x] - (other[rowO + x] * norm).toInt()); x += 2 }
                y += 2
            }
            if (sad < best) { best = sad; bx = dx; by = dy }
        }
        return intArrayOf(bx, by)
    }
}
