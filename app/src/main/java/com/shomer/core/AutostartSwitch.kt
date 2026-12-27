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
 * By itself only in P with the car on and the screen lit; when the user pressed the button, whenever the car
 * stands. Only on BYD's own screen, only Shomer's row, at most [TRIES] tries per drive. The switch counts as off
 * only once it was read as off there; until then the notice on the car screen stays.
 */
class AutostartSwitch(private val core: Core) {
    data class Row(val blocked: Boolean, val x: Int, val y: Int)

    private val dump = File(core.paths.state, "ui.xml")

    private val left = AtomicInteger(TRIES)
    private val busy = AtomicBoolean(false)
    @Volatile private var stopWatching: (() -> Unit)? = null

    /**
     * No loop: a car event (gear, speed, power) may start one attempt. Watches until it really worked: an update
     * can be installed while driving, and then the first chance is the next time the car stands in P.
     */
    fun start() {
        if (done()) return
        stopWatching = core.vehicle.observe { consider() }
        consider()
    }

    private fun consider() {
        if (!core.vehicle.value.power.on) { left.set(TRIES); return } // new drive, new tries
        if (left.get() <= 0 || !parked()) return
        work {
            Thread.sleep(SETTLE_MS) // not in the middle of a manoeuvre
            if (!done() && parked()) {
                left.decrementAndGet()
                attempt(::parked)
            }
        }
    }

    /** The user pressed the button and BYD's list is open: do it for them if the car stands, else read what they do. */
    fun asked() = work {
        Thread.sleep(1_000)
        if (!attempt(::standing)) {
            for (i in 0 until 24) {
                Thread.sleep(5_000)
                if (!inFront()) break
                val r = look() ?: continue
                if (r.blocked) core.boot.onConfirmed("") else { confirm(); break }
            }
        }
    }

    private fun work(job: () -> Unit) {
        if (!busy.compareAndSet(false, true)) return
        Thread({
            try { job() } catch (t: Throwable) { Log.w(TAG, "autostart switch: ${t.message}") } finally {
                dump.delete()
                busy.set(false)
                if (done()) { stopWatching?.invoke(); stopWatching = null }
            }
        }, "autostart-switch").apply { isDaemon = true }.start()
    }

    /** Only ever called after the switch was read as off on BYD's own screen. */
    private fun confirm() {
        core.boot.onConfirmed(WebModule.VERSION)
        Log.i(TAG, "BYD autostart switch is off for Shomer")
    }

    private fun done() = core.boot.read().confirmed == WebModule.VERSION

    private fun standing(): Boolean {
        val v = core.vehicle.value
        return v.power.on && v.speedKmh == 0 && ParkWake().screenOn()
    }

    private fun parked() = standing() && core.vehicle.value.gear.label == "P"

    private fun attempt(allowed: () -> Boolean): Boolean {
        if (!allowed()) return false
        if (!inFront()) { run("am", "start", "-n", "$PKG/.frame.AppStartManagement"); Thread.sleep(2_000) }
        var row = look()
        for (i in 0 until SCROLLS) {
            if (row != null || !allowed() || !inFront()) break
            run("input", "swipe", "960", "800", "960", "450", "400")
            Thread.sleep(800)
            row = look()
        }
        if (row?.blocked == true && allowed() && inFront()) {
            run("input", "tap", "${row.x}", "${row.y}")
            Thread.sleep(1_000)
            row = look()
        }
        val ok = row?.blocked == false
        if (ok) confirm() else Log.w(TAG, "BYD autostart switch not done: " + if (row == null) "row not found" else "still blocked")
        if (inFront()) run("input", "keyevent", "BACK")
        return ok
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
        private const val TRIES = 3
        private const val SCROLLS = 6
        private const val SETTLE_MS = 5_000L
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
