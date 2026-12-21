package com.example.videocam

import android.opengl.GLES11Ext
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * LiteIE (github.com/mubaisam/LiteIE, 58 weights) for video. A 96x54 copy of the camera frame goes through the
 * network on the CPU every 3rd frame; the curve map is smoothed over time (EMA) and applied by the record shader.
 * Gated by ISO and mean brightness, so daylight is left alone. All calls are on the GL thread.
 */
class LiteIe {
    companion object {
        @Volatile var on = false
        @Volatile var iso = 0
        private const val W = 96
        private const val H = 54
        private val W1 = floatArrayOf(0.01877406f,0.01867014f,0.0188298f,0.01888733f,0.01878297f,0.01894304f,0.01901648f,0.01891205f,0.01907215f,0.01559466f,0.01548044f,0.01565298f,0.01569886f,0.01558429f,0.01575715f,0.01583773f,0.01572306f,0.01589604f,0.01529142f,0.01518651f,0.01535624f,0.01540172f,0.01529654f,0.01546655f,0.01553069f,0.01542522f,0.01559545f)
        private const val B1 = -0.01870492f
        private val W2 = floatArrayOf(0.03304132f,0.03560568f,0.03288976f,0.03557732f,0.03813784f,0.03541663f,0.03285506f,0.03540585f,0.03269101f,0.01461307f,0.01960926f,0.01458807f,0.01955329f,0.0245711f,0.0195253f,0.0145364f,0.01953753f,0.01451164f,0.00525256f,-0.0005846017f,0.005416863f,-0.0007913605f,-0.006663172f,-0.0006234869f,0.005218373f,-0.0006143067f,0.005384641f)
        private val B2 = floatArrayOf(-0.3830753f,-0.3814872f,-0.3887521f)
        const val GLSL = "uniform sampler2D uLiteMap;uniform float uLiteStrength;uniform float uLiteN;" +
            "vec3 liteIe(vec3 x,vec2 uv){if(uLiteStrength<=0.0)return x;x=clamp(x,0.0,1.0);vec3 y=x;" +
            "vec3 c=texture2D(uLiteMap,uv).rgb*2.0-1.0;" +
            "for(int i=0;i<15;i++){if(float(i)>=uLiteN)break;y+=c*(y*y-y);}return mix(x,y,uLiteStrength);}"
    }

    private var program = 0
    private var fbo = 0
    private val tex = IntArray(2) // 0 = small frame, 1 = curve map
    private var frame = 0
    private var strength = 0f
    private var steps = 1f
    private val pixels = ByteBuffer.allocateDirect(W * H * 4).order(ByteOrder.nativeOrder())
    private val upload = ByteBuffer.allocateDirect(W * H * 4).order(ByteOrder.nativeOrder())
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private val input = FloatArray(W * H * 3)
    private val a = FloatArray(W * H * 3)
    private val b = FloatArray(W * H * 3)
    private val mid = FloatArray(W * H)
    private val curve = FloatArray(W * H * 3)
    private var primed = false

    private fun shader(type: Int, code: String) = GLES20.glCreateShader(type).also { GLES20.glShaderSource(it, code); GLES20.glCompileShader(it) }

    private fun setup() {
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 p;varying vec2 v;void main(){v=p*0.5+0.5;gl_Position=vec4(p,0.0,1.0);}"))
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, "#extension GL_OES_EGL_image_external : require\nprecision mediump float;varying vec2 v;uniform samplerExternalOES s;void main(){gl_FragColor=texture2D(s,v);}"))
        GLES20.glLinkProgram(program)
        GLES20.glGenTextures(2, tex, 0)
        for (t in tex) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            for (p in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_LINEAR)
            for (p in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T)) GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, p, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, W, H, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        }
        val f = IntArray(1); GLES20.glGenFramebuffers(1, f, 0); fbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex[0], 0)
    }

    /** The shared pair of 3x3 convolutions (3 -> 1 -> 3), then leaky ReLU, or tanh for the curve pass. */
    private fun conv(src: FloatArray, dst: FloatArray, last: Boolean) {
        for (y in 0 until H) for (x in 0 until W) {
            var sum = B1
            var k = 0
            for (c in 0 until 3) for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx; val yy = y + dy
                if (xx in 0 until W && yy in 0 until H) sum += W1[k] * src[(yy * W + xx) * 3 + c]
                k++
            }
            mid[y * W + x] = sum
        }
        for (y in 0 until H) for (x in 0 until W) for (c in 0 until 3) {
            var sum = B2[c]
            var k = c * 9
            for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx; val yy = y + dy
                if (xx in 0 until W && yy in 0 until H) sum += W2[k] * mid[yy * W + xx]
                k++
            }
            dst[(y * W + x) * 3 + c] = if (last) kotlin.math.tanh(sum) else if (sum > 0f) sum else 0.01f * sum
        }
    }

    private fun analyse(oes: Int) {
        val oldFbo = IntArray(1); val view = IntArray(4)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, oldFbo, 0)
        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, view, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE6)
        if (program == 0) setup()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, W, H)
        GLES20.glUseProgram(program)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oes)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "s"), 6)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        val at = GLES20.glGetAttribLocation(program, "p")
        GLES20.glEnableVertexAttribArray(at)
        GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(at)
        pixels.position(0)
        GLES20.glReadPixels(0, 0, W, H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        var mean = 0f
        for (i in 0 until W * H) for (c in 0 until 3) {
            val v = (pixels.get(i * 4 + c).toInt() and 255) / 255f
            input[i * 3 + c] = v; mean += v
        }
        mean /= input.size
        // gate: high ISO or a dark picture; bright scenes get nothing
        val wanted = if (mean > 0.6f) 0f else maxOf(((iso - 400) / 600f).coerceIn(0f, 1f), ((0.25f - mean) / 0.13f).coerceIn(0f, 1f))
        strength += 0.2f * (wanted - strength)
        if (wanted > 0f || strength > 0.01f) {
            conv(input, a, false); conv(a, b, false); conv(b, a, true)
            for (i in curve.indices) curve[i] = if (primed) curve[i] + 0.2f * (a[i] - curve[i]) else a[i]
            primed = true
            val m = mean.toDouble()
            steps = if (m < 0.1) 8f else Math.round(10.6301 - 49.3563 * m + 193.9553 * m * m - 507.2211 * m * m * m + 582.7439 * m * m * m * m).toFloat().coerceIn(1f, 15f)
            upload.position(0)
            for (i in 0 until W * H) {
                for (c in 0 until 3) upload.put(((curve[i * 3 + c] * 0.5f + 0.5f) * 255f + 0.5f).toInt().coerceIn(0, 255).toByte())
                upload.put(-1)
            }
            upload.position(0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[1])
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, W, H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, upload)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, oldFbo[0])
        GLES20.glViewport(view[0], view[1], view[2], view[3])
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    /** Call with the record program in use, before its draw. */
    fun bind(target: Int, oes: Int) {
        if (on && frame++ % 3 == 0) { analyse(oes); GLES20.glUseProgram(target) }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE5)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[1])
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(target, "uLiteMap"), 5)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(target, "uLiteStrength"), if (on && primed) strength else 0f)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(target, "uLiteN"), steps)
    }
}
