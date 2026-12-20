package com.shomer.core

import java.util.concurrent.TimeUnit

/**
 * UID 2000 cannot query Settings through ContentResolver on Android 10
 * (`Unable to find app for caller`). The `settings` binary talks to the same store
 * without that package check.
 */
object ShellSettings {
    fun get(namespace: String, key: String): String? {
        val out = run("settings", "get", namespace, key) ?: return null
        val v = out.trim()
        return v.takeIf { it.isNotEmpty() && it != "null" && it != "NULL" }
    }

    fun getInt(namespace: String, key: String, default: Int = 0): Int =
        get(namespace, key)?.toIntOrNull() ?: default

    fun run(vararg args: String, timeoutMs: Long = 4_000): String? = try {
        val p = Runtime.getRuntime().exec(args)
        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroy()
            null
        } else p.inputStream.bufferedReader().readText()
    } catch (t: Throwable) {
        Log.w(TAG, "shell ${args.joinToString(" ")}: ${t.message}")
        null
    }

    private const val TAG = "Shell"
}
