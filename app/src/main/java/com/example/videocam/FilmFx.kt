package com.example.videocam

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Real-film texture for the four vintage film looks (ids 36..39) and the VHS tape look (id 43, tape artifacts instead of film): animated luminance-weighted grain with a little
 * colour noise, plus, in video, the artifacts of a running print: frame-to-frame exposure flicker, vertical scratches
 * and dust specks that change every frame. Photos get the grain, a soft vignette and a few dust specks.
 * The preview shader, the recorder shader and the still-photo path all use the same numbers, so they match.
 */
object FilmFx {
    fun isFilm(id: Int) = id in CineLut.FILM_ROSE..CineLut.FILM_LAVENDER
    fun isVhs(id: Int) = id == CineLut.VHS

    /** Grain amount chosen in the Looks panel (0..1, 1 = as designed). Applies to preview, recording and photos. */
    @Volatile var userScale = 1f

    /** Grain strength (0..~0.1) for a look id; 0 = no film texture. */
    fun grain(id: Int): Float = if (id == CineLut.VHS) 0.045f else userScale * when (id) {
        CineLut.FILM_ROSE -> 0.070f
        CineLut.FILM_TEAL -> 0.085f
        CineLut.FILM_MIST -> 0.060f
        CineLut.FILM_LAVENDER -> 0.065f
        else -> 0f
    }

    /** Running-film artifacts (flicker, scratches, dust) strength 0..1 for video. */
    fun artifacts(id: Int): Float = if (isFilm(id)) 1f else 0f

    /**
     * GLSL helpers; [uFilm] = (grain, seconds, artifacts, grainCellPx). Declares uVhs itself (1 = VHS tape look), so the
     * shader only needs `uniform vec4 uFilm;` and `sTex`. Cheap by design: one hash per pixel for grain, one for dust,
     * the scratch / tape code only runs on the few pixels it can touch, and the VHS taps run only when the VHS look is on.
     */
    const val GLSL =
        "uniform float uVhs;" +
        "float fh11(float p){p=fract(p*0.1031);p*=p+33.33;p*=p+p;return fract(p);}" +
        "float fh21(vec2 p){vec3 q=fract(vec3(p.xyx)*0.1031);q+=dot(q,q.yzx+33.33);return fract((q.x+q.y)*q.z);}" +
        // VHS input: per-line wobble, torn tracking band, head-switching shift at the bottom, smeared colour with fringes
        "vec3 vhsTap(vec2 tc,vec2 uv){" +
        "float t=uFilm.y;float seed=floor(t*30.0);float ln=floor(uv.y*288.0);" +
        "float jit=(fh21(vec2(ln,seed))-0.5)*0.0012;" +
        "float head=(1.0-smoothstep(0.0,0.06,uv.y))*(fh21(vec2(ln,seed+3.0))-0.5)*0.06;" +
        "float roll=(1.0-smoothstep(0.0,0.03,abs(uv.y-fract(t*0.09))))*(fh21(vec2(ln,seed+7.0))-0.5)*0.03*step(0.55,fh11(floor(t*0.09)*3.1));" +
        "vec2 p=tc+vec2(jit+head+roll,0.0);" +
        "vec3 a=texture2D(sTex,p).rgb;vec3 b=texture2D(sTex,p+vec2(0.0045,0.0)).rgb;vec3 d=texture2D(sTex,p-vec2(0.0045,0.0)).rgb;" +
        "vec3 cs=(a+b+d)*0.3333;float y=dot(a,vec3(0.2126,0.7152,0.0722));float ys=dot(cs,vec3(0.2126,0.7152,0.0722));" +
        "vec3 col=vec3(y)+(cs-vec3(ys))*1.15;col.r=mix(col.r,b.r,0.3);col.b=mix(col.b,d.b,0.3);return col;}" +
        // VHS output: scanlines, tape noise, head-switching noise, tracking band, white dropouts
        "vec3 vhsPost(vec3 c,vec2 fc,vec2 uv){" +
        "float seed=floor(uFilm.y*30.0);float sc=max(uFilm.w/1.7,0.6);float ln=floor(fc.y/sc);" +
        "c*=1.0-0.09*mod(ln,2.0);" +
        "c+=(fh21(vec2(floor(fc.x/(sc*5.0)),ln+seed*31.0))-0.5)*0.07;" +
        "float hb=1.0-smoothstep(0.0,0.055,uv.y);" +
        "if(hb>0.0){c=mix(c,vec3(fh21(vec2(floor(fc.x/(sc*2.0)),ln+seed*7.0))),hb*0.75);}" +
        "float tb=(1.0-smoothstep(0.0,0.02,abs(uv.y-fract(uFilm.y*0.09))))*step(0.55,fh11(floor(uFilm.y*0.09)*3.1));" +
        "if(tb>0.0){c=mix(c,vec3(fh21(vec2(floor(fc.x/(sc*3.0)),ln+seed*5.0))),tb*0.45);}" +
        "if(fh11(ln*0.173+seed*3.7)>0.9993){c=mix(c,vec3(0.95),step(abs(uv.x-fh11(ln+seed*11.0)),0.035));}" +
        "return c;}" +
        "vec3 filmFx(vec3 c,vec2 fc,vec2 uv){" +
        "float gr=uFilm.x;if(gr<=0.0&&uFilm.z<=0.0&&uVhs<0.5)return c;" +
        "float seed=floor(uFilm.y*24.0);" +
        "if(gr>0.0){" +
        "float l=dot(c,vec3(0.2126,0.7152,0.0722));" +
        "float h0=fh21(floor(fc/max(uFilm.w,1.0))+seed*17.31);float n=h0-0.5;float n2=fract(h0*57.31)-0.5;" +
        "c+=(vec3(n)+vec3(n2*0.5,0.0,-n2*0.5))*gr*(0.35+2.6*l*(1.0-l))*2.0;" +
        "c*=1.0-0.18*dot(uv-0.5,uv-0.5);}" +
        "if(uFilm.z>0.0){" +
        "c*=1.0+(fh11(seed*3.7)-0.5)*0.05*uFilm.z;" +
        "float sx=fh11(seed*1.3+2.0);" +
        "if(fh11(seed*5.1)>0.72){float dx=abs(uv.x-sx);if(dx<0.0013){c+=(1.0-smoothstep(0.0,0.0013,dx))*0.16*uFilm.z*(0.5+0.5*fh11(floor(uv.y*40.0)+seed));}}" +
        "vec2 sc=uv*vec2(34.0,60.0);vec2 ce=floor(sc);" +
        "if(fh21(ce+seed*13.0)>0.993){vec2 cp=fract(sc);vec2 ctr=vec2(fh21(ce+1.7),fh21(ce+9.1));" +
        "float d=length((cp-ctr)*vec2(1.0,0.57));float s=1.0-smoothstep(0.04,0.13,d);" +
        "float lit=step(0.5,fh21(ce+4.3));c=mix(c,vec3(0.04+0.86*lit),s*0.75*uFilm.z);}" +
        "}" +
        "if(uVhs>0.5){c=vhsPost(c,fc,uv);}" +
        "return clamp(c,0.0,1.0);}"

    // ---- stills ----

    /** 256x256 soft grain, built once (replaces a hash per pixel on a 12 MP photo with a table lookup). */
    private val tile: FloatArray by lazy {
        val t = 256
        val r = java.util.Random(7)
        val raw = FloatArray(t * t) { r.nextFloat() - 0.5f }
        val out = FloatArray(t * t)
        for (y in 0 until t) for (x in 0 until t) {
            val l = (x + t - 1) and (t - 1); val rr = (x + 1) and (t - 1)
            val u = (y + t - 1) and (t - 1); val d = (y + 1) and (t - 1)
            out[y * t + x] = (raw[y * t + x] * 2f + raw[y * t + l] * 0.5f + raw[y * t + rr] * 0.5f + raw[u * t + x] * 0.5f + raw[d * t + x] * 0.5f) * 0.8f
        }
        out
    }

    /** Film texture for a saved still. Returns [src] untouched for non-film looks. */
    fun applyPhoto(src: Bitmap, id: Int): Bitmap {
        val gr = grain(id)
        if (gr <= 0f && !isFilm(id)) return src
        val bmp = if (src.isMutable) src else src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
        val w = bmp.width
        val h = bmp.height
        val cellSize = max(1, (max(w, h) / 1500f).toInt())
        val seed = (System.nanoTime() and 0xFFFF).toInt()
        val ox = seed and 255
        val oy = (seed shr 3) and 255
        val cx = w / 2f
        val cy = h / 2f
        val inv = 1f / (cx * cx + cy * cy)
        val t = tile
        // squared horizontal distance per column, computed once instead of per pixel
        val dx2 = FloatArray(w) { (it - cx) * (it - cx) }
        if (gr > 0f) Perf.parallelFor(h) { y ->
            val row = IntArray(w)
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            val dy2 = (y - cy) * (y - cy)
            val ty = (((y / cellSize) + oy) and 255) * 256
            val ty2 = (((y / cellSize) + oy + 101) and 255) * 256
            var gx = 0
            var sub = 0
            for (x in 0 until w) {
                val p = row[x]
                var r = ((p shr 16) and 0xFF) * (1f / 255f)
                var g = ((p shr 8) and 0xFF) * (1f / 255f)
                var b = (p and 0xFF) * (1f / 255f)
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val n = t[ty + ((gx + ox) and 255)]
                val n2 = t[ty2 + ((gx + ox + 57) and 255)]
                val wgt = gr * (0.35f + 2.6f * l * (1f - l)) * 2f
                val vig = 1f - 0.09f * (dx2[x] + dy2) * inv
                r = (r + (n + n2 * 0.5f) * wgt) * vig
                g = (g + n * wgt) * vig
                b = (b + (n - n2 * 0.5f) * wgt) * vig
                row[x] = (p and 0xFF000000.toInt()) or
                    ((r.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 16) or
                    ((g.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 8) or
                    (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                if (++sub == cellSize) { sub = 0; gx++ }
            }
            synchronized(bmp) { bmp.setPixels(row, 0, w, 0, y, w, 1) }
        }
        if (!isFilm(id)) return bmp
        // a handful of dust specks, like a scanned negative
        val rnd = java.util.Random(seed.toLong())
        val specks = max(3, (w.toLong() * h / 2_500_000L).toInt() * 4)
        val rad = max(1.5f, w / 1800f)
        for (i in 0 until specks) {
            val px = rnd.nextInt(w)
            val py = rnd.nextInt(h)
            val rr = rad * (0.6f + rnd.nextFloat())
            val white = rnd.nextBoolean()
            val ir = rr.toInt() + 1
            for (yy in max(0, py - ir)..min(h - 1, py + ir)) for (xx in max(0, px - ir)..min(w - 1, px + ir)) {
                val d = sqrt(((xx - px) * (xx - px) + (yy - py) * (yy - py)).toFloat())
                if (d > rr) continue
                val a = (1f - d / rr) * 0.7f
                val p = bmp.getPixel(xx, yy)
                val tr = if (white) 235 else 12
                val rch = (((p shr 16) and 0xFF) * (1 - a) + tr * a).toInt()
                val gch = (((p shr 8) and 0xFF) * (1 - a) + tr * a).toInt()
                val bch = ((p and 0xFF) * (1 - a) + tr * a).toInt()
                bmp.setPixel(xx, yy, (p and 0xFF000000.toInt()) or (rch shl 16) or (gch shl 8) or bch)
            }
        }
        return bmp
    }

    /**
     * VHS tape look for a saved still: smeared colour with red/blue fringes, scanlines, tape noise, a torn tracking band and
     * head-switching noise along the bottom. Works row by row on a small buffer, so it is quick even on a 12 MP photo.
     */
    fun applyVhsPhoto(src: Bitmap): Bitmap {
        val bmp = if (src.isMutable) src else src.copy(Bitmap.Config.ARGB_8888, true) ?: return src
        val w = bmp.width
        val h = bmp.height
        val sc = max(1f, h.coerceAtLeast(w).toFloat() / 1920f)      // 1.0 at 1080p-ish, larger for big photos
        val smear = max(2, (4 * sc).toInt())                         // colour smear half-width in px
        val fringe = max(1, (2 * sc).toInt())
        val rnd = java.util.Random(System.nanoTime())
        val bandY = (h * (0.25f + 0.5f * rnd.nextFloat())).toInt()
        val bandH = max(2, (h * 0.018f).toInt())
        val headRows = (h * 0.045f).toInt()
        val t = tile
        val ox = rnd.nextInt(256)
        val oy = rnd.nextInt(256)
        val lineH = max(1, sc.toInt())
        Perf.parallelFor(h) { y ->
            val row = IntArray(w)
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            val inBand = y in bandY..(bandY + bandH)
            val inHead = y >= h - headRows
            // per-row horizontal shift: tiny wobble everywhere, big tear in the band and the head-switching rows
            val rr = java.util.Random(y * 7919L + 13L)
            var shift = if (rr.nextInt(12) == 0) ((rr.nextFloat() - 0.5f) * 3f * sc).toInt() else 0
            if (inBand) shift += ((rr.nextFloat() - 0.5f) * 40f * sc).toInt()
            if (inHead) shift += ((rr.nextFloat() - 0.5f) * 60f * sc).toInt()
            val out = IntArray(w)
            // running sums for a box blur of the colour (chroma smear)
            val rs = IntArray(w + 1); val gs = IntArray(w + 1); val bs = IntArray(w + 1)
            for (x in 0 until w) {
                val p = row[(x - shift).coerceIn(0, w - 1)]
                rs[x + 1] = rs[x] + ((p shr 16) and 0xFF)
                gs[x + 1] = gs[x] + ((p shr 8) and 0xFF)
                bs[x + 1] = bs[x] + (p and 0xFF)
            }
            val scan = if ((y / lineH) % 2 == 1) 0.91f else 1f
            val ty = (((y / lineH) + oy) and 255) * 256
            for (x in 0 until w) {
                val a = (x - smear).coerceAtLeast(0)
                val b = (x + smear + 1).coerceAtMost(w)
                val cnt = (b - a).toFloat()
                val sr = (rs[b] - rs[a]) / cnt
                val sg = (gs[b] - gs[a]) / cnt
                val sb = (bs[b] - bs[a]) / cnt
                val o = row[(x - shift).coerceIn(0, w - 1)]
                val oR = ((o shr 16) and 0xFF).toFloat()
                val oG = ((o shr 8) and 0xFF).toFloat()
                val oB = (o and 0xFF).toFloat()
                val ly = 0.2126f * oR + 0.7152f * oG + 0.0722f * oB
                val ls = 0.2126f * sr + 0.7152f * sg + 0.0722f * sb
                // sharp luminance + smeared colour (+15% saturation), red and blue fringes
                var r = ly + (sr - ls) * 1.15f
                var g = ly + (sg - ls) * 1.15f
                var bl = ly + (sb - ls) * 1.15f
                val rf = row[(x - shift + fringe).coerceIn(0, w - 1)]
                val bf = row[(x - shift - fringe).coerceIn(0, w - 1)]
                r = r * 0.7f + ((rf shr 16) and 0xFF) * 0.3f
                bl = bl * 0.7f + (bf and 0xFF) * 0.3f
                val noise = t[ty + (((x / lineH) / 5 + ox) and 255)] * 255f * 0.16f   // horizontal tape noise
                val k = scan
                if (inHead) { val m = t[ty + ((x + ox) and 255)] * 255f + 128f; r = r * 0.3f + m * 0.7f; g = g * 0.3f + m * 0.7f; bl = bl * 0.3f + m * 0.7f }
                else if (inBand) { val m = t[ty + ((x / 3 + ox) and 255)] * 255f + 128f; r = r * 0.6f + m * 0.4f; g = g * 0.6f + m * 0.4f; bl = bl * 0.6f + m * 0.4f }
                r = r * k + noise; g = g * k + noise; bl = bl * k + noise
                out[x] = (row[x] and 0xFF000000.toInt()) or
                    (r.coerceIn(0f, 255f).toInt() shl 16) or (g.coerceIn(0f, 255f).toInt() shl 8) or bl.coerceIn(0f, 255f).toInt()
            }
            synchronized(bmp) { bmp.setPixels(out, 0, w, 0, y, w, 1) }
        }
        return bmp
    }
}
