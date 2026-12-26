package com.example.videocam

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import com.awxkee.jxlcoder.JxlChannelsConfiguration
import com.awxkee.jxlcoder.JxlCoder
import com.awxkee.jxlcoder.JxlCompressionOption
import com.awxkee.jxlcoder.JxlDecodingSpeed
import com.awxkee.jxlcoder.JxlEffort
import java.io.ByteArrayOutputStream
import java.nio.ByteOrder
import java.nio.IntBuffer

/** HEIF and JPEG XL still encoders, 8 and 10 bit. */
object PhotoEncoders {
    const val JPEG = 0
    const val JXL = 1
    const val HEIF = 2
    val NAMES = listOf("JPEG", "JPEG XL", "HEIF")

    private const val HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC
    private const val TILE = 512
    private const val P010 = 54 // CodecCapabilities.COLOR_FormatYUVP010 (Android 13)

    private class Encoder(val name: String, val caps: CodecCapabilities)

    private fun findEncoder(tenBit: Boolean): Encoder? {
        val colour = if (tenBit) P010 else CodecCapabilities.COLOR_FormatYUV420Flexible
        val found = ArrayList<Pair<Boolean, Encoder>>()
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder || info.supportedTypes.none { it.equals(HEVC, true) }) continue
            val caps = runCatching { info.getCapabilitiesForType(HEVC) }.getOrNull() ?: continue
            if (colour !in caps.colorFormats) continue
            if (tenBit && caps.profileLevels.none { it.profile == CodecProfileLevel.HEVCProfileMain10 }) continue
            if (caps.videoCapabilities?.isSizeSupported(TILE, TILE) != true) continue
            val software = info.name.startsWith("c2.android") || info.name.startsWith("OMX.google")
            found.add(software to Encoder(info.name, caps))
        }
        return found.minByOrNull { if (it.first) 1 else 0 }?.second
    }

    /** True when this phone can write a HEIF at this bit depth. 10-bit needs Android 13 and a Main10 P010 encoder. */
    fun heifSupported(tenBit: Boolean): Boolean =
        (!tenBit || Build.VERSION.SDK_INT >= 33) && runCatching { findEncoder(tenBit) != null }.getOrDefault(false)

    private fun configure(enc: Encoder, codec: MediaCodec, tenBit: Boolean, quality: Int) {
        val f = MediaFormat.createVideoFormat(HEVC, TILE, TILE)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, if (tenBit) P010 else CodecCapabilities.COLOR_FormatYUV420Flexible)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0) // every tile is a key frame
        val profile = if (tenBit) CodecProfileLevel.HEVCProfileMain10 else CodecProfileLevel.HEVCProfileMain
        val level = enc.caps.profileLevels.filter { it.profile == profile }.maxOfOrNull { it.level }
        if (level != null) {
            f.setInteger(MediaFormat.KEY_PROFILE, profile)
            f.setInteger(MediaFormat.KEY_LEVEL, level)
        }
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL)
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC)
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        val ec = enc.caps.encoderCapabilities
        if (ec != null && ec.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CQ)) {
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_CQ)
            val range = ec.qualityRange
            f.setInteger(MediaFormat.KEY_QUALITY, range.lower + (range.upper - range.lower) * quality.coerceIn(0, 100) / 100)
        } else {
            // about 2..4 bits per pixel at the nominal 30 frames per second
            val bpp = 2.0 + (quality.coerceIn(85, 100) - 85) / 15.0 * 2.0
            val wanted = (TILE * TILE * 30 * bpp).toInt()
            f.setInteger(MediaFormat.KEY_BIT_RATE, enc.caps.videoCapabilities!!.bitrateRange.clamp(wanted))
        }
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    /**
     * Fills one tile of the encoder's input from the picture (full range BT.601 Y'CbCr, 4:2:0).
     * [px] holds the picture rows that this tile row covers, as RGB floats 0..1.
     */
    private fun fillTile(img: Image, px: FloatArray, w: Int, rows: Int, x0: Int, tenBit: Boolean) {
        val y = img.planes[0]; val u = img.planes[1]; val v = img.planes[2]
        val yb = y.buffer.order(ByteOrder.LITTLE_ENDIAN)
        val ub = u.buffer.order(ByteOrder.LITTLE_ENDIAN)
        val vb = v.buffer.order(ByteOrder.LITTLE_ENDIAN)
        val max = if (tenBit) 1023f else 255f
        val mid = if (tenBit) 512f else 128f
        fun put(b: java.nio.ByteBuffer, at: Int, value: Float) {
            val n = (value + 0.5f).toInt().coerceIn(0, max.toInt())
            if (tenBit) b.putShort(at, (n shl 6).toShort()) else b.put(at, n.toByte())
        }
        var j = 0
        while (j < TILE) {
            var i = 0
            while (i < TILE) {
                var rs = 0f; var gs = 0f; var bs = 0f
                for (dy in 0..1) for (dx in 0..1) {
                    val sx = minOf(x0 + i + dx, w - 1) // edge pixels are repeated past the picture
                    val sy = minOf(j + dy, rows - 1)
                    val o = (sy * w + sx) * 3
                    val r = px[o]; val g = px[o + 1]; val b = px[o + 2]
                    put(yb, (j + dy) * y.rowStride + (i + dx) * y.pixelStride, (0.299f * r + 0.587f * g + 0.114f * b) * max)
                    rs += r; gs += g; bs += b
                }
                val r = rs / 4f; val g = gs / 4f; val b = bs / 4f
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                put(ub, (j / 2) * u.rowStride + (i / 2) * u.pixelStride, (b - luma) / 1.772f * max + mid)
                put(vb, (j / 2) * v.rowStride + (i / 2) * v.pixelStride, (r - luma) / 1.402f * max + mid)
                i += 2
            }
            j += 2
        }
    }

    private fun rgbRows(bmp: Bitmap, y0: Int, rows: Int): FloatArray {
        val w = bmp.width
        val out = FloatArray(w * rows * 3)
        if (Deep.isDeep(bmp)) {
            val a = Deep.readRows(bmp, y0, rows)
            for (i in 0 until w * rows) for (c in 0..2) out[i * 3 + c] = a[i * 4 + c].coerceIn(0f, 1f)
        } else {
            val a = IntArray(w * rows)
            bmp.getPixels(a, 0, w, 0, y0, w, rows)
            for (i in a.indices) {
                out[i * 3] = ((a[i] shr 16) and 255) / 255f
                out[i * 3 + 1] = ((a[i] shr 8) and 255) / 255f
                out[i * 3 + 2] = (a[i] and 255) / 255f
            }
        }
        return out
    }

    /**
     * [bmp] as a HEIC file: 10-bit (HEVC Main10) when it is an RGBA_F16 picture, otherwise 8-bit. [displayP3] says
     * what the pixel values mean. Throws when the phone's encoder cannot do it.
     */
    fun heif(bmp: Bitmap, quality: Int, displayP3: Boolean, exif: ByteArray?): ByteArray {
        val tenBit = Deep.isDeep(bmp)
        val enc = findEncoder(tenBit) ?: throw IllegalStateException("No ${if (tenBit) "10-bit " else ""}HEVC encoder")
        val w = bmp.width
        val h = bmp.height
        val cols = (w + TILE - 1) / TILE
        val rows = (h + TILE - 1) / TILE
        val total = cols * rows
        val codec = MediaCodec.createByCodecName(enc.name)
        val frames = sortedMapOf<Long, ByteArray>()
        var config: ByteArray? = null
        try {
            configure(enc, codec, tenBit, quality)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var next = 0
            var inputDone = false
            var stripRow = -1
            var strip = FloatArray(0)
            var stripRows = 0
            var lastProgress = SystemClock.elapsedRealtime()
            var finished = false
            while (!finished) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        if (next < total) {
                            val row = next / cols
                            if (row != stripRow) {
                                stripRow = row
                                stripRows = minOf(TILE, h - row * TILE)
                                strip = rgbRows(bmp, row * TILE, stripRows)
                            }
                            val img = codec.getInputImage(index) ?: throw IllegalStateException("Encoder gave no input image")
                            fillTile(img, strip, w, stripRows, (next % cols) * TILE, tenBit)
                            val size = TILE * TILE * 3 / 2 * (if (tenBit) 2 else 1)
                            codec.queueInputBuffer(index, 0, size, next * 33_333L, 0)
                            next++
                        } else {
                            codec.queueInputBuffer(index, 0, 0, total * 33_333L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        }
                        lastProgress = SystemClock.elapsedRealtime()
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                if (out >= 0) {
                    if (info.size > 0) {
                        val buf = codec.getOutputBuffer(out)!!
                        val data = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.get(data)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) config = data
                        else {
                            check(info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) { "Encoder made a non-key tile" }
                            frames[info.presentationTimeUs] = data
                        }
                    }
                    finished = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(out, false)
                    lastProgress = SystemClock.elapsedRealtime()
                } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    codec.outputFormat.getByteBuffer("csd-0")?.let { b -> config = ByteArray(b.remaining()).also { b.duplicate().get(it) } }
                }
                check(SystemClock.elapsedRealtime() - lastProgress < 10_000) { "HEVC encoder stopped responding" }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
        check(frames.size == total) { "Encoder returned ${frames.size} of $total tiles" }
        var sets = config?.let { HeifBox.parameterSets(it) } ?: emptyList()
        if (sets.size < 3) sets = HeifBox.parameterSets(frames.values.first())
        check(sets.size >= 3) { "Encoder gave no parameter sets" }
        return HeifBox.heic(
            HeifBox.Picture(
                w, h, TILE, cols, rows, if (tenBit) 10 else 8, sets, frames.values.map { HeifBox.sample(it) },
                if (displayP3) 12 else 1, if (displayP3) displayP3Icc() else null, exif
            )
        )
    }

    /** The system's Display P3 ICC profile, taken from a tiny JPEG it writes. */
    private fun displayP3Icc(): ByteArray? {
        val b = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        b.setColorSpace(ColorSpace.get(ColorSpace.Named.DISPLAY_P3))
        val o = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 90, o)
        b.recycle()
        return HeifBox.iccOfJpeg(o.toByteArray())
    }

    /**
     * [bmp] as JPEG XL. A 10-bit (RGBA_F16) picture is handed to the library as RGBA_1010102 (Android 13+): its
     * RGBA_F16 path reads half floats as integers and would save a wrong picture.
     */
    fun jxl(bmp: Bitmap, quality: Int, displayP3: Boolean, exif: ByteArray?): ByteArray {
        var input = bmp
        if (Deep.isDeep(bmp)) {
            check(Build.VERSION.SDK_INT >= 33) { "10-bit JPEG XL needs Android 13" }
            val w = bmp.width
            val h = bmp.height
            val packed = IntArray(w * h)
            var y = 0
            while (y < h) {
                val n = minOf(64, h - y)
                val a = Deep.readRows(bmp, y, n)
                for (i in 0 until w * n) {
                    fun q(c: Int) = (a[i * 4 + c].coerceIn(0f, 1f) * 1023f + 0.5f).toInt()
                    packed[y * w + i] = (3 shl 30) or (q(2) shl 20) or (q(1) shl 10) or q(0)
                }
                y += n
            }
            input = Bitmap.createBitmap(
                w, h, Bitmap.Config.RGBA_1010102, false,
                ColorSpace.get(if (displayP3) ColorSpace.Named.DISPLAY_P3 else ColorSpace.Named.SRGB)
            )
            input.copyPixelsFromBuffer(IntBuffer.wrap(packed))
        }
        return try {
            val data = JxlCoder.encode(
                input, JxlChannelsConfiguration.RGB, JxlCompressionOption.LOSSY, JxlEffort.CHEETAH,
                quality.coerceIn(30, 100), JxlDecodingSpeed.SLOWEST
            )
            HeifBox.jxlWithExif(data, exif)
        } finally {
            if (input !== bmp) input.recycle()
        }
    }
}
