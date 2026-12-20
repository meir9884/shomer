package com.shomer.core.vehicle

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import com.shomer.core.Log
import android.os.Handler
import android.os.Looper
import java.util.concurrent.FutureTask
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

    /**
     * Builds the context once. ActivityThread must be created on the core's main thread (it makes
     * Handlers bound to the calling thread's Looper), so the work is posted there and awaited with a
     * deadline. Returns null if the system does not answer within [timeoutS].
     */
    @Synchronized
    fun get(timeoutS: Long = 10): Context? {
        cached?.let { return it }
        val task = FutureTask<Context?> { create() }
        return try {
            if (Looper.myLooper() == Looper.getMainLooper()) task.run()
            else Handler(Looper.getMainLooper()).post(task)
            task.get(timeoutS, TimeUnit.SECONDS).also { cached = it }
        } catch (t: Throwable) {
            Log.e("CarContext", "could not create a context: " + rootCause(t), t)
            task.cancel(false)
            null
        }
    }

    private fun rootCause(t: Throwable): String {
        var c: Throwable = t
        while (c.cause != null && c.cause !== c) c = c.cause!!
        return "${c.javaClass.simpleName}: ${c.message}"
    }

    @Volatile
    private var shellCtx: Context? = null

    /**
     * A context of the system's shell package (com.android.shell), which belongs to our user (2000).
     * System services that check "does this package belong to the caller" accept it, and it holds the
     * shell's own permissions (location included). Built from the car context's system context.
     */
    @Synchronized
    fun shell(): Context? {
        shellCtx?.let { return it }
        val base = get() ?: return null
        return try {
            base.createPackageContext("com.android.shell", 0).also {
                forceOpPackage(it, com.shomer.core.ShellPackage.NAME)
                shellCtx = it
            }
        } catch (t: Throwable) {
            Log.e("CarContext", "no shell context: " + rootCause(t), t)
            null
        }
    }

    private fun create(): Context? {
        val at = Class.forName("android.app.ActivityThread")
        val thread = at.getMethod("currentActivityThread").invoke(null)
            ?: at.getMethod("systemMain").invoke(null)
            ?: return null
        val system = at.getMethod("getSystemContext").invoke(thread) as Context
        val pkg = system.createPackageContext(PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
        // createPackageContext keeps the parent's op package ("android"). UID 2000 then fails AppOps.
        forceOpPackage(pkg, PACKAGE)
        forceOpPackage(system, com.shomer.core.ShellPackage.opPackage(android.os.Process.myUid(), system.opPackageName))
        return LocalChecks(pkg)
    }

    /**
     * ContextImpl stores mOpPackageName separately from the package name. AMS compares that
     * op package to the caller UID; leaving "android" on a shell process is the SecurityException
     * seen when Sentry starts the recorder.
     */
    internal fun forceOpPackage(ctx: Context, pkg: String) {
        var c: Class<*>? = ctx.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField("mOpPackageName")
                f.isAccessible = true
                f.set(ctx, pkg)
                return
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            } catch (t: Throwable) {
                Log.w("CarContext", "op package: ${t.message}")
                return
            }
        }
        try {
            val base = (ctx as? android.content.ContextWrapper)?.baseContext ?: return
            if (base !== ctx) forceOpPackage(base, pkg)
        } catch (_: Throwable) {}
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
