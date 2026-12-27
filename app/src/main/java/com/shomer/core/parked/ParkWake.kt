package com.shomer.core.parked

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.shomer.core.Log
import com.shomer.core.PermissionBypassContext
import com.shomer.core.vehicle.CarContext

/**
 * Holds the CPU while Shomer is running so ACC-OFF does not freeze the core within a second.
 * On DiLink 3.0, ACC-OFF puts PowerManager into wakefulness=Asleep and `userActivity()` is
 * ignored until `wakeUp()`. The cabin backlight is turned off while parked and always restored
 * on ACC-ON. A high-perf WifiLock keeps the STA radio from sleeping with the screen.
 */
internal class ParkWake {
    private var lock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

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

    fun screenOn(): Boolean = try { powerManager()?.isInteractive ?: true } catch (_: Throwable) { true }

    /**
     * Resets the head unit's sleep timer without lighting the screen: PowerManager.userActivity(time, noChangeLights=true).
     * A wake lock alone is not enough on BYD: at ACC-OFF their power manager suspends the unit when the
     * activity timer runs out. OverDrive does the same every 10 s while parked. Ignored while Asleep —
     * [systemWakeUp] must run first after ACC-OFF.
     */
    fun poke(): Boolean = try {
        val ctx = CarContext.shell() ?: CarContext.get()
        val pm = ctx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm == null) false else {
            val now = SystemClock.uptimeMillis()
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

    /**
     * DiLink 3.0 ignores userActivity while the device is Asleep. wakeUp() with the ACC-OFF
     * sleep reason brings PowerManager back so the 10 s poke can keep it awake.
     */
    fun systemWakeUp(): Boolean {
        return try {
        val pm = powerManager() ?: return false
        val now = SystemClock.uptimeMillis()
        val reason = accOffReasonId()
        val wake = PowerManager::class.java.methods.firstOrNull { m ->
            m.name == "wakeUp" && m.parameterTypes.size == 3 &&
                m.parameterTypes[0] == Long::class.javaPrimitiveType
        } ?: PowerManager::class.java.methods.firstOrNull { m ->
            m.name == "wakeUp" && m.parameterTypes.size == 2
        } ?: PowerManager::class.java.methods.firstOrNull { m ->
            m.name == "wakeUp" && m.parameterTypes.size == 1
        }
        if (wake == null) {
            Log.w(TAG, "wakeUp: method missing")
            false
        } else {
            when (wake.parameterTypes.size) {
                3 -> wake.invoke(pm, now, reason, "ACC_ON")
                2 -> wake.invoke(pm, now, reason)
                else -> wake.invoke(pm, now)
            }
            Log.i(TAG, "system wakeUp reason=$reason")
            true
        }
    } catch (t: Throwable) {
        Log.w(TAG, "wakeUp: ${t.cause?.message ?: t.message}")
        false
        }
    }

    /**
     * [on]=false: skip if the panel is already dark (no flicker). [on]=true: always restore,
     * so ACC-ON never leaves the cabin screen black.
     */
    fun setBacklight(on: Boolean): Boolean = try {
        if (!on) {
            val status = powerScreenStatus()
            if (shouldSkipBacklightOff(status)) {
                true
            } else backlightOff()
        } else backlightOn()
    } catch (t: Throwable) {
        Log.w(TAG, "backlight ${if (on) "on" else "off"}: ${t.cause?.message ?: t.message}")
        false
    }

    @Synchronized fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        try {
            val raw = CarContext.shell() ?: CarContext.get()
            if (raw == null) {
                Log.w(TAG, "wifi lock held=false (no context)")
                return
            }
            // Shell createPackageContext can return applicationContext=null; never call through that.
            val ctx = lockContext(raw)
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: (ctx.applicationContext ?: ctx).getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm == null) {
                Log.w(TAG, "wifi lock held=false (no WifiManager)")
                return
            }
            @Suppress("DEPRECATION")
            val wl = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_TAG)
            wl.setReferenceCounted(false)
            wl.acquire()
            wifiLock = wl
            Log.i(TAG, "wifi lock held=${wl.isHeld}")
        } catch (t: Throwable) {
            Log.w(TAG, "wifi lock held=false: ${t.message}")
        }
    }

    fun wifiLockHeld(): Boolean = wifiLock?.isHeld == true

    @Synchronized fun releaseWifiLock() {
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: Throwable) {}
        wifiLock = null
    }

    @Synchronized fun release() {
        releaseWifiLock()
        try {
            lock?.takeIf { it.isHeld }?.release()
        } catch (_: Throwable) {}
        lock = null
    }

    private fun backlightOff(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (invokePmLong("turnBacklightOff", now) || invokePmLong("TurnBacklightOff", now)) {
            Log.i(TAG, "backlight off (PowerManager)")
            return true
        }
        if (invokeSetting("turnBacklightOff")) {
            Log.i(TAG, "backlight off (BYDAutoSettingDevice)")
            return true
        }
        Log.w(TAG, "backlight off: no method answered")
        return false
    }

    private fun backlightOn(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (invokePmLong("turnBacklightOn", now) || invokePmLong("TurnBacklightOn", now)) {
            Log.i(TAG, "backlight on (PowerManager)")
            return true
        }
        if (invokeSetting("turnBacklightOn")) {
            Log.i(TAG, "backlight on (BYDAutoSettingDevice)")
            return true
        }
        Log.w(TAG, "backlight on: no method answered")
        return false
    }

    private fun invokePmLong(name: String, uptime: Long): Boolean {
        return try {
        val pm = powerManager() ?: return false
        val m = PowerManager::class.java.methods.firstOrNull {
            it.name == name && it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == Long::class.javaPrimitiveType
        } ?: PowerManager::class.java.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
        if (m == null) false else {
            if (m.parameterTypes.isEmpty()) m.invoke(pm) else m.invoke(pm, uptime)
            true
        }
        } catch (_: Throwable) { false }
    }

    private fun invokeSetting(name: String): Boolean {
        return try {
            val cls = Class.forName(SETTING)
            val dev = cls.getMethod("getInstance", Context::class.java).invoke(null, CarContext.get())
                ?: return false
            val m = dev.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.isEmpty() }
                ?: return false
            m.invoke(dev)
            true
        } catch (_: Throwable) { false }
    }

    private fun powerScreenStatus(): Int? {
        return try {
            val pm = powerManager() ?: return null
            val m = PowerManager::class.java.methods.firstOrNull {
                it.name == "getPowerScreenStatus" && it.parameterTypes.isEmpty()
            } ?: return null
            (m.invoke(pm) as? Number)?.toInt()
        } catch (_: Throwable) { null }
    }

    private fun powerManager(): PowerManager? {
        val ctx = CarContext.shell() ?: CarContext.get() ?: return null
        return ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }

    companion object {
        const val TAG = "Shomer:ParkedWakeLock"
        const val WIFI_TAG = "Shomer:ParkedWifiLock"
        private const val SETTING = "android.hardware.bydauto.setting.BYDAutoSettingDevice"

        /** PowerManager.GO_TO_SLEEP_REASON_ACCOFF, or 13 on SDK ≥ 32 / 9 below. */
        fun accOffReasonId(sdk: Int = Build.VERSION.SDK_INT, reflected: Int? = reflectAccOffReason()): Int =
            reflected ?: if (sdk >= 32) 13 else 9

        fun reflectAccOffReason(): Int? = try {
            PowerManager::class.java.getField("GO_TO_SLEEP_REASON_ACCOFF").getInt(null)
        } catch (_: Throwable) {
            try {
                PowerManager::class.java.getDeclaredField("GO_TO_SLEEP_REASON_ACCOFF").apply { isAccessible = true }.getInt(null)
            } catch (_: Throwable) { null }
        }

        /** Screen already dark: skip turnBacklightOff to avoid a flicker. */
        fun shouldSkipBacklightOff(screenStatus: Int?): Boolean = screenStatus == 0

        /** ACC-ON must always light the cabin display, even if we think it is already on. */
        fun restoreBacklightOnAccOn(): Boolean = true

        /** `(applicationContext ?: this)` wrapped so a null app context cannot NPE WifiManager. */
        fun lockContext(ctx: Context): Context = PermissionBypassContext.wrap(ctx)
    }
}
