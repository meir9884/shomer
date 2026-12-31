package com.shomer.core.parked

import com.shomer.core.Log
import com.shomer.core.ShellSettings

/**
 * Keeps Shomer's [com.shomer.app.WakeService] in Android's list of enabled accessibility services, so the
 * system itself starts the app after a restart while parked. Adds only our entry and never drops another one.
 * Android removes the entry whenever the app is force-stopped, so it is checked at every start and while parked.
 */
object WakeGate {
    const val SERVICE = "com.shomer.app/com.shomer.app.WakeService"
    private const val KEY = "enabled_accessibility_services"
    private const val TAG = "WakeGate"

    private fun parts(list: String?) =
        list.orEmpty().split(':').map { it.trim() }.filter { it.isNotEmpty() && it != "null" }

    private fun ours(s: String) = s == SERVICE || s == "com.shomer.app/.app.WakeService"

    /** The list with our entry, or null when it is there already. */
    fun merged(list: String?): String? =
        parts(list).let { p -> if (p.any(::ours)) null else (p + SERVICE).joinToString(":") }

    fun without(list: String?): String = parts(list).filterNot(::ours).joinToString(":")

    /** [dump]: `dumpsys activity services <component>`. */
    fun bound(dump: String?): Boolean = dump != null && "WakeService" in dump && "app=ProcessRecord" in dump

    @Volatile private var retried = false

    @Synchronized
    fun ensure() {
        val now = read() ?: return
        val next = merged(now)
        if (next != null) write(next)
        if (ShellSettings.getInt("secure", "accessibility_enabled") != 1)
            ShellSettings.run("settings", "put", "secure", "accessibility_enabled", "1")
        if (waitBound(10)) { Log.i(TAG, "wake service is bound"); return }
        // A bind that was refused once stays pending: take our entry out and put it back while the app is alive.
        // Once per run only: each time leaves two seconds without our entry, and at a restart the entry is all that counts.
        if (retried) return
        retried = true
        val again = read() ?: return
        val rest = without(again)
        if (rest.isEmpty()) ShellSettings.run("settings", "delete", "secure", KEY) else write(rest)
        Thread.sleep(2_000)
        write(merged(read() ?: rest) ?: return)
        ShellSettings.run("settings", "put", "secure", "accessibility_enabled", "1")
        if (waitBound(15)) Log.i(TAG, "wake service is bound (second try)")
        else Log.w(TAG, "wake service is listed but not bound now (it is bound again at the next restart)")
    }

    /** Null when the list could not be read: then nothing is written, so no other service is ever lost. */
    private fun read(): String? = ShellSettings.run("settings", "get", "secure", KEY)?.trim()?.takeIf { it.isNotEmpty() }

    private fun write(v: String) { ShellSettings.run("settings", "put", "secure", KEY, v) }

    private fun waitBound(seconds: Int): Boolean {
        for (i in 0..seconds / 2) {
            if (bound(ShellSettings.run("dumpsys", "activity", "services", SERVICE))) return true
            Thread.sleep(2_000)
        }
        return false
    }
}
