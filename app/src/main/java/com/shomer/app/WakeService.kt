package com.shomer.app

import android.accessibilityservice.AccessibilityService
import android.os.PowerManager
import android.os.UserManager
import android.view.accessibility.AccessibilityEvent

/**
 * The way back after a restart of the head unit while the car is off.
 *
 * BYD then sets `sys.quickboot.enable=1`, and its BroadcastQueue refuses to start any app but three of its own
 * for a broadcast; it also clears the alarms and jobs of every app it kills. So BootReceiver, RecoverReceiver
 * and ReviveJob cannot run until the car is switched on. The system's own bind to an enabled accessibility
 * service does not pass through that check (it needs only BYD's autostart switch), as OverDrive relies on.
 *
 * It reads nothing: our own package only, no window content.
 */
class WakeService : AccessibilityService() {
    override fun onServiceConnected() {
        val app = applicationContext
        AppLog.add(app, "wake service connected")
        Thread({
            val lock = try {
                (app.getSystemService(POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Shomer:WakeService").apply { acquire(60_000) }
            } catch (_: Throwable) { null }
            try {
                // Bound before the first unlock; the ADB key and the token are readable only after it.
                val um = app.getSystemService(USER_SERVICE) as UserManager
                for (i in 0 until 100) { if (um.isUserUnlocked) break; Thread.sleep(500) }
                Revive.run(app, "wake service")
            } catch (t: Throwable) {
                AppLog.add(app, "wake service: ${t.javaClass.simpleName} ${t.message}")
            } finally {
                try { lock?.takeIf { it.isHeld }?.release() } catch (_: Throwable) {}
            }
        }, "wake-service").start()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
