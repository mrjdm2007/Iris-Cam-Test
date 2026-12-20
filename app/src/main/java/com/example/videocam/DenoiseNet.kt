package com.example.videocam

import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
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
 *  - One TFLite interpreter (GPU delegate with serialization caching in codeCacheDir, CPU fallback) is created once ([warmUp] at start-up /
 *    when Heavy is chosen); one direct input buffer and one output buffer are reused for every tile.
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

    fun assetName(): String? = FILES.firstOrNull { AiModels.has(it) }
    fun available(): Boolean = runCatching { assetName() != null }.getOrDefault(false)

    private const val CACHE_TOKEN = "dncnn_25_v1" // bump it when the model file changes

    private val exec = Executors.newSingleThreadExecutor()
    private var interp: Interpreter? = null
    private var gpu: GpuDelegate? = null
    private var modelBuf: ByteBuffer? = null // must stay alive as long as the interpreter
    private var side = 256
    private lateinit var inBuf: ByteBuffer   // one direct buffer, reused for every tile
    private lateinit var outBuf: ByteBuffer
    private lateinit var inF: FloatBuffer
    private lateinit var outF: FloatBuffer

    /**
     * The interpreter is created once. The GPU delegate stores its compiled programs in the app's code cache
     * (serialization params), so shader compilation happens only on the first run after install / model change.
     * If the GPU delegate can't be used, the same model runs on the CPU.
     */
    @Synchronized private fun session(): Interpreter? {
        if (interp == null) {
            val name = assetName() ?: return null
            val bytes = AiModels.bytes(name)
            val mb = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
            mb.put(bytes); mb.rewind()
            var ip: Interpreter
            try {
                val g = GpuDelegate(
                    GpuDelegateFactory.Options().setSerializationParams(AiModels.ctx.codeCacheDir.absolutePath, CACHE_TOKEN)
                )
                gpu = g
                ip = Interpreter(mb, Interpreter.Options().addDelegate(g))
            } catch (_: Throwable) { // no usable GPU delegate on this phone
                runCatching { gpu?.close() }
                gpu = null
                ip = Interpreter(mb, Interpreter.Options().setNumThreads(4))
            }
            side = Math.round(sqrt(ip.getInputTensor(0).numElements().toDouble())).toInt().coerceIn(64, 1024)
            inBuf = ByteBuffer.allocateDirect(side * side * 4).order(ByteOrder.nativeOrder())
            outBuf = ByteBuffer.allocateDirect(side * side * 4).order(ByteOrder.nativeOrder())
            inF = inBuf.asFloatBuffer(); outF = outBuf.asFloatBuffer()
            modelBuf = mb
            interp = ip
        }
        return interp
    }

    private fun runTile(m: Interpreter) {
        inBuf.rewind(); outBuf.rewind()
        m.run(inBuf, outBuf)
    }

    /** Creates the session (and runs one empty tile so the GPU programs are built or loaded from the cache) in the background, once. */
    fun warmUp() {
        if (interp != null || !available()) return
        exec.execute {
            runCatching {
                synchronized(this) {
                    val m = session() ?: return@runCatching
                    for (i in 0 until side * side) inF.put(i, 0.5f)
                    runTile(m)
                }
            }
        }
    }

    @Synchronized fun release() {
        runCatching { interp?.close() }
        runCatching { gpu?.close() }
        interp = null; gpu = null; modelBuf = null
    }

    private fun smooth(e0: Float, e1: Float, v: Float): Float {
        val t = ((v - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Share of the denoised luminance blended back: 35-50% at ISO 350-750, 65-80% above ISO 750. */
    fun opacity(iso: Int): Float = when {
        iso < MIN_ISO -> 0f
        iso <= 750 -> 0.35f + 0.15f * (iso - MIN_ISO) / (750 - MIN_ISO).toFloat()
        else -> 0.65f + 0.15f * ((iso - 750) / 2450f).coerceIn(0f, 1f)
    }

    /** Returns a denoised copy of [src] (luminance by DnCNN, colour by the GLSL chroma filter), or null. [src] is not touched. */
    @Synchronized fun denoise(src: Bitmap, iso: Int): Bitmap? {
        if (iso < MIN_ISO || src.isRecycled || !available()) return null
        return try {
            val m = session() ?: return null
            val w = src.width; val h = src.height
            val s = side
            val core = s - 2 * TRIM
            val maxA = opacity(iso)
            val out = src.copy(Bitmap.Config.ARGB_8888, true) ?: return null
            val tilePx = IntArray(s * s)
            val outPx = IntArray(core.coerceAtMost(w) * core.coerceAtMost(h))
            var cy = 0
            while (cy < h) {
                var cx = 0
                while (cx < w) {
                    val x0 = (cx - TRIM).coerceIn(0, maxOf(0, w - s))
                    val y0 = (cy - TRIM).coerceIn(0, maxOf(0, h - s))
                    val tw = min(s, w - x0); val th = min(s, h - y0)
                    src.getPixels(tilePx, 0, tw, x0, y0, tw, th)
                    // Y only (edge replication when the picture is smaller than a tile)
                    for (ty in 0 until s) {
                        val sy = min(ty, th - 1)
                        for (tx in 0 until s) {
                            val p = tilePx[sy * tw + min(tx, tw - 1)]
                            inF.put(ty * s + tx, (0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)) / 255f)
                        }
                    }
                    runTile(m)
                    val ex = min(cx + core, w); val ey = min(cy + core, h)
                    val cw = ex - cx; val chh = ey - cy
                    for (yy in cy until ey) for (xx in cx until ex) {
                        val tx = xx - x0; val ty = yy - y0
                        val i = ty * s + tx
                        val p = tilePx[ty * tw + tx]
                        var r = ((p shr 16) and 255) / 255f; var g = ((p shr 8) and 255) / 255f; var b = (p and 255) / 255f
                        val y = 0.299f * r + 0.587f * g + 0.114f * b
                        val yd = if (OUTPUT_IS_NOISE) y - outF.get(i) else outF.get(i)
                        val shadow = 1f - smooth(0.2f, 0.7f, y)
                        val a = maxA * (0.4f + 0.6f * shadow) // mostly into the shadows
                        val delta = a * (yd - y) // luminance change only: colour is carried over unchanged
                        r += delta; g += delta; b += delta
                        outPx[(yy - cy) * cw + (xx - cx)] = (0xFF shl 24) or
                            ((r * 255f + 0.5f).toInt().coerceIn(0, 255) shl 16) or ((g * 255f + 0.5f).toInt().coerceIn(0, 255) shl 8) or (b * 255f + 0.5f).toInt().coerceIn(0, 255)
                    }
                    out.setPixels(outPx, 0, cw, cx, cy, cw, chh)
                    cx += core
                }
                cy += core
            }
            // colour noise: one GLSL bilateral pass on Cb/Cr, strength follows the same ISO ladder
            val c = PhotoGpuProcessor.chromaDenoise(out, (maxA * 1.15f).coerceIn(0.3f, 0.95f))
            if (c != null) { out.recycle(); c } else out
        } catch (t: Throwable) {
            android.util.Log.w("IrisCam", "Heavy denoise failed", t)
            release()
            null
        }
    }
}
