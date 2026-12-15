package com.example.videocam

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import java.util.Random

/** One entry of the lighting picker. [asset] is the cropped photo shown next to it. */
class LightingMode(val name: String, val desc: String, val asset: String)

object LightingModes {
    val all: List<LightingMode> = listOf(
        LightingMode("Thunder / Lightning", "Stark, sudden, cool electric blue-white flashes with hard dramatic shadows", "lighting/lt01.jpg"),
        LightingMode("Campfire / Fireplace", "Deep, flickering warm amber and fiery orange glow from a hearth or camp", "lighting/lt02.jpg"),
        LightingMode("TV Screen Glow", "Shifting, flickering cool cyan, teal and pale blue bouncing onto the viewer", "lighting/lt03.jpg"),
        LightingMode("Emergency / Siren", "Rapidly alternating, high-intensity split red and blue strobe illumination", "lighting/lt04.jpg"),
        LightingMode("Golden Hour / Sunset", "Deep, radiant honey-gold warm continuous glow with glowing rim-lit highlights", "lighting/lt05.jpg"),
        LightingMode("Neon Cyberpunk", "Saturated, vibrant pink and blue neon nightlife illumination", "lighting/lt06.jpg"),
        LightingMode("Bioluminescence", "Glowing, ethereal aquatic cyan lighting casting mysterious oceanic tones", "lighting/lt07.jpg"),
        LightingMode("Welding / Industrial", "Blinding, erratic cool blue-white electric spark flash with harsh-contrast shadows", "lighting/lt08.jpg"),
        LightingMode("Passing Headlights", "Sweeping, directional warm halogen and cool headlight beams passing by", "lighting/lt09.jpg"),
        LightingMode("Club / Party Strobe", "Rapid pulsing multi-colour strobe effect with vibrant green, violet and party light", "lighting/lt10.jpg"),
        LightingMode("Tactical Red", "Monochromatic red glow, dramatic combat / darkroom / submarine atmosphere", "lighting/lt11.jpg"),
        LightingMode("Aurora Borealis", "Ethereal, gently pulsing spectral green and violet ambient glow", "lighting/lt12.jpg"),
        LightingMode("Fireworks Flash", "Explosive, vibrant bursts of multi-colour gold, red and blue pyrotechnic flashes", "lighting/lt13.jpg"),
        LightingMode("Sci-Fi Alien Glow", "Eerie, radioactive vibrant acid green and phosphor glowing light", "lighting/lt14.jpg"),
        LightingMode("Moonlit Fog", "Desaturated, diffused pale silvery nocturnal light through misty atmospheric darkness", "lighting/lt15.jpg")
    )
}

/** A soft coloured light (or a tiny dot) in screen-relative coordinates. Radius is relative to sqrt(width * height). */
class LightSpot {
    var x = 0f
    var y = 0f
    var r = 0f
    var cr = 0
    var cg = 0
    var cb = 0
    var a = 0f
    var dot = false
}

/**
 * Live lighting conditions: every frame is a dark base colour plus a handful of coloured lights in different zones of
 * the screen that move, flicker and flash like the real thing. Mirror of the JavaScript engine in monitor.html.
 */
class LightingEngine(val mode: Int) {
    val baseRgb = FloatArray(3)
    val spots = ArrayList<LightSpot>(80)
    var count = 0
        private set

    private val rnd = Random()
    private var t0 = -1.0
    private var last = 0.0

    // per-mode state
    private var next = -1.0
    private var started = false
    private var pulses = ArrayList<DoubleArray>()
    private var scale = 1.0
    private var sx = 0.7
    private val c = DoubleArray(3)
    private val tc = DoubleArray(3)
    private val c2 = DoubleArray(3)
    private var ci = 0.7
    private var ti = 0.7
    private var ci2 = 0.4
    private var cx = 0.1
    private var tx = 0.1
    private var on = false
    private var glow = 0.0
    private var acc = 0.0
    private val sparks = ArrayList<DoubleArray>()      // x, y, vx, vy, age
    private val plankton = ArrayList<DoubleArray>()    // x, y, t, life, colourIdx
    private val cars = ArrayList<DoubleArray>()        // t, dir, dur, warm, y
    private val bursts = ArrayList<DoubleArray>()      // t, x, y, colourIdx, 10 angles

    private fun hash(n: Int): Double {
        var x = n * 374761393 + 668265263
        x = (x xor (x ushr 13)) * 1274126177
        x = x xor (x ushr 16)
        return (x and 0xFFFFFF) / 16777215.0
    }

    private fun noise(x: Double, seed: Int): Double {
        val i = floor(x).toInt()
        val f = x - floor(x)
        val s = f * f * (3 - 2 * f)
        val k = seed * 7919
        val a = hash(i * 131 + k)
        val b = hash((i + 1) * 131 + k)
        return a + (b - a) * s
    }

    private fun rr(a: Double, b: Double) = a + rnd.nextDouble() * (b - a)
    private fun clamp(v: Double, a: Double, b: Double) = if (v < a) a else if (v > b) b else v

    private fun setBase(r: Double, g: Double, b: Double) {
        baseRgb[0] = clamp(r, 0.0, 255.0).toFloat()
        baseRgb[1] = clamp(g, 0.0, 255.0).toFloat()
        baseRgb[2] = clamp(b, 0.0, 255.0).toFloat()
    }

    private fun add(x: Double, y: Double, r: Double, cr: Int, cg: Int, cb: Int, a: Double, dot: Boolean = false) {
        if (a <= 0.003) return
        val s: LightSpot
        if (count < spots.size) s = spots[count] else {
            s = LightSpot()
            spots.add(s)
        }
        s.x = x.toFloat(); s.y = y.toFloat(); s.r = r.toFloat()
        s.cr = cr; s.cg = cg; s.cb = cb
        s.a = (if (a > 1.0) 1.0 else a).toFloat()
        s.dot = dot
        count++
    }

    private fun add(x: Double, y: Double, r: Double, col: IntArray, a: Double, dot: Boolean = false) =
        add(x, y, r, col[0], col[1], col[2], a, dot)

    /** Advance to [now] seconds (any monotonic clock) and fill [baseRgb] and [spots]. */
    fun update(now: Double) {
        if (t0 < 0) {
            t0 = now
            last = now
        }
        val dt = min(0.1, max(0.001, now - last))
        last = now
        val t = now - t0
        count = 0
        when (mode) {
            0 -> thunder(t)
            1 -> campfire(t)
            2 -> tv(t, dt)
            3 -> siren(t)
            4 -> golden(t)
            5 -> neon(t)
            6 -> bio(t)
            7 -> welding(t, dt)
            8 -> headlights(t)
            9 -> club(t)
            10 -> tactical(t)
            11 -> aurora(t)
            12 -> fireworks(t)
            13 -> alien(t)
            else -> fog(t)
        }
    }

    // 0 THUNDER
    private fun thunder(t: Double) {
        if (!started) {
            started = true; next = 0.8; sx = 0.7; scale = 1.0
        }
        if (t >= next) {
            pulses = ArrayList()
            val n = 2 + rnd.nextInt(3)
            var at = t
            scale = if (rnd.nextDouble() < 0.3) 0.4 else 1.0
            for (i in 0 until n) {
                pulses.add(doubleArrayOf(at, (if (i == 0 || i == n - 1) 0.7 else 0.45) + rnd.nextDouble() * 0.3))
                at += 0.05 + rnd.nextDouble() * 0.12
            }
            sx = 0.15 + rnd.nextDouble() * 0.7
            next = t + 2.2 + rnd.nextDouble() * 6
        }
        var env = 0.0
        var tail = 0.0
        for (p in pulses) {
            val age = t - p[0]
            if (age < 0) continue
            val e = p[1] * exp(-age * 16) * min(1.0, age / 0.012 + 0.15)
            if (e > env) env = e
            tail = max(tail, p[1] * 0.35 * exp(-age * 3.2))
        }
        env *= scale; tail *= scale
        setBase(3 + env * 120 + tail * 30, 5 + env * 140 + tail * 40, 11 + env * 190 + tail * 70)
        add(0.2, 0.85, 1.0, 25, 50, 120, 0.22 + 0.08 * noise(t * 0.6, 1))
        add(sx, 0.12, 0.9, 205, 225, 255, env)
        add(sx, 0.3, 1.4, 120, 160, 255, env * 0.6 + tail * 0.5)
        add(1 - sx, 0.7, 0.8, 90, 120, 230, tail * 0.5)
    }

    // 1 CAMPFIRE
    private fun campfire(t: Double) {
        val f1 = clamp(0.62 + 0.38 * noise(t * 8, 1) + 0.12 * (noise(t * 23, 2) - 0.5), 0.2, 1.0)
        val f2 = clamp(0.6 + 0.4 * noise(t * 9 + 7, 3), 0.2, 1.0)
        val f3 = clamp(0.6 + 0.4 * noise(t * 11 + 3, 4), 0.2, 1.0)
        val f4 = clamp(0.55 + 0.45 * noise(t * 14 + 1, 5), 0.2, 1.0)
        setBase(18.0, 5.0, 0.0)
        add(0.5 + 0.1 * (noise(t * 1.8, 6) - 0.5), 1.05, 0.95, 255, 100, 15, 0.9 * f1)
        add(0.25 + 0.1 * (noise(t * 2.2, 7) - 0.5), 1.0, 0.7, 255, 150, 30, 0.65 * f2)
        add(0.78 + 0.1 * (noise(t * 2.0, 8) - 0.5), 1.0, 0.7, 255, 60, 0, 0.65 * f3)
        add(0.5 + 0.06 * (noise(t * 3.1, 9) - 0.5), 0.82, 0.45, 255, 190, 70, 0.5 * f4)
        add(0.5, 0.15, 0.9, 90, 26, 0, 0.35 * f1)
    }

    // 2 TV SCREEN GLOW
    private val tvPalette = arrayOf(
        intArrayOf(60, 200, 255), intArrayOf(0, 170, 190), intArrayOf(150, 215, 255),
        intArrayOf(30, 110, 200), intArrayOf(205, 240, 255), intArrayOf(10, 130, 150)
    )

    private fun tv(t: Double, dt: Double) {
        if (!started) {
            started = true; next = 0.0
            for (i in 0..2) { c[i] = tvPalette[0][i].toDouble(); tc[i] = c[i]; c2[i] = tvPalette[1][i].toDouble() }
            ci = 0.7; ti = 0.7; ci2 = 0.4; cx = 0.1; tx = 0.1
        }
        if (t >= next) {
            val p = tvPalette[rnd.nextInt(tvPalette.size)]
            for (i in 0..2) tc[i] = p[i].toDouble()
            val q = rnd.nextDouble()
            ti = if (q < 0.14) 0.12 else if (q < 0.3) 1.0 else 0.35 + rnd.nextDouble() * 0.55
            tx = 0.02 + rnd.nextDouble() * 0.2
            next = t + 0.1 + rnd.nextDouble() * (if (rnd.nextDouble() < 0.3) 1.5 else 0.5)
            val p2 = tvPalette[rnd.nextInt(tvPalette.size)]
            for (i in 0..2) c2[i] = p2[i].toDouble()
        }
        val k = 1 - exp(-dt * 16)
        val k2 = 1 - exp(-dt * 4)
        for (i in 0..2) c[i] += (tc[i] - c[i]) * k
        ci += (ti - ci) * k
        ci2 += (ti * 0.7 - ci2) * k2
        cx += (tx - cx) * k2
        setBase(3 + ci * 10, 6 + ci * 22, 10 + ci * 32)
        add(cx, 0.32, 1.1, c[0].toInt(), c[1].toInt(), c[2].toInt(), 0.95 * ci)
        add(0.45, 1.0, 0.8, c2[0].toInt(), c2[1].toInt(), c2[2].toInt(), 0.55 * ci2)
        add(0.9, 0.7, 0.6, 20, 80, 120, 0.2)
    }

    // 3 EMERGENCY / SIREN
    private fun sirenEnv(p: Double): Double {
        var best = 0.0
        for (k in 0..2) {
            val a = p - k * 0.1
            if (a >= 0) {
                val e = exp(-a * 22)
                if (e > best) best = e
            }
        }
        return best
    }

    private fun siren(t: Double) {
        val cyc = t % 1.0
        val red = if (cyc < 0.5) sirenEnv(cyc) else 0.0
        val blue = if (cyc >= 0.5) sirenEnv(cyc - 0.5) else 0.0
        setBase(5 + red * 60, 0.0, 8 + blue * 70)
        add(0.0, 0.4, 1.0, 255, 20, 20, red)
        add(0.2, 0.85, 0.7, 255, 40, 30, red * 0.55)
        add(1.0, 0.4, 1.0, 30, 60, 255, blue)
        add(0.8, 0.85, 0.7, 40, 90, 255, blue * 0.55)
        add(0.5, 0.5, 1.0, 60, 0, 90, 0.2)
    }

    // 4 GOLDEN HOUR
    private fun golden(t: Double) {
        val br = 0.93 + 0.07 * noise(t * 0.4, 1)
        setBase(150.0, 70.0, 14.0)
        add(0.9 + 0.03 * sin(t * 0.3), 0.1, 0.9, 255, 190, 90, 0.8 * br)
        add(0.78 + 0.04 * sin(t * 0.21), 0.0, 0.6, 255, 228, 150, 0.6 * br)
        add(0.2 + 0.05 * sin(t * 0.17), 0.95, 0.8, 255, 120, 30, 0.55)
        add(0.5 + 0.3 * sin(t * 0.2), 0.5 + 0.2 * cos(t * 0.17), 0.5, 255, 210, 130, 0.22)
    }

    // 5 NEON CYBERPUNK
    private fun neon(t: Double) {
        setBase(8.0, 0.0, 18.0)
        add(0.5 + 0.4 * sin(t * 0.35), 0.3 + 0.25 * sin(t * 0.5 + 1), 0.6, 255, 20, 140, 0.9)
        add(0.5 + 0.4 * cos(t * 0.3 + 2), 0.6 + 0.3 * sin(t * 0.4), 0.6, 0, 210, 255, 0.85)
        add(0.5 + 0.35 * sin(t * 0.22 + 4), 0.5 + 0.4 * cos(t * 0.27), 0.65, 130, 40, 255, 0.65)
        val gate = noise(t * 1.3, 5) > 0.7
        val flick = if (gate && noise(t * 30, 4) > 0.5) 0.15 else 1.0
        add(0.92, 0.22, 0.45, 255, 60, 200, 0.8 * flick)
        add(0.08, 0.72 + 0.05 * sin(t * 0.7), 0.45, 0, 255, 230, 0.6 + 0.1 * noise(t * 4, 6))
        add(0.5, 0.95, 0.5, 255, 40, 120, 0.3 + 0.2 * sin(t * 0.9))
    }

    // 6 BIOLUMINESCENCE
    private val bioPalette = arrayOf(
        intArrayOf(0, 255, 220), intArrayOf(0, 170, 255), intArrayOf(40, 255, 180), intArrayOf(0, 120, 200), intArrayOf(90, 255, 255)
    )

    private fun bio(t: Double) {
        if (!started) {
            started = true; next = 0.3
        }
        if (t >= next) {
            plankton.add(doubleArrayOf(rr(0.1, 0.9), rr(0.3, 0.95), t, rr(2.2, 3.6), rnd.nextInt(bioPalette.size).toDouble()))
            if (plankton.size > 8) plankton.removeAt(0)
            next = t + rr(0.5, 1.8)
        }
        setBase(0.0, 22.0, 34.0)
        add(0.5, -0.1, 1.2, 20, 110, 140, 0.5 + 0.15 * sin(t * 0.5))
        for (i in 0 until 5) {
            val col = bioPalette[i]
            val q = sin(t * 0.6 + i * 2)
            add(
                0.5 + 0.45 * sin(t * (0.13 + 0.05 * i) + i * 1.7), 0.5 + 0.45 * cos(t * (0.11 + 0.04 * i) + i * 2.3),
                0.4 + 0.12 * sin(t * 0.4 + i), col, 0.22 + 0.2 * q * q
            )
        }
        for (p in plankton) {
            val u = (t - p[2]) / p[3]
            if (u < 0 || u > 1) continue
            add(p[0], p[1] - 0.06 * (t - p[2]), 0.2 + 0.15 * u, bioPalette[p[4].toInt()], 0.8 * sin(PI * u))
        }
    }

    // 7 WELDING
    private fun welding(t: Double, dt: Double) {
        if (!started) {
            started = true; on = false; next = 0.5; glow = 0.0; acc = 0.0
        }
        if (t >= next) {
            on = !on
            next = t + if (on) rr(0.3, 1.5) else rr(0.15, 0.7)
        }
        var intensity = 0.0
        if (on) {
            intensity = 0.55 + 0.45 * noise(t * 60, 6)
            if (rnd.nextDouble() < 0.12) intensity = 1.0
            glow = intensity
            acc += dt * 45
            while (acc >= 1 && sparks.size < 30) {
                acc -= 1
                val ang = rr(-PI * 0.95, -PI * 0.05)
                val sp = rr(0.25, 0.7)
                sparks.add(doubleArrayOf(0.5, 0.62, cos(ang) * sp, sin(ang) * sp, 0.0))
            }
        } else {
            glow *= exp(-dt * 10)
            acc = 0.0
        }
        val it = sparks.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p[4] += dt; p[0] += p[2] * dt; p[1] += p[3] * dt; p[3] += 1.1 * dt
            if (p[4] > 0.7 || p[1] > 1.05) it.remove()
        }
        val g = if (on) intensity else glow
        setBase(6 + g * 40, 8 + g * 55, 14 + g * 110)
        val x = 0.5 + 0.03 * (noise(t * 9, 7) - 0.5)
        add(x, 0.6, 0.5 + 0.5 * g, 190, 215, 255, g)
        add(x, 0.62, 0.22, 255, 255, 255, g * g)
        add(0.5, 0.5, 0.9, 70, 120, 255, 0.45 * g)
        for (q in sparks) add(q[0], q[1], 0.007, 255, 200, 120, 1 - q[4] / 0.7, true)
    }

    // 8 PASSING HEADLIGHTS
    private fun headlights(t: Double) {
        if (!started) {
            started = true; next = 0.6
        }
        if (t >= next) {
            cars.add(doubleArrayOf(t, if (rnd.nextBoolean()) 1.0 else -1.0, rr(1.6, 3.4), if (rnd.nextDouble() < 0.55) 1.0 else 0.0, rr(0.5, 0.68)))
            next = t + rr(3.0, 7.0)
        }
        var gl = 0.0
        add(0.08, 0.05, 0.6, 255, 190, 90, 0.25)
        add(0.9, 0.1, 0.5, 200, 230, 255, 0.18)
        val it = cars.iterator()
        while (it.hasNext()) {
            val car = it.next()
            val u = (t - car[0]) / car[2]
            if (u > 1) { it.remove(); continue }
            val bell = sin(PI * u).pow(1.5)
            val x = if (car[1] > 0) -0.4 + 1.8 * u else 1.4 - 1.8 * u
            val warm = car[3] > 0.5
            val r = if (warm) 255 else 190
            val g = if (warm) 215 else 220
            val b = if (warm) 140 else 255
            add(x, car[4], 0.8, r, g, b, 0.95 * bell)
            add(x - car[1] * 0.12, car[4] + 0.02, 0.35, 255, 255, 255, 0.55 * bell)
            add(x, 0.88, 0.6, r, g, b, 0.4 * bell)
            gl = max(gl, bell)
        }
        setBase(5 + gl * 30, 7 + gl * 28, 13 + gl * 22)
    }

    // 9 CLUB / PARTY STROBE
    private val clubPalette = arrayOf(
        intArrayOf(0, 255, 110), intArrayOf(150, 60, 255), intArrayOf(255, 40, 200), intArrayOf(40, 120, 255), intArrayOf(255, 230, 60)
    )

    private fun club(t: Double) {
        val bp = t % 0.5
        val beat = floor(t / 0.5).toInt()
        val env = exp(-bp * 6)
        val cyc = t % 8
        val strobe = cyc > 6.8 && (t * 12) % 1 < 0.3
        setBase(6.0, 0.0, 10.0)
        for (i in 0 until 5) {
            val col = clubPalette[(i + beat) % 5]
            add(
                0.5 + 0.5 * sin(t * (0.9 + 0.3 * i) + i * 1.3), 0.5 + 0.45 * cos(t * (0.7 + 0.2 * i) + i * 0.9),
                0.5, col, 0.5 + 0.4 * env
            )
        }
        add(0.5, 0.5, 1.2, clubPalette[beat % 5], 0.3 * env)
        if (strobe) add(0.5, 0.5, 2.0, 255, 255, 255, 1.0)
    }

    // 10 TACTICAL RED
    private fun tactical(t: Double) {
        val p = 0.5 + 0.5 * sin(t * 2.6)
        val fl = if (noise(t * 40, 8) > 0.92) 0.5 else 1.0
        setBase(28 + 20 * p, 0.0, 0.0)
        add(0.5, 0.0, 1.0, 255, 15, 10, (0.35 + 0.65 * p) * fl)
        add(0.05, 0.55, 0.7, 255, 30, 20, (0.3 + 0.3 * p) * fl)
        add(0.95, 0.55, 0.7, 255, 30, 20, (0.3 + 0.3 * p) * fl)
        add(0.5 + 0.55 * sin(t * 2.6), 0.55 + 0.1 * sin(t * 1.3), 0.5, 255, 60, 40, 0.55)
    }

    // 11 AURORA
    private fun aurora(t: Double) {
        setBase(2.0, 8.0, 16.0)
        add(0.2 + 0.3 * sin(t * 0.12), 0.15 + 0.1 * sin(t * 0.2), 0.7, 70, 255, 150, 0.6 + 0.25 * sin(t * 0.35))
        add(0.7 + 0.25 * sin(t * 0.09 + 2), 0.2 + 0.1 * sin(t * 0.17 + 1), 0.7, 40, 230, 190, 0.5)
        add(0.5 + 0.3 * sin(t * 0.15 + 4), 0.05, 0.65, 150, 80, 230, 0.4 + 0.2 * sin(t * 0.3 + 1))
        add(0.4 + 0.2 * sin(t * 0.1), 0.38 + 0.08 * sin(t * 0.23), 0.5, 120, 255, 170, 0.3 * (0.5 + 0.5 * sin(t * 0.5)))
        add(0.5, 1.0, 0.8, 10, 30, 70, 0.4)
    }

    // 12 FIREWORKS
    private val fwPalette = arrayOf(
        intArrayOf(255, 200, 60), intArrayOf(255, 60, 60), intArrayOf(80, 140, 255),
        intArrayOf(80, 255, 120), intArrayOf(255, 90, 220), intArrayOf(255, 255, 255)
    )

    private fun fireworks(t: Double) {
        if (!started) {
            started = true; next = 0.3
        }
        if (t >= next) {
            val b = DoubleArray(14)
            b[0] = t; b[1] = rr(0.15, 0.85); b[2] = rr(0.12, 0.5); b[3] = rnd.nextInt(fwPalette.size).toDouble()
            for (i in 0 until 10) b[4 + i] = rr(0.0, PI * 2)
            bursts.add(b)
            if (bursts.size > 4) bursts.removeAt(0)
            next = t + rr(0.4, 1.6)
        }
        var flashMax = 0.0
        var fc = fwPalette[5]
        setBase(4.0, 4.0, 10.0)
        for (b in bursts) {
            val age = t - b[0]
            if (age > 2.2) continue
            val col = fwPalette[b[3].toInt()]
            val f = if (age < 0.05) age / 0.05 else exp(-(age - 0.05) * 3.2)
            val r = 0.3 + 0.5 * (1 - exp(-age * 4))
            add(b[1], b[2], r, col, f)
            add(b[1], b[2], 0.15, 255, 255, 255, f * 0.7)
            if (f > flashMax) { flashMax = f; fc = col }
            val out = (1 - exp(-age * 2.5)) * 0.35
            for (k in 0 until 10) {
                val a = b[4 + k]
                val tw = 0.6 + 0.4 * sin(age * 30 + k * 2)
                add(b[1] + cos(a) * out, b[2] + sin(a) * out + 0.06 * age * age, 0.008, col, max(0.0, 1 - age / 1.8) * tw, true)
            }
        }
        setBase(4 + fc[0] * 0.2 * flashMax, 4 + fc[1] * 0.2 * flashMax, 10 + fc[2] * 0.2 * flashMax)
    }

    // 13 SCI-FI ALIEN GLOW
    private fun alien(t: Double) {
        val g = 0.55 + 0.45 * noise(t * 1.7, 10)
        val m = if (noise(t * 8, 12) > 0.88) 0.2 else 1.0
        setBase(0.0, 10.0, 3.0)
        add(0.5 + 0.1 * sin(t * 0.3), 0.35, 0.8, 130, 255, 40, 0.75 * g * m)
        add(0.2, 0.8, 0.6, 0, 255, 120, 0.45 * (0.5 + 0.5 * sin(t * 0.7 + 1)) * m)
        add(0.85, 0.6, 0.55, 190, 255, 60, 0.4 * noise(t * 1.1, 11) * m)
        add(0.5, ((t * 0.25) % 1.3) - 0.15, 0.4, 160, 255, 120, 0.45 * m)
    }

    // 14 MOONLIT FOG
    private fun fog(t: Double) {
        setBase(14.0, 20.0, 30.0)
        add(0.8, 0.05, 0.8, 190, 210, 240, 0.5 + 0.05 * sin(t * 0.4))
        for (i in 0 until 4) {
            add(
                0.5 + 0.5 * sin(t * (0.05 + 0.02 * i) + i * 2), 0.45 + 0.4 * cos(t * (0.04 + 0.015 * i) + i * 1.3),
                0.55, 120, 140, 170, 0.25 + 0.12 * sin(t * 0.2 + i)
            )
        }
    }
}
