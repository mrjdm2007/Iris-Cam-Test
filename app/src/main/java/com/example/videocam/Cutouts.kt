package com.example.videocam

import android.graphics.Bitmap
import android.os.SystemClock
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Person cut-outs (foreground masks) for still photos.
 *
 * - [StandbyCutout] keeps a fresh mask of the live preview while the camera waits in photo mode (about 20 a second,
 *   only while a face is found), so half of the portrait work is already done when the shutter is pressed.
 * - [segmentSubject] is the one place a photo is segmented after the shot. Portrait blur, background colour shift
 *   and bokeh used to run the model three times each; now a photo is segmented at most once and the mask is shared.
 */
object CutoutCache {
    /** A foreground mask, 0..1 per pixel, [w] x [h], row 0 = top, upright like the picture. */
    class Cutout(val mask: FloatArray, val w: Int, val h: Int, val atMs: Long)

    /** Newest mask of the live preview. Null when no face has been seen for a moment. */
    @Volatile
    var standby: Cutout? = null

    /** The standby mask if it is younger than [maxAgeMs], else null. */
    fun fresh(maxAgeMs: Long = 800L): Cutout? {
        val c = standby ?: return null
        return if (SystemClock.elapsedRealtime() - c.atMs <= maxAgeMs) c else null
    }

    /** A mask can be reused for a picture of this size only if the shapes match (same orientation, same crop). */
    fun matches(c: Cutout, picW: Int, picH: Int): Boolean {
        if (picW < 2 || picH < 2) return false
        val a = c.w.toFloat() / c.h
        val b = picW.toFloat() / picH
        return abs(a - b) < 0.04f
    }

    private val subject: SubjectSegmenter by lazy {
        SubjectSegmentation.getClient(SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build())
    }

    /** A private copy of [source] no larger than 1024 px, so segmentation can run on another thread while [source] is still being edited. */
    fun scaledForSeg(source: Bitmap): Bitmap {
        val scale = min(1f, 1024f / max(source.width, source.height))
        val w = max(1, (source.width * scale).roundToInt())
        val h = max(1, (source.height * scale).roundToInt())
        return if (w == source.width && h == source.height) source.copy(Bitmap.Config.ARGB_8888, false)
        else Bitmap.createScaledBitmap(source, w, h, true)
    }

    /** Subject Segmentation of a finished photo (down-scaled to 1024 px). Null when the model finds nothing. */
    fun segmentSubject(source: Bitmap): Cutout? {
        if (source.width < 16 || source.height < 16) return null
        val small = scaledForSeg(source)
        try {
            return segmentSmall(small)
        } finally {
            small.recycle()
        }
    }

    /** Runs the model on an already scaled copy (see [scaledForSeg]); the caller recycles it. */
    fun segmentSmall(small: Bitmap): Cutout? {
        val w = small.width
        val h = small.height
        try {
            val result = Tasks.await(subject.process(InputImage.fromBitmap(small, 0)), 60, TimeUnit.SECONDS)
            val buf = result.foregroundConfidenceMask?.duplicate() ?: return null
            val mask = FloatArray(w * h)
            if (buf.remaining() < mask.size) return null
            buf.get(mask)
            return Cutout(mask, w, h, SystemClock.elapsedRealtime())
        } catch (_: Throwable) {
            return null
        }
    }
}

/**
 * Live cut-outs for photo standby. [submit] takes a small upright copy of the preview and, when the previous one is
 * finished, runs ML Kit Selfie Segmentation (stream mode) on it and stores the mask in [CutoutCache.standby].
 */
class StandbyCutout {
    private val seg: Segmenter = Segmentation.getClient(
        SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build()
    )
    private val busyFlag = AtomicBoolean(false)

    @Volatile
    private var closed = false

    val isBusy: Boolean get() = busyFlag.get()

    /** Takes ownership of [bmp] (recycled when the model is done). */
    fun submit(bmp: Bitmap) {
        if (closed || !busyFlag.compareAndSet(false, true)) {
            bmp.recycle()
            return
        }
        try {
            seg.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { r ->
                    try {
                        val w = r.width
                        val h = r.height
                        val buf = r.buffer
                        buf.rewind()
                        val m = FloatArray(w * h)
                        for (i in m.indices) m[i] = buf.float
                        if (!closed) CutoutCache.standby = CutoutCache.Cutout(m, w, h, SystemClock.elapsedRealtime())
                    } catch (_: Throwable) {
                    }
                }
                .addOnCompleteListener {
                    bmp.recycle()
                    busyFlag.set(false)
                }
        } catch (_: Throwable) {
            bmp.recycle()
            busyFlag.set(false)
        }
    }

    fun close() {
        closed = true
        CutoutCache.standby = null
        try {
            seg.close()
        } catch (_: Throwable) {
        }
    }
}
