package com.example.videocam

import java.io.ByteArrayOutputStream

/**
 * Container writing for HEIF and JPEG XL. Plain Kotlin (no Android classes), so it can be tested on a computer.
 *
 * HEIF: the picture is a grid of equal HEVC intra tiles (the same layout phones use for HEIC), with colour
 * information (nclx and optionally an ICC profile) and an optional Exif item.
 */
object HeifBox {

    private class Out {
        val b = ByteArrayOutputStream()
        fun u8(v: Int) { b.write(v and 255) }
        fun u16(v: Int) { u8(v shr 8); u8(v) }
        fun u32(v: Long) { u16((v shr 16).toInt()); u16(v.toInt()) }
        fun u32(v: Int) = u32(v.toLong())
        fun str(s: String) { b.write(s.toByteArray(Charsets.US_ASCII)) }
        fun bytes(a: ByteArray) { b.write(a) }
        fun done(): ByteArray = b.toByteArray()
    }

    private fun box(type: String, body: Out.() -> Unit): ByteArray {
        val inner = Out().apply(body).done()
        return Out().apply { u32(8 + inner.size); str(type); bytes(inner) }.done()
    }

    private fun full(type: String, version: Int, flags: Int, body: Out.() -> Unit): ByteArray =
        box(type) { u8(version); u8(flags shr 16); u16(flags); body() }

    /** Splits an Annex B stream (00 00 01 start codes) into NAL units. */
    fun nalUnits(a: ByteArray): List<ByteArray> {
        val starts = ArrayList<Pair<Int, Int>>() // (start code position, first NAL byte)
        var i = 0
        while (i + 2 < a.size) {
            if (a[i].toInt() == 0 && a[i + 1].toInt() == 0 && a[i + 2].toInt() == 1) {
                val code = if (i > 0 && a[i - 1].toInt() == 0) i - 1 else i
                starts.add(code to i + 3); i += 3
            } else i++
        }
        return starts.indices.mapNotNull { k ->
            val from = starts[k].second
            val to = if (k + 1 < starts.size) starts[k + 1].first else a.size
            if (to > from) a.copyOfRange(from, to) else null
        }
    }

    private fun nalType(n: ByteArray) = (n[0].toInt() shr 1) and 0x3F

    /** Parameter sets (VPS 32, SPS 33, PPS 34) from the codec config or the first frame. */
    fun parameterSets(annexB: ByteArray) = nalUnits(annexB).filter { nalType(it) in 32..34 }

    /** One coded tile as length-prefixed NAL units, without parameter sets and access unit delimiters. */
    fun sample(annexB: ByteArray): ByteArray {
        val o = Out()
        for (n in nalUnits(annexB)) if (nalType(n) !in 32..35) { o.u32(n.size); o.bytes(n) }
        return o.done()
    }

    private fun unescape(n: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        var zeros = 0
        for (x in n) {
            if (zeros >= 2 && x.toInt() == 3) { zeros = 0; continue }
            zeros = if (x.toInt() == 0) zeros + 1 else 0
            o.write(x.toInt())
        }
        return o.toByteArray()
    }

    private fun hvcC(sets: List<ByteArray>, bits: Int): ByteArray {
        val sps = unescape(sets.first { nalType(it) == 33 })
        // NAL header (2), vps id / sub-layer count / nesting (1), then 12 bytes of profile_tier_level
        val layers = ((sps[2].toInt() shr 1) and 7) + 1
        val nesting = sps[2].toInt() and 1
        return box("hvcC") {
            u8(1)
            bytes(sps.copyOfRange(3, 15))
            u16(0xF000); u8(0xFC)
            u8(0xFC or 1) // 4:2:0
            u8(0xF8 or (bits - 8)); u8(0xF8 or (bits - 8))
            u16(0)
            u8((layers shl 3) or (nesting shl 2) or 3) // 4-byte NAL lengths
            val types = listOf(32, 33, 34).filter { t -> sets.any { nalType(it) == t } }
            u8(types.size)
            for (t in types) {
                val list = sets.filter { nalType(it) == t }
                u8(0x80 or t); u16(list.size)
                for (n in list) { u16(n.size); bytes(n) }
            }
        }
    }

    class Picture(
        val width: Int, val height: Int, val tile: Int, val cols: Int, val rows: Int,
        val bits: Int, val parameterSets: List<ByteArray>, val samples: List<ByteArray>,
        /** CICP colour primaries: 1 = sRGB / BT.709, 12 = Display P3. Transfer is sRGB, matrix BT.601, full range. */
        val primaries: Int, val icc: ByteArray? = null,
        /** TIFF-structured Exif, starting with "Exif\0\0". */
        val exif: ByteArray? = null
    )

    fun heic(p: Picture): ByteArray {
        require(p.samples.size == p.cols * p.rows) { "Missing tiles" }
        require(p.width <= 65535 && p.height <= 65535)
        val brand = if (p.bits > 8) "heix" else "heic"
        val ftyp = box("ftyp") { str(brand); u32(0); str("mif1"); str(brand) }

        val tiles = p.samples.size
        val gridId = 1
        val exifId = if (p.exif != null) tiles + 2 else 0
        val grid = Out().apply { u8(0); u8(0); u8(p.rows - 1); u8(p.cols - 1); u16(p.width); u16(p.height) }.done()
        val exifData = p.exif?.let { e -> Out().apply { u32(6); bytes(e) }.done() }
        val payloads = ArrayList<Pair<Int, ByteArray>>()
        payloads.add(gridId to grid)
        p.samples.forEachIndexed { i, s -> payloads.add((i + 2) to s) }
        if (exifData != null) payloads.add(exifId to exifData)

        // properties, numbered from 1 in this order
        val props = ArrayList<ByteArray>()
        fun prop(b: ByteArray): Int { props.add(b); return props.size }
        val pHvc = prop(hvcC(p.parameterSets, p.bits))
        val pTileSize = prop(full("ispe", 0, 0) { u32(p.tile); u32(p.tile) })
        val pFullSize = prop(full("ispe", 0, 0) { u32(p.width); u32(p.height) })
        val pDepth = prop(full("pixi", 0, 0) { u8(3); u8(p.bits); u8(p.bits); u8(p.bits) })
        val pNclx = prop(box("colr") { str("nclx"); u16(p.primaries); u16(13); u16(6); u8(0x80) })
        val pIcc = p.icc?.let { icc -> prop(box("colr") { str("prof"); bytes(icc) }) } ?: 0
        val colour = listOf(pNclx, pIcc).filter { it > 0 }

        fun meta(offsets: LongArray): ByteArray = full("meta", 0, 0) {
            bytes(full("hdlr", 0, 0) { u32(0); str("pict"); u32(0); u32(0); u32(0); u8(0) })
            bytes(full("pitm", 0, 0) { u16(gridId) })
            bytes(full("iloc", 0, 0) {
                u8(0x44); u8(0x00) // 4-byte offsets and lengths
                u16(payloads.size)
                payloads.forEachIndexed { i, (id, data) ->
                    u16(id); u16(0); u16(1); u32(offsets[i]); u32(data.size)
                }
            })
            bytes(full("iinf", 0, 0) {
                u16(payloads.size)
                for ((id, _) in payloads) {
                    val type = if (id == gridId) "grid" else if (id == exifId) "Exif" else "hvc1"
                    val hidden = if (type == "hvc1") 1 else 0
                    bytes(full("infe", 2, hidden) { u16(id); u16(0); str(type); u8(0) })
                }
            })
            bytes(full("iref", 0, 0) {
                bytes(box("dimg") { u16(gridId); u16(tiles); for (i in 0 until tiles) u16(i + 2) })
                if (exifId > 0) bytes(box("cdsc") { u16(exifId); u16(1); u16(gridId) })
            })
            bytes(box("iprp") {
                bytes(box("ipco") { for (b in props) bytes(b) })
                bytes(full("ipma", 0, 0) {
                    u32(tiles + 1)
                    fun assoc(id: Int, list: List<Pair<Int, Boolean>>) {
                        u16(id); u8(list.size)
                        for ((n, essential) in list) u8((if (essential) 0x80 else 0) or n)
                    }
                    assoc(gridId, listOf(pFullSize to false, pDepth to false) + colour.map { it to false })
                    for (i in 0 until tiles) assoc(i + 2, listOf(pHvc to true, pTileSize to false, pDepth to false) + colour.map { it to false })
                })
            })
        }

        val offsets = LongArray(payloads.size)
        val metaSize = meta(offsets).size
        var at = (ftyp.size + metaSize + 8).toLong()
        payloads.forEachIndexed { i, (_, data) -> offsets[i] = at; at += data.size }
        val total = payloads.sumOf { it.second.size }
        val out = ByteArrayOutputStream(at.toInt())
        out.write(ftyp)
        out.write(meta(offsets))
        out.write(Out().apply { u32(8 + total); str("mdat") }.done())
        for ((_, data) in payloads) out.write(data)
        return out.toByteArray()
    }

    /** The "Exif\0\0..." block of a JPEG's APP1 segment, or null. */
    fun exifOfJpeg(j: ByteArray): ByteArray? = segment(j, 0xE1, "Exif\u0000\u0000")

    /** The ICC profile of a JPEG (single APP2 segment, which is all a display profile needs), or null. */
    fun iccOfJpeg(j: ByteArray): ByteArray? = segment(j, 0xE2, "ICC_PROFILE\u0000")?.let { it.copyOfRange(14, it.size) }

    private fun segment(j: ByteArray, marker: Int, tag: String): ByteArray? {
        var i = 2
        while (i + 4 <= j.size && (j[i].toInt() and 255) == 0xFF) {
            val m = j[i + 1].toInt() and 255
            if (m == 0xDA) break
            val len = ((j[i + 2].toInt() and 255) shl 8) or (j[i + 3].toInt() and 255)
            if (len < 2 || i + 2 + len > j.size) break
            if (m == marker && len - 2 >= tag.length &&
                String(j, i + 4, tag.length, Charsets.US_ASCII) == tag) return j.copyOfRange(i + 4, i + 2 + len)
            i += 2 + len
        }
        return null
    }

    /** Puts Exif into a JPEG XL file: a bare codestream is wrapped in the JXL container first. */
    fun jxlWithExif(jxl: ByteArray, exif: ByteArray?): ByteArray {
        if (exif == null || exif.size <= 6 || jxl.size < 12) return jxl
        // the Exif box holds a 4-byte offset followed by the TIFF header
        val box = box("Exif") { u32(0); bytes(exif.copyOfRange(6, exif.size)) }
        val out = ByteArrayOutputStream(jxl.size + box.size + 40)
        if ((jxl[0].toInt() and 255) == 0xFF && jxl[1].toInt() == 0x0A) {
            out.write(byteArrayOf(0, 0, 0, 12, 'J'.code.toByte(), 'X'.code.toByte(), 'L'.code.toByte(), ' '.code.toByte(), 13, 10, 0x87.toByte(), 10))
            out.write(box("ftyp") { str("jxl "); u32(0); str("jxl ") })
            out.write(box)
            out.write(box("jxlc") { bytes(jxl) })
        } else {
            // already a container: signature (12 bytes), then ftyp; Exif goes right after ftyp
            val ftypLen = ((jxl[12].toInt() and 255) shl 24) or ((jxl[13].toInt() and 255) shl 16) or
                ((jxl[14].toInt() and 255) shl 8) or (jxl[15].toInt() and 255)
            val cut = 12 + ftypLen
            if (cut <= 12 || cut > jxl.size) return jxl
            out.write(jxl, 0, cut)
            out.write(box)
            out.write(jxl, cut, jxl.size - cut)
        }
        return out.toByteArray()
    }
}
