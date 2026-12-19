package com.example.videocam

import android.graphics.Bitmap

/** What CropRenderer needs from a portrait-video segmenter (the ML Kit one, [PortraitVideoSegmenter]). */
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

object AiModels {
    /** PowerManager thermal status (0 none .. 6 shutdown), kept up to date by MainActivity. */
    @Volatile var thermal = 0

    fun factory(subject: Boolean, onMask: (FloatArray, Int, Int, Any?) -> Unit): PortraitSegmenter =
        PortraitVideoSegmenter(subject, 3, onMask)
}
