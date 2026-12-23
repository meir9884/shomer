package com.shomer.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.shomer.core.PermissionBypassContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Fold / unfold the door mirrors from the app process. On this BYD family the write is honoured from an
 * app context in cases where the shell core's is not (a fact from OverDrive), so the core sends both.
 * Setting device, feature 0x4C10A028: 1 = fold, 2 = unfold. The core has already checked P and 0 km/h.
 */
object MirrorFold {
    private const val TAG = "ShomerMirrors"
    private const val SETTING = "android.hardware.bydauto.setting.BYDAutoSettingDevice"
    private const val FOLD_SET = 0x4C10A028

    /** The car's return code (0 = accepted), or a negative number when the call did not go through. */
    fun set(ctx: Context, fold: Boolean): Int {
        var code = -99
        val done = CountDownLatch(1)
        // BYD's device classes create Handlers, so they are built on a thread with a Looper.
        Handler(Looper.getMainLooper()).post {
            code = try { write(ctx, if (fold) 1 else 2) } catch (t: Throwable) { Log.w(TAG, "mirrors", t); -98 }
            done.countDown()
        }
        done.await(3, TimeUnit.SECONDS)
        Log.i(TAG, "fold=$fold → $code")
        return code
    }

    private fun write(ctx: Context, value: Int): Int {
        val dev = Class.forName(SETTING).getMethod("getInstance", Context::class.java)
            .invoke(null, PermissionBypassContext(ctx.applicationContext)) ?: return -97
        val evCls = Class.forName("android.hardware.bydauto.BYDAutoEventValue")
        val ev = evCls.getConstructor().newInstance()
        evCls.getField("intValue").setInt(ev, value)
        return when (val r = dev.javaClass.getMethod("set", IntArray::class.java, evCls).invoke(dev, intArrayOf(FOLD_SET), ev)) {
            is Int -> r
            is Boolean -> if (r) 0 else -1
            else -> -96
        }
    }
}
