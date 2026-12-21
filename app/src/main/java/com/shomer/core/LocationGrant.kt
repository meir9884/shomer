package com.shomer.core

/**
 * Background GPS on BYD Android 10: the package-name appops form is ignored.
 * `cmd appops set --uid <uid> COARSE_LOCATION allow` is what actually sticks.
 *
 * Each apply() spawns several `pm`/`appops`/`settings` processes. Calling it every 2 s
 * while GPS has no fix (underground garage) burned CPU. At most once per 10 minutes.
 */
object LocationGrant {
    const val PACKAGE = "com.shomer.app"
    const val MIN_INTERVAL_MS = 10 * 60_000L

    @Volatile private var lastApplyAt = 0L

    fun due(now: Long = System.currentTimeMillis(), lastAt: Long = lastApplyAt): Boolean =
        lastAt == 0L || now - lastAt >= MIN_INTERVAL_MS

    fun apply(now: Long = System.currentTimeMillis(), force: Boolean = false) {
        if (!force && !due(now)) return
        lastApplyAt = now
        ShellSettings.run("pm", "grant", PACKAGE, "android.permission.ACCESS_FINE_LOCATION")
        ShellSettings.run("pm", "grant", PACKAGE, "android.permission.ACCESS_COARSE_LOCATION")
        ShellSettings.run("pm", "grant", PACKAGE, "android.permission.ACCESS_BACKGROUND_LOCATION")
        val uid = uidOf(PACKAGE) ?: return
        ShellSettings.run("cmd", "appops", "set", "--uid", uid, "COARSE_LOCATION", "allow")
        ShellSettings.run("cmd", "appops", "set", "--uid", uid, "FINE_LOCATION", "allow")
        Log.i(TAG, "location appops uid=$uid")
    }

    fun uidOf(pkg: String): String? {
        val line = ShellSettings.run("pm", "list", "packages", "-U", pkg) ?: return null
        return UID.find(line)?.groupValues?.get(1)
    }

    /** Test helper: pretend the last apply happened at [at]. */
    internal fun resetThrottle(at: Long = 0L) { lastApplyAt = at }

    private val UID = Regex("uid:(\\d+)")
    private const val TAG = "Location"
}
