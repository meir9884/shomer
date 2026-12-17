package com.shomer.core.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.util.zip.ZipFile
import kotlin.math.abs

/**
 * BYD's own guide-line drawing, one picture per steering angle (about every 5°), copied pixel for pixel from
 * BYD's reverse view on this car (tools/cal/lut.py) and warped onto our full camera picture.
 * Pictures live in the APK as assets/guides/<cam>_<±angle>.png (1280x960, transparent around the lines).
 */
class GuideAtlas(private val apkPath: String, cam: String) {
    private val prefix = "assets/guides/${cam}_"
    private val angles: IntArray = try {
        ZipFile(apkPath).use { z ->
            z.entries().asSequence().map { it.name }
                .filter { it.startsWith(prefix) && it.endsWith(".png") }
                .mapNotNull { it.removePrefix(prefix).removeSuffix(".png").toIntOrNull() }
                .sorted().toList().toIntArray()
        }
    } catch (_: Throwable) { IntArray(0) }

    val available get() = angles.isNotEmpty()

    /** The recorded angle nearest to the wheel's angle (null when there are no pictures). */
    fun nearest(steerDeg: Double): Int? = angles.minByOrNull { abs(it - steerDeg) }

    fun load(angle: Int): Bitmap? = try {
        ZipFile(apkPath).use { z ->
            val name = prefix + (if (angle < 0) "-" else "+") + abs(angle).toString().padStart(4, '0') + ".png"
            val e = z.getEntry(name) ?: return null
            z.getInputStream(e).use { BitmapFactory.decodeStream(it) }
        }
    } catch (_: Throwable) { null }
}
