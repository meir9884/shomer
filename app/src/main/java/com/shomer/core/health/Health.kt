package com.shomer.core.health

/**
 * How the head unit is doing, and what Shomer should do about it.
 * NORMAL: everything on. STRAINED: heavy modules lower their load (fewer fps, no AI).
 * CRITICAL: as little as possible, and heavy modules pause if it does not pass. The car always comes first.
 */
enum class Level { NORMAL, STRAINED, CRITICAL, UNKNOWN }

data class Health(
    val level: Level,
    /** Whole head unit, % of all cores. */
    val systemCpu: Int,
    /** Shomer core process, % of one core. */
    val ownCpu: Int,
    val maxTempC: Int,
    val ownRssMb: Int,
) {
    companion object {
        val UNKNOWN = Health(Level.UNKNOWN, -1, -1, -1, -1)

        fun level(systemCpu: Int, tempC: Int): Level = when {
            systemCpu >= 95 || tempC >= 90 -> Level.CRITICAL
            systemCpu >= 85 || tempC >= 80 -> Level.STRAINED
            else -> Level.NORMAL
        }
    }
}

/** Parsing of /proc counters. Pure functions, unit-tested. */
object ProcStats {
    /** From the first line of /proc/stat: (busy, total) jiffies. */
    fun systemTicks(statFirstLine: String): Pair<Long, Long>? {
        val f = statFirstLine.trim().split(Regex("\\s+"))
        if (f.firstOrNull() != "cpu" || f.size < 8) return null
        val v = f.drop(1).mapNotNull { it.toLongOrNull() }
        if (v.size < 7) return null
        val idle = v[3] + v[4] // idle + iowait
        val total = v.take(8).sum()
        return (total - idle) to total
    }

    /** From /proc/self/stat: utime + stime in jiffies. The command name may contain spaces, so split after ')'. */
    fun processTicks(selfStat: String): Long? {
        val rest = selfStat.substringAfterLast(')').trim().split(' ')
        // After ')': field 3 is index 0, so utime (14) and stime (15) are indexes 11 and 12.
        val u = rest.getOrNull(11)?.toLongOrNull() ?: return null
        val s = rest.getOrNull(12)?.toLongOrNull() ?: return null
        return u + s
    }

    fun percent(delta: Long, over: Long): Int = if (over <= 0) 0 else ((delta * 100) / over).toInt().coerceIn(0, 100 * 64)
}
