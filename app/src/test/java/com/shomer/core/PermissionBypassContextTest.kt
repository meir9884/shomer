package com.shomer.core

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class PermissionBypassContextTest {
    /** Shell createPackageContext: applicationContext is null. */
    private class NullAppContext : ContextWrapper(null) {
        override fun getApplicationContext(): Context? = null
        override fun getSystemService(name: String): Any? = "svc:$name"
        override fun checkSelfPermission(permission: String) = PackageManager.PERMISSION_DENIED
        override fun checkCallingOrSelfPermission(permission: String) = PackageManager.PERMISSION_DENIED
        override fun checkPermission(permission: String, pid: Int, uid: Int) = PackageManager.PERMISSION_DENIED
        override fun enforceCallingOrSelfPermission(permission: String, message: String?) {
            throw SecurityException(permission)
        }
        override fun enforcePermission(permission: String, pid: Int, uid: Int, message: String?) {
            throw SecurityException(permission)
        }
        override fun enforceCallingPermission(permission: String, message: String?) {
            throw SecurityException(permission)
        }
    }

    @Test fun nullApplicationContextReturnsSelf() {
        val wrapped = PermissionBypassContext.wrap(NullAppContext())
        assertSame(wrapped, wrapped.applicationContext)
        // The live wrapper is usable even when the shell Context has a null applicationContext.
        wrapped.getSystemService(Context.WIFI_SERVICE)
    }

    @Test fun wrapUsesLiveApplicationContextWhenPresent() {
        val app = NullAppContext()
        val child = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = app
        }
        val wrapped = PermissionBypassContext.wrap(child)
        // app.applicationContext is null, so wrap falls back to the live app context we passed
        // after resolving applicationContext ?: ctx. child.applicationContext is app, wrap(app).
        assertSame(wrapped, wrapped.applicationContext)
    }

    @Test fun permissionChecksAreBypassed() {
        val wrapped = PermissionBypassContext(NullAppContext())
        assertEquals(PackageManager.PERMISSION_GRANTED, wrapped.checkSelfPermission("android.permission.ACCESS_APPOPSDATA"))
        assertEquals(PackageManager.PERMISSION_GRANTED, wrapped.checkCallingOrSelfPermission("android.permission.ACCESS_APPOPSDATA"))
        assertEquals(PackageManager.PERMISSION_GRANTED, wrapped.checkPermission("android.permission.ACCESS_APPOPSDATA", 1, 2000))
        wrapped.enforceCallingOrSelfPermission("android.permission.ACCESS_APPOPSDATA", "no")
        wrapped.enforcePermission("android.permission.ACCESS_APPOPSDATA", 1, 2000, "no")
        wrapped.enforceCallingPermission("android.permission.ACCESS_APPOPSDATA", "no")
    }
}
