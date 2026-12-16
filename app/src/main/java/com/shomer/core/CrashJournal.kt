package com.shomer.core

import java.io.File

/**
 * Remembers how recent runs of the core ended, to decide on safe mode.
 *
 * Each run appends "start <time>" and, on a clean exit, "clean <time>". A start without a clean
 * end means the previous run died (crash, kill, head-unit reboot). If [limit] of the last runs within
 * [windowMs] died, the next run starts in safe mode: only the modules needed to look and fix.
 */
class CrashJournal(
    private val file: File,
    private val limit: Int = 3,
    private val windowMs: Long = 600_000,
) {
    /** Call once at startup. Returns true when this run should be in safe mode. */
    fun beginRun(now: Long): Boolean {
        val runs = read()
        val unclean = runs.count { !it.second && now - it.first <= windowMs }
        val kept = (runs + (now to false)).takeLast(20)
        write(kept)
        return unclean >= limit
    }

    /** Call on an orderly shutdown. */
    fun endRunCleanly() {
        val runs = read().toMutableList()
        if (runs.isNotEmpty()) runs[runs.size - 1] = runs.last().first to true
        write(runs)
    }

    /** Clears history, e.g. when the user leaves safe mode on purpose. */
    fun reset() = write(emptyList())

    /** (startTime, endedCleanly) pairs, oldest first. */
    private fun read(): List<Pair<Long, Boolean>> = try {
        if (!file.exists()) emptyList()
        else file.readLines().mapNotNull { line ->
            val p = line.trim().split(' ')
            val t = p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            t to (p.getOrNull(1) == "clean")
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun write(runs: List<Pair<Long, Boolean>>) {
        try {
            file.parentFile?.mkdirs()
            file.writeText(runs.joinToString("") { "${it.first} ${if (it.second) "clean" else "open"}\n" })
        } catch (_: Exception) {}
    }
}
