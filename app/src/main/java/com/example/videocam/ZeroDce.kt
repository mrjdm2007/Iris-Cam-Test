package com.example.videocam

import android.graphics.Bitmap
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Accelerator
import java.io.File

/**
 * Zero-DCE used only to lift deep shadows after Mertens. The model (models/zerodce_512_fp16.tflite, float
 * [1,512,512,3] RGB 0..1) sees a small copy; only its brightening is kept, in a bilateral grid, blended at a low
 * opacity into dark areas. Midtones, highlights and colour stay as Mertens made them.
 */
object ZeroDce {
    private val FILES = listOf("models/zerodce_512_fp16.tflite", "models/zerodce_512.tflite")
    private const val S = 512
    private const val G = 16
    private const val Z = 8

    private fun name() = FILES.firstOrNull { AiModels.has(it) }
    private var cached: CompiledModel? = null
    fun available(): Boolean = name() != null

    private fun luma(r: Float, g: Float, b: Float) = 0.299f * r + 0.587f * g + 0.114f * b

    /** Changes [bmp] (mutable ARGB_8888) in place. Returns false, leaving it untouched, if the model cannot run. */
    @Synchronized fun apply(bmp: Bitmap, opacity: Float): Boolean = runCatching {
        val NAME = requireNotNull(name())
        val ctx = AiModels.ctx
        val model = cached ?: run {
            val file = File(ctx.filesDir, NAME)
            fun load(a: Accelerator) = CompiledModel.Options(a).let {
                if (file.isFile) CompiledModel.create(file.absolutePath, it) else CompiledModel.create(ctx.assets, NAME, it)
            }
            (runCatching { load(Accelerator.GPU) }.getOrNull() ?: load(Accelerator.CPU)).also { cached = it }
        }
        val small = Bitmap.createScaledBitmap(bmp, S, S, true)
        val px = IntArray(S * S)
        small.getPixels(px, 0, S, 0, 0, S, S)
        if (small !== bmp) small.recycle()
        val input = FloatArray(S * S * 3)
        for (i in px.indices) {
            input[i * 3] = ((px[i] shr 16) and 255) / 255f
            input[i * 3 + 1] = ((px[i] shr 8) and 255) / 255f
            input[i * 3 + 2] = (px[i] and 255) / 255f
        }
        val ins = model.createInputBuffers()
        val outs = model.createOutputBuffers()
        val result = try {
            ins[0].writeFloat(input)
            model.run(ins, outs)
            outs[0].readFloat()
        } finally {
            ins.forEach { it.close() }; outs.forEach { it.close() }
        }
        require(result.size == input.size) { "unexpected model output" }

        val sum = FloatArray(G * G * Z)
        val count = FloatArray(G * G * Z)
        for (i in px.indices) {
            val before = luma(input[i * 3], input[i * 3 + 1], input[i * 3 + 2])
            val after = luma(result[i * 3], result[i * 3 + 1], result[i * 3 + 2])
            val cell = ((before * (Z - 1) + 0.5f).toInt().coerceIn(0, Z - 1) * G + (i / S) * G / S) * G + (i % S) * G / S
            sum[cell] += ((after + 0.02f) / (before + 0.02f)).coerceIn(1f, 4f)
            count[cell] += 1f
        }

        val w = bmp.width
        val h = bmp.height
        val bands = Perf.workers() * 4
        Perf.parallelFor(bands) { band ->
        val row = IntArray(w)
        for (y in h * band / bands until h * (band + 1) / bands) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            val gy = ((y + 0.5f) * G / h - 0.5f).coerceIn(0f, G - 1f)
            for (x in 0 until w) {
                val p = row[x]
                val cr = (p shr 16) and 255
                val cg = (p shr 8) and 255
                val cb = p and 255
                if (luma(cr / 255f, cg / 255f, cb / 255f) >= 0.451f) continue // no lift there
                val gx = ((x + 0.5f) * G / w - 0.5f).coerceIn(0f, G - 1f)
                val gz = luma(cr / 255f, cg / 255f, cb / 255f) * (Z - 1)
                var total = 0f
                var weight = 0f
                for (dz in 0..1) for (dy in 0..1) for (dx in 0..1) {
                    val ix = minOf(gx.toInt() + dx, G - 1)
                    val iy = minOf(gy.toInt() + dy, G - 1)
                    val iz = minOf(gz.toInt() + dz, Z - 1)
                    val cell = (iz * G + iy) * G + ix
                    val k = (1f - kotlin.math.abs(gx - (gx.toInt() + dx))) *
                        (1f - kotlin.math.abs(gy - (gy.toInt() + dy))) * (1f - kotlin.math.abs(gz - (gz.toInt() + dz)))
                    total += k * sum[cell]
                    weight += k * count[cell]
                }
                val lift = if (weight > 0f) total / weight else 1f
                val t = ((gz / (Z - 1) - 0.08f) / 0.37f).coerceIn(0f, 1f)
                val gain = 1f + (lift - 1f) * opacity * (1f - t * t * (3f - 2f * t))
                row[x] = (0xFF shl 24) or ((cr * gain).toInt().coerceIn(0, 255) shl 16) or
                    ((cg * gain).toInt().coerceIn(0, 255) shl 8) or (cb * gain).toInt().coerceIn(0, 255)
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
        }
        true
    }.onFailure { android.util.Log.w("IrisCam", "Zero-DCE failed", it) }.getOrDefault(false)
}
