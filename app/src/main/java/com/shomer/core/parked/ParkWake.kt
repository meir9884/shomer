package com.shomer.core.parked

import android.content.Context
import android.os.PowerManager
import com.shomer.core.Log
import com.shomer.core.vehicle.CarContext

/** Holds the CPU while Shomer is running so ACC-OFF does not freeze the core within a second. */
internal class ParkWake {
    private var lock: PowerManager.WakeLock? = null

    @Synchronized fun acquire() {
        if (lock?.isHeld == true) return
        try {
            val ctx = CarContext.shell() ?: CarContext.get() ?: return
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG)
            wl.setReferenceCounted(false)
            wl.acquire()
            lock = wl
            Log.i(TAG, "partial wake lock held")
        } catch (t: Throwable) {
            Log.w(TAG, "wake lock: ${t.message}")
        }
    }

    @Synchronized fun release() {
        try {
            lock?.takeIf { it.isHeld }?.release()
        } catch (_: Throwable) {}
        lock = null
    }

    companion object { const val TAG = "Shomer:ParkedWakeLock" }
}
