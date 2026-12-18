package com.example.videocam

import kotlin.math.exp
import kotlin.math.max

/**
 * Grading helpers shared by the preview, the recording shader and the photo passes:
 *  - Highlight roll-off (before the LUT): a soft shoulder above 0.75 luma that also takes over-range values from the
 *    contrast / gain stage instead of clipping them. 1 = Reinhard-style knee, 2 = filmic (exponential shoulder plus a gentle
 *    toe). Hue is kept because the colour is scaled by the luma ratio.
 *  - Purkinje shift (low-light colour): see GLSL below.
 */
object ToneFx {
    @Volatile var roll: () -> Int = { 0 }
    @Volatile var purk: () -> Int = { 0 }


    val ROLL_NAMES = listOf("Off", "Soft knee (Reinhard)", "Filmic (shoulder + toe)")
    val PURK_NAMES = listOf("Off", "Subtle · red −5%, blue +3%", "Medium · red −7.5%, blue +4.5%", "Strong · red −10%, blue +6%")

    const val GLSL = "uniform float uRoll;uniform float uPurk;" +
        "vec3 rollOff(vec3 c){float L=dot(c,vec3(0.2126,0.7152,0.0722));float n=L;" +
        "if(L>0.75){float x=(L-0.75)/0.25;float y=uRoll<1.5?x/(1.0+0.35*x):1.0-exp(-x);n=0.75+0.25*y;}" +
        "if(uRoll>1.5&&L<0.1){n=L*(0.88+0.12*smoothstep(0.0,0.1,L));}" +
        "return c*(n/max(L,0.0001));}" +
        // Purkinje shift: strictly below 0.15 luma, red down, blue / cyan up, shadow saturation down (fades to nothing at 0.15)
        "vec3 purkinje(vec3 c){float Y=dot(c,vec3(0.2126,0.7152,0.0722));float w=1.0-smoothstep(0.09,0.15,Y);if(w<0.001)return c;" +
        "float rr=uPurk<1.5?0.05:(uPurk<2.5?0.075:0.10);float bb=uPurk<1.5?0.03:(uPurk<2.5?0.045:0.06);float ss=uPurk<1.5?0.08:(uPurk<2.5?0.12:0.16);" +
        "c.r*=1.0-rr*w;c.b*=1.0+bb*w;c.g*=1.0+bb*0.4*w;" +
        "float y2=dot(c,vec3(0.2126,0.7152,0.0722));return mix(vec3(y2),c,1.0-ss*w);}"

    // ---- CPU mirrors for photos ----
    private fun smooth(a: Float, b: Float, x: Float): Float { val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

    fun rollOffCpu(r: Float, g: Float, b: Float, level: Int, out: FloatArray) {
        val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
        if (l <= 0.75f && (level < 2 || l >= 0.1f)) { out[0] = r; out[1] = g; out[2] = b; return } // untouched range
        var n = l
        if (l > 0.75f) {
            val x = (l - 0.75f) / 0.25f
            val y = if (level < 2) x / (1f + 0.35f * x) else 1f - exp(-x)
            n = 0.75f + 0.25f * y
        }
        if (level >= 2 && l < 0.1f) n = l * (0.88f + 0.12f * smooth(0f, 0.1f, l))
        val k = n / max(l, 0.0001f)
        out[0] = r * k; out[1] = g * k; out[2] = b * k
    }
}
