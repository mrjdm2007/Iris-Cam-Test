package com.example.videocam

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Monocular depth for still photos: Depth Anything V2 Small (INT8, ONNX Runtime). Strictly photo mode and strictly after
 * the picture is saved - never on live video. The model is loaded for one estimate and released straight away. The
 * normalised depth map (near = 1) is cached next to the app so the photo can be refocused later (see DepthRefocus).
 */
object DepthAnything {
    const val SIZE = 392 // multiple of 14, the model's patch size
    fun available() = AiModels.has(AiModels.DEPTH)

    private val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "depth").apply { priority = Thread.MIN_PRIORITY } }
    @Volatile private var newest: Uri? = null

    private fun dir(ctx: Context) = File(ctx.filesDir, "depth").apply { mkdirs() }
    private fun file(ctx: Context, uri: Uri) = File(dir(ctx), "${ContentUris.parseId(uri)}.dep")
    fun has(ctx: Context, uri: Uri) = runCatching { file(ctx, uri).isFile }.getOrDefault(false)

    /** Photo saved: estimate + cache in the background, once the phone is idle (no photo still processing) and not hot. */
    fun enqueue(ctx: Context, uri: Uri, idle: () -> Boolean) {
        if (!available() || AiModels.thermal >= 3) return
        newest = uri
        val app = ctx.applicationContext
        ex.execute {
            if (newest != uri) return@execute // a newer photo replaces this one
            var waits = 0
            while (!idle() && waits++ < 40) Thread.sleep(500)
            if (AiModels.thermal >= 3) return@execute
            runCatching {
                val bmp = decode(app, uri, SIZE) ?: return@runCatching
                val sq = if (bmp.width == SIZE && bmp.height == SIZE) bmp else Bitmap.createScaledBitmap(bmp, SIZE, SIZE, true)
                if (sq !== bmp) bmp.recycle()
                val d = estimate(sq)
                sq.recycle()
                if (d != null) { save(app, uri, d); prune(app) }
            }
        }
    }

    /** First run optimises the graph and saves it; every later run loads that file and skips parsing and optimising. */
    private fun openSession(env: ai.onnxruntime.OrtEnvironment, threads: Int): ai.onnxruntime.OrtSession {
        val opt = File(AiModels.ctx.filesDir, "depth_opt_ort1.20.onnx")
        if (opt.isFile) {
            try {
                val o = ai.onnxruntime.OrtSession.SessionOptions()
                o.setIntraOpNumThreads(threads)
                o.setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.NO_OPT)
                return env.createSession(opt.absolutePath, o)
            } catch (_: Throwable) { opt.delete() } // stale after an update: rebuild below
        }
        val tmp = File(opt.absolutePath + ".tmp")
        val o = ai.onnxruntime.OrtSession.SessionOptions()
        o.setIntraOpNumThreads(threads)
        o.setOptimizationLevel(ai.onnxruntime.OrtSession.SessionOptions.OptLevel.ALL_OPT)
        runCatching { o.setOptimizedModelFilePath(tmp.absolutePath) }
        val s = env.createSession(AiModels.bytes(AiModels.DEPTH), o)
        runCatching { if (tmp.isFile) tmp.renameTo(opt) }
        return s
    }

    /** [sq] is SIZE x SIZE. Returns SIZE*SIZE depth, 0..1, near = 1 (2%..98% percentile normalised). */
    fun estimate(sq: Bitmap): FloatArray? {
        val env = ai.onnxruntime.OrtEnvironment.getEnvironment()
        var s: ai.onnxruntime.OrtSession? = null
        return try {
            s = openSession(env, Perf.workers().coerceIn(1, 6))
            val n = SIZE * SIZE
            val buf = java.nio.ByteBuffer.allocateDirect(3 * n * 4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
            val px = IntArray(n); sq.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE)
            val mean = floatArrayOf(0.485f, 0.456f, 0.406f); val inv = floatArrayOf(1f / 0.229f, 1f / 0.224f, 1f / 0.225f)
            for (i in 0 until n) {
                val p = px[i]
                buf.put(i, (((p shr 16) and 255) / 255f - mean[0]) * inv[0])
                buf.put(n + i, (((p shr 8) and 255) / 255f - mean[1]) * inv[1])
                buf.put(2 * n + i, ((p and 255) / 255f - mean[2]) * inv[2])
            }
            val t = ai.onnxruntime.OnnxTensor.createTensor(env, buf, longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong()))
            val d = FloatArray(n)
            s.run(mapOf(s.inputNames.first() to t)).use { res ->
                val fb = (res.get(0) as ai.onnxruntime.OnnxTensor).floatBuffer
                if (fb.remaining() < n) return null
                fb.get(d, 0, n)
            }
            t.close()
            val smp = FloatArray(n / 4) { d[it * 4] }; smp.sort()
            val lo = smp[(smp.size * 0.02f).toInt()]; val hi = smp[(smp.size * 0.98f).toInt() - 1]
            val span = max(hi - lo, 1e-4f)
            for (i in 0 until n) d[i] = ((d[i] - lo) / span).coerceIn(0f, 1f)
            d
        } catch (_: Throwable) { null } finally { runCatching { s?.close() } } // released right away
    }

    private fun save(ctx: Context, uri: Uri, d: FloatArray) {
        DataOutputStream(file(ctx, uri).outputStream().buffered()).use { o ->
            o.writeInt(SIZE)
            val b = ByteArray(d.size) { (d[it] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte() }
            o.write(b)
        }
    }

    fun load(ctx: Context, uri: Uri): FloatArray? = runCatching {
        DataInputStream(file(ctx, uri).inputStream().buffered()).use { i ->
            val s = i.readInt()
            if (s != SIZE) return null
            val b = ByteArray(s * s); i.readFully(b)
            FloatArray(b.size) { (b[it].toInt() and 255) / 255f }
        }
    }.getOrNull()

    private fun prune(ctx: Context) {
        val fs = dir(ctx).listFiles()?.sortedByDescending { it.lastModified() } ?: return
        fs.drop(40).forEach { it.delete() }
    }

    /** Decodes with sub-sampling (no big allocations), applies the EXIF rotation and fits the long edge to [maxSide]. */
    fun decode(ctx: Context, uri: Uri, maxSide: Int): Bitmap? {
        val cr = ctx.contentResolver
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
        if (o.outWidth <= 0) return null
        var sample = 1
        while (max(o.outWidth, o.outHeight) / (sample * 2) >= maxSide) sample *= 2
        var b = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: return null
        val orient = runCatching { cr.openInputStream(uri)?.use { android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1) } }.getOrNull() ?: 1
        val deg = when (orient) { 6 -> 90f; 3 -> 180f; 8 -> 270f; else -> 0f }
        if (deg != 0f) {
            val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(deg) }, true)
            if (r !== b) b.recycle(); b = r
        }
        val long = max(b.width, b.height)
        if (long > maxSide) {
            val k = maxSide / long.toFloat()
            val r = Bitmap.createScaledBitmap(b, (b.width * k).toInt().coerceAtLeast(1), (b.height * k).toInt().coerceAtLeast(1), true)
            if (r !== b) b.recycle(); b = r
        }
        return b
    }
}
