package com.shomer.core

import com.shomer.core.parked.ParkWake
import com.shomer.core.web.WebModule
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * BYD blocks autostart of every app again after each install. Meir asked (27.12) that Shomer clears its own
 * switch by itself, so this does what he did by hand: opens BYD's list, turns off the one switch next to
 * "Shomer", checks that it moved, and goes back.
 *
 * Only in P with the car on and the screen lit, only on BYD's own screen, only Shomer's row, at most
 * [TRIES] times per core start. If it fails, the notice on the car screen stays and it is done by hand.
 */
class AutostartSwitch(private val core: Core) {
    data class Row(val blocked: Boolean, val x: Int, val y: Int)

    private val dump = File(core.paths.state, "ui.xml")

    private val left = AtomicInteger(TRIES)
    private val busy = AtomicBoolean(false)
    @Volatile private var stopWatching: (() -> Unit)? = null

    /** No loop: each car event (gear, speed, power) may start one attempt, until it worked or the tries are used up. */
    fun start() {
        if (done()) return
        stopWatching = core.vehicle.observe { consider() }
        consider()
    }

    private fun consider() {
        if (left.get() <= 0 || !parked() || !busy.compareAndSet(false, true)) return
        Thread({
            try {
                Thread.sleep(SETTLE_MS) // cameras and the web page first; also not in the middle of a manoeuvre
                if (!done() && parked()) {
                    left.decrementAndGet()
                    val ok = attempt()
                    Log.i(TAG, if (ok) "BYD autostart switch is off for Shomer" else "BYD autostart switch: not done")
                    if (ok) core.boot.onConfirmed(WebModule.VERSION)
                }
            } catch (t: Throwable) { Log.w(TAG, "autostart switch: ${t.message}") } finally {
                dump.delete()
                busy.set(false)
                if (done() || left.get() <= 0) { stopWatching?.invoke(); stopWatching = null }
            }
        }, "autostart-switch").apply { isDaemon = true }.start()
    }

    private fun done() = core.boot.read().confirmed == WebModule.VERSION

    private fun parked(): Boolean {
        val v = core.vehicle.value
        return v.power.on && v.gear.label == "P" && v.speedKmh == 0 && ParkWake().screenOn()
    }

    private fun attempt(): Boolean {
        run("am", "start", "-n", "$PKG/.frame.AppStartManagement")
        Thread.sleep(2_000)
        try {
            var row = look()
            for (i in 0 until SCROLLS) {
                if (row != null || !parked() || !inFront()) break
                run("input", "swipe", "960", "800", "960", "450", "400")
                Thread.sleep(800)
                row = look()
            }
            val r = row ?: return false
            if (!r.blocked) return true
            if (!parked() || !inFront()) return false
            run("input", "tap", "${r.x}", "${r.y}")
            Thread.sleep(1_000)
            return look()?.blocked == false
        } finally {
            if (inFront()) run("input", "keyevent", "BACK")
        }
    }

    private fun inFront() = run("dumpsys", "window").lineSequence().any { "mCurrentFocus" in it && PKG in it }

    private fun look(): Row? {
        dump.delete()
        run("uiautomator", "dump", dump.path)
        return if (dump.exists()) find(dump.readText()) else null
    }

    private fun run(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val killer = Thread({
            try { if (!p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly() } catch (_: InterruptedException) {}
        }, "autostart-timeout").apply { isDaemon = true; start() }
        return p.inputStream.bufferedReader().use { it.readText() }.also { killer.interrupt() }
    }

    companion object {
        private const val TAG = "Autostart"
        const val PKG = "com.byd.appstartmanagement"
        private const val TRIES = 2
        private const val SCROLLS = 6
        private const val SETTLE_MS = 20_000L
        private val NODE = Regex("<node [^>]*>")
        private val BOUNDS = Regex("\\[(\\d+),(\\d+)]\\[(\\d+),(\\d+)]")

        private fun attr(node: String, name: String) = Regex(" $name=\"([^\"]*)\"").find(node)?.groupValues?.get(1).orEmpty()

        /** The switch in the row whose label is exactly "Shomer", on BYD's screen only; null = not on screen. */
        fun find(xml: String): Row? {
            val nodes = NODE.findAll(xml).map { it.value }.filter { attr(it, "package") == PKG }.toList()
            val at = nodes.indexOfFirst { attr(it, "resource-id") == "$PKG:id/text" && attr(it, "text") == "Shomer" }
            val sw = nodes.getOrNull(at + 1)?.takeIf { at >= 0 && attr(it, "resource-id") == "$PKG:id/select_button" } ?: return null
            val b = BOUNDS.find(attr(sw, "bounds"))?.groupValues?.drop(1)?.map { it.toInt() } ?: return null
            if (b[2] <= b[0] || b[3] <= b[1]) return null
            return Row(attr(sw, "checked") == "true", (b[0] + b[2]) / 2, (b[1] + b[3]) / 2)
        }
    }
}
