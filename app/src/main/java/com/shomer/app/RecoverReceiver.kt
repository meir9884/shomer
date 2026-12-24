package com.shomer.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock

/**
 * Low-frequency parked recovery: if the core died and the user did not press stop, start it again.
 * Crash-loop backoff and the stop flag live in the core itself. Not a shell watchdog: one inexact
 * alarm every few minutes.
 */
class RecoverReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        Thread({
            try {
                val c = CoreControl(app)
                if (!c.isRunning()) c.start(userAsked = false) else AppLog.handOver(app, c)
            } catch (t: Throwable) {
                AppLog.add(app, "recover failed: ${t.javaClass.simpleName} ${t.message}")
            } finally {
                schedule(app)
            }
        }, "core-recover").start()
    }

    companion object {
        private const val EVERY_MS = 180_000L

        fun schedule(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(
                ctx, 71, Intent(ctx, RecoverReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + EVERY_MS, pi)
        }
    }
}
