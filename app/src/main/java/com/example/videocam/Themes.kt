package com.example.videocam

import android.content.Context

object Themes {
    private class T(val name: String, val accent: Long, val on: Long, val bg: Long, val bar: Long, val card: Long, val tile: Long, val stroke: Long)
    private val all = listOf(
        T("Classic amber", 0xFFF2B445, 0xFF1B1300, 0xFF0B0B0C, 0xFF111112, 0xFF161618, 0xFF222225, 0xFF2C2C2F),
        T("Ocean", 0xFF4FC3F7, 0xFF00202E, 0xFF07111A, 0xFF0B1824, 0xFF10202E, 0xFF193044, 0xFF254258),
        T("Emerald", 0xFF4ADE9A, 0xFF002114, 0xFF07100C, 0xFF0B1711, 0xFF102019, 0xFF193026, 0xFF254236),
        T("Rose", 0xFFFF8FAB, 0xFF33000F, 0xFF12090C, 0xFF1A0E12, 0xFF23141A, 0xFF342029, 0xFF482D38),
        T("Lavender", 0xFFB9A5FF, 0xFF160A3D, 0xFF0D0B14, 0xFF14111F, 0xFF1B172A, 0xFF29233D, 0xFF393153),
        T("Sunset coral", 0xFFFF8A65, 0xFF2D0C00, 0xFF140B0D, 0xFF1D1013, 0xFF27161A, 0xFF382127, 0xFF4C2E35),
        T("Mint slate", 0xFF7FE7D9, 0xFF00201C, 0xFF0E1214, 0xFF151B1E, 0xFF1C2428, 0xFF29343A, 0xFF38474E),
        T("Royal gold", 0xFFFFD166, 0xFF241A00, 0xFF090C1A, 0xFF0E1226, 0xFF141A33, 0xFF20284A, 0xFF2E3862),
        T("Crimson", 0xFFFF6B6B, 0xFF2E0000, 0xFF0C0A0A, 0xFF141010, 0xFF1C1616, 0xFF2A2121, 0xFF3A2D2D),
        T("Lime graphite", 0xFFC6F35A, 0xFF172000, 0xFF0C0D0B, 0xFF131411, 0xFF1A1C17, 0xFF272A22, 0xFF363A2F),
        T("Mono silver", 0xFFE4E4E7, 0xFF111113, 0xFF000000, 0xFF0A0A0B, 0xFF121214, 0xFF1F1F22, 0xFF303034)
    )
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
        mapOf("#0B0B0C" to Ui.BG, "#111112" to Ui.BAR, "#161618" to Ui.CARD, "#222225" to Ui.TILE, "#2C2C2F" to Ui.STROKE, "#F2B445" to Ui.ACCENT)
            .entries.forEachIndexed { i, e -> s = s.replace(e.key, "@@$i", true) }
        listOf(Ui.BG, Ui.BAR, Ui.CARD, Ui.TILE, Ui.STROKE, Ui.ACCENT).forEachIndexed { i, c -> s = s.replace("@@$i", hex(c)) }
        return s.toByteArray()
    }
    val names get() = all.map { it.name }
    private fun prefs(c: Context) = c.getSharedPreferences("theme", Context.MODE_PRIVATE)
    fun current(c: Context) = prefs(c).getInt("id", 0).coerceIn(0, all.size - 1)
    fun save(c: Context, i: Int) { prefs(c).edit().putInt("id", i).commit() }
    fun load(c: Context) = all[current(c)].let {
        Ui.ACCENT = it.accent.toInt(); Ui.ON_ACCENT = it.on.toInt(); Ui.BG = it.bg.toInt(); Ui.BAR = it.bar.toInt()
        Ui.CARD = it.card.toInt(); Ui.TILE = it.tile.toInt(); Ui.STROKE = it.stroke.toInt()
        corner = get(c, "corner", 1).coerceIn(0, 2); font = get(c, "font", 0).coerceIn(0, 3); motion = get(c, "motion", 1).coerceIn(0, 2)
        black = get(c, "black", 0) == 1
        if (black) { Ui.BG = 0xFF000000.toInt(); Ui.BAR = Ui.BG }
    }
}
