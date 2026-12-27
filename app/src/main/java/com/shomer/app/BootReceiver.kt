package com.shomer.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

/**
 * Starts the core after the head unit boots, after a BYD ACC/ignition wake, and after an update.
 * The core itself waits until the head unit has been up for a minute, so the car's own services
 * get the CPU first at boot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val action = intent.action
        if (!BootActions.startsCore(action)) return
        val afterUpdate = BootActions.afterUpdate(action)
        val app = ctx.applicationContext
        if (!BootActions.frequent(action)) AppLog.add(app, "got ${action?.substringAfterLast('.')}")
        KeeperService.ensure(app)
        Thread({
            try {
                if (afterUpdate) CoreControl(app).restartAfterUpdate()
                else Revive.run(app, action?.substringAfterLast('.') ?: "", rewatch = !BootActions.frequent(action))
            } catch (t: Throwable) {
                // Before the first unlock the app's settings are not readable yet; the next broadcast tries again.
                AppLog.add(app, "boot start failed: ${t.javaClass.simpleName} ${t.message}")
            }
            RecoverReceiver.schedule(app)
        }, "boot-start").start()
    }

    companion object {
        /** SCREEN_ON cannot be declared in the manifest from Android 8. */
        fun registerScreenOn(ctx: Context) {
            try {
                ctx.applicationContext.registerReceiver(BootReceiver(), IntentFilter(BootActions.SCREEN_ON))
            } catch (_: Throwable) {}
        }
    }
}
