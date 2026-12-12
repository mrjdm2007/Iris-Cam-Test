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

    private fun load(ctx: Context, name: String): Interpreter? = try {
        val f = File(dir(ctx), name)
        val bytes: ByteArray = if (f.isFile) f.readBytes() else ctx.assets.open(name).use { it.readBytes() }
        val bb = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        bb.put(bytes)
        bb.rewind()
        Interpreter(bb, Interpreter.Options().setNumThreads(Perf.analysisThreads()))
    } catch (_: Throwable) {
        null
    }

    /** Result of the whole AI chain. [note] explains skipped stages (missing model, etc.). */
    class Result(val bitmap: Bitmap, val note: String?)

    /**
     * [src] is the merged, upright frame. It is consumed (recycled) and a new bitmap is returned.
     * [iso] is the sensor ISO of the base frame. [progress] gets a 0..1 value (called off the main thread).
     */
    fun run(ctx: Context, src: Bitmap, iso: Int, progress: (stage: String, frac: Float) -> Unit): Result {
        val notes = ArrayList<String>()
        val w = src.width
        val h = src.height
        var px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        src.recycle()

        // ---- stage 1: NAFNet denoise (ISO >= 200) ----
        if (iso >= NAF_MIN_ISO) {
            val naf = load(ctx, NAFNET_FILE)
            if (naf == null) notes.add("NAFNet model not found: denoise skipped") else {
                try {
                    px = nafnetTiles(naf, px, w, h) { progress("Denoise", it) }
                } catch (t: Throwable) {
                    notes.add("NAFNet failed (${t.message}): denoise skipped")
                } finally {
                    naf.close()
                }
            }
        }

        // ---- stage 2: Zero-DCE gain map ----
        val dce = load(ctx, ZERODCE_FILE)
        if (dce == null) notes.add("Zero-DCE model not found: tone lift skipped") else {
            try {
                zeroDceGain(dce, px, w, h) { progress("Tone", it) }
            } catch (t: Throwable) {
                notes.add("Zero-DCE failed (${t.message}): tone lift skipped")
            } finally {
                dce.close()
            }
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

    /** Denoises [px] in overlapping square tiles; seams are blended over the overlap. Returns the new pixel array. */
    private fun nafnetTiles(interp: Interpreter, px: IntArray, w: Int, h: Int, progress: (Float) -> Unit): IntArray {
        val io = ioOf(interp)
        val t = io.size
        if (w < t || h < t) return px
        val out = px.copyOf()
        val stride = t - OVERLAP
        val xs = ArrayList<Int>()
        var x = 0
        while (true) {
            xs.add(min(x, w - t)); if (x + t >= w) break; x += stride
        }
        val ys = ArrayList<Int>()
        var y = 0
        while (true) {
            ys.add(min(y, h - t)); if (y + t >= h) break; y += stride
        }
        val inBuf = ByteBuffer.allocateDirect(4 * 3 * t * t).order(ByteOrder.nativeOrder())
        val outBuf = ByteBuffer.allocateDirect(4 * 3 * t * t).order(ByteOrder.nativeOrder())
        val plane = t * t
        val total = xs.size * ys.size
        var done = 0
        for ((yi, y0) in ys.withIndex()) {
            for ((xi, x0) in xs.withIndex()) {
                inBuf.rewind()
                if (io.nchw) {
                    val fb = inBuf.asFloatBuffer()
                    for (c in 0 until 3) for (yy in 0 until t) {
                        val row = (y0 + yy) * w + x0
                        for (xx in 0 until t) {
                            val p = px[row + xx]
                            fb.put(plane * c + yy * t + xx, ((p shr (16 - 8 * c)) and 255) / 255f)
                        }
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
                // feathering: ramp up over the overlap on the sides that have an earlier neighbour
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
                if (done % 6 == 0 || done == total) progress(done.toFloat() / total)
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

    /**
     * Runs Zero-DCE on a 512x512 copy, turns its result into a smooth per-pixel gain (enhanced / original luma),
     * upsamples that gain bilinearly to full resolution and multiplies it into [px] in linear light.
     * Highlights are protected: the gain fades to 1 above ~60-95% luma.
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
            gain[i] = ((le + 0.002f) / (li + 0.002f)).coerceIn(1f, 4f) // lift only: never darken the HDR base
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
