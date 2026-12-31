package com.shomer.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PowerManager
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The one way back when the core is down: boot, wake, the parked alarm and the persisted job all end here.
 *
 * BYD restarts the head unit every night (reason "bydcloud") and puts it back to sleep within about 20 s, so a
 * single attempt is not enough: this holds the CPU for a bounded time and retries while ADB is still coming up.
 */
object Revive {
    private const val HOLD_MS = 150_000L
    private const val TRIES = 30
    private const val QUICK_TRIES = 20
    private val busy = AtomicBoolean(false)

    /** Another try helps only while ADB did not answer; anything else is a decision (stopped, started). */
    fun again(result: String, attempt: Int) = result.startsWith("adb") && attempt < TRIES

    /** Every second at first: after a restart while parked the app may have only seconds before BYD kills it. */
    fun gapMs(attempt: Int) = if (attempt <= QUICK_TRIES) 1_000L else 5_000L

    /** Blocks; call from a worker thread. [rewatch] also puts the shell loop back when the core is already up. */
    fun run(ctx: Context, why: String, rewatch: Boolean = false) {
        val app = ctx.applicationContext
        if (!busy.compareAndSet(false, true)) return
        try {
            val c = CoreControl(app)
            if (c.isRunning()) {
                if (rewatch) c.start(userAsked = false) else AppLog.handOver(app, c)
                return
            }
            val lock = try {
                (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Shomer:Revive")
                    .apply { setReferenceCounted(false); acquire(HOLD_MS) }
            } catch (t: Throwable) { AppLog.add(app, "revive wake lock: ${t.message}"); null }
            try {
                AppLog.add(app, "core down, reviving ($why)")
                var n = 1
                while (again(c.start(userAsked = false), n)) {
                    Thread.sleep(gapMs(n))
                    n++
                }
                // The core takes its own wake lock as soon as it runs; hold ours until it answers.
                for (i in 0 until 20) { if (c.isRunning()) break; Thread.sleep(3_000) }
                AppLog.handOver(app, c)
            } finally {
                try { lock?.takeIf { it.isHeld }?.release() } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            AppLog.add(app, "revive failed ($why): ${t.javaClass.simpleName} ${t.message}")
        } finally {
            busy.set(false)
        }
    }
}

/**
 * Alarms are wiped by a restart, and BYD delivers BOOT_COMPLETED to other apps only when the car is switched on.
 * A persisted job is reloaded by the system itself, so it runs in one of the head unit's short night wakes.
 */
class ReviveJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean {
        Thread({
            Revive.run(applicationContext, "job")
            RecoverReceiver.schedule(applicationContext)
            jobFinished(p, false)
        }, "job-revive").start()
        return true
    }

    override fun onStopJob(p: JobParameters) = false

    companion object {
        private const val ID = 72
        private const val EVERY_MS = 15 * 60_000L // the shortest period Android allows

        fun ensure(ctx: Context) {
            try {
                val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                if (js.getPendingJob(ID) != null) return
                js.schedule(
                    JobInfo.Builder(ID, ComponentName(ctx, ReviveJob::class.java))
                        .setPeriodic(EVERY_MS).setPersisted(true).build(),
                )
            } catch (t: Throwable) { AppLog.add(ctx, "revive job: ${t.message}") }
        }
    }
}
