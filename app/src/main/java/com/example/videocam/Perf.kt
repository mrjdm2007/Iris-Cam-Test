package com.example.videocam

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Central scheduler. Recording is never slowed down by secondary work: when the phone runs short of capacity, the less
 * important tasks run less often instead. Order of importance (most important first):
 * recording frames, exposure + autofocus, stabilisation, portrait processing, scene tags, monitoring overlays.
 *
 * It also decides how many worker threads / how big the reusable analysis buffers are, from the load of the current
 * setup (or from the manual Performance slider in Tools).
 */
object Perf {
    enum class Task { EYE, PORTRAIT, OVERLAY, SCENE }

    val cores: Int = Runtime.getRuntime().availableProcessors()

    /** True = the level follows the load of the current setup; false = the slider value is used. */
    @Volatile var auto = true
    @Volatile var manualLevel = 60
    @Volatile var autoLevel = 40

    /** 0 = fine, 1 = mild, 2 = heavy, 3 = critical (see [updatePressure]). */
    @Volatile var pressure = 0
        private set

    val level: Int get() = if (auto) autoLevel else manualLevel.coerceIn(0, 100)

    /** Threads for AI work (TFLite, ML Kit pools): 1 at the lowest level, up to all cores minus two for camera + encoder. */
    fun analysisThreads(): Int = (1 + (level / 100f) * (cores - 3)).roundToInt().coerceIn(1, max(1, cores - 2))

    /** Parallel portrait-segmentation workers: light setups run on one, heavy ones use three. */
    fun segWorkers(): Int = when {
        level >= 70 -> 3
        level >= 35 -> 2
        else -> 1
    }

    /** 0.5 .. 1.5: scales the size of reusable analysis buffers and the analysis picture size (the "memory" side of the slider). */
    fun memoryScale(): Float = 0.5f + level / 100f

    /** Interval multiplier for [t] under the current pressure (1 = normal). */
    fun slow(t: Task): Float = when (pressure) {
        0 -> 1f
        1 -> when (t) {
            Task.OVERLAY -> 2f
            Task.SCENE -> 3f
            else -> 1f
        }
        2 -> when (t) {
            Task.OVERLAY -> 4f
            Task.SCENE -> 6f
            Task.PORTRAIT -> 1.5f
            Task.EYE -> 1.3f
        }
        else -> when (t) {
            Task.OVERLAY -> 8f
            Task.SCENE -> 12f
            Task.PORTRAIT -> 2f
            Task.EYE -> 2f
        }
    }

    /** Load of the chosen setup, 0..100, for the automatic level. */
    fun estimate(cfg: Config, portraitVideo: Boolean): Int {
        var l = 15
        if (cfg.mode == 1) {
            l = 25
            if (cfg.scene == 3 || cfg.photoFormat == 2) l += 40
            if (cfg.portraitPhotoModeEnabled) l += 15
            if (cfg.faceAf) l += 5
            return l.coerceIn(10, 100)
        }
        val h = if (cfg.outH in 1 until cfg.height) cfg.outH else cfg.height
        l += when {
            h >= 2160 -> 40
            h >= 1440 -> 28
            h >= 1080 -> 14
            else -> 6
        }
        if (cfg.fps >= 60) l += 14 else if (cfg.fps >= 48) l += 8
        if (cfg.filterId > 0) l += 10
        if (cfg.stab != 0) l += 8
        if (portraitVideo) l += 14
        if (cfg.faceAf) l += 5
        if (cfg.hevc) l += 4
        return l.coerceIn(10, 100)
    }

    /**
     * [thermal] is PowerManager's status (0 none .. 6 shutdown), [encoderRatio] is encoded fps / wanted fps while
     * recording (1 = on target), [cpu] is this app's CPU use 0..1 of all cores.
     */
    fun updatePressure(thermal: Int, encoderRatio: Float, recording: Boolean, cpu: Float) {
        var p = 0
        if (thermal >= 3) p = 3 else if (thermal == 2) p = 2 else if (thermal == 1) p = 1
        if (recording) {
            if (encoderRatio < 0.80f) p = max(p, 3) else if (encoderRatio < 0.92f) p = max(p, 2) else if (encoderRatio < 0.97f) p = max(p, 1)
        }
        if (cpu > 0.92f) p = max(p, 2) else if (cpu > 0.80f) p = max(p, 1)
        pressure = p
    }
}
