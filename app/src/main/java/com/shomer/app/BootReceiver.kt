package com.shomer.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Starts the core after the head unit boots, and after an update finished installing.
 * The core itself waits until the head unit has been up for a minute, so the car's own services
 * get the CPU first at boot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val afterUpdate = intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        val app = ctx.applicationContext
        Thread({
            val c = CoreControl(app)
            if (afterUpdate) c.restartAfterUpdate() else c.start(userAsked = false)
            RecoverReceiver.schedule(app)
        }, "boot-start").start()
    }
}
