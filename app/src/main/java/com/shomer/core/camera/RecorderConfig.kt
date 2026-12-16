package com.shomer.core.camera

import java.io.File
import java.util.Properties

/**
 * Recorder settings, read from state/recorder.conf (key=value). Missing keys use these defaults.
 * - fps 15: plenty for a dashcam; the camera itself sends ~25, we encode only what we need.
 * - bitrate 5 Mbps for the 2560x1920 grid ≈ 2.2 GB per hour of driving.
 * - releaseOnReverse: until a real reverse test on this car proves both can run together,
 *   we hand the cameras back to the car the moment it shifts into R.
 */
data class RecorderConfig(
    val enabled: Boolean = true,
    val fps: Int = 15,
    val bitrateMbps: Int = 5,
    val segmentSeconds: Int = 120,
    val releaseOnReverse: Boolean = true,
    val burnIn: Boolean = true,
) {
    companion object {
        fun load(file: File): RecorderConfig {
            val d = RecorderConfig()
            if (!file.exists()) return d
            val p = Properties().apply { try { file.inputStream().use { load(it) } } catch (_: Throwable) {} }
            fun int(k: String, def: Int, lo: Int, hi: Int) = p.getProperty(k)?.trim()?.toIntOrNull()?.coerceIn(lo, hi) ?: def
            fun bool(k: String, def: Boolean) = p.getProperty(k)?.trim()?.toBooleanStrictOrNull() ?: def
            return RecorderConfig(
                enabled = bool("enabled", d.enabled),
                fps = int("fps", d.fps, 5, 25),
                bitrateMbps = int("bitrate_mbps", d.bitrateMbps, 2, 16),
                segmentSeconds = int("segment_seconds", d.segmentSeconds, 30, 600),
                releaseOnReverse = bool("release_on_reverse", d.releaseOnReverse),
                burnIn = bool("burn_in", d.burnIn),
            )
        }
    }
}
