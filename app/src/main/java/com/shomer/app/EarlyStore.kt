package com.shomer.app

import android.content.Context
import android.content.SharedPreferences
import android.os.UserManager
import java.io.File

/**
 * What the app needs to start the core, kept where Android lets it be read from the first second after a restart.
 *
 * The normal app folder is locked until the first unlock. On 31.12 the system bound WakeService 25 s after BYD's
 * nightly restart, but the ADB key was in the locked folder, and the app was gone before it opened.
 */
object EarlyStore {
    private val KEYS = listOf("adbkey", "adbkey.pub")

    private fun early(ctx: Context) = ctx.applicationContext.createDeviceProtectedStorageContext()

    private fun unlocked(ctx: Context) =
        (ctx.getSystemService(Context.USER_SERVICE) as UserManager).isUserUnlocked

    fun prefs(ctx: Context): SharedPreferences = early(ctx).getSharedPreferences("core", Context.MODE_PRIVATE)

    /** The folder with the ADB key. While locked and without a copy it throws: a new key would need a new approval. */
    @Synchronized
    fun keyDir(ctx: Context): File {
        val dir = early(ctx).filesDir
        if (KEYS.all { File(dir, it).length() > 0 }) return dir
        check(unlocked(ctx)) { "key is not readable before the first unlock" }
        copyKeys(ctx.applicationContext.filesDir, dir)
        return dir
    }

    /** Copies a complete key only, private file first; the original stays where it was. */
    fun copyKeys(from: File, to: File): Boolean {
        if (!KEYS.all { File(from, it).length() > 0 }) return false
        for (name in KEYS) {
            val tmp = File(to, "$name.tmp")
            File(from, name).copyTo(tmp, overwrite = true)
            if (!tmp.renameTo(File(to, name))) return false
        }
        return true
    }

    /** Run once per app start, so that the copy is there before the next restart. */
    fun prepare(ctx: Context) {
        try {
            if (!unlocked(ctx)) return
            val had = File(early(ctx).filesDir, KEYS[0]).exists()
            val dir = keyDir(ctx)
            val p = prefs(ctx)
            if (p.getString("token", null) == null) {
                val old = ctx.applicationContext.getSharedPreferences("core", Context.MODE_PRIVATE).getString("token", null)
                if (old != null) p.edit().putString("token", old).commit()
            }
            if (!had && File(dir, KEYS[0]).exists()) AppLog.add(ctx, "start key is now readable right after a restart")
        } catch (t: Throwable) {
            AppLog.add(ctx, "early store: ${t.javaClass.simpleName} ${t.message}")
        }
    }
}
