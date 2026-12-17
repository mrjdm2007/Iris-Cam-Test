package com.example.videocam

import android.content.Context
import android.graphics.Bitmap
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import java.util.concurrent.Executors

/** What CropRenderer needs from a portrait-video segmenter (the existing ML Kit one and the RVM one both fit). */
interface PortraitSegmenter {
    val isBusy: Boolean
    var refine: Boolean
    /** Extra minimum gap between passes (0 = use the renderer's own cadence). */
    val minIntervalNs: Long get() = 0L
    fun submit(bitmap: Bitmap, tag: Any? = null)
    /** Forget temporal state (lens switch, portrait off, subject lost). */
    fun reset() {}
    fun close()
}

/** Model options kept in Config: 0 = current ML Kit model (unchanged), 1 = the new LiteRT model. */
object AiModels {
    lateinit var ctx: Context
    /** Either file name works; the model repo calls it modnet.tflite. */
    fun modnet(): String = listOf("models/modnet.tflite", "models/modnet_fp16.tflite").firstOrNull { has(it) } ?: "models/modnet.tflite"
    fun hasModnet() = has("models/modnet.tflite") || has("models/modnet_fp16.tflite")
    // Layout/normalisation of the exported files. Check against the .tflite input signature if the mask looks wrong.
    const val NCHW = true

    /** A model can be bundled in assets/models/ or copied to the app's files/models/ folder (no rebuild needed). */
    private fun file(asset: String) = java.io.File(ctx.filesDir, asset)

    fun has(asset: String): Boolean = file(asset).isFile || runCatching { ctx.assets.open(asset).close(); true }.getOrDefault(false)

    fun open(asset: String): CompiledModel {
        val f = file(asset)
        fun make(acc: Accelerator) =
            if (f.isFile) CompiledModel.create(f.absolutePath, CompiledModel.Options(acc))
            else CompiledModel.create(ctx.assets, asset, CompiledModel.Options(acc))
        return try { make(Accelerator.GPU) } catch (_: Throwable) { make(Accelerator.CPU) } // GPU compile failed
    }

    /** RGBA bitmap -> float tensor 0..1 (or -1..1 when [signed]), NCHW or NHWC. */
    private val pxLocal = ThreadLocal<IntArray>()
    fun toTensor(b: Bitmap, signed: Boolean, out: FloatArray) {
        val w = b.width; val h = b.height; val n = w * h
        val px = pxLocal.get()?.takeIf { it.size == n } ?: IntArray(n).also { pxLocal.set(it) }
        b.getPixels(px, 0, w, 0, 0, w, h)
        val k = if (signed) 2f / 255f else 1f / 255f
        val o = if (signed) -1f else 0f
        for (i in 0 until n) {
            val p = px[i]
            val r = ((p shr 16) and 255) * k + o
            val g = ((p shr 8) and 255) * k + o
            val bl = (p and 255) * k + o
            if (NCHW) { out[i] = r; out[n + i] = g; out[2 * n + i] = bl }
            else { out[i * 3] = r; out[i * 3 + 1] = g; out[i * 3 + 2] = bl }
        }
    }

    fun factory(model: Int, subject: Boolean, onMask: (FloatArray, Int, Int, Any?) -> Unit): PortraitSegmenter =
        if (model == 1 && hasModnet()) ModNetVideoMatte(onMask) else PortraitVideoSegmenter(subject, 3, onMask)
}

/**
 * Video portrait: MODNet (same file as photo) on LiteRT CompiledModel + GPU, run on the existing 512 px render pass,
 * never on the 1080p stream. The model stays loaded while the renderer lives and is released in [close].
 * Capped at ~8-12 fps; each new alpha is blended with the previous one. Falls back to ML Kit if it can't load.
 */
class ModNetVideoMatte(private val onMask: (FloatArray, Int, Int, Any?) -> Unit) : PortraitSegmenter {
    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var busy = false
    @Volatile private var closed = false
    @Volatile private var gapNs = 83_000_000L // ~12 fps; 125 ms (8 fps) when the subject is small
    private var model: CompiledModel? = null
    private var ins: List<TensorBuffer> = emptyList()
    private var outs: List<TensorBuffer> = emptyList()
    private val src = FloatArray(512 * 512 * 3)
    @Volatile private var prev: FloatArray? = null
    private val bufs = arrayOf(FloatArray(512 * 512), FloatArray(512 * 512))
    private var bi = 0
    private val fallback by lazy { PortraitVideoSegmenter(false, 2, onMask) }
    private var failed = false

    override val isBusy get() = if (failed) fallback.isBusy else busy
    override var refine = false
    override val minIntervalNs get() = if (failed) 0L else gapNs

    /** Subject lost / portrait off / lens switch: drop the old alpha so no ghost edge is blended in. */
    override fun reset() { prev = null }

    override fun submit(bitmap: Bitmap, tag: Any?) {
        if (failed) { fallback.submit(bitmap, tag); return }
        if (busy || closed) { bitmap.recycle(); return }
        busy = true
        exec.execute {
            try { run(bitmap, tag) } catch (_: Throwable) { if (model == null) failed = true }
            finally { bitmap.recycle(); busy = false }
        }
    }

    private fun run(b0: Bitmap, tag: Any?) {
        if (model == null) {
            val m = AiModels.open(AiModels.modnet())
            ins = m.createInputBuffers(); outs = m.createOutputBuffers()
            model = m
        }
        val m = model ?: return
        val b = if (b0.width == 512 && b0.height == 512) b0 else Bitmap.createScaledBitmap(b0, 512, 512, true)
        AiModels.toTensor(b, true, src)
        if (b !== b0) b.recycle()
        ins[0].writeFloat(src)
        m.run(ins, outs)
        val r = outs[0].readFloat()
        val n = 512 * 512
        if (r.size < n) return
        val a = bufs[bi]; bi = 1 - bi // two rotating output buffers: no per-frame allocation
        val p = prev
        var cover = 0f; var diff = 0f
        for (i in 0 until n) {
            val v = r[i].coerceIn(0f, 1f)
            val o = if (p != null) 0.7f * v + 0.3f * p[i] else v
            if (i and 15 == 0) { cover += o; if (p != null) diff += kotlin.math.abs(v - p[i]) }
            a[i] = o
        }
        prev = a
        val samples = n / 16
        cover /= samples; diff /= samples
        // 12 fps while the subject moves, 8 fps when it is small or the mask is steady (saves GPU, battery and heat)
        gapNs = if (cover < 0.08f || diff < 0.004f) 125_000_000L else 83_000_000L
        if (!closed) onMask(a, 512, 512, tag)
    }

    override fun close() {
        closed = true
        exec.execute { runCatching { ins.forEach { it.close() }; outs.forEach { it.close() }; model?.close() }; model = null }
        exec.shutdown()
        if (failed) fallback.close()
    }
}

/** Photo portrait: MODNet (FP16, 512x512, soft alpha 0..1). Loaded at the shutter, released straight after. */
object ModNetMatte {
    fun available() = AiModels.hasModnet()

    /** [b] must be 512x512. Returns 512*512 alpha or null (caller keeps the ML Kit path). */
    fun run(b: Bitmap): FloatArray? {
        if (b.width != 512 || b.height != 512 || !available()) return null
        var m: CompiledModel? = null
        return try {
            m = AiModels.open(AiModels.modnet())
            val i = m.createInputBuffers(); val o = m.createOutputBuffers()
            val t = FloatArray(512 * 512 * 3)
            AiModels.toTensor(b, true, t)
            i[0].writeFloat(t)
            m.run(i, o)
            val a = o[0].readFloat()
            i.forEach { it.close() }; o.forEach { it.close() }
            if (a.size < 512 * 512) null else FloatArray(512 * 512) { a[it].coerceIn(0f, 1f) }
        } catch (_: Throwable) { null } finally { runCatching { m?.close() } }
    }
}
