package com.example.videocam

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * HDR mode AI stages, run one after the other on the merged full-resolution frame:
 *  1. NAFNet (SIDD, width 32, fp16) denoise in overlapping 256x256 tiles - only when ISO >= 200;
 *  2. Zero-DCE (512x512, fp16) low-light curve estimation - its 512x512 result becomes a gain map that is
 *     upsampled to full resolution and applied in linear light, protecting highlights.
 * Models are looked up in the app's private "models" folder (Tools > HDR AI models > Import) and then in assets/.
 */
object HdrAi {
    const val NAFNET_FILE = "nafnet_sidd_width32_fp16.tflite"
    const val ZERODCE_FILE = "zerodce_512_fp16.tflite"
    const val NAF_MIN_ISO = 200
    private const val OVERLAP = 32

    private fun dir(ctx: Context) = File(ctx.filesDir, "models").also { it.mkdirs() }

    fun hasNafnet(ctx: Context) = find(ctx, NAFNET_FILE)
    fun hasZeroDce(ctx: Context) = find(ctx, ZERODCE_FILE)

    private fun find(ctx: Context, name: String): Boolean {
        if (File(dir(ctx), name).let { it.isFile && it.length() > 1024 }) return true
        return try {
            ctx.assets.open(name).use { true }
        } catch (_: Throwable) {
            false
        }
    }

    /** Copies picked .tflite files into the private models folder (matched by file name). Returns how many were stored. */
    fun importModels(ctx: Context, uris: List<Uri>): Int {
        var n = 0
        for (u in uris) {
            try {
                var name = ""
                ctx.contentResolver.query(u, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (i >= 0) name = c.getString(i) ?: ""
                    }
                }
                val lower = name.lowercase()
                val target = when {
                    lower.contains("nafnet") -> NAFNET_FILE
                    lower.contains("zerodce") || lower.contains("zero_dce") || lower.contains("zero-dce") -> ZERODCE_FILE
                    else -> continue
                }
                val tmp = File(dir(ctx), "$target.part")
                ctx.contentResolver.openInputStream(u)?.use { ins -> tmp.outputStream().use { ins.copyTo(it) } } ?: continue
                val dst = File(dir(ctx), target)
                dst.delete()
                if (tmp.renameTo(dst)) n++
            } catch (_: Throwable) {
            }
        }
        return n
    }

    private fun load(ctx: Context, name: String, threads: Int): Interpreter? = try {
        val f = File(dir(ctx), name)
        val bytes: ByteArray = if (f.isFile) f.readBytes() else ctx.assets.open(name).use { it.readBytes() }
        val bb = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        bb.put(bytes)
        bb.rewind()
        Interpreter(bb, Interpreter.Options().setNumThreads(threads))
    } catch (_: Throwable) {
        null
    }

    /** Result of the whole chain. [note] explains skipped stages (missing model, too hot, out of time). */
    class Result(val bitmap: Bitmap, val note: String?)

    /**
     * Light, time-boxed enhancement of the merged frame [src] (consumed). Order:
     *  1. denoise on a reduced copy (about 1000 px long side, so NAFNet only needs ~20 tiles instead of ~250) and add
     *     the difference back at full size (removes colour blotches and low-frequency noise without touching detail);
     *     without the model, or when the phone is hot, a cheap chroma-only blur is used instead;
     *  2. Zero-DCE 512x512 gain map, upsampled to full size, for shadow recovery (never lifts highlights);
     *  3. a soft shoulder on the brightest tones, for cleaner highlights.
     * [budgetMs] is the total time the AI stages may use; stages that would not fit are skipped.
     */
    fun run(ctx: Context, src: Bitmap, iso: Int, hot: Boolean, budgetMs: Long, progress: (stage: String, frac: Float) -> Unit): Result {
        val notes = ArrayList<String>()
        val t0 = System.nanoTime()
        val deadline = t0 + budgetMs * 1_000_000L
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        src.recycle()
        val oldPrio = android.os.Process.getThreadPriority(android.os.Process.myTid())
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) // keep the UI and camera smooth
        val threads = minOf(3, Perf.analysisThreads())
        try {
            // ---- 1. denoise ----
            var naf: Interpreter? = null
            if (iso >= NAF_MIN_ISO && !hot) {
                naf = load(ctx, NAFNET_FILE, threads)
                if (naf == null) notes.add("NAFNet model missing: light denoise only")
            } else if (iso >= NAF_MIN_ISO && hot) {
                notes.add("phone is warm: light denoise only")
            }
            try {
                val ok = denoiseReduced(px, w, h, naf, deadline) { progress("Denoise", it) }
                if (!ok) notes.add("denoise ran out of time: light denoise used")
            } catch (t: Throwable) {
                notes.add("denoise failed (${t.message})")
            } finally {
                naf?.close()
            }
            // ---- 2. shadow recovery ----
            if (System.nanoTime() < deadline) {
                val dce = load(ctx, ZERODCE_FILE, threads)
                if (dce == null) notes.add("Zero-DCE model missing: no extra shadow lift") else {
                    try {
                        zeroDceGain(dce, px, w, h) { progress("Shadows", it) }
                    } catch (t: Throwable) {
                        notes.add("Zero-DCE failed (${t.message})")
                    } finally {
                        dce.close()
                    }
                }
            } else notes.add("out of time: shadow lift skipped")
            // ---- 3. cleaner highlights ----
            shoulder(px)
        } finally {
            android.os.Process.setThreadPriority(oldPrio)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return Result(out, if (notes.isEmpty()) null else notes.joinToString("; "))
    }

    // ------------------------------------------------------------------------------------------------------------

    private class Io(val nchw: Boolean, val size: Int, val channelsOut: Int, val outNchw: Boolean, val outH: Int, val outW: Int)

    private fun ioOf(interp: Interpreter): Io {
        val s = interp.getInputTensor(0).shape()
        if (interp.getInputTensor(0).dataType() != DataType.FLOAT32) throw IllegalStateException("model input is not float32")
        if (interp.getOutputTensor(0).dataType() != DataType.FLOAT32) throw IllegalStateException("model output is not float32")
        val nchw = s.size == 4 && s[1] == 3 && s[3] != 3
        val o = interp.getOutputTensor(0).shape()
        val outNchw = o.size == 4 && o[1] in intArrayOf(3, 24) && o[3] !in intArrayOf(3, 24)
        val oc = if (outNchw) o[1] else o[3]
        val oh = if (outNchw) o[2] else o[1]
        val ow = if (outNchw) o[3] else o[2]
        val size = if (nchw) s[2] else s[1]
        return Io(nchw, size, oc, outNchw, oh, ow)
    }

    /**
     * Denoises [px] (full size, edited in place) through a reduced copy. Returns false when NAFNet could not finish in
     * time (the chroma-only fallback was used instead).
     */
    private fun denoiseReduced(px: IntArray, w: Int, h: Int, naf: Interpreter?, deadline: Long, progress: (Float) -> Unit): Boolean {
        val f = maxOf(2, Math.ceil(maxOf(w, h) / 1100.0).toInt())
        val sw = w / f
        val sh = h / f
        if (sw < 8 || sh < 8) return true
        // area-averaged reduced copy
        val small = IntArray(sw * sh)
        for (y in 0 until sh) {
            for (x in 0 until sw) {
                var r = 0; var g = 0; var b = 0
                val x0 = x * f; val y0 = y * f
                for (dy in 0 until f) {
                    val row = (y0 + dy) * w + x0
                    for (dx in 0 until f) {
                        val p = px[row + dx]
                        r += (p shr 16) and 255; g += (p shr 8) and 255; b += p and 255
                    }
                }
                val n = f * f
                small[y * sw + x] = (0xFF shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
            }
        }
        progress(0.1f)
        var den: IntArray? = null
        var ok = true
        if (naf != null) {
            den = nafnetTiles(naf, small, sw, sh, deadline) { progress(0.1f + 0.7f * it) }
            if (den == null) ok = false
        }
        if (den == null) den = chromaBlur(small, sw, sh)
        progress(0.85f)
        // add the difference (denoised - original) back at full size with bilinear upsampling
        val xa = IntArray(w); val xb = IntArray(w); val wx = FloatArray(w)
        for (x in 0 until w) {
            val fx = ((x + 0.5f) / f - 0.5f).coerceIn(0f, sw - 1f)
            xa[x] = fx.toInt(); xb[x] = min(sw - 1, xa[x] + 1); wx[x] = fx - xa[x]
        }
        for (y in 0 until h) {
            val fy = ((y + 0.5f) / f - 0.5f).coerceIn(0f, sh - 1f)
            val ya = fy.toInt(); val yb = min(sh - 1, ya + 1); val wy = fy - ya
            val ra = ya * sw; val rb = yb * sw
            val row = y * w
            for (x in 0 until w) {
                val a = xa[x]; val b = xb[x]; val ww = wx[x]
                var outP = 0xFF shl 24
                for (c in 0..2) {
                    val sh8 = 16 - 8 * c
                    val d00 = ((den[ra + a] shr sh8) and 255) - ((small[ra + a] shr sh8) and 255)
                    val d01 = ((den[ra + b] shr sh8) and 255) - ((small[ra + b] shr sh8) and 255)
                    val d10 = ((den[rb + a] shr sh8) and 255) - ((small[rb + a] shr sh8) and 255)
                    val d11 = ((den[rb + b] shr sh8) and 255) - ((small[rb + b] shr sh8) and 255)
                    val top = d00 + (d01 - d00) * ww
                    val bot = d10 + (d11 - d10) * ww
                    val d = top + (bot - top) * wy
                    val v = (((px[row + x] shr sh8) and 255) + d + 0.5f).toInt().coerceIn(0, 255)
                    outP = outP or (v shl sh8)
                }
                px[row + x] = outP
            }
        }
        progress(1f)
        return ok
    }

    /** Cheap fallback: blur only the colour (Cb/Cr) of the reduced copy, keep its brightness detail. */
    private fun chromaBlur(src: IntArray, w: Int, h: Int): IntArray {
        val n = w * h
        val yP = IntArray(n); val cb = IntArray(n); val cr = IntArray(n)
        for (i in 0 until n) {
            val p = src[i]
            val r = (p shr 16) and 255; val g = (p shr 8) and 255; val b = p and 255
            yP[i] = (77 * r + 150 * g + 29 * b) shr 8
            cb[i] = b - yP[i]
            cr[i] = r - yP[i]
        }
        val rad = 2
        val tmp = IntArray(n)
        for (plane in arrayOf(cb, cr)) {
            for (y in 0 until h) {
                var s = 0
                for (i in -rad..rad) s += plane[y * w + i.coerceIn(0, w - 1)]
                for (x in 0 until w) {
                    tmp[y * w + x] = s
                    s += plane[y * w + (x + rad + 1).coerceIn(0, w - 1)] - plane[y * w + (x - rad).coerceIn(0, w - 1)]
                }
            }
            for (x in 0 until w) {
                var s = 0
                for (j in -rad..rad) s += tmp[j.coerceIn(0, h - 1) * w + x]
                for (y in 0 until h) {
                    plane[y * w + x] = s / 25
                    s += tmp[(y + rad + 1).coerceIn(0, h - 1) * w + x] - tmp[(y - rad).coerceIn(0, h - 1) * w + x]
                }
            }
        }
        val out = IntArray(n)
        for (i in 0 until n) {
            val r = (yP[i] + cr[i]).coerceIn(0, 255)
            val b = (yP[i] + cb[i]).coerceIn(0, 255)
            // g from y = 0.30 r + 0.59 g + 0.11 b
            val g = ((yP[i] * 256 - 77 * r - 29 * b) / 150).coerceIn(0, 255)
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    /** NAFNet over overlapping square tiles of [px] (w x h). Returns null when [deadline] (nanoTime) passes. */
    private fun nafnetTiles(interp: Interpreter, px: IntArray, w: Int, h: Int, deadline: Long, progress: (Float) -> Unit): IntArray? {
        val io = ioOf(interp)
        val t = io.size
        if (w < t || h < t) return null
        val out = px.copyOf()
        val stride = t - OVERLAP
        val xs = ArrayList<Int>()
        var x = 0
        while (true) { xs.add(min(x, w - t)); if (x + t >= w) break; x += stride }
        val ys = ArrayList<Int>()
        var y = 0
        while (true) { ys.add(min(y, h - t)); if (y + t >= h) break; y += stride }
        val inBuf = ByteBuffer.allocateDirect(4 * 3 * t * t).order(ByteOrder.nativeOrder())
        val outBuf = ByteBuffer.allocateDirect(4 * 3 * t * t).order(ByteOrder.nativeOrder())
        val plane = t * t
        val total = xs.size * ys.size
        var done = 0
        for (yi in ys.indices) {
            val y0 = ys[yi]
            for (xi in xs.indices) {
                if (System.nanoTime() > deadline) return null
                val x0 = xs[xi]
                inBuf.rewind()
                if (io.nchw) {
                    val fb = inBuf.asFloatBuffer()
                    for (c in 0 until 3) for (yy in 0 until t) {
                        val row = (y0 + yy) * w + x0
                        for (xx in 0 until t) fb.put(plane * c + yy * t + xx, ((px[row + xx] shr (16 - 8 * c)) and 255) / 255f)
                    }
                } else {
                    for (yy in 0 until t) {
                        val row = (y0 + yy) * w + x0
                        for (xx in 0 until t) {
                            val p = px[row + xx]
                            inBuf.putFloat(((p shr 16) and 255) / 255f)
                            inBuf.putFloat(((p shr 8) and 255) / 255f)
                            inBuf.putFloat((p and 255) / 255f)
                        }
                    }
                }
                inBuf.rewind(); outBuf.rewind()
                interp.run(inBuf, outBuf)
                outBuf.rewind()
                val of = outBuf.asFloatBuffer()
                val hasL = xi > 0
                val hasT = yi > 0
                for (yy in 0 until t) {
                    val ay = if (hasT && yy < OVERLAP) (yy + 0.5f) / OVERLAP else 1f
                    val row = (y0 + yy) * w + x0
                    for (xx in 0 until t) {
                        val ax = if (hasL && xx < OVERLAP) (xx + 0.5f) / OVERLAP else 1f
                        val a = ax * ay
                        val r: Float; val g: Float; val b: Float
                        if (io.outNchw) {
                            r = of.get(yy * t + xx); g = of.get(plane + yy * t + xx); b = of.get(2 * plane + yy * t + xx)
                        } else {
                            val i = (yy * t + xx) * 3
                            r = of.get(i); g = of.get(i + 1); b = of.get(i + 2)
                        }
                        val nr = (r * 255f + 0.5f).toInt().coerceIn(0, 255)
                        val ng = (g * 255f + 0.5f).toInt().coerceIn(0, 255)
                        val nb = (b * 255f + 0.5f).toInt().coerceIn(0, 255)
                        val old = out[row + xx]
                        if (a >= 0.999f) {
                            out[row + xx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                        } else {
                            val oR = (old shr 16) and 255; val oG = (old shr 8) and 255; val oB = old and 255
                            out[row + xx] = (0xFF shl 24) or
                                ((oR + (nr - oR) * a).roundToInt().coerceIn(0, 255) shl 16) or
                                ((oG + (ng - oG) * a).roundToInt().coerceIn(0, 255) shl 8) or
                                (oB + (nb - oB) * a).roundToInt().coerceIn(0, 255)
                        }
                    }
                }
                done++
                if (done % 4 == 0 || done == total) progress(done.toFloat() / total)
            }
        }
        return out
    }

    private val toLin = FloatArray(256) { v ->
        val c = v / 255f
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }
    private const val LIN_STEPS = 4096
    private val toSrgb = IntArray(LIN_STEPS + 1) { i ->
        val l = i / LIN_STEPS.toFloat()
        val c = if (l <= 0.0031308f) l * 12.92f else 1.055f * l.pow(1f / 2.4f) - 0.055f
        (c * 255f + 0.5f).toInt().coerceIn(0, 255)
    }

    /** Soft shoulder: tones above ~80% are compressed smoothly so highlights roll off instead of clipping harshly. */
    private fun shoulder(px: IntArray) {
        val scale = FloatArray(256) { y ->
            if (y <= 204 || y == 0) 1f else {
                val yn = y / 255f
                val knee = 0.8f
                val mapped = knee + (1f - knee) * (1f - Math.exp((-(yn - knee) / (1f - knee)).toDouble()).toFloat())
                (mapped / yn).coerceIn(0.5f, 1f)
            }
        }
        for (i in px.indices) {
            val p = px[i]
            val r = (p shr 16) and 255; val g = (p shr 8) and 255; val b = p and 255
            val y = (77 * r + 150 * g + 29 * b) shr 8
            if (y <= 204) continue
            val s = scale[y]
            px[i] = (0xFF shl 24) or ((r * s).toInt().coerceIn(0, 255) shl 16) or ((g * s).toInt().coerceIn(0, 255) shl 8) or (b * s).toInt().coerceIn(0, 255)
        }
    }

    /**
     * Runs Zero-DCE on a 512x512 copy, turns its result into a smooth per-pixel gain (enhanced / original luma),
     * upsamples that gain bilinearly to full resolution and multiplies it into [px] in linear light.
     * Highlights are protected: the gain fades to 1 above ~60-95% luma, and it never exceeds 3x.
     */
    private fun zeroDceGain(interp: Interpreter, px: IntArray, w: Int, h: Int, progress: (Float) -> Unit) {
        val io = ioOf(interp)
        val n = io.size
        // 512x512 copy by area-averaging (box filter): cheap and alias-free
        val small = FloatArray(n * n * 3)
        val cnt = IntArray(n * n)
        for (y in 0 until h) {
            val sy = min(n - 1, (y.toLong() * n / h).toInt())
            val row = y * w
            for (x in 0 until w) {
                val sx = min(n - 1, (x.toLong() * n / w).toInt())
                val p = px[row + x]
                val i = sy * n + sx
                small[i * 3] += ((p shr 16) and 255).toFloat()
                small[i * 3 + 1] += ((p shr 8) and 255).toFloat()
                small[i * 3 + 2] += (p and 255).toFloat()
                cnt[i]++
            }
        }
        for (i in 0 until n * n) {
            val c = max(1, cnt[i]) * 255f
            small[i * 3] /= c; small[i * 3 + 1] /= c; small[i * 3 + 2] /= c
        }
        progress(0.1f)
        val inBuf = ByteBuffer.allocateDirect(4 * 3 * n * n).order(ByteOrder.nativeOrder())
        val plane = n * n
        if (io.nchw) {
            val fb = inBuf.asFloatBuffer()
            for (i in 0 until plane) for (c in 0 until 3) fb.put(plane * c + i, small[i * 3 + c])
        } else {
            for (v in small) inBuf.putFloat(v)
        }
        inBuf.rewind()
        val outBuf = ByteBuffer.allocateDirect(4 * io.channelsOut * io.outH * io.outW).order(ByteOrder.nativeOrder())
        interp.run(inBuf, outBuf)
        outBuf.rewind()
        val of = outBuf.asFloatBuffer()
        val oh = io.outH
        val ow = io.outW
        val enhanced = FloatArray(oh * ow * 3)
        fun o(i: Int, c: Int): Float = if (io.outNchw) of.get(c * oh * ow + i) else of.get(i * io.channelsOut + c)
        if (io.channelsOut == 3) {
            // the model already returns the enhanced picture
            for (i in 0 until oh * ow) for (c in 0 until 3) enhanced[i * 3 + c] = o(i, c).coerceIn(0f, 1f)
        } else if (io.channelsOut == 24) {
            // the model returns 8 curve-parameter maps (3 channels each): x = x + r * (x^2 - x), eight times
            for (i in 0 until oh * ow) {
                // the curves are applied to the same-position input pixel (model output size equals input size)
                val sx = min(n - 1, (i % ow) * n / ow)
                val sy = min(n - 1, (i / ow) * n / oh)
                val si = sy * n + sx
                for (c in 0 until 3) {
                    var x = small[si * 3 + c]
                    for (k in 0 until 8) {
                        val r = o(i, k * 3 + c)
                        x += r * (x * x - x)
                    }
                    enhanced[i * 3 + c] = x.coerceIn(0f, 1f)
                }
            }
        } else throw IllegalStateException("unexpected output with ${io.channelsOut} channels")
        progress(0.5f)
        // gain map at model resolution
        val gain = FloatArray(oh * ow)
        for (i in 0 until oh * ow) {
            val sx = min(n - 1, (i % ow) * n / ow)
            val sy = min(n - 1, (i / ow) * n / oh)
            val si = sy * n + sx
            val li = 0.2126f * toLin[(small[si * 3] * 255f + 0.5f).toInt().coerceIn(0, 255)] +
                0.7152f * toLin[(small[si * 3 + 1] * 255f + 0.5f).toInt().coerceIn(0, 255)] +
                0.0722f * toLin[(small[si * 3 + 2] * 255f + 0.5f).toInt().coerceIn(0, 255)]
            val le = 0.2126f * toLin[(enhanced[i * 3] * 255f + 0.5f).toInt()] +
                0.7152f * toLin[(enhanced[i * 3 + 1] * 255f + 0.5f).toInt()] +
                0.0722f * toLin[(enhanced[i * 3 + 2] * 255f + 0.5f).toInt()]
            gain[i] = ((le + 0.002f) / (li + 0.002f)).coerceIn(1f, 3f) // lift only: never darken the HDR base
        }
        // light smoothing of the gain map (3x3 box, twice) so it cannot create halos after upsampling
        var g = gain
        repeat(2) {
            val t = FloatArray(g.size)
            for (y in 0 until oh) for (x in 0 until ow) {
                var s = 0f; var c = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val yy = y + dy; val xx = x + dx
                    if (yy in 0 until oh && xx in 0 until ow) { s += g[yy * ow + xx]; c++ }
                }
                t[y * ow + x] = s / c
            }
            g = t
        }
        progress(0.6f)
        // apply at full resolution
        for (y in 0 until h) {
            val fy = ((y + 0.5f) * oh / h - 0.5f).coerceIn(0f, oh - 1f)
            val y0 = fy.toInt(); val y1 = min(oh - 1, y0 + 1); val wy = fy - y0
            val row = y * w
            for (x in 0 until w) {
                val fx = ((x + 0.5f) * ow / w - 0.5f).coerceIn(0f, ow - 1f)
                val x0 = fx.toInt(); val x1 = min(ow - 1, x0 + 1); val wx = fx - x0
                val top = g[y0 * ow + x0] + (g[y0 * ow + x1] - g[y0 * ow + x0]) * wx
                val bot = g[y1 * ow + x0] + (g[y1 * ow + x1] - g[y1 * ow + x0]) * wx
                var gn = top + (bot - top) * wy
                val p = px[row + x]
                val r8 = (p shr 16) and 255; val g8 = (p shr 8) and 255; val b8 = p and 255
                // highlight protection: no lift above ~95% luma, full lift below ~60%
                val luma = (77 * r8 + 150 * g8 + 29 * b8) shr 8
                val tt = ((luma - 153f) / 90f).coerceIn(0f, 1f)
                gn = 1f + (gn - 1f) * (1f - tt * tt * (3f - 2f * tt))
                if (gn <= 1.002f) continue
                val r = (toLin[r8] * gn).coerceIn(0f, 1f)
                val gg = (toLin[g8] * gn).coerceIn(0f, 1f)
                val b = (toLin[b8] * gn).coerceIn(0f, 1f)
                px[row + x] = (0xFF shl 24) or
                    (toSrgb[(r * LIN_STEPS).toInt()] shl 16) or
                    (toSrgb[(gg * LIN_STEPS).toInt()] shl 8) or
                    toSrgb[(b * LIN_STEPS).toInt()]
            }
        }
        progress(1f)
    }
}
