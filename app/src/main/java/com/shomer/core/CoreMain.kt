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
 * power, and nothing relaunches it behind the user's back: if it dies, it stays dead until the app
 * starts it again (on open, boot or update), and repeated deaths put it in safe mode.
 */
object CoreMain {
    private const val TAG = "Core"
    private const val INSTANCE_LOCK = "shomer.core.lock"
    private const val BOOT_GRACE_MS = 60_000L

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
        val safeMode = journal.beginRun(now)
        val apk = System.getenv("CLASSPATH")?.split(':')?.lastOrNull { it.endsWith(".apk") } ?: ""
        Log.i(TAG, "start pid=${android.os.Process.myPid()} uid=${android.os.Process.myUid()} safe=$safeMode apk=$apk")

        // Right after boot the car's own services need the CPU: wait until the head unit has been up a minute.
        val up = android.os.SystemClock.uptimeMillis()
        if (up < BOOT_GRACE_MS) {
            Log.i(TAG, "boot grace: waiting ${(BOOT_GRACE_MS - up) / 1000}s")
            Thread.sleep(BOOT_GRACE_MS - up)
        }

        Looper.prepareMainLooper()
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

        core.shutdown = { reason ->
            Log.i(TAG, "shutdown: $reason")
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

        core.host.startAll(safeMode)
        Looper.loop()
    }
}
