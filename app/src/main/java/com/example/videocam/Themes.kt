package com.example.videocam

import android.content.Context

object Themes {
    // background, surface container, primary (60-30-10: only the accent), secondary (text, icons), tertiary (assists), recording
    private class T(val name: String, val bg: Long, val card: Long, val accent: Long, val second: Long, val third: Long, val rec: Long = 0xFFE53935)
    private val all = listOf(
        T("Carbon & Tungsten Amber", 0xFF0F0E0D, 0xFF1C1A17, 0xFFF5B041, 0xFFD5C3B0, 0xFFE06D53),
        T("Bioluminescent Slate", 0xFF0B0F14, 0xFF151D26, 0xFF64D2FF, 0xFF8FA7B8, 0xFFFF6B6B, 0xFFFF6B6B),
        T("M-Graphite & Signal Red", 0xFF121212, 0xFF1E1E1E, 0xFFE53935, 0xFFE0E0E0, 0xFFFFB300),
        T("Forest Canopy & Sage", 0xFF0E130F, 0xFF18211A, 0xFFA8D5A2, 0xFFBFCBBF, 0xFFE6C280),
        T("Electric Indigo & Lilac", 0xFF110D1A, 0xFF1E182B, 0xFFD0BCFF, 0xFFCCC2DC, 0xFFEFB8C8),
        T("Digital Citrus & Ink", 0xFF111311, 0xFF1C201C, 0xFFC8F031, 0xFF9FA89F, 0xFFFF7A3D, 0xFFFF7A3D),
        T("Espresso & Cream", 0xFF161210, 0xFF251E1A, 0xFFE8D5B7, 0xFFB59E8C, 0xFFC97A63)
    )
    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = (((a shr s) and 255) * (1 - t) + ((b shr s) and 255) * t).toInt() shl s
        return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
    }
    val names get() = all.map { it.name }
    private fun prefs(c: Context) = c.getSharedPreferences("theme", Context.MODE_PRIVATE)
    fun current(c: Context) = prefs(c).getInt("id2", 0).coerceIn(0, all.size - 1)
    fun save(c: Context, i: Int) { prefs(c).edit().putInt("id2", i).commit() }
    fun load(c: Context) = all[current(c)].let {
        Ui.ACCENT = it.accent.toInt(); Ui.ON_ACCENT = it.bg.toInt(); Ui.BG = it.bg.toInt(); Ui.BAR = it.card.toInt()
        Ui.CARD = it.card.toInt(); Ui.TILE = mix(Ui.CARD, it.second.toInt(), 0.08f); Ui.STROKE = mix(Ui.CARD, it.second.toInt(), 0.18f)
        Ui.MUTED = it.second.toInt(); Ui.TERTIARY = it.third.toInt(); Ui.REC = it.rec.toInt()
        corner = get(c, "corner", 1).coerceIn(0, 2); font = get(c, "font", 0).coerceIn(0, 3); motion = get(c, "motion", 1).coerceIn(0, 2)
        black = get(c, "black", 0) == 1
        if (black) { Ui.BG = 0xFF000000.toInt() }
    }

    var corner = 1; var black = false; var font = 0; var motion = 1
    val corners = listOf("Sharp", "Soft", "Round"); val fonts = listOf("Default", "Condensed", "Serif", "Mono"); val motions = listOf("Off", "Normal", "Relaxed")
    val radius get() = floatArrayOf(0.3f, 1f, 1.8f)[corner]
    val speed get() = floatArrayOf(0f, 1f, 1.6f)[motion]
    val family get() = arrayOf("sans-serif", "sans-serif-condensed", "serif", "monospace")[font]
    fun get(c: Context, key: String, def: Int) = prefs(c).getInt(key, def)
    fun put(c: Context, key: String, v: Int) { prefs(c).edit().putInt(key, v).commit(); load(c) }

    /** Colours the framework widgets (dialogs, sliders, switches) of one screen. */
    fun apply(a: android.app.Activity) {
        a.theme.applyStyle(a.resources.getIdentifier("Pal${current(a)}", "style", a.packageName), true)
        a.window.statusBarColor = Ui.BG
        a.window.navigationBarColor = Ui.BG
        a.window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Ui.BG))
    }

    /** The laptop page follows the phone's theme. */
    fun web(page: ByteArray): ByteArray {
        fun hex(c: Int) = "#%06X".format(c and 0xFFFFFF)
        var s = String(page)
        mapOf("#0B0B0C" to Ui.BG, "#111112" to Ui.BAR, "#161618" to Ui.CARD, "#222225" to Ui.TILE, "#2C2C2F" to Ui.STROKE, "#F2B445" to Ui.ACCENT, "#929296" to Ui.MUTED)
            .entries.forEachIndexed { i, e -> s = s.replace(e.key, "@@$i", true) }
        listOf(Ui.BG, Ui.BAR, Ui.CARD, Ui.TILE, Ui.STROKE, Ui.ACCENT, Ui.MUTED).forEachIndexed { i, c -> s = s.replace("@@$i", hex(c)) }
        return s.toByteArray()
    }
}
