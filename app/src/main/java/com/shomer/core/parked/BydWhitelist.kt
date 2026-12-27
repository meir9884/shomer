package com.shomer.core.parked

import android.os.IBinder
import android.os.Parcel
import com.shomer.core.LocationGrant
import com.shomer.core.Log
import com.shomer.core.PermissionBypassContext
import com.shomer.core.ShellSettings
import com.shomer.core.vehicle.CarContext
import java.util.concurrent.TimeUnit

/**
 * BYD DiLink 3.0 ACC-OFF survival. AOSP `deviceidle` is ignored by this firmware, so Shomer
 * registers with the six vendor keep-alive gates OverDrive uses. Facts (service names, methods,
 * shell commands) come from that research; this code is ours. Every step is isolated: one
 * missing binder or unknown AppOp must never abort the rest, and must never crash the core.
 */
object BydWhitelist {
    const val PACKAGE = "com.shomer.app"
    const val ACC_DESCRIPTOR = "android.os.IAccModeManager"
    /** Direct binder fallback when the Stub class is not on this firmware. */
    const val ACC_TRANSACT_FALLBACK = 2
    val APP_OPS = listOf(
        "RUN_IN_BACKGROUND",
        "RUN_ANY_IN_BACKGROUND",
        "WAKE_LOCK",
        "AUTO_START",
        "BOOT_COMPLETED",
    )

    /**
     * Append [pkg] to an `ssc_whitelist` value. Returns null when [pkg] is already present
     * (caller must not write). Never drops existing entries such as `com.overdrive.app`.
     */
    fun mergeSsc(current: String?, pkg: String = PACKAGE): String? {
        val raw = current?.trim().orEmpty()
        val empty = raw.isEmpty() || raw.equals("null", true)
        val parts = if (empty) emptyList() else raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.any { it == pkg }) return null
        return (parts + pkg).joinToString(",")
    }

    /** The list has an "rm…" twin with the same signature, and method order is not guaranteed: never pick that one. */
    fun pickAccMethod(names: Collection<String>): String? =
        names.firstOrNull { it == "setPkg2AccWhiteList" }
            ?: names.filter { it.contains("whitelist", ignoreCase = true) }
                .firstOrNull { n -> listOf("set", "add").any { n.startsWith(it, ignoreCase = true) } }

    /** True when AppOps rejected this op name; the remaining ops still run. */
    fun unknownOp(output: String?): Boolean {
        val t = output.orEmpty()
        return t.contains("Unknown operation", ignoreCase = true) ||
            t.contains("Unknown command", ignoreCase = true)
    }

    fun apply() {
        step("acc") { accMode() }
        step("datacache") { dataCache() }
        step("appstartup") { appStartup() }
        step("ssc") { sscWhitelist() }
        step("accprop") { accPersistProp() }
        step("appops") { appOps() }
        step("adb") { adbPersist() }
        // Harmless on BYD, still useful on stock Android. Failure is ignored.
        step("deviceidle") {
            val (rc, text) = runCapture("dumpsys", "deviceidle", "whitelist", "+$PACKAGE")
            Log.i(TAG, "deviceidle: rc=$rc ${text.trim().take(60).ifBlank { "ok" }}")
        }
        Log.i(TAG, "BYD ACC-OFF whitelist finished for $PACKAGE (see step outcomes above)")
    }

    private fun step(name: String, work: () -> Unit) {
        try {
            work()
        } catch (t: Throwable) {
            Log.w(TAG, "$name: ${t.cause?.message ?: t.message}")
        }
    }

    /** 1. accmodemanager: Stub whitelist method, else binder.transact(2). */
    private fun accMode() {
        val binder = serviceBinder("accmodemanager")
        if (binder == null) {
            Log.w(TAG, "accmodemanager: service missing")
            return
        }
        if (accViaStub(binder)) {
            Log.i(TAG, "accmodemanager: Stub whitelist ok")
            return
        }
        val transactOk = accViaTransact(binder, ACC_TRANSACT_FALLBACK)
        if (transactOk) Log.i(TAG, "accmodemanager: transact($ACC_TRANSACT_FALLBACK) ok")
        else Log.w(TAG, "accmodemanager: transact($ACC_TRANSACT_FALLBACK) failed")
    }

    private fun accViaStub(binder: IBinder): Boolean {
        return try {
            val stub = Class.forName("android.os.IAccModeManager\$Stub")
            val mgr = stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder) ?: return false
            val byName = mgr.javaClass.methods
                .filter { it.parameterTypes.size == 1 && it.parameterTypes[0] == String::class.java }
                .associateBy { it.name }
            val name = pickAccMethod(byName.keys) ?: return false
            byName.getValue(name).invoke(mgr, PACKAGE)
            Log.i(TAG, "accmodemanager.$name")
            true
        } catch (_: ClassNotFoundException) {
            false
        } catch (t: Throwable) {
            Log.w(TAG, "accmodemanager Stub: ${t.cause?.message ?: t.message}")
            false
        }
    }

    private fun accViaTransact(binder: IBinder, code: Int): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ACC_DESCRIPTOR)
            data.writeString(PACKAGE)
            val sent = binder.transact(code, data, reply, 0)
            try { reply.readException() } catch (t: Throwable) {
                Log.w(TAG, "accmodemanager transact reply: ${t.message}")
                return false
            }
            sent
        } catch (t: Throwable) {
            Log.w(TAG, "accmodemanager transact: ${t.message}")
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * 2. byd_datacached.setAppStartupData(uid, 0); if that service is absent (DiLink 3 /
     * Android 10), bg_datacache.setAppOpsData(uid, 0).
     */
    private fun dataCache() {
        val uid = uidStr() ?: run { Log.w(TAG, "datacache: no uid for $PACKAGE"); return }
        if (invokeCache("byd_datacached", "setAppStartupData", uid)) {
            Log.i(TAG, "byd_datacached.setAppStartupData uid=$uid")
            return
        }
        if (invokeCache("bg_datacache", "setAppOpsData", uid)) {
            Log.i(TAG, "bg_datacache.setAppOpsData uid=$uid")
            return
        }
        Log.w(TAG, "datacache: neither byd_datacached nor bg_datacache answered")
    }

    private fun invokeCache(service: String, method: String, uid: String): Boolean {
        return try {
            val raw = CarContext.get() ?: CarContext.shell() ?: return false
            // BYD datacache client checks ACCESS_APPOPSDATA locally; UID 2000 fails that pre-check.
            val ctx = PermissionBypassContext.wrap(raw)
            val svc = ctx.getSystemService(service) ?: return false
            val m = svc.javaClass.methods.firstOrNull {
                it.name == method && it.parameterTypes.size == 2
            } ?: return false
            val second = m.parameterTypes[1]
            val arg1: Any = when (m.parameterTypes[0]) {
                Int::class.javaPrimitiveType, Integer::class.java -> uid.toInt()
                else -> uid
            }
            val arg2: Any = when (second) {
                Int::class.javaPrimitiveType, Integer::class.java -> 0
                else -> "0"
            }
            m.invoke(svc, arg1, arg2)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "$service.$method: ${t.cause?.message ?: t.message}")
            false
        }
    }

    /** 3. BYD app-startup provider. */
    private fun appStartup() {
        val out = runCapture(
            "content", "call",
            "--uri", "content://com.byd.appstartup/whitelist",
            "--method", "add",
            "--arg", PACKAGE,
        )
        val text = out.second.trim().take(80).ifBlank { "rc=${out.first}" }
        if (out.first == 0 && !text.contains("Exception", ignoreCase = true) &&
            !text.contains("Error", ignoreCase = true)
        ) {
            Log.i(TAG, "appstartup: ok $text")
        } else {
            Log.w(TAG, "appstartup: rc=${out.first} $text")
        }
    }

    /** 4. Smart Sleep Controller lists, global and secure. Append only. */
    private fun sscWhitelist() {
        for (ns in listOf("global", "secure")) {
            val next = mergeSsc(ShellSettings.get(ns, "ssc_whitelist"))
            if (next == null) {
                Log.i(TAG, "ssc_whitelist $ns already has $PACKAGE")
            } else {
                val wrote = ShellSettings.run("settings", "put", ns, "ssc_whitelist", next)
                val now = ShellSettings.get(ns, "ssc_whitelist")
                if (now != null && now.split(',').map { it.trim() }.any { it == PACKAGE }) {
                    Log.i(TAG, "ssc_whitelist $ns ok ← $now")
                } else {
                    Log.w(TAG, "ssc_whitelist $ns write failed (now=${now ?: wrote ?: "null"})")
                }
            }
        }
    }

    /**
     * Best-effort persist.sys.acc.whitelist. DiLink often rejects setprop (error 0x18);
     * the real outcome is logged either way. Never drops packages already listed.
     */
    private fun accPersistProp() {
        val current = ShellSettings.run("getprop", "persist.sys.acc.whitelist")?.trim()
        val next = mergeSsc(current)
        if (next == null) {
            Log.i(TAG, "persist.sys.acc.whitelist already has $PACKAGE (${current ?: ""})")
            return
        }
        val (rc, text) = runCapture("setprop", "persist.sys.acc.whitelist", next)
        val after = ShellSettings.run("getprop", "persist.sys.acc.whitelist")?.trim()
        if (after != null && after.split(',').map { it.trim() }.any { it == PACKAGE }) {
            Log.i(TAG, "persist.sys.acc.whitelist ok ← $after")
        } else {
            Log.w(TAG, "persist.sys.acc.whitelist not writable rc=$rc ${text.trim().take(60)} now=${after ?: "null"}")
        }
    }

    /** 5. AppOps. Unknown ops are skipped; later ops still run. */
    private fun appOps() {
        for (op in APP_OPS) {
            val (rc, text) = runCapture("cmd", "appops", "set", PACKAGE, op, "allow")
            when {
                unknownOp(text) -> Log.i(TAG, "appops $op: unknown on this firmware, skipped")
                rc != 0 -> Log.w(TAG, "appops $op: rc=$rc ${text.take(60)}")
                else -> Log.i(TAG, "appops $op allow")
            }
        }
    }

    /** 6. Keep ADB authorization across ACC-OFF so the core can be reached after park. */
    private fun adbPersist() {
        ShellSettings.run("setprop", "persist.sys.adb.status_memory_enable", "true")
        Log.i(TAG, "persist.sys.adb.status_memory_enable=true")
    }

    private fun uidStr(): String? {
        LocationGrant.uidOf(PACKAGE)?.let { return it }
        return try {
            val raw = CarContext.get() ?: CarContext.shell() ?: return null
            PermissionBypassContext.wrap(raw).packageManager.getApplicationInfo(PACKAGE, 0).uid.toString()
        } catch (_: Throwable) { null }
    }

    private fun serviceBinder(name: String): IBinder? = try {
        Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, name) as? IBinder
    } catch (_: Throwable) { null }

    /** stdout+stderr and exit code. AppOps writes "Unknown operation string" to stderr. */
    internal fun runCapture(vararg args: String, timeoutMs: Long = 4_000): Pair<Int, String> = try {
        val p = Runtime.getRuntime().exec(args)
        val out = StringBuilder()
        val drain = Thread {
            try { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } } catch (_: Throwable) {}
            try { p.errorStream.bufferedReader().forEachLine { out.appendLine(it) } } catch (_: Throwable) {}
        }.apply { isDaemon = true; start() }
        val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            p.destroy()
            drain.join(500)
            -1 to out.toString()
        } else {
            drain.join(500)
            p.exitValue() to out.toString()
        }
    } catch (t: Throwable) {
        Log.w(TAG, "shell ${args.joinToString(" ")}: ${t.message}")
        -1 to (t.message ?: "error")
    }

    private const val TAG = "BydWhitelist"
}
