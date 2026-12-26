package com.example.videocam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Surface
import java.io.DataOutputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Hardware H.264 for one browser over a WebSocket, drawn by the preview's GPU pass. */
class WebH264(
    private val grade: () -> PreviewGrade,
    private val rotation: () -> Int,
    private val shortSide: () -> Int,
    private val taken: () -> Boolean // the nearby-phone monitor owns the encoder output
) {
    private val viewing = AtomicBoolean(false)
    @Volatile private var viewer: Socket? = null

    fun close() { runCatching { viewer?.close() } }

    fun serve(sock: Socket, key: String, raw: OutputStream) {
        val accept = android.util.Base64.encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
            android.util.Base64.NO_WRAP
        )
        raw.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
        raw.flush()
        // closing without sending anything makes the page use the JPEG stream instead
        if (taken() || !viewing.compareAndSet(false, true)) return
        viewer = sock
        sock.sendBufferSize = 256 * 1024
        runCatching { sock.tcpNoDelay = true; sock.trafficClass = 0x88 }
        val out = DataOutputStream(raw.buffered(32 * 1024))
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var current: List<Int> = emptyList()
        val inFlight = AtomicInteger(0)
        var max1080 = true
        var high = true
        var pingAt = 0L
        var sentAt = System.currentTimeMillis()
        var turn = -1
        var turnAt = 0L
        var lastPts = 0L
        var rate = 0 // bits per second in use
        var busyMs = 0L // time spent blocked on the network in this window
        var windowAt = System.currentTimeMillis()

        /** One binary WebSocket message: [type] then the parts. */
        fun send(type: Int, head: ByteArray, data: ByteArray) {
            val n = 1 + head.size + data.size
            out.write(0x82)
            if (n < 126) out.write(n)
            else if (n < 65536) { out.write(126); out.writeShort(n) }
            else { out.write(127); out.writeLong(n.toLong()) }
            out.write(type); out.write(head); out.write(data); out.flush()
        }
        fun release() {
            if (surface != null && grade().mirror === surface) grade().mirror = null
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            surface?.release()
            codec = null; surface = null; current = emptyList()
        }
        try {
            val info = MediaCodec.BufferInfo()
            while (!sock.isClosed && !taken()) {
                val now = System.currentTimeMillis()
                if (now - pingAt > 1000) { pingAt = now; send(0, ByteArray(0), ByteArray(0)) } // notices a closed tab
                if (now - sentAt > 1500) { inFlight.set(0); sentAt = now }
                val deg = rotation()
                if (deg != turn || now - turnAt > 1000) { turn = deg; turnAt = now; send(3, ByteArray(0), java.nio.ByteBuffer.allocate(4).putInt(deg).array()) }
                val g = grade()
                val sw = g.srcW
                val sh = g.srcH
                if (sw == 0 || sh == 0) { Thread.sleep(100); continue }
                val p = if (max1080) shortSide() else 720
                fun round(x: Int) = (x + 8) / 16 * 16
                val w = if (sw <= sh) p else round(p * sw / sh)
                val h = if (sw <= sh) round(p * sh / sw) else p
                val want = listOf(w, h)
                if (want != current) {
                    release()
                    current = want
                    inFlight.set(0)
                    val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, if (p == 1080) 16_000_000 else 10_000_000)
                        setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                        if (android.os.Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    if (high) { // High profile: visibly sharper than the default at the same bitrate
                        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                    }
                    val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    codec = c
                    try {
                        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    } catch (e: Exception) {
                        if (high) high = false else if (p == 1080) max1080 = false else throw e
                        release()
                        continue
                    }
                    rate = if (p == 1080) 16_000_000 else 10_000_000
                    surface = c.createInputSurface()
                    c.start()
                    g.mirrorW = w; g.mirrorH = h
                    g.mirrorGate = { (inFlight.get() < 5).also { if (it) inFlight.incrementAndGet() } }
                }
                // set every pass: a camera restart brings a new renderer
                if (g.mirror !== surface) g.mirror = surface
                val c = codec ?: continue
                val i = c.dequeueOutputBuffer(info, 10_000)
                if (i < 0) continue
                val data = ByteArray(info.size)
                c.getOutputBuffer(i)!!.apply { position(info.offset); limit(info.offset + info.size); get(data) }
                c.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    send(1, java.nio.ByteBuffer.allocate(12).putInt(current[0]).putInt(current[1]).putInt(rotation()).array(), data)
                    turn = -1
                } else {
                    // how long this picture lasts (90 kHz ticks), so the browser plays at the camera's real rate
                    val ticks = if (lastPts == 0L) 3000 else ((info.presentationTimeUs - lastPts) * 9 / 100).coerceIn(1500L, 18000L).toInt()
                    lastPts = info.presentationTimeUs
                    val meta = java.nio.ByteBuffer.allocate(5).put((if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) 1 else 0).toByte()).putInt(ticks).array()
                    val before = System.currentTimeMillis()
                    send(2, meta, data)
                    val after = System.currentTimeMillis()
                    busyMs += after - before
                    if (after - windowAt >= 2000) { // lower the bitrate only while sending can't keep up, then win it back
                        val share = busyMs.toFloat() / (after - windowAt)
                        val top = if (minOf(current[0], current[1]) >= 1080) 16_000_000 else 10_000_000
                        val next = if (share > 0.5f) (rate * 3 / 4).coerceAtLeast(4_000_000)
                            else if (share < 0.2f) (rate / 8 * 9).coerceAtMost(top) else rate
                        if (next != rate) {
                            rate = next
                            runCatching { c.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, next) }) }
                        }
                        busyMs = 0L; windowAt = after
                    }
                    sentAt = System.currentTimeMillis()
                    inFlight.updateAndGet { maxOf(0, it - 1) }
                }
            }
        } catch (_: Exception) {
        } finally {
            release()
            viewing.set(false)
        }
    }
}
