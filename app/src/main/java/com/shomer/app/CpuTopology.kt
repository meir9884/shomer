package com.shomer.app

import java.io.File

/**
 * Finds the head unit's efficient cores, where the core process is pinned so the fast cores stay
 * free for BYD's own UI. Pure parsing is separated from file reading so it is unit-tested.
 */
object CpuTopology {
    /** Hex mask of the lowest-capacity tier (e.g. "f" for cores 0-3), or null if all cores look alike. */
    fun efficientMask(capacities: Map<Int, Int>): String? {
        if (capacities.size < 2) return null
        val min = capacities.values.min()
        val max = capacities.values.max()
        if (max - min < max / 10) return null // one tier: nothing to choose
        var mask = 0L
        for ((cpu, cap) in capacities) if (cap <= min + min / 20) mask = mask or (1L shl cpu)
        return java.lang.Long.toHexString(mask)
    }

    /** Reads cpu_capacity, or the max frequency when the kernel has no capacity file. */
    fun read(dir: File = File("/sys/devices/system/cpu")): Map<Int, Int> {
        val cpus = dir.listFiles { f -> f.name.matches(Regex("cpu\\d+")) } ?: return emptyMap()
        val out = HashMap<Int, Int>()
        for (c in cpus) {
            val n = c.name.removePrefix("cpu").toInt()
            val v = readInt(File(c, "cpu_capacity")) ?: readInt(File(c, "cpufreq/cpuinfo_max_freq")) ?: continue
            out[n] = v
        }
        return out
    }

    private fun readInt(f: File) = try { f.readText().trim().toInt() } catch (_: Exception) { null }
}
