package com.shomer.core

/**
 * MediaCodec and friends ask ActivityThread for the current op package. Under app_process that
 * is often "android", which AppOps rejects for UID 2000. Point the process at com.android.shell.
 */
object ShellIdentity {
    fun apply() {
        val pkg = ShellPackage.opPackage(android.os.Process.myUid(), currentReported())
        try {
            Class.forName("android.ddm.DdmHandleAppName")
                .getMethod("setAppName", String::class.java, Int::class.javaPrimitiveType)
                .invoke(null, pkg, 0)
        } catch (_: Throwable) {}
        try {
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getMethod("currentActivityThread").invoke(null) ?: return
            val bound = at.getDeclaredField("mBoundApplication").apply { isAccessible = true }.get(thread) ?: return
            val info = bound.javaClass.getDeclaredField("appInfo").apply { isAccessible = true }.get(bound) ?: return
            info.javaClass.getField("packageName").set(info, pkg)
        } catch (_: Throwable) {}
    }

    private fun currentReported(): String? = try {
        Class.forName("android.app.ActivityThread").getMethod("currentPackageName").invoke(null) as? String
    } catch (_: Throwable) { null }
}
