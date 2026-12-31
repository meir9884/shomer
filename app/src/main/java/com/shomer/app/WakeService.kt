package com.shomer.app

import android.accessibilityservice.AccessibilityService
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
        // At once: the app may be killed within seconds, while the core it starts belongs to the shell and stays.
        Thread({
            try { Revive.run(app, "wake service") } catch (t: Throwable) {
                AppLog.add(app, "wake service: ${t.javaClass.simpleName} ${t.message}")
            }
        }, "wake-service").start()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}
}
