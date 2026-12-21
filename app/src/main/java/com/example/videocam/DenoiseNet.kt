package com.example.videocam

import android.graphics.Bitmap
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.sqrt

/**
 * "Heavy" denoise for normal photos: Qualcomm DnCNN (dncnn_25, 555K parameters) on the LUMINANCE (Y) only, plus a tiny
 * one-pass GLSL chroma bilateral for the colour noise.
 *
 *  - Model input [1, 256, 256, 1] float 0..1 (Y of BT.601). Only Y goes through the network; Cb/Cr are untouched by it.
 *  - 256 x 256 overlapping tiles; 16 px are trimmed on every interior side when stitching (no seams).
 *  - Skipped below ISO 350. Blend opacity: 35-50% at ISO 350-750, 65-80% above ISO 750, mostly into the shadows.
 *  - One LiteRT compiled model (GPU with program-cache serialization in codeCacheDir, CPU fallback) is created once ([warmUp] at start-up /
 *    when Heavy is chosen); one input array is reused for every tile.
 *  - Colour noise: [PhotoGpuProcessor.chromaDenoise] (Cb/Cr bilateral, luminance untouched).
 *
 * The model file is NOT bundled: put it at assets/models/ or in the app's files/models/ folder as one of [FILES].
 * [OUTPUT_IS_NOISE]: the Qualcomm export returns the denoised picture; set true if your export returns the noise instead.
 */
object DenoiseNet {
    private val FILES = listOf("models/dncnn_25.tflite", "models/dncnn_25_float.tflite", "models/dncnn_25_fp16.tflite", "models/dncnn.tflite")
    const val OUTPUT_IS_NOISE = false
    const val MIN_ISO = 350
    private const val TRIM = 16
    /** Last problem (shown to the user when Heavy could not run). */
    @Volatile var lastError: String? = null

    fun assetName(): String? = FILES.firstOrNull { AiModels.has(it) }
    /** The DnCNN-25 network is switched off: it is trained on synthetic Gaussian noise (plastic skin / smeared detail on real sensor noise), and it needs a lot of RAM and time. Heavy denoise now uses the GPU filters. */
    const val ENABLED = false
    fun available(): Boolean = ENABLED && runCatching { assetName() != null }.getOrDefault(false)

    private const val CACHE_TOKEN = "dncnn_25_v1" // bump it when the model file changes

    private val exec = Executors.newSingleThreadExecutor()
    private var model: CompiledModel? = null
    private var ins: List<TensorBuffer> = emptyList()
    private var outs: List<TensorBuffer> = emptyList()
    private var side = 256
    private var tensor = FloatArray(256 * 256) // reused for every tile

    /**
     * The LiteRT GPU compiled model is created once. Its compiled programs are serialized into the app's code cache
     * (GpuOptions.serializationDir + modelCacheKey: LiteRT's counterpart of GpuDelegateFactory.Options.setSerializationParams),
     * so shader compilation happens only on the first run after install or after the model changes. CPU fallback.
     */
    private fun open(name: String): CompiledModel {
        val ctx = AiModels.ctx
        val f = File(ctx.filesDir, name)
        fun make(o: CompiledModel.Options) =
            if (f.isFile) CompiledModel.create(f.absolutePath, o) else CompiledModel.create(ctx.assets, name, o)
        val gpu = CompiledModel.Options(Accelerator.GPU)
        gpu.gpuOptions = CompiledModel.GpuOptions(
            serializationDir = ctx.codeCacheDir.absolutePath,
            modelCacheKey = CACHE_TOKEN,
            serializeProgramCache = true
        )
        return try { make(gpu) } catch (_: Throwable) { make(CompiledModel.Options(Accelerator.CPU)) }
    }

    @Synchronized private fun session(): CompiledModel? {
        if (model == null) {
            val name = assetName() ?: return null
            val m = open(name)
            ins = m.createInputBuffers(); outs = m.createOutputBuffers()
            side = 256 // DnCNN-25 is exported for a fixed 256 x 256 x 1 input
            tensor = FloatArray(side * side)
            model = m
        }
        return model
    }

    private fun runTile(m: CompiledModel): FloatArray {
        ins[0].writeFloat(tensor)
        m.run(ins, outs)
        return outs[0].readFloat()
    }

    /** Creates the session (and runs one empty tile so the GPU programs are built or loaded from the cache) in the background, once. */
    fun warmUp() {
        if (model != null || !available()) return
        exec.execute {
            runCatching {
                synchronized(this) {
                    val m = session() ?: return@runCatching
                    java.util.Arrays.fill(tensor, 0.5f)
                    runTile(m)
                    touch()
                }
            }
        }
    }

    @Synchronized fun release() {
        runCatching { ins.forEach { it.close() }; outs.forEach { it.close() }; model?.close() }
        model = null; ins = emptyList(); outs = emptyList()
    }

    private fun smooth(e0: Float, e1: Float, v: Float): Float {
        val t = ((v - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Share of the denoised luminance blended back: 55-75% at ISO 350-750, 85-100% above ISO 750 (the first values were too gentle: grain stayed visible). */
    fun opacity(iso: Int): Float = when {
        iso < MIN_ISO -> 0f
        iso <= 750 -> 0.55f + 0.20f * (iso - MIN_ISO) / (750 - MIN_ISO).toFloat()
        else -> 0.85f + 0.15f * ((iso - 750) / 2450f).coerceIn(0f, 1f)
    }

    /** Time the network may use per picture. DnCNN costs ~40 GMAC per 256 px tile, so a 12 MP picture at full size is minutes of work. */
    private const val BUDGET_MS = 9000L
    /** Downscale factor used by the last run (1 = full resolution). */
    @Volatile var lastScale = 1

    private val idle = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
    private var idleTask: java.util.concurrent.ScheduledFuture<*>? = null

    /** The GPU session and its buffers are freed 20 s after the last use, so the model does not sit in RAM all day. */
    private fun touch() {
        idleTask?.cancel(false)
        idleTask = idle.schedule({ release() }, 20, java.util.concurrent.TimeUnit.SECONDS)
    }

    /**
     * Returns a denoised copy of [src] (luminance by DnCNN, colour by the GLSL chroma filter), or null. [src] is not touched.
     *
     * The network is timed on one tile first. If the whole picture would not finish inside [BUDGET_MS], the luminance is
     * averaged down by the smallest factor (2, 3, 4, 6, 8, 12) that does, DnCNN runs on that smaller picture, and the
     * correction is scaled back up smoothly. So it always finishes, evenly over the whole picture, with no patchy tiles;
     * on a slow phone it removes the blotchy low-frequency luminance noise rather than the finest grain.
     */
    @Synchronized fun denoise(src: Bitmap, iso: Int, minOpacity: Float = 0f, onProgress: ((Int) -> Unit)? = null): Bitmap? {
        if ((iso < MIN_ISO && minOpacity <= 0f) || src.isRecycled || !available()) return null
        lastError = null
        return try {
            val m = session() ?: return null
            val w = src.width; val h = src.height
            val s = side
            val core = s - 2 * TRIM
            val maxA = maxOf(opacity(iso), minOpacity)

            // 1. time one tile (the first run may still be building GPU programs, so time the second)
            java.util.Arrays.fill(tensor, 0.5f)
            runTile(m)
            val t0 = System.nanoTime()
            runTile(m)
            val tileMs = maxOf(1.0, (System.nanoTime() - t0) / 1e6)

            // 2. smallest downscale that fits the time budget
            var f = 1
            for (cand in intArrayOf(1, 2, 3, 4, 6, 8, 12)) {
                f = cand
                val tiles = ((w + cand - 1) / cand + core - 1) / core * (((h + cand - 1) / cand + core - 1) / core)
                if (tiles * tileMs <= BUDGET_MS) break
            }
            val lw = (w + f - 1) / f; val lh = (h + f - 1) / f
            val totalTiles = ((lw + core - 1) / core) * ((lh + core - 1) / core)
            if (totalTiles * tileMs > BUDGET_MS * 1.6) {
                lastError = "model too slow on this phone (%.0f ms per tile)".format(tileMs)
                return null
            }
            lastScale = f

            // 3. luminance of the (possibly averaged-down) picture
            val lowY = FloatArray(lw * lh)
            val strip = IntArray(w * f)
            for (by in 0 until lh) {
                val rows = min(f, h - by * f)
                src.getPixels(strip, 0, w, 0, by * f, w, rows)
                for (bx in 0 until lw) {
                    var sum = 0f; var n = 0
                    val xe = min(w, (bx + 1) * f)
                    for (r in 0 until rows) for (x in bx * f until xe) {
                        val p = strip[r * w + x]
                        sum += 0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)
                        n++
                    }
                    lowY[by * lw + bx] = sum / (255f * n)
                }
            }

            // 4. DnCNN over the luminance in overlapping tiles (16 px trimmed on interior sides)
            val den = FloatArray(lw * lh)
            val started = System.nanoTime()
            var done = 0
            var cy = 0
            while (cy < lh) {
                var cx = 0
                while (cx < lw) {
                    if ((System.nanoTime() - started) / 1_000_000L > BUDGET_MS * 2 + 3000L) throw java.util.concurrent.TimeoutException("denoise took too long")
                    val x0 = (cx - TRIM).coerceIn(0, maxOf(0, lw - s))
                    val y0 = (cy - TRIM).coerceIn(0, maxOf(0, lh - s))
                    val tw = min(s, lw - x0); val th = min(s, lh - y0)
                    for (ty in 0 until s) {
                        val sy = y0 + min(ty, th - 1)
                        for (tx in 0 until s) tensor[ty * s + tx] = lowY[sy * lw + x0 + min(tx, tw - 1)]
                    }
                    val res = runTile(m)
                    val ex = min(cx + core, lw); val ey = min(cy + core, lh)
                    for (yy in cy until ey) for (xx in cx until ex) {
                        val i = (yy - y0) * s + (xx - x0)
                        den[yy * lw + xx] = if (OUTPUT_IS_NOISE) lowY[yy * lw + xx] - res[i] else res[i]
                    }
                    done++
                    onProgress?.invoke(done * 90 / totalTiles)
                    cx += core
                }
                cy += core
            }
            // den becomes the luminance correction (denoised - original) at low resolution
            for (i in den.indices) den[i] -= lowY[i]

            // 5. apply the correction to the full-size picture (bilinear when it was computed at a lower resolution)
            val out = src.copy(Bitmap.Config.ARGB_8888, true) ?: return null
            val ix0 = IntArray(w); val ix1 = IntArray(w); val wx = FloatArray(w)
            for (x in 0 until w) {
                val fx = if (f == 1) x.toFloat() else ((x + 0.5f) / f - 0.5f).coerceIn(0f, (lw - 1).toFloat())
                ix0[x] = fx.toInt(); ix1[x] = min(ix0[x] + 1, lw - 1); wx[x] = fx - ix0[x]
            }
            val rowsPer = 64
            val bands = (h + rowsPer - 1) / rowsPer
            Perf.parallelFor(bands) { bi ->
                val y0 = bi * rowsPer
                val n = min(rowsPer, h - y0)
                val px = IntArray(w * n)
                out.getPixels(px, 0, w, 0, y0, w, n)
                for (ry in 0 until n) {
                    val y = y0 + ry
                    val fy = if (f == 1) y.toFloat() else ((y + 0.5f) / f - 0.5f).coerceIn(0f, (lh - 1).toFloat())
                    val iy0 = fy.toInt(); val iy1 = min(iy0 + 1, lh - 1); val wy = fy - iy0
                    val r0 = iy0 * lw; val r1 = iy1 * lw
                    for (x in 0 until w) {
                        val d0 = den[r0 + ix0[x]] * (1f - wx[x]) + den[r0 + ix1[x]] * wx[x]
                        val d1 = den[r1 + ix0[x]] * (1f - wx[x]) + den[r1 + ix1[x]] * wx[x]
                        val corr = d0 * (1f - wy) + d1 * wy
                        val p = px[ry * w + x]
                        var r = ((p shr 16) and 255) / 255f; var g = ((p shr 8) and 255) / 255f; var b = (p and 255) / 255f
                        val yl = 0.299f * r + 0.587f * g + 0.114f * b
                        val shadow = 1f - smooth(0.2f, 0.7f, yl)
                        val delta = maxA * (0.55f + 0.45f * shadow) * corr // luminance change only: colour is carried over
                        r += delta; g += delta; b += delta
                        px[ry * w + x] = (0xFF shl 24) or
                            ((r * 255f + 0.5f).toInt().coerceIn(0, 255) shl 16) or ((g * 255f + 0.5f).toInt().coerceIn(0, 255) shl 8) or (b * 255f + 0.5f).toInt().coerceIn(0, 255)
                    }
                }
                out.setPixels(px, 0, w, 0, y0, w, n)
            }
            onProgress?.invoke(95)
            // colour noise: one GLSL bilateral pass on Cb/Cr, strength follows the same ISO ladder
            var c = PhotoGpuProcessor.chromaDenoise(out, (maxA * 1.15f).coerceIn(0.45f, 1f))
            if (f >= 2) {
                // the net ran on a reduced picture, so only low-frequency noise was removed: add a light full-resolution
                // edge-aware luminance pass for the fine grain (stronger the more the picture was reduced)
                val fine = PhotoGpuProcessor.enhanceDetails(c ?: out, (0.05f * f).coerceAtMost(0.3f), 0.08f)
                if (fine != null) { if (c != null) c.recycle(); c = fine }
            }
            onProgress?.invoke(100)
            touch()
            if (c != null) { out.recycle(); c } else out
        } catch (t: Throwable) {
            android.util.Log.w("IrisCam", "Heavy denoise failed", t)
            lastError = t.javaClass.simpleName + (t.message?.let { ": " + it.take(80) } ?: "")
            release()
            null
        }
    }
}
