package com.example.videocam

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.log10
import kotlin.math.pow

/**
 * TOOLS > Colours: ARRI LogC3, ARRI LogC4 and AgX, baked into 33-point 3D LUTs.
 * Input is the phone's sRGB-encoded picture (the camera is asked for its plain sRGB curve while a profile is on).
 * The log profiles re-encode that picture; they cannot bring back range the sensor or the ISP already clipped.
 *
 * LogC curves: ARRI's published LogC3 (EI 800) and LogC4 formulas. Gamut: Rec.709 to ARRI Wide Gamut 3 / 4.
 * AgX: ported from the AgX tone mapping shader in three.js (MIT licence, (c) three.js authors), itself based
 * on Filament and Blender's AgX.
 */
object ColourProfiles {
    const val LOGC3 = 43
    const val LOGC4 = 44
    const val AGX = 45

    // ARRI's own display LUTs (assets/luts). They expect LogC input, so it is encoded first.
    const val REC709 = 46
    const val CLASSIC709 = 47
    const val HLG = 48
    const val PQ = 49

    fun isColour(id: Int) = id in LOGC3..PQ
    fun isLog(id: Int) = id in LOGC3..AGX
    fun isHdr(id: Int) = id == HLG || id == PQ

    fun assetFor(id: Int): String? = when (id) {
        REC709 -> "luts/ARRI_LogC3-to-Gamma24_Rec709_D65-v1_33.cube"
        CLASSIC709 -> "luts/ARRI_LogC3-to-Gamma24_Rec709_D65-Classic_33.cube"
        HLG -> "luts/ARRI_LogC4-to-HLG_1K_Rec2020-D65_DW203_v1_33.cube"
        PQ -> "luts/ARRI_LogC3-to-St2084_1K_Rec2020-D65_DW203_v2_33.cube"
        else -> null
    }

    /** The log encoding a display LUT expects. */
    fun logFor(id: Int) = if (id == HLG) LOGC4 else LOGC3

    /** Trilinear lookup in an n-point cube stored red fastest; replaces [v]. */
    fun lookup(f: FloatArray, n: Int, v: FloatArray) {
        val i = IntArray(3)
        val t = FloatArray(3)
        for (k in 0..2) {
            val p = v[k].coerceIn(0f, 1f) * (n - 1)
            i[k] = minOf(p.toInt(), n - 2)
            t[k] = p - i[k]
        }
        for (c in 0..2) {
            var sum = 0f
            for (corner in 0..7) {
                var w = 1f
                var index = 0
                var stride = 1
                for (k in 0..2) {
                    val hi = (corner shr k) and 1
                    w *= if (hi == 1) t[k] else 1f - t[k]
                    index += (i[k] + hi) * stride
                    stride *= n
                }
                sum += w * f[index * 3 + c]
            }
            v[c] = sum
        }
    }

    /** Turns an HLG or PQ (Rec.2020) pixel back into sRGB, so the SDR screen shows what is being recorded. */
    private fun toScreen(id: Int, v: FloatArray) {
        if (id == PQ) {
            for (k in 0..2) {
                val p = v[k].coerceIn(0f, 1f).pow(32f / 2523f)
                val nits = 10000f * ((p - 0.8359375f).coerceAtLeast(0f) / (18.8515625f - 18.6875f * p)).pow(16384f / 2610f)
                v[k] = nits / 203f
            }
        } else {
            for (k in 0..2) {
                val e = v[k].coerceIn(0f, 1f)
                v[k] = if (e <= 0.5f) e * e / 3f else (exp((e - 0.55991073f) / 0.17883277f) + 0.28466892f) / 12f
            }
            val y = 0.2627f * v[0] + 0.6780f * v[1] + 0.0593f * v[2]
            val gain = 1000f / 203f * y.pow(0.2f)
            for (k in 0..2) v[k] *= gain
        }
        mul(FROM_2020, v)
        for (k in 0..2) {
            val x = v[k].coerceAtLeast(0f)
            v[k] = srgb((if (x > 0.8f) 0.8f + 0.2f * (1f - exp(-(x - 0.8f) / 0.2f)) else x).coerceIn(0f, 1f))
        }
    }

    private val AWG3 = floatArrayOf(
        0.631321f, 0.270801f, 0.097878f,
        0.036820f, 0.793037f, 0.170143f,
        0.017369f, 0.148789f, 0.833841f
    )
    private val AWG4 = floatArrayOf(
        0.565837f, 0.340331f, 0.093832f,
        0.088626f, 0.809347f, 0.102028f,
        0.017750f, 0.109448f, 0.872802f
    )

    // row-major forms of the shader's matrices
    private val TO_2020 = floatArrayOf(
        0.6274f, 0.3293f, 0.0433f,
        0.0691f, 0.9195f, 0.0113f,
        0.0164f, 0.0880f, 0.8956f
    )
    private val FROM_2020 = floatArrayOf(
        1.6605f, -0.5876f, -0.0728f,
        -0.1246f, 1.1329f, -0.0083f,
        -0.0182f, -0.1006f, 1.1187f
    )
    private val INSET = floatArrayOf(
        0.856627153f, 0.095121241f, 0.048251606f,
        0.137318973f, 0.761241991f, 0.101439036f,
        0.111898213f, 0.076799419f, 0.811302368f
    )
    private val OUTSET = floatArrayOf(
        1.127100582f, -0.110606643f, -0.016493939f,
        -0.141329763f, 1.157823702f, -0.016493939f,
        -0.141329763f, -0.110606643f, 1.251936407f
    )

    private fun mul(m: FloatArray, v: FloatArray) {
        val r = v[0]
        val g = v[1]
        val b = v[2]
        for (i in 0..2) v[i] = m[i * 3] * r + m[i * 3 + 1] * g + m[i * 3 + 2] * b
    }

    private fun linear(c: Float) = if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)

    private fun srgb(c: Float) = if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f

    fun logC3(x: Float): Float =
        if (x > 0.010591f) 0.247190f * log10(5.555556f * x + 0.052272f) + 0.385537f
        else 5.367655f * x + 0.092809f

    fun logC4(x: Float): Float {
        val a = (262144.0 - 16.0) / 117.45
        val b = (1023.0 - 95.0) / 1023.0
        val c = 95.0 / 1023.0
        val s = 7.0 * ln(2.0) * 2.0.pow(7.0 - 14.0 * c / b) / (a * b)
        val t = (2.0.pow(14.0 * (-c / b) + 6.0) - 64.0) / a
        val y = if (x >= t) (log2(a * x + 64.0) - 6.0) / 14.0 * b + c else (x - t) / s
        return y.toFloat()
    }

    private fun sigmoid(x: Float): Float {
        val x2 = x * x
        val x4 = x2 * x2
        return 15.5f * x4 * x2 - 40.14f * x4 * x + 31.96f * x4 - 6.868f * x2 * x + 0.4298f * x2 + 0.1191f * x - 0.00232f
    }

    /** [v] holds an sRGB-encoded pixel on entry and the profile's output on exit. */
    fun apply(id: Int, v: FloatArray) {
        for (i in 0..2) v[i] = linear(v[i])
        if (id == AGX) {
            mul(TO_2020, v)
            mul(INSET, v)
            for (i in 0..2) {
                val ev = log2(v[i].coerceAtLeast(1e-10f))
                v[i] = sigmoid(((ev + 12.47393f) / (4.026069f + 12.47393f)).coerceIn(0f, 1f))
            }
            mul(OUTSET, v)
            for (i in 0..2) v[i] = v[i].coerceAtLeast(0f).pow(2.2f)
            mul(FROM_2020, v)
            for (i in 0..2) v[i] = srgb(v[i].coerceIn(0f, 1f))
        } else {
            mul(if (id == LOGC3) AWG3 else AWG4, v)
            for (i in 0..2) v[i] = (if (id == LOGC3) logC3(v[i]) else logC4(v[i])).coerceIn(0f, 1f)
        }
    }

    /** n*n*n RGB triples, red fastest (the .cube ordering). */
    fun build(id: Int, n: Int, cube: FloatArray? = null, cubeN: Int = 0, screen: Boolean = false): FloatArray {
        val out = FloatArray(n * n * n * 3)
        val v = FloatArray(3)
        var i = 0
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            v[0] = r / (n - 1f)
            v[1] = g / (n - 1f)
            v[2] = b / (n - 1f)
            if (cube == null) {
                apply(id, v)
            } else {
                apply(logFor(id), v)
                lookup(cube, cubeN, v)
                if (screen) toScreen(id, v)
            }
            out[i++] = v[0]
            out[i++] = v[1]
            out[i++] = v[2]
        }
        return out
    }
}
