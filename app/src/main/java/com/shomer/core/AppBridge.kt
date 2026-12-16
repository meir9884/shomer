package com.shomer.core

import android.os.Binder
import android.os.Bundle
import android.os.IBinder

/**
 * Calls into the Shomer app from the core, through the app's ContentProvider ("com.shomer.app.bridge").
 * The app owns what only an app may have on Android 10: windows on screen and the microphone.
 * Every call carries the core's token; the app ignores calls without it.
 *
 * Uses IActivityManager.getContentProviderExternal, the same path the system's own `content` shell
 * command uses. Calls are rare (a gear change, a recording start), never per frame, and always made
 * off the camera/GPU thread with a deadline.
 */
object AppBridge {
    private const val AUTHORITY = "com.shomer.app.bridge"

    fun call(method: String, token: String, extras: Bundle? = null, timeoutS: Long = 3): Bundle? =
        try {
            Deadline.run(timeoutS, "bridge-$method") { callNow(method, token, extras) }
        } catch (t: Throwable) {
            Log.w("Bridge", "$method failed: ${Deadline.rootCause(t)}")
            null
        }

    private fun callNow(method: String, token: String, extras: Bundle?): Bundle? {
        val amClass = Class.forName("android.app.ActivityManager")
        val am = amClass.getMethod("getService").invoke(null)!!
        val iam = Class.forName("android.app.IActivityManager")
        val binderToken: IBinder = Binder()
        val get = iam.methods.first { it.name == "getContentProviderExternal" }
        val holder = when (get.parameterTypes.size) {
            4 -> get.invoke(am, AUTHORITY, 0, binderToken, "shomer")
            else -> get.invoke(am, AUTHORITY, 0, binderToken)
        } ?: error("the app's bridge is not available")
        try {
            val provider = holder.javaClass.getField("provider").get(holder)!!
            // Android 10 also has a deprecated 4-argument call() that sends authority "unknown",
            // which the provider rejects: take the one that names the authority.
            val calls = provider.javaClass.methods.filter { it.name == "call" }
            val five = calls.firstOrNull { it.parameterTypes.size == 5 && it.parameterTypes[1] == String::class.java }
            val result = if (five != null) five.invoke(provider, "com.android.shell", AUTHORITY, method, token, extras)
            else calls.first { it.parameterTypes.size == 4 }.invoke(provider, "com.android.shell", method, token, extras)
            result as Bundle?
            (result as Bundle?)?.classLoader = android.view.Surface::class.java.classLoader
            return result as Bundle?
        } finally {
            try {
                iam.methods.first { it.name == "removeContentProviderExternal" }.invoke(am, AUTHORITY, binderToken)
            } catch (_: Throwable) {}
        }
    }
}
