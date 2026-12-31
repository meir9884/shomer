package com.shomer.core.camera

import java.io.File
import java.util.Properties

/**
 * Recorder settings, read from state/recorder.conf (key=value). Missing keys use these defaults.
 * - fps 15: plenty for a dashcam; the camera itself sends ~25, we encode only what we need.
 * - bitrate 5 Mbps for the 2560x1920 grid ≈ 2.2 GB per hour of driving.
 * - releaseOnReverse false: measured on the car (2026-12-16), closing our camera while the car opens its
 *   reverse view crashed BYD's camera service (bmmcameraserver SIGSEGV in BMMCamDevice::close) and the
 *   reverse screen stayed black for seconds. The service serves both clients at once, so we keep recording.
 * - audio on: cabin microphone, recorded by the app (see AudioIngest). The user chose on by default.
 * - reverseView on: in R, the full uncropped rear camera is shown over the right pane of the car's own
 *   reverse screen. overlay* is that pane in screen pixels (Seal U DM-i, 1920x1080 head unit).
 */
data class RecorderConfig(
    val enabled: Boolean = true,
    val fps: Int = 15,
    val bitrateMbps: Int = 5,
    val segmentSeconds: Int = 120,
    val releaseOnReverse: Boolean = false,
    val burnIn: Boolean = true,
    val audio: Boolean = true,
    val reverseView: Boolean = true,
    /** With the turn signal on: "side" the camera on that side, "rear" the rear camera, "off" nothing. */
    val signalView: String = "side",
    /** A parking sensor sees something close (at walking speed): the camera facing it. */
    val sensorView: Boolean = true,
    /** Guide lines that follow the steering wheel, over the full rear view. */
    val guides: Boolean = true,
    /** Sentry: while the car is off, keep watching at 1 frame a second; on motion record at full rate and alert. */
    val sentry: Boolean = false,
    /** Sentry stops by itself after this many hours parked (protects the 12V battery). */
    /** Sentry stops when the big battery falls to this % (0 = never). OverDrive's default is 10. */
    val sentryMinSoc: Int = 10,
    /** Seconds kept from before an event (held in memory, never on disk until something happens). */
    val preSeconds: Int = 5,
    /** When Sentry may run; empty = whenever the car is parked. See [SentrySchedule]. */
    val sentrySchedule: String = "",
    /** How long an event records after the last motion. */
    val eventSeconds: Int = 10,
    /** Driving recordings may use at most this much of the card (GB); 0 = keep filling up to the free-space floor. */
    val maxGb: Int = 0,
    /** Driving recordings older than this many days are deleted; 0 = no age limit. Saved clips and events are never touched. */
    val keepDays: Int = 0,
    /** When the card is full, spare saved clips and Sentry events (off by default: the oldest file goes, whatever it is). */
    val protectSaved: Boolean = false,
    /** Size and place of the camera window; the overlay* pane below is its "full" size. */
    val window: ViewWindow = ViewWindow(),
    val overlayX: Int = 820,
    val overlayY: Int = 84,
    val overlayW: Int = 1100,
    val overlayH: Int = 821,
) {
    fun save(file: File) {
        file.parentFile?.mkdirs()
        file.writeText(buildString {
            appendLine("enabled=$enabled")
            appendLine("fps=$fps")
            appendLine("bitrate_mbps=$bitrateMbps")
            appendLine("segment_seconds=$segmentSeconds")
            appendLine("release_on_reverse=$releaseOnReverse")
            appendLine("burn_in=$burnIn")
            appendLine("audio=$audio")
            appendLine("reverse_view=$reverseView")
            appendLine("signal_view=$signalView")
            appendLine("sensor_view=$sensorView")
            appendLine("guides=$guides")
            appendLine("sentry=$sentry")
            appendLine("sentry_min_soc=$sentryMinSoc")
            appendLine("pre_seconds=$preSeconds")
            appendLine("sentry_schedule=$sentrySchedule")
            appendLine("event_seconds=$eventSeconds")
            appendLine("max_gb=$maxGb")
            appendLine("keep_days=$keepDays")
            appendLine("protect_saved=$protectSaved")
            appendLine("view_size=${window.size}")
            appendLine("view_place=${window.place}")
            appendLine("view_x=${window.x}")
            appendLine("view_y=${window.y}")
            appendLine("overlay_x=$overlayX")
            appendLine("overlay_y=$overlayY")
            appendLine("overlay_w=$overlayW")
            appendLine("overlay_h=$overlayH")
        })
    }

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
                // Closing AVMCamera in R crashed bmmcameraserver. The key is kept so old conf files still load.
                releaseOnReverse = false,
                burnIn = bool("burn_in", d.burnIn),
                audio = bool("audio", d.audio),
                reverseView = bool("reverse_view", d.reverseView),
                signalView = p.getProperty("signal_view")?.trim()?.takeIf { it in listOf("side", "rear", "off") } ?: d.signalView,
                sensorView = bool("sensor_view", d.sensorView),
                guides = bool("guides", d.guides),
                sentry = bool("sentry", d.sentry),
                sentryMinSoc = int("sentry_min_soc", d.sentryMinSoc, 0, 30),
                maxGb = int("max_gb", d.maxGb, 0, 2048),
                keepDays = int("keep_days", d.keepDays, 0, 365),
                protectSaved = bool("protect_saved", d.protectSaved),
                preSeconds = int("pre_seconds", d.preSeconds, 0, 15),
                sentrySchedule = SentrySchedule.parse(p.getProperty("sentry_schedule")).format(),
                eventSeconds = int("event_seconds", d.eventSeconds, 5, 120),
                window = ViewWindow(
                    size = p.getProperty("view_size")?.trim()?.takeIf { it in ViewWindow.SIZES } ?: d.window.size,
                    place = p.getProperty("view_place")?.trim()?.takeIf { it in ViewWindow.PLACES } ?: d.window.place,
                    x = int("view_x", 0, 0, 4000), y = int("view_y", 0, 0, 4000),
                ),
                overlayX = int("overlay_x", d.overlayX, 0, 4000),
                overlayY = int("overlay_y", d.overlayY, 0, 4000),
                overlayW = int("overlay_w", d.overlayW, 200, 4000),
                overlayH = int("overlay_h", d.overlayH, 150, 4000),
            )
        }
    }
}
