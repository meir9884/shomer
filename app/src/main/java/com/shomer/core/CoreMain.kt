package com.shomer.core

import android.net.LocalServerSocket
import android.os.Looper
import com.shomer.core.health.HealthModule
import com.shomer.core.vehicle.VehicleModule
import com.shomer.core.web.WebModule
import java.io.File
import kotlin.system.exitProcess

/**
 * Entry point of the core process, started by the app over ADB:
 *   CLASSPATH=<apk> app_process /system/bin --nice-name=shomer.core com.shomer.core.CoreMain <root>
 *
 * Runs as the shell user so it can reach BYD's services. It is the only Shomer process with that
 * power. If it dies, the app may start it again (open, boot, update, or parked recovery) unless
 * the user pressed stop. Repeated deaths put it in safe mode; a crash loop is not retried forever.
 */
object CoreMain {
    private const val TAG = "Core"
    private const val INSTANCE_LOCK = "shomer.core.lock"
    private const val BOOT_GRACE_MS = 60_000L
    private const val BOOT_GRACE_DARK_MS = 30_000L
    private const val UNLOCK_WAIT_S = 60

    fun graceLeft(upMs: Long, screenOn: Boolean): Long =
        ((if (screenOn) BOOT_GRACE_MS else BOOT_GRACE_DARK_MS) - upMs).coerceAtLeast(0)

    @JvmStatic
    fun main(args: Array<String>) {
        val paths = Paths(File(args.getOrNull(0) ?: Paths.DEFAULT_ROOT))
        paths.ensure()
        Log.init(paths.logs)

        if (paths.stopFlag.exists() || paths.updateFlag.exists()) {
            Log.i(TAG, "not starting: " + if (paths.stopFlag.exists()) "stopped by user" else "update in progress")
            exitProcess(0)
        }

        // One core at a time. The abstract socket disappears with the process, so a crash never leaves a stale lock.
        val lock = try {
            LocalServerSocket(INSTANCE_LOCK)
        } catch (_: Exception) {
            Log.i(TAG, "already running, exiting")
            exitProcess(0)
        }

        val journal = CrashJournal(paths.crashJournal)
        val now = System.currentTimeMillis()
        val crashes = uncleanTimes(paths.crashJournal, now)
        val recover = CrashRecovery()
        if (recover.looping(now, crashes)) {
            Log.w(TAG, "crash loop: starting in the journal's safe-mode path, no extra restart spin")
        } else {
            val wait = recover.decide(now, crashes, stopped = false, parked = true)
            if (wait != null && wait > 0) {
                Log.i(TAG, "crash recovery backoff ${wait}ms")
                Thread.sleep(wait.coerceAtMost(60_000))
            }
        }
        val safeMode = journal.beginRun(now)
        val apk = System.getenv("CLASSPATH")?.split(':')?.lastOrNull { it.endsWith(".apk") } ?: ""
        Log.i(TAG, "start pid=${android.os.Process.myPid()} uid=${android.os.Process.myUid()} safe=$safeMode apk=$apk")

        Looper.prepareMainLooper()
        ShellIdentity.apply()
        // Before anything that waits: after BYD's nightly restart the head unit is asleep again within ~20 s.
        val bootWake = com.shomer.core.parked.ParkWake()
        bootWake.acquire()
        // BYD's list of apps to spare lives in memory only, so a restart empties it: first thing, before the wait.
        Thread({
            try { com.shomer.core.parked.BydWhitelist.apply() } catch (t: Throwable) { Log.w(TAG, "byd whitelist: ${t.message}") }
        }, "byd-whitelist").apply { isDaemon = true; start() }

        // Right after boot the car's own services need the CPU: wait until the head unit has been up a minute.
        // With the screen off nobody is using the car, so half of that is enough and Shomer beats the sleep timer.
        while (graceLeft(android.os.SystemClock.uptimeMillis(), bootWake.screenOn()) > 0) {
            bootWake.poke()
            Thread.sleep(1_000)
        }
        // Shared storage opens only at the first unlock, a few seconds later; the core outlives the app, so it waits here.
        for (i in 0 until UNLOCK_WAIT_S) {
            // The property is empty until the unlock. Long after boot there is nothing to wait for.
            if (android.os.SystemClock.elapsedRealtime() > 180_000 ||
                (prop("sys.user.0.ce_available") == "true" && prop("sys.boot_completed") == "1")) break
            bootWake.poke()
            Thread.sleep(1_000)
        }
        val core = Core(paths, apk, safeMode, now)
        core.host.add(HealthModule())
        core.host.add(WebModule())
        core.host.add(VehicleModule())
        core.host.add(com.shomer.core.vehicle.LocationModule())
        core.host.add(com.shomer.core.camera.RecorderModule())
        core.host.add(com.shomer.core.telegram.TelegramModule())
        core.host.add(com.shomer.core.trips.TripsModule())
        core.host.add(com.shomer.core.auto.AutomationModule())
        core.host.add(com.shomer.core.access.AccessModule())
        core.host.add(com.shomer.core.remote.TunnelModule())
        core.host.add(com.shomer.core.remote.RelayModule())
        core.host.add(com.shomer.core.parked.ParkedModule())
        core.host.add(com.shomer.core.ota.OtaManager())
        core.host.add(com.shomer.core.cloud.CloudLogModule())

        core.shutdown = { reason ->
            Log.i(TAG, "shutdown: $reason")
            if (reason.startsWith("stopped")) core.boot.onUserStop()
            core.host.stopAll()
            journal.endRunCleanly()
            try {
                lock.close()
            } catch (_: Exception) {}
            exitProcess(0)
        }
        Runtime.getRuntime().addShutdownHook(Thread { journal.endRunCleanly() })
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            // A module's worker thread died: hand it to the host (restart with backoff), keep the rest running.
            // Module threads are named "mod-<id>" for exactly this.
            Log.e(TAG, "uncaught on ${t.name}", e)
            if (t.name.startsWith("mod-")) core.host.fail(t.name.removePrefix("mod-"), "קריסה: ${e.javaClass.simpleName}", e)
        }

        val upS = android.os.SystemClock.elapsedRealtime() / 1000
        if (upS < 900) Log.i(TAG, "up ${upS}s after a restart: reason=${prop("sys.boot.reason")} byd=${prop("persist.sys.cloud_reboot_reson")} " +
            "at=${prop("persist.sys.cloud_reboot_time")} quickboot=${prop("sys.quickboot.enable")}")
        val lateMin = try {
            core.boot.onStart(ShellSettings.get("global", "boot_count").orEmpty(), android.os.SystemClock.elapsedRealtime())
        } catch (t: Throwable) { Log.w(TAG, "boot watch: ${t.message}"); 0 }

        core.host.startAll(safeMode)
        try { core.autostart.start() } catch (t: Throwable) { Log.w(TAG, "autostart switch: ${t.message}") }
        bootWake.release() // from here ParkedModule decides, including the battery limits
        if (lateMin > 0) {
            Log.w(TAG, "head unit restarted and Shomer came up only $lateMin min later")
            Thread({
                Thread.sleep(90_000) // Telegram needs a moment to connect
                try { core.notifier?.send("⚠️ מחשב הרכב הופעל מחדש, ו-Shomer עלה רק אחרי $lateMin דק׳." + if (core.boot.read().confirmed == WebModule.VERSION) "" else " המתג של BYD עוד לא כובה. ברכב: הגדרות ← מערכת ואבחון ← הפעלה אוטומטית.") } catch (_: Throwable) {}
            }, "late-boot").apply { isDaemon = true; start() }
        }
        try { LocationGrant.apply(force = true) } catch (t: Throwable) { Log.w(TAG, "location grant: ${t.message}") }
        Thread({
            try { com.shomer.core.parked.WakeGate.ensure() } catch (t: Throwable) { Log.w(TAG, "wake gate: ${t.message}") }
        }, "wake-gate").apply { isDaemon = true; start() }
        Looper.loop()
    }

    private fun prop(name: String) = ShellSettings.run("getprop", name)?.trim().orEmpty()

    /** Unclean run starts still inside the recovery window. */
    private fun uncleanTimes(file: File, now: Long): List<Long> = try {
        if (!file.exists()) emptyList()
        else file.readLines().mapNotNull { line ->
            val p = line.trim().split(' ')
            val t = p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
            if (p.getOrNull(1) == "clean") null else t
        }.filter { now - it <= 600_000 }
    } catch (_: Exception) { emptyList() }
}
