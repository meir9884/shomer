package com.shomer.core.health

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import java.io.File

/**
 * Measures the head unit and Shomer itself, and publishes a [Level] the heavy modules obey.
 * Samples every 15 s while the car is on (5 s at a critical load, to notice at once that it passed) and every 2 minutes while it is off: a few file reads,
 * no shell commands. Its own numbers are also what we compare against the plan's budget.
 */
class HealthModule : Module {
    override val id = "health"
    override val essential = true

    private var core: Core? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var unobserve: (() -> Unit)? = null

    private var lastSys: Pair<Long, Long>? = null
    private var lastOwn: Long? = null
    private var lastAt = 0L
    private val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    private val hz = 100L // USER_HZ on Android

    override fun start(core: Core) {
        this.core = core
        val t = HandlerThread("mod-health").apply { start() }
        thread = t
        handler = Handler(t.looper).also { it.post(tick) }
        // Sample sooner when the car switches on, so the first minutes of driving are covered.
        var wasOn = false
        unobserve = core.vehicle.observe { v ->
            // Only on the off → on edge: speed and gear change often and must not trigger samples.
            if (v.power.on && !wasOn) handler?.let { it.removeCallbacks(tick); it.post(tick) }
            wasOn = v.power.on
        }
    }

    override fun stop() {
        unobserve?.invoke()
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        thread = null; handler = null
    }

    override fun detail(): String = core?.health?.value?.let {
        "מערכת ${it.systemCpu}% · Shomer ${it.ownCpu}% · ${it.maxTempC}°C · ${it.ownRssMb}MB"
    } ?: ""

    private val tick = object : Runnable {
        override fun run() {
            try {
                sample()
            } catch (t: Throwable) {
                Log.w("Health", "sample failed", t)
            }
            val on = core?.vehicle?.value?.power?.on == true
            val busy = core?.health?.value?.level == Level.CRITICAL
            handler?.postDelayed(this, if (busy) 5_000 else if (on) 15_000 else 120_000)
        }
    }

    private fun sample() {
        val now = SystemClock.elapsedRealtime()
        val sys = ProcStats.systemTicks(File("/proc/stat").useLines { it.first() })
        val own = ProcStats.processTicks(File("/proc/self/stat").readText())
        val prevSys = lastSys
        val prevOwn = lastOwn
        val elapsedTicks = (now - lastAt) * hz / 1000
        lastSys = sys; lastOwn = own; lastAt = now
        if (sys == null || prevSys == null || own == null || prevOwn == null || elapsedTicks <= 0) return

        val sysCpu = ProcStats.percent(sys.first - prevSys.first, sys.second - prevSys.second)
        val ownCpu = ProcStats.percent(own - prevOwn, elapsedTicks)
        val temp = maxTemp()
        val rss = rssMb()
        val h = Health(Health.level(sysCpu, temp), sysCpu, ownCpu, temp, rss)
        val prev = core?.health?.value
        core?.health?.publish(h)
        if (prev?.level != h.level) Log.i("Health", "level ${h.level}: $h")
        if (ownCpu > 15 * cores) Log.w("Health", "Shomer is above its budget: $ownCpu%")
    }

    private val NOT_TEMPERATURE = Regex("lmh|dcvs|bcl|ibat|vbat|soc|limit|cdev")

    /** Highest reading among thermal zones, in °C. Zones report millidegrees (most) or degrees. */
    private fun maxTemp(): Int {
        val zones = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") } ?: return -1
        var max = -1
        for (z in zones) {
            // Skip zones that are limits or battery values, not temperatures (e.g. lmh-dcvs reports a throttle cap).
            val type = try { File(z, "type").readText().trim().lowercase() } catch (_: Exception) { "" }
            if (NOT_TEMPERATURE.containsMatchIn(type)) continue
            val raw = try { File(z, "temp").readText().trim().toInt() } catch (_: Exception) { continue }
            val c = if (raw > 1000) raw / 1000 else raw
            if (c in 1..150 && c > max) max = c
        }
        return max
    }

    private fun rssMb(): Int = try {
        File("/proc/self/status").useLines { lines ->
            lines.firstOrNull { it.startsWith("VmRSS:") }?.filter { it.isDigit() }?.toInt()?.div(1024) ?: -1
        }
    } catch (_: Exception) {
        -1
    }
}
