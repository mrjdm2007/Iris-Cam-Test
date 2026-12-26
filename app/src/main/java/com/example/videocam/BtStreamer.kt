package com.example.videocam

import java.io.DataInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Camera side: controls and status travel over Bluetooth, picture and sound over Wi-Fi. */
class BtStreamer(
    private val control: BtLink,
    private val state: ((String) -> Unit) -> Unit,
    private val onCommand: (String, String) -> Unit,
    private val onClosed: () -> Unit,
    private val snapshot: (hd: Boolean, quality: Int, done: (ByteArray?) -> Unit) -> Boolean
) {
    @Volatile private var running = true
    @Volatile private var video: BtLink? = null
    private var server: ServerSocket? = null
    private var offeredAt = 0L
    @Volatile private var ackAt = 0L
    /** Why the camera side is paused (app in background, settings open), or null while live. */
    @Volatile var pause: String? = null
    @Volatile private var viewerAway = false
    @Volatile private var heard = System.currentTimeMillis()
    @Volatile private var hd = true
    @Volatile private var quality = 86
    private val inFlight = AtomicInteger(0)
    private val sentTimes = java.util.concurrent.ConcurrentLinkedQueue<Long>()

    fun start() {
        heard = System.currentTimeMillis()
        control.onMessage = { type, data ->
            heard = System.currentTimeMillis()
            if (type == BtLink.WANT_VIDEO) { // data: 1 = the monitor has no video connection
                viewerAway = false
                if ((video?.alive != true || data.firstOrNull() == 1.toByte()) && System.currentTimeMillis() - offeredAt > 2500) offerVideo()
            }
            if (type == BtLink.PAUSE) viewerAway = true
            if (type == BtLink.CMD) String(data).split('\n').let { if (it.size == 2) { if (it[0] == "monres") hd = it[1] == "1080" else onCommand(it[0], it[1]) } }
        }
        control.onClosed = { onClosed() }
        Thread {
            while (running && control.alive) {
                // the monitor pings while it is watching; silence means the link is half-dead
                if (!viewerAway && System.currentTimeMillis() - heard > 10_000) { control.close(); break }
                val why = pause
                if (control.pending() > 2) { Thread.sleep(200); continue } // Bluetooth is behind: skip, don't pile up
                if (why == null) state { control.send(BtLink.STATE, it.toByteArray()) }
                else control.send(BtLink.STATE, org.json.JSONObject().put("paused", why).toString().toByteArray())
                Thread.sleep(400)
            }
        }.start()
        Thread { pictureLoop() }.start()
    }

    /** Microphone samples (48 kHz mono), sent over Wi-Fi with the picture. Dropped when the link is busy, to stay live. */
    fun pushAudio(pcm: ByteArray, n: Int) {
        val v = video?.takeIf { it.alive } ?: return
        if (pause == null && !viewerAway && v.pending() < 16) v.send(BtLink.AUDIO, Adpcm.encode(pcm, n))
    }

    fun stop(sayBye: Boolean = false) {
        running = false
        control.onClosed = {}
        if (sayBye) control.bye() else control.close()
        video?.close()
        runCatching { server?.close() }
    }

    private fun addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && (it.name.startsWith("wlan") || it.name.startsWith("ap") || it.name.startsWith("swlan")) }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    /** Opens a one-time port and tells the monitor, over Bluetooth, where to connect. */
    private fun offerVideo() {
        offeredAt = System.currentTimeMillis()
        video?.close()
        runCatching { server?.close() }
        val s = ServerSocket(0).also { server = it; it.soTimeout = 15_000 }
        val token = UUID.randomUUID().toString()
        Thread {
            runCatching {
                val sock = s.accept()
                sock.soTimeout = 3000
                val got = ByteArray(token.length).also { DataInputStream(sock.getInputStream()).readFully(it) }
                if (String(got) != token) { sock.close(); return@runCatching }
                sock.soTimeout = 0
                sock.tcpNoDelay = true
                sock.trafficClass = 0x88 // ask the network to treat this as video
                inFlight.set(0)
                sentTimes.clear()
                val link = BtLink(sock.getInputStream(), sock.getOutputStream(), sock, control.peer)
                link.onMessage = { type, _ -> if (type == BtLink.ACK) acknowledged() }
                video = link
                link.start()
            }
            runCatching { s.close() }
        }.start()
        control.send(BtLink.WIFI, "${s.localPort} $token ${addresses().joinToString(" ")}".toByteArray())
    }

    /** Lower the JPEG quality when pictures take long to arrive, raise it again when the network is quick. */
    private fun acknowledged() {
        val now = System.currentTimeMillis()
        ackAt = now
        val took = now - (sentTimes.poll() ?: now)
        quality = if (took > 250) (quality - 4).coerceAtLeast(68) else if (took < 140) (quality + 1).coerceAtMost(92) else quality
        inFlight.updateAndGet { maxOf(0, it - 1) }
    }

    private fun pictureLoop() {
        try {
            while (running && control.alive) {
                val v = video?.takeIf { it.alive }
                if (v == null || pause != null || viewerAway) { Thread.sleep(100); continue }
                val start = System.currentTimeMillis()
                // at most 3 pictures on their way, so delay can't pile up
                if (inFlight.get() >= 3 && start - ackAt > 1500) { inFlight.set(0); sentTimes.clear(); ackAt = start }
                if (inFlight.get() < 3) {
                    inFlight.incrementAndGet()
                    val captured = snapshot(hd, quality) { jpeg ->
                        if (jpeg != null && v.alive) { sentTimes.add(System.currentTimeMillis()); v.send(BtLink.JPEG, jpeg) }
                        else inFlight.updateAndGet { maxOf(0, it - 1) }
                    }
                    if (!captured) inFlight.updateAndGet { maxOf(0, it - 1) }
                }
                Thread.sleep((33 - (System.currentTimeMillis() - start)).coerceAtLeast(5)) // 30 fps at most
            }
        } catch (t: Throwable) {
            android.util.Log.w("IrisCam", "Monitor video failed", t)
            control.close()
        }
    }
}
