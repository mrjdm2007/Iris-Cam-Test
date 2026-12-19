package com.example.videocam

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Full-resolution Mertens exposure fusion on the GPU.
 *
 *  - every frame is kept at full resolution (12 MP) and gets a full-resolution Gaussian / Laplacian pyramid (16-bit float),
 *  - the quality weights (contrast / saturation / exposure, ghost handling, normalisation over the frames) are computed by
 *    [Mertens.prepare] on a ~1024 px copy only; the normalised weight maps are then sampled with bilinear filtering at
 *    every pyramid level (levels finer than the weight map: plain bilinear up-sampling, coarser levels: the weight map's
 *    mip chain), so the weights are smooth and cost almost nothing,
 *  - frames are processed one after the other and added into one accumulator pyramid (the blend is linear), so only one
 *    frame's pyramid plus the accumulator is ever in GPU memory,
 *  - the fine Laplacian bands are Wiener-shrunk per frame (strength from the frame's own measured noise, more in the
 *    shadows, less on faces, chroma harder than luma): this is the multi-frame denoise,
 *  - the collapsed result gets the low-frequency colour correction of [Mertens.prepare] (chroma restore), an edge-preserving
 *    denoise, gentle sharpening and the tone finish, and is written upright in strips.
 *
 * [render] returns false (and [MertensHdr] then falls back to the older working-size pyramid) whenever the GPU can't do it:
 * no OpenGL ES 3 / float render targets, too many pixels, not enough GPU memory, or any GL error.
 */
internal object MertensPyrGpu {
    private const val MAX_PIXELS = 20_000_000L
    private const val MIN_TOP = 8
    /** 1 = normal; scales the multi-frame Wiener shrinkage of the fine bands. */
    private const val NR_STRENGTH = 1.0f
    /** Shrinkage threshold per pyramid level, relative to the frame's pixel noise. Level 0 is the finest band. */
    private val LEVEL_NR = floatArrayOf(0.9f, 0.8f, 0.6f, 0.4f, 0.25f, 0.1f)

    private const val HEAD = "#version 300 es\nprecision highp float;\nprecision highp int;\nprecision highp sampler2D;\n"
    private const val VERT = "#version 300 es\nlayout(location=0) in vec2 aPos;\nvoid main(){gl_Position=vec4(aPos,0.0,1.0);}\n"

    private const val COMMON = """
int rf(int i,int n){if(i<0)i=-i;if(i>=n)i=2*n-2-i;return clamp(i,0,n-1);}
const vec3 YW=vec3(0.299,0.587,0.114);
"""

    /** Inverse of the 5-tap reduce: zero-insert + the same binomial kernel (x4). Reads the coarser level from uUp. */
    private const val EXPAND = """
uniform sampler2D uUp;
vec4 expandAt(ivec2 p,ivec2 sz){
  int xi=p.x>>1;int yi=p.y>>1;
  int ax[3];float wx[3];int ay[3];float wy[3];
  if((p.x&1)==0){ax[0]=rf(xi-1,sz.x);ax[1]=xi;ax[2]=rf(xi+1,sz.x);wx[0]=0.125;wx[1]=0.75;wx[2]=0.125;}
  else{ax[0]=xi;ax[1]=rf(xi+1,sz.x);ax[2]=0;wx[0]=0.5;wx[1]=0.5;wx[2]=0.0;}
  if((p.y&1)==0){ay[0]=rf(yi-1,sz.y);ay[1]=yi;ay[2]=rf(yi+1,sz.y);wy[0]=0.125;wy[1]=0.75;wy[2]=0.125;}
  else{ay[0]=yi;ay[1]=rf(yi+1,sz.y);ay[2]=0;wy[0]=0.5;wy[1]=0.5;wy[2]=0.0;}
  vec4 s=vec4(0.0);
  for(int j=0;j<3;j++){
    if(wy[j]==0.0)continue;
    for(int i=0;i<3;i++){
      if(wx[i]==0.0)continue;
      s+=wx[i]*wy[j]*texelFetch(uUp,ivec2(ax[i],ay[j]),0);
    }
  }
  return s;
}
"""

    /** Level 0 of a frame's pyramid: the frame at the alignment shift; moved objects are swapped for the reference (as in the CPU path). */
    private const val FS_INIT = """
uniform sampler2D uFrame;uniform sampler2D uRef;uniform sampler2D uGhost;uniform sampler2D uInv;
uniform vec2 uFull;uniform vec2 uShift;uniform int uK;uniform int uHasGhost;
out vec4 o;
void main(){
  vec2 p=gl_FragCoord.xy;
  vec3 c=texture(uFrame,(p+uShift)/uFull).rgb;
  if(uHasGhost==1){
    vec4 gq=texture(uGhost,p/uFull);
    float m=gq[uK];
    float t=1.0-m;
    if(t>0.01){
      vec3 r=texture(uRef,p/uFull).rgb;
      float lr=floor((77.0*floor(r.r*255.0+0.5)+150.0*floor(r.g*255.0+0.5)+29.0*floor(r.b*255.0+0.5))/256.0);
      float inv=texelFetch(uInv,ivec2(int(lr),uK),0).r;
      float s=min(6.0,inv/max(lr,3.0));
      c=mix(c,min(vec3(1.0),r*s),t);
    }
  }
  o=vec4(c,1.0);
}
"""

    /** 5-tap binomial blur + decimate by two along one axis (same kernel and border rule as Mertens.reduce). */
    private const val FS_REDUCE = """
uniform sampler2D uSrc;uniform ivec2 uSrcSize;uniform int uAxis;
out vec4 o;
void main(){
  ivec2 p=ivec2(gl_FragCoord.xy);
  const float W[5]=float[5](1.0,4.0,6.0,4.0,1.0);
  vec4 s=vec4(0.0);
  for(int k=0;k<5;k++){
    ivec2 q;
    if(uAxis==0)q=ivec2(rf(2*p.x-2+k,uSrcSize.x),p.y);
    else q=ivec2(p.x,rf(2*p.y-2+k,uSrcSize.y));
    s+=W[k]*texelFetch(uSrc,q,0);
  }
  o=s*(1.0/16.0);
}
"""

    /** Laplacian band of one frame at one level, shrunk (denoised), weighted and ADDED into the accumulator (blending is on). */
    private const val FS_ACC = """
uniform sampler2D uG;uniform sampler2D uWt;uniform sampler2D uM;
uniform ivec2 uUpSize;uniform vec2 uLevel;uniform vec4 uSel;uniform float uLod;uniform int uTop;uniform float uT;
out vec4 o;
void main(){
  ivec2 p=ivec2(gl_FragCoord.xy);
  vec3 g=texelFetch(uG,p,0).rgb;
  vec2 uv=(vec2(p)+0.5)/uLevel;
  float w=dot(textureLod(uWt,uv,uLod),uSel);
  vec3 band;
  if(uTop==1){band=g;}
  else{
    vec3 up=expandAt(p,uUpSize).rgb;
    band=g-up;
    if(uT>0.0){
      float base=dot(up,YW);
      float sg=uT*(1.0+1.5*(1.0-smoothstep(0.03,0.5,base)));
      sg*=(1.0-0.5*textureLod(uM,uv,0.0).r);
      float y=dot(band,YW);vec3 ch=band-vec3(y);
      float t1=sg*1.5;
      float gy=y*y/(y*y+t1*t1+1e-12);
      float tc=t1*2.0;
      float cm=dot(ch,ch);
      float gc=cm/(cm+tc*tc+1e-12);
      band=vec3(y*gy)+ch*gc;
    }
  }
  o=vec4(band*w,0.0);
}
"""

    /** res_l = acc_l + expand(res_{l+1}) */
    private const val FS_COLLAPSE = """
uniform sampler2D uAcc;uniform ivec2 uUpSize;
out vec4 o;
void main(){
  ivec2 p=ivec2(gl_FragCoord.xy);
  o=vec4(texelFetch(uAcc,p,0).rgb+expandAt(p,uUpSize).rgb,1.0);
}
"""

    /** Edge-preserving denoise + sharpening on the fused picture, chroma correction, tone finish, dither, rotation. */
    private const val FS_FINAL = """
uniform sampler2D uRes;uniform sampler2D uCD;uniform sampler2D uM;
uniform vec2 uFull;uniform float uRot;uniform float uY0;uniform float uR;
uniform vec4 uTone;uniform float uSat;uniform float uDn;uniform float uSharp;
out vec4 fragColor;
void main(){
  float ox=floor(gl_FragCoord.x);float oy=floor(gl_FragCoord.y);float x;float yl;
  if(uRot<45.0){x=ox;yl=oy;}else if(uRot<135.0){x=oy;yl=uR-1.0-ox;}else if(uRot<225.0){x=uFull.x-1.0-ox;yl=uR-1.0-oy;}else{x=uFull.x-1.0-oy;yl=ox;}
  float y=uY0+yl;
  vec2 uv=(vec2(x,y)+0.5)/uFull;
  vec2 px=1.0/uFull;
  vec4 mk=texture(uM,uv);
  vec3 s0=texture(uRes,uv).rgb;float l0=dot(s0,YW);
  float dn=uDn*(1.0-0.5*mk.r);
  float sg=max(0.004,0.05*mix(1.0,0.3,smoothstep(0.08,0.55,l0)));float k2=-0.5/(sg*sg);
  vec3 sum=s0;float ws=1.0;vec3 bl=vec3(0.0);
  const vec3 T[8]=vec3[8](vec3(1.5,0.0,1.0),vec3(-1.5,0.0,1.0),vec3(0.0,1.5,1.0),vec3(0.0,-1.5,1.0),vec3(1.1,1.1,0.7),vec3(-1.1,1.1,0.7),vec3(1.1,-1.1,0.7),vec3(-1.1,-1.1,0.7));
  for(int i=0;i<8;i++){
    vec3 t=texture(uRes,uv+T[i].xy*px).rgb;
    float dl=dot(t,YW)-l0;
    float ww=exp(dl*dl*k2)*T[i].z*dn;
    sum+=ww*t;ws+=ww;
    if(i<4)bl+=t;
  }
  vec3 den=sum/ws;bl*=0.25;
  float dls=dot(den,YW)-dot(bl,YW);dls=sign(dls)*max(0.0,abs(dls)-0.006);
  den+=vec3(dls*uSharp*1.2*smoothstep(0.08,0.35,l0));
  vec3 c=den+texture(uCD,uv).rgb;
  float y0=dot(c,YW);float yc=clamp(y0,0.0,1.0);
  float v=clamp((yc-uTone.x)/(uTone.y-uTone.x),0.0,1.0);
  float y1=clamp(v-uTone.z*sin(6.2831853*v)/6.2831853,0.0,1.0);
  vec3 d=(c-y0)*uSat;float hi=max(d.r,max(d.g,d.b));float lo=min(d.r,min(d.g,d.b));float s=1.0;
  if(y1+hi>1.0&&hi>0.000001)s=min(s,(1.0-y1)/hi);
  if(y1+lo<0.0&&lo<-0.000001)s=min(s,y1/(-lo));
  d*=s;
  float n=fract(sin(dot(vec2(mod(x,1024.0),mod(y,1024.0)),vec2(12.9898,78.233)))*43758.5453)-0.5;
  vec3 oc=clamp(floor((y1+d)*255.0+0.5+n),0.0,255.0)/255.0;
  fragColor=vec4(oc.b,oc.g,oc.r,1.0);
}
"""

    private class Gl {
        val textures = ArrayList<Int>()
        val programs = ArrayList<Int>()
        var fbo = 0

        fun tex(w: Int, h: Int, internal: Int, format: Int, type: Int, filter: Int, data: java.nio.Buffer?): Int {
            val id = IntArray(1)
            GLES30.glGenTextures(1, id, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, if (filter == GLES30.GL_LINEAR_MIPMAP_LINEAR) GLES30.GL_LINEAR else filter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internal, w, h, 0, format, type, data)
            textures.add(id[0])
            return id[0]
        }

        /** 16-bit float RGBA render target / texture. */
        fun half(w: Int, h: Int) = tex(w, h, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, GLES30.GL_LINEAR, null)

        fun release() {
            try {
                if (fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                if (textures.isNotEmpty()) GLES30.glDeleteTextures(textures.size, textures.toIntArray(), 0)
                for (p in programs) GLES30.glDeleteProgram(p)
            } catch (_: Throwable) {
            }
        }
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            android.util.Log.w("IrisCam", "Pyramid shader error: " + GLES30.glGetShaderInfoLog(s))
            GLES30.glDeleteShader(s)
            return 0
        }
        return s
    }

    private fun program(gl: Gl, fragment: String): Int {
        val vs = shader(GLES30.GL_VERTEX_SHADER, VERT)
        val fs = shader(GLES30.GL_FRAGMENT_SHADER, HEAD + COMMON + fragment)
        if (vs == 0 || fs == 0) return 0
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vs)
        GLES30.glAttachShader(p, fs)
        GLES30.glLinkProgram(p)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            android.util.Log.w("IrisCam", "Pyramid program error: " + GLES30.glGetProgramInfoLog(p))
            GLES30.glDeleteProgram(p)
            return 0
        }
        gl.programs.add(p)
        return p
    }

    private fun lum(q: Int): Float = (77 * ((q shr 16) and 255) + 150 * ((q shr 8) and 255) + 29 * (q and 255)) * (1f / (256f * 255f))

    private fun floatBuf(n: Int): FloatBuffer = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /**
     * Noise of one frame in 0..1 gamma-coded luma units: the lower-middle part of the distribution of |4-neighbour
     * Laplacian| on a sparse grid (a quantile that real texture and edges barely move), converted to a pixel sigma.
     */
    internal fun noiseSigma(b: Bitmap): Float {
        val w = b.width
        val h = b.height
        if (w < 32 || h < 32) return 0.01f
        val rows = Array(3) { IntArray(w) }
        val hist = IntArray(2048)
        var cnt = 0
        var y = 8
        while (y < h - 8) {
            for (j in 0..2) b.getPixels(rows[j], 0, w, 0, y - 1 + j, w, 1)
            var x = 5
            while (x < w - 5) {
                val lap = Math.abs(lum(rows[0][x]) + lum(rows[2][x]) + lum(rows[1][x - 1]) + lum(rows[1][x + 1]) - 4f * lum(rows[1][x]))
                hist[min(2047, (lap * 8192f).toInt())]++
                cnt++
                x += 7
            }
            y += 9
        }
        if (cnt < 100) return 0.01f
        var acc = 0
        var i = 0
        val target = (cnt * 0.4f).toInt()
        while (i < 2047 && acc + hist[i] < target) { acc += hist[i]; i++ }
        val p40 = (i + 0.5f) / 8192f
        // |N(0, s)| has its 40 % point at 0.524 s; the Laplacian of white noise has s = sqrt(20) sigma
        return (p40 / (0.524f * sqrt(20f))).coerceIn(0.0015f, 0.05f)
    }

    /**
     * [decode] returns frame k fully decoded (sensor orientation, ARGB_8888, [fw] x [fh]); each is recycled here.
     * [prep] comes from [Mertens.prepare] on the working-size copies. Writes the upright picture into [out].
     */
    fun render(decode: (Int) -> Bitmap?, fw: Int, fh: Int, prep: MertensPrepared, rot: Int, out: Bitmap): Boolean {
        val count = prep.count
        if (count !in 2..4) return false
        if (fw.toLong() * fh > MAX_PIXELS || fw < 64 || fh < 64) return false
        val cdelta = prep.chromaDelta

        var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        val gl = Gl()
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) return false
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) return false
            val cfgAttr = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE
            )
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val nCfg = IntArray(1)
            if (!EGL14.eglChooseConfig(display, cfgAttr, 0, cfgs, 0, 1, nCfg, 0) || nCfg[0] == 0) return false
            context = EGL14.eglCreateContext(display, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            surface = EGL14.eglCreatePbufferSurface(display, cfgs[0], intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0)
            if (context == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display, surface, surface, context)) return false

            // needs float render targets (core in ES 3.2, an extension before)
            val ext = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
            val glVer = GLES30.glGetString(GLES30.GL_VERSION) ?: ""
            if (!(glVer.contains("OpenGL ES 3.2") || ext.contains("GL_EXT_color_buffer_float") || ext.contains("GL_EXT_color_buffer_half_float"))) return false
            val maxTex = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            val stripRows0 = (4_000_000 / fw).coerceIn(16, fh)
            val stripRows = if (stripRows0 > 16) (stripRows0 / 16) * 16 else stripRows0
            val stripOutW = if (rot == 90 || rot == 270) stripRows else fw
            val stripOutH = if (rot == 90 || rot == 270) fw else stripRows
            if (maxOf(fw, fh, prep.w, prep.h, stripOutW, stripOutH) > maxTex[0]) return false

            val pInit = program(gl, FS_INIT)
            val pReduce = program(gl, FS_REDUCE)
            val pAcc = program(gl, EXPAND + FS_ACC)
            val pCollapse = program(gl, EXPAND + FS_COLLAPSE)
            val pFinal = program(gl, FS_FINAL)
            if (pInit == 0 || pReduce == 0 || pAcc == 0 || pCollapse == 0 || pFinal == 0) return false

            // pyramid geometry (same level rule as the working-size fusion)
            val maxLevel = (ln(min(fw, fh).toFloat() / MIN_TOP) / ln(2f)).toInt().coerceAtLeast(2)
            val levels = maxLevel + 1
            val lw = IntArray(levels)
            val lh = IntArray(levels)
            lw[0] = fw; lh[0] = fh
            for (l in 1 until levels) { lw[l] = (lw[l - 1] + 1) / 2; lh[l] = (lh[l - 1] + 1) / 2 }

            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) { /* clear */ }

            // ---- working-size data: weights (mip-mapped), ghost masks, ghost transfer tables, colour correction, masks ----
            val w = prep.w
            val h = prep.h
            val np = w * h
            val wb = floatBuf(np * 4)
            for (i in 0 until np) for (c in 0 until 4) wb.put(if (c < count) prep.weights[c][i] else 0f)
            wb.position(0)
            val tW = gl.tex(w, h, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_FLOAT, GLES30.GL_LINEAR_MIPMAP_LINEAR, wb)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)

            val gm = prep.ghostMasks
            val gi = prep.ghostInv
            val hasAnyGhost = gm != null && gi != null
            val gb = floatBuf(if (hasAnyGhost) np * 4 else 4)
            if (hasAnyGhost) {
                for (i in 0 until np) for (c in 0 until 4) gb.put(if (c < count) (gm!![c]?.get(i) ?: 1f) else 1f)
            } else {
                for (c in 0 until 4) gb.put(1f)
            }
            gb.position(0)
            val tG = if (hasAnyGhost) gl.tex(w, h, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_FLOAT, GLES30.GL_LINEAR, gb)
            else gl.tex(1, 1, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_FLOAT, GLES30.GL_LINEAR, gb)

            val ib = floatBuf(256 * 4)
            for (k in 0 until 4) for (v in 0 until 256) ib.put(if (k < count && gi != null && gi[k] != null) gi[k]!![v] else v.toFloat())
            ib.position(0)
            val tInv = gl.tex(256, 4, GLES30.GL_R32F, GLES30.GL_RED, GLES30.GL_FLOAT, GLES30.GL_NEAREST, ib)

            val cb = floatBuf(if (cdelta != null) np * 4 else 4)
            if (cdelta != null) {
                for (i in 0 until np) { cb.put(cdelta[0][i]); cb.put(cdelta[1][i]); cb.put(cdelta[2][i]); cb.put(0f) }
            } else {
                for (c in 0 until 4) cb.put(0f)
            }
            cb.position(0)
            val tCD = if (cdelta != null) gl.tex(w, h, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_FLOAT, GLES30.GL_LINEAR, cb)
            else gl.tex(1, 1, GLES30.GL_RGBA16F, GLES30.GL_RGBA, GLES30.GL_FLOAT, GLES30.GL_LINEAR, cb)

            val mbytes = prep.maskBytes
            val mdata = ByteBuffer.allocateDirect(if (mbytes != null) np * 4 else 4).order(ByteOrder.nativeOrder())
            mdata.put(mbytes ?: ByteArray(4)).position(0)
            val tM = if (mbytes != null) gl.tex(w, h, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, GLES30.GL_LINEAR, mdata)
            else gl.tex(1, 1, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, GLES30.GL_LINEAR, mdata)
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false

            // ---- full-resolution pyramids ----
            val gTex = IntArray(levels) { gl.half(lw[it], lh[it]) }   // current frame's Gaussian pyramid, later the collapse result
            val aTex = IntArray(levels) { gl.half(lw[it], lh[it]) }   // accumulator: weighted sum of the frames' Laplacian pyramids
            val tmpTex = gl.half((fw + 1) / 2, fh)
            val frameTex = gl.tex(fw, fh, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, GLES30.GL_LINEAR, null)
            val refTex = gl.tex(fw, fh, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, GLES30.GL_LINEAR, null)
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false // out of GPU memory: the caller uses the lighter path

            val fb = IntArray(1)
            GLES30.glGenFramebuffers(1, fb, 0)
            gl.fbo = fb[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, gl.fbo)

            // fullscreen quad (client-side vertex array)
            val quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            quad.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quad)

            fun bind(unit: Int, tex: Int) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            }
            fun target(tex: Int, tw: Int, th: Int): Boolean {
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
                GLES30.glViewport(0, 0, tw, th)
                return true
            }
            fun draw() = GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            fun u(p: Int, name: String) = GLES30.glGetUniformLocation(p, name)

            // the accumulator starts at zero
            GLES30.glClearColor(0f, 0f, 0f, 0f)
            for (l in 0 until levels) { target(aTex[l], lw[l], lh[l]); GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT) }
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) return false

            val scaleX = fw.toFloat() / w
            val scaleY = fh.toFloat() / h
            val order = ArrayList<Int>()
            order.add(prep.ref)
            for (k in 0 until count) if (k != prep.ref) order.add(k)

            for (k in order) {
                val bmp = decode(k) ?: return false
                if (bmp.width != fw || bmp.height != fh) { bmp.recycle(); return false }
                val sigma = noiseSigma(bmp)
                val frameT = if (k == prep.ref) refTex else frameTex
                bind(0, frameT)
                GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
                bmp.recycle()
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false

                // level 0: the frame, shifted into the reference's geometry
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glUseProgram(pInit)
                bind(0, frameT); bind(1, refTex); bind(2, tG); bind(3, tInv)
                GLES30.glUniform1i(u(pInit, "uFrame"), 0)
                GLES30.glUniform1i(u(pInit, "uRef"), 1)
                GLES30.glUniform1i(u(pInit, "uGhost"), 2)
                GLES30.glUniform1i(u(pInit, "uInv"), 3)
                GLES30.glUniform2f(u(pInit, "uFull"), fw.toFloat(), fh.toFloat())
                val sh = prep.shifts[k]
                GLES30.glUniform2f(u(pInit, "uShift"), if (k == prep.ref) 0f else sh[0] * scaleX, if (k == prep.ref) 0f else sh[1] * scaleY)
                GLES30.glUniform1i(u(pInit, "uK"), k)
                GLES30.glUniform1i(u(pInit, "uHasGhost"), if (hasAnyGhost && gm!![k] != null && k != prep.ref) 1 else 0)
                target(gTex[0], fw, fh)
                draw()

                // Gaussian pyramid: separable 5-tap reduce
                GLES30.glUseProgram(pReduce)
                GLES30.glUniform1i(u(pReduce, "uSrc"), 0)
                for (l in 0 until levels - 1) {
                    GLES30.glUniform2i(u(pReduce, "uSrcSize"), lw[l], lh[l])
                    bind(0, gTex[l])
                    GLES30.glUniform1i(u(pReduce, "uAxis"), 0)
                    target(tmpTex, lw[l + 1], lh[l])
                    draw()
                    bind(0, tmpTex)
                    GLES30.glUniform2i(u(pReduce, "uSrcSize"), lw[l + 1], lh[l])
                    GLES30.glUniform1i(u(pReduce, "uAxis"), 1)
                    target(gTex[l + 1], lw[l + 1], lh[l + 1])
                    draw()
                }

                // Laplacian bands x weights, added to the accumulator
                GLES30.glUseProgram(pAcc)
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
                GLES30.glUniform1i(u(pAcc, "uG"), 0)
                GLES30.glUniform1i(u(pAcc, "uUp"), 1)
                GLES30.glUniform1i(u(pAcc, "uWt"), 2)
                GLES30.glUniform1i(u(pAcc, "uM"), 3)
                bind(2, tW); bind(3, tM)
                val sel = FloatArray(4)
                sel[k] = 1f
                GLES30.glUniform4f(u(pAcc, "uSel"), sel[0], sel[1], sel[2], sel[3])
                for (l in 0 until levels) {
                    val top = l == levels - 1
                    bind(0, gTex[l])
                    bind(1, if (top) gTex[l] else gTex[l + 1])
                    GLES30.glUniform2f(u(pAcc, "uLevel"), lw[l].toFloat(), lh[l].toFloat())
                    GLES30.glUniform2i(u(pAcc, "uUpSize"), if (top) 1 else lw[l + 1], if (top) 1 else lh[l + 1])
                    // finer than the weight map: plain bilinear up-sampling; coarser: its mip chain
                    GLES30.glUniform1f(u(pAcc, "uLod"), max(0f, ln(w.toFloat() / lw[l]) / ln(2f)))
                    GLES30.glUniform1i(u(pAcc, "uTop"), if (top) 1 else 0)
                    val t = if (top) 0f else NR_STRENGTH * prep.denoise * sigma * (LEVEL_NR.getOrNull(l) ?: 0f)
                    GLES30.glUniform1f(u(pAcc, "uT"), t)
                    target(aTex[l], lw[l], lh[l])
                    draw()
                }
                GLES30.glDisable(GLES30.GL_BLEND)
                GLES30.glFinish()
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false
            }

            // collapse: res_l = acc_l + expand(res_{l+1}); the result of level l is written over the (now free) frame pyramid
            GLES30.glUseProgram(pCollapse)
            GLES30.glUniform1i(u(pCollapse, "uAcc"), 0)
            GLES30.glUniform1i(u(pCollapse, "uUp"), 1)
            var upper = aTex[levels - 1]
            for (l in levels - 2 downTo 0) {
                bind(0, aTex[l]); bind(1, upper)
                GLES30.glUniform2i(u(pCollapse, "uUpSize"), lw[l + 1], lh[l + 1])
                target(gTex[l], lw[l], lh[l])
                draw()
                upper = gTex[l]
            }
            GLES30.glFinish()
            if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false
            val resTex = gTex[0]

            // ---- finish + rotate, in strips ----
            val outTex = gl.tex(stripOutW, stripOutH, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, GLES30.GL_NEAREST, null)
            target(outTex, stripOutW, stripOutH)
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) != GLES30.GL_FRAMEBUFFER_COMPLETE) return false
            GLES30.glUseProgram(pFinal)
            bind(0, resTex); bind(1, tCD); bind(2, tM)
            GLES30.glUniform1i(u(pFinal, "uRes"), 0)
            GLES30.glUniform1i(u(pFinal, "uCD"), 1)
            GLES30.glUniform1i(u(pFinal, "uM"), 2)
            GLES30.glUniform2f(u(pFinal, "uFull"), fw.toFloat(), fh.toFloat())
            GLES30.glUniform1f(u(pFinal, "uRot"), rot.toFloat())
            val tone = prep.tone
            GLES30.glUniform4f(u(pFinal, "uTone"), tone.black, tone.white, tone.sCurve, 0f)
            GLES30.glUniform1f(u(pFinal, "uSat"), tone.sat)
            GLES30.glUniform1f(u(pFinal, "uDn"), prep.denoise)
            GLES30.glUniform1f(u(pFinal, "uSharp"), prep.sharpen)

            val readBuf = ByteBuffer.allocateDirect(stripOutW * stripOutH * 4).order(ByteOrder.nativeOrder())
            val outInts = IntArray(stripOutW * stripOutH)
            var y0 = 0
            while (y0 < fh) {
                val y1 = min(fh, y0 + stripRows)
                val r = y1 - y0
                val ow = if (rot == 90 || rot == 270) r else fw
                val oh = if (rot == 90 || rot == 270) fw else r
                GLES30.glUniform1f(u(pFinal, "uY0"), y0.toFloat())
                GLES30.glUniform1f(u(pFinal, "uR"), r.toFloat())
                GLES30.glViewport(0, 0, ow, oh)
                draw()
                readBuf.clear()
                GLES30.glReadPixels(0, 0, ow, oh, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBuf)
                if (GLES30.glGetError() != GLES30.GL_NO_ERROR) return false
                readBuf.position(0)
                readBuf.asIntBuffer().get(outInts, 0, ow * oh)
                when (rot) {
                    90 -> out.setPixels(outInts, 0, ow, fh - y1, 0, ow, oh)
                    270 -> out.setPixels(outInts, 0, ow, y0, 0, ow, oh)
                    180 -> out.setPixels(outInts, 0, ow, 0, fh - y1, ow, oh)
                    else -> out.setPixels(outInts, 0, ow, 0, y0, ow, oh)
                }
                y0 = y1
            }
            return true
        } catch (t: Throwable) {
            android.util.Log.w("IrisCam", "Full-resolution GPU pyramid failed, using the lighter path", t)
            return false
        } finally {
            try {
                if (display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT) gl.release()
            } catch (_: Throwable) {
            }
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                }
            } catch (_: Throwable) {
            }
        }
    }
}
