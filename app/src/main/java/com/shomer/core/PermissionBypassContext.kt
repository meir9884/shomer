package com.shomer.core

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager

/**
 * Shell (`UID 2000`) and `app_process` contexts fail local permission pre-checks that BYD
 * client code runs before talking to system services. The OS still enforces the real
 * permission on the service side; this wrapper only skips those local checks.
 *
 * `createPackageContext` on this firmware can also return a Context whose
 * [getApplicationContext] is null — WifiManager then NPEs. Always return a live Context.
 */
class PermissionBypassContext(base: Context) : ContextWrapper(base) {
    override fun getApplicationContext(): Context {
        val app = try {
            baseContext?.applicationContext
        } catch (_: Throwable) {
            null
        }
        return app ?: this
    }

    override fun getSystemService(name: String): Any? = try {
        baseContext?.getSystemService(name)
    } catch (_: Throwable) {
        null
    }

    override fun getPackageManager(): PackageManager = baseContext.packageManager

    override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_GRANTED
    override fun checkCallingOrSelfPermission(permission: String) = PackageManager.PERMISSION_GRANTED
    override fun checkPermission(permission: String, pid: Int, uid: Int) = PackageManager.PERMISSION_GRANTED
    override fun enforceCallingOrSelfPermission(permission: String, message: String?) {}
    override fun enforcePermission(permission: String, pid: Int, uid: Int, message: String?) {}
    override fun enforceCallingPermission(permission: String, message: String?) {}

    companion object {
        /** Null-safe application context, then wrap so BYD / WifiManager never see a null Context. */
        fun wrap(ctx: Context): PermissionBypassContext {
            val app = try {
                ctx.applicationContext
            } catch (_: Throwable) {
                null
            }
            val base = app ?: ctx
            return if (base is PermissionBypassContext) base else PermissionBypassContext(base)
        }
    }
}
