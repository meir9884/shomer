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

    /**
     * Resets the head unit's sleep timer without lighting the screen: PowerManager.userActivity(time, noChangeLights=true).
     * A wake lock alone is not enough on BYD: at ACC-OFF their power manager suspends the unit when the
     * activity timer runs out. OverDrive does the same every 10 s while parked.
     */
    fun poke(): Boolean = try {
        val ctx = CarContext.shell() ?: CarContext.get()
        val pm = ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm == null) false else {
            val now = android.os.SystemClock.uptimeMillis()
            try {
                PowerManager::class.java.getMethod("userActivity", Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                    .invoke(pm, now, true)
            } catch (_: NoSuchMethodException) {
                PowerManager::class.java.getMethod("userActivity", Long::class.javaPrimitiveType).invoke(pm, now)
            }
            true
        }
    } catch (t: Throwable) {
        if (!pokeFailLogged) { pokeFailLogged = true; Log.w(TAG, "userActivity: ${t.cause?.message ?: t.message}") }
        false
    }
    @Volatile private var pokeFailLogged = false

    @Synchronized fun release() {
        try {
            lock?.takeIf { it.isHeld }?.release()
        } catch (_: Throwable) {}
        lock = null
    }

    companion object { const val TAG = "Shomer:ParkedWakeLock" }
}
