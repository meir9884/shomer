package com.shomer.core.vehicle

/**
 * GPS readings forwarded by the car app. The core runs as shell (UID 2000); on this BYD that
 * identity is refused by appops, so the app is the source of truth for a live fix.
 */
object LocationIngest {
    /** Fresh in-memory /api/location fixes already won; skip the last_fix file read. */
    fun skipDiskRead(freshMemoryFix: Boolean) = freshMemoryFix

    fun parse(
        lat: Double,
        lon: Double,
        speedKmh: Int,
        accuracyM: Int,
        at: Long,
        now: Long = System.currentTimeMillis(),
    ): Fix? {
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        if (lat == 0.0 && lon == 0.0) return null
        if (accuracyM < 0 || accuracyM > 500) return null
        if (at <= 0L || at > now + 60_000L) return null
        return Fix(lat, lon, speedKmh.coerceAtLeast(0), accuracyM, at)
    }

    fun persist(stateDir: java.io.File, f: Fix) {
        try {
            java.io.File(stateDir, "last_fix").writeText("${f.lat} ${f.lon} ${f.accuracyM} ${f.at} ${f.speedKmh}")
        } catch (_: Throwable) {}
    }

    fun restore(stateDir: java.io.File): Fix? = try {
        val p = java.io.File(stateDir, "last_fix").readText().trim().split(' ')
        if (p.size >= 4) Fix(p[0].toDouble(), p[1].toDouble(), p.getOrNull(4)?.toIntOrNull() ?: 0, p[2].toInt(), p[3].toLong())
        else null
    } catch (_: Throwable) { null }
}
