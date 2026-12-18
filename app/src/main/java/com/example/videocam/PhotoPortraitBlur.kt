package com.example.videocam

import android.graphics.Bitmap
import android.graphics.Color
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Soft subject mask + intentionally mild background defocus for still photos. */
object PhotoPortraitBlur {
    private val segmenter: SubjectSegmenter by lazy {
        SubjectSegmentation.getClient(SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build())
    }

    /** Two box-blur passes over the subject mask, so the outline fades instead of looking cut out. */
    private fun feather(m: FloatArray, w: Int, h: Int) {
        // a small feather only: the old wide one (~3% of the picture) let background blur creep into hair, ears and the sides of the face
        val r = maxOf(1, maxOf(w, h) / 400)
        val line = FloatArray(maxOf(w, h))
        fun pass(start: Int, step: Int, n: Int) {
            for (i in 0 until n) line[i] = m[start + i * step]
            var sum = 0f
            for (k in -r..r) sum += line[k.coerceIn(0, n - 1)]
            for (i in 0 until n) {
                m[start + i * step] = sum / (2 * r + 1)
                sum += line[(i + r + 1).coerceAtMost(n - 1)] - line[(i - r).coerceAtLeast(0)]
            }
        }
        repeat(1) {
            for (y in 0 until h) pass(y * w, 1, w)
            for (x in 0 until w) pass(x, w, h)
        }
    }

    fun apply(source: Bitmap, percent: Int, detectedFaceCount: Int = 0, preIn: CutoutCache.Cutout? = null, engine: Int = 0, modnetMask: FloatArray? = null, toneLevel: Int = 0): Bitmap? {
        val modnet = (engine == 1 && ModNetMatte.available()) || (engine == 2 && OnnxMatte.available())
        val pre = if (modnet) null else preIn // MODNet makes its own matte
        val manual = percent.coerceIn(0, 200) != 40
        if (source.width < 2 || source.height < 2) return source.copy(Bitmap.Config.ARGB_8888, true)
        if (manual && percent.coerceIn(0, 200) == 0) return source.copy(Bitmap.Config.ARGB_8888, true)
        if (!manual && detectedFaceCount <= 0 && !modnet) return source.copy(Bitmap.Config.ARGB_8888, true)
        val scale = min(1f, 1024f / max(source.width, source.height))
        // With a ready-made cut-out (from standby or shared with the other effects) the model is not run again.
        val sw = pre?.w ?: if (modnet) 512 else max(1, (source.width * scale).roundToInt())
        val sh = pre?.h ?: if (modnet) 512 else max(1, (source.height * scale).roundToInt())
        val small = if (pre != null || (modnet && modnetMask != null) || (sw == source.width && sh == source.height)) source else Bitmap.createScaledBitmap(source, sw, sh, true)
        try {
            var mask: FloatArray = FloatArray(0)
            var fromModnet = false
            var mw = sw; var mh = sh
            if (pre != null) {
                mask = pre.mask.copyOf()
            } else if (modnet && ((modnetMask != null).also { if (it) mask = modnetMask!! } || (if (engine == 2) OnnxMatte.run(small) else ModNetMatte.run(small))?.also { mask = it } != null)) {
                fromModnet = true // soft alpha from MODNet (model already released)
            } else {
                val result = Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)), 60, TimeUnit.SECONDS)
                val buf = result.foregroundConfidenceMask?.duplicate() ?: return null
                mask = FloatArray(sw * sh)
                if (buf.remaining() < mask.size) return null
                buf.get(mask)
            }
            val foregroundRatio = mask.count { it >= 0.5f }.toFloat() / mask.size.coerceAtLeast(1)
            // Slider position 40% means Auto. A single face with a small foreground
            // footprint is treated as a person in a wide landscape composition.
            // The slider runs to 200%: up to 100% is the established blur, 100-200% keeps adding blur.
            val amount = if (manual) percent.coerceIn(0, 200) else when {
                detectedFaceCount >= 2 -> 35
                detectedFaceCount == 1 && foregroundRatio < 0.20f -> 40
                detectedFaceCount == 1 -> 80
                else -> if (modnet) (if (foregroundRatio < 0.20f) 40 else 80) else 0 // MODNet needs no face
            }
            if (amount == 0) return source.copy(Bitmap.Config.ARGB_8888, true)

            // Snap the soft person mask to the real edges of the picture (hair, ears, glasses), then feather only a little.
            if (fromModnet) {
                // guided-filter upscale to 768 px using the photo as the guide: sharper hair / shoulder edges than the plain 512 matte
                val g = if (Perf.workers() >= 4) 768 else 640 // fewer cores (Performance setting) -> a smaller guide
                val gb = runCatching { Bitmap.createScaledBitmap(source, g, g, true) }.getOrNull()
                if (gb != null) {
                    runCatching { val r = GuidedMatte.refine(mask, sw, gb, g); mask = r; mw = g; mh = g }
                    gb.recycle()
                }
            } else if (small.width == sw && small.height == sh) {
                runCatching { MatteRefiner.refine(mask, sw, sh, small, maxOf(4, max(sw, sh) / 150), 0.0008f) }
            }
            feather(mask, mw, mh)
            // Prefer a full-resolution GPU blur; retain the original CPU resize fallback.
            val downsample = (100 - (amount * 0.36f)).roundToInt().coerceIn(6, 100)
            val radius = (1f + amount * 0.036f).coerceIn(1f, 16f)
            val gpuBlur = runCatching { PhotoGpuProcessor.gaussianBlur(source, radius) }.getOrNull()
            val blur = gpuBlur ?: run {
                val bw = max(1, source.width * downsample / 100)
                val bh = max(1, source.height * downsample / 100)
                val tiny = Bitmap.createScaledBitmap(source, bw, bh, true)
                Bitmap.createScaledBitmap(tiny, source.width, source.height, true).also { tiny.recycle() }
            }
            // subtle background tone-down on the blurred layer only (blended across the soft alpha edge)
            val blurUse = BgTone.matrix(toneLevel)?.let { m -> runCatching { PhotoGpuProcessor.applyColorMatrix(blur, m.array) }.getOrNull() } ?: blur
            // The subject mask is still produced by ML Kit; the full-resolution
            // blend is delegated to GLES. Keep the established CPU blend as fallback.
            if (foregroundRatio >= 0.01f) {
                val gpu = runCatching {
                    PhotoGpuProcessor.blendPortrait(source, blurUse, mask, mw, mh)
                }.getOrNull()
                if (gpu != null) {
                    if (blurUse !== blur) blurUse.recycle()
                    blur.recycle()
                    return gpu
                }
            }
            val w = source.width; val h = source.height
            val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val srcRow = IntArray(w); val blurRow = IntArray(w); val outRow = IntArray(w)
            var foregroundCount = 0
            for (y in 0 until h) {
                source.getPixels(srcRow, 0, w, 0, y, w, 1)
                blurUse.getPixels(blurRow, 0, w, 0, y, w, 1)
                val fy = ((y + 0.5f) * mh / h - 0.5f).coerceIn(0f, (mh-1).toFloat())
                val y0=fy.toInt(); val y1=min(mh-1,y0+1); val wy=fy-y0
                for (x in 0 until w) {
                    val fx=((x+0.5f)*mw/w-0.5f).coerceIn(0f,(mw-1).toFloat())
                    val x0=fx.toInt(); val x1=min(mw-1,x0+1); val wx=fx-x0
                    val top=mask[y0*mw+x0]+(mask[y0*mw+x1]-mask[y0*mw+x0])*wx
                    val bottom=mask[y1*mw+x0]+(mask[y1*mw+x1]-mask[y1*mw+x0])*wx
                    val confidence=(top+(bottom-top)*wy).coerceIn(0f,1f)
                    val t=((confidence-0.18f)/0.62f).coerceIn(0f,1f)
                    val fg=t*t*(3f-2f*t)
                    if(fg>0.8f) foregroundCount++
                    val orig=srcRow[x]; val softened=blurRow[x]; val bg=1f-fg
                    outRow[x]=Color.argb(Color.alpha(orig),
                        (Color.red(orig)*fg+Color.red(softened)*bg).roundToInt().coerceIn(0,255),
                        (Color.green(orig)*fg+Color.green(softened)*bg).roundToInt().coerceIn(0,255),
                        (Color.blue(orig)*fg+Color.blue(softened)*bg).roundToInt().coerceIn(0,255))
                }
                output.setPixels(outRow,0,w,0,y,w,1)
            }
            if (blurUse !== blur) blurUse.recycle()
            blur.recycle()
            if(foregroundCount < (w.toLong()*h/100L).toInt()) { output.recycle(); return null }
            return output
        } finally {
            if(small !== source) small.recycle()
        }
    }
}
