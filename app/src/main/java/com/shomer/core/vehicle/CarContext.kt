package com.shomer.core.vehicle

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import com.shomer.core.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * An Android Context inside the core process (started by app_process, so it has none), which BYD's
 * device classes need for getInstance(). The OS still enforces real permissions at the service side;
 * the wrapper only skips the local pre-checks in BYD's client code, which assume an app UID.
 */
object CarContext {
    private const val PACKAGE = "com.shomer.app"

    @Volatile
    private var cached: Context? = null

    /** Builds the context once. Returns null if the system does not answer within [timeoutS]. */
    @Synchronized
    fun get(timeoutS: Long = 10): Context? {
        cached?.let { return it }
        val ex = Executors.newSingleThreadExecutor { r -> Thread(r, "mod-vehicle-ctx").apply { isDaemon = true } }
        return try {
            ex.submit<Context?> { create() }.get(timeoutS, TimeUnit.SECONDS).also { cached = it }
        } catch (t: Throwable) {
            Log.e("CarContext", "could not create a context", t)
            null
        } finally {
            ex.shutdownNow()
        }
    }

    private fun create(): Context? {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("currentActivityThread").invoke(null)
            ?: at.getMethod("systemMain").invoke(null)
            ?: return null
        val system = at.getMethod("getSystemContext").invoke(thread) as Context
        val pkg = system.createPackageContext(PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
        return LocalChecks(pkg)
    }

    private class LocalChecks(base: Context) : ContextWrapper(base) {
        override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_GRANTED
        override fun checkCallingOrSelfPermission(permission: String) = PackageManager.PERMISSION_GRANTED
        override fun checkPermission(permission: String, pid: Int, uid: Int) = PackageManager.PERMISSION_GRANTED
        override fun enforceCallingOrSelfPermission(permission: String, message: String?) {}
        override fun enforcePermission(permission: String, pid: Int, uid: Int, message: String?) {}
        override fun enforceCallingPermission(permission: String, message: String?) {}
        override fun getApplicationContext(): Context = this
    }
}
