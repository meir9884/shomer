package com.shomer.core

/**
 * Background GPS on BYD Android 10: the package-name appops form is ignored.
 * `cmd appops set --uid <uid> COARSE_LOCATION allow` is what actually sticks.
 */
object LocationGrant {
    const val PACKAGE = "com.shomer.app"

    fun apply() {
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

    private val UID = Regex("uid:(\\d+)")
    private const val TAG = "Location"
}
