package com.example.videocam

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Portrait video helper: runs ML Kit Selfie Segmentation (the video-oriented model) on small frames and
 * hands back a person mask. The recorder feeds it a 256x256 picture about 8 times a second; the mask is
 * smoothed over time so the background blur doesn't flicker between updates.
 */
class PortraitVideoSegmenter(
    /** Called off the GL thread with a smoothed 0..255 person mask of [width] x [height]. */
    private val onMask: (mask: ByteArray, width: Int, height: Int) -> Unit
) {
    private val segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
            .enableRawSizeMask()
            .build()
    )
    private val exec: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile
    private var busy = false

    @Volatile
    private var closed = false
    private var previous: FloatArray? = null

    val isBusy: Boolean get() = busy

    /** Takes ownership of [bitmap] (recycled when the model is done with it). */
    fun submit(bitmap: Bitmap) {
        if (busy || closed) {
            bitmap.recycle()
            return
        }
        busy = true
        try {
            segmenter.process(InputImage.fromBitmap(bitmap, 0))
                .addOnSuccessListener(exec) { result ->
                    try {
                        val w = result.width
                        val h = result.height
                        val n = w * h
                        val buf = result.buffer
                        buf.rewind()
                        val prev = previous?.takeIf { it.size == n }
                        val next = FloatArray(n)
                        val out = ByteArray(n)
                        for (i in 0 until n) {
                            val v = buf.float.coerceIn(0f, 1f)
                            val s = if (prev != null) prev[i] * 0.5f + v * 0.5f else v
                            next[i] = s
                            out[i] = (s * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
                        }
                        previous = next
                        if (!closed) onMask(out, w, h)
                    } catch (_: Throwable) {
                    }
                }
                .addOnCompleteListener(exec) {
                    bitmap.recycle()
                    busy = false
                }
        } catch (_: Throwable) {
            bitmap.recycle()
            busy = false
        }
    }

    fun close() {
        closed = true
        try {
            segmenter.close()
        } catch (_: Throwable) {
        }
        exec.shutdown()
    }
}
