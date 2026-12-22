package com.shomer.app

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Looper
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The phone's link to the car while parked (Meir, 22.12): the Bluetooth link stays up for proximity,
 * but calls, WhatsApp voice notes and music must stay on the phone until the car is switched on.
 * Same method as OverDrive's ParkedPhoneAudioGuard:
 * - calls: the car's hands-free client refuses the audio channel for that phone (setAudioRouteAllowed);
 * - media: the car's media sink (A2DP sink, profile 11) is disconnected; HFP itself is never touched.
 * Restore (car on) allows call audio again and reconnects media.
 * Also: [connect] asks the hands-free client to link a phone — from the app, because the shell
 * core's request is ignored on this firmware (every attempt on 22.12 returned false).
 * Runs on the bridge's binder thread, never the main thread (profile binding waits for a callback).
 */
object PhoneAudio {
    private const val TAG = "ShomerPhoneAudio"
    private const val HFP_CLIENT = 16
    private const val MEDIA_SINK = 11
    private val proxies = HashMap<Int, BluetoothProfile>()

    /** park=true: keep audio on the phone. Returns a short status for the core's log. */
    fun apply(ctx: Context, address: String, park: Boolean): String {
        val dev = device(address) ?: return "no device"
        val out = StringBuilder()
        try {
            val allowed = hfpService(ctx)?.let { svc ->
                val get = svc.javaClass.getMethod("getAudioRouteAllowed", BluetoothDevice::class.java)
                get.invoke(svc, dev) as? Boolean
            }
            if (allowed == null) out.append("call:unknown ")
            else if (allowed == park) {
                val svc = hfpService(ctx)!!
                svc.javaClass.getMethod("setAudioRouteAllowed", BluetoothDevice::class.java, Boolean::class.javaPrimitiveType)
                    .invoke(svc, dev, !park)
                out.append(if (park) "call:held " else "call:allowed ")
            } else out.append("call:ok ")
        } catch (t: Throwable) { out.append("call:err(${root(t)}) ") }
        try {
            val media = proxy(ctx, MEDIA_SINK)
            if (media != null) {
                val connected = media.getConnectionState(dev) == BluetoothProfile.STATE_CONNECTED
                if (park && connected) {
                    val ok = media.javaClass.getMethod("disconnect", BluetoothDevice::class.java).invoke(media, dev)
                    out.append("media:off=$ok")
                } else if (!park && !connected) {
                    val ok = media.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(media, dev)
                    out.append("media:on=$ok")
                } else out.append("media:ok")
            } else out.append("media:unavailable")
        } catch (t: Throwable) { out.append("media:err(${root(t)})") }
        Log.i(TAG, "$address park=$park → $out")
        return out.toString()
    }

    /** Ask the car's hands-free client to connect this phone. */
    fun connect(ctx: Context, address: String): Boolean = try {
        val dev = device(address)
        val p = proxy(ctx, HFP_CLIENT)
        dev != null && p != null &&
            p.javaClass.getMethod("connect", BluetoothDevice::class.java).invoke(p, dev) == true
    } catch (t: Throwable) { Log.w(TAG, "connect: ${root(t)}"); false }

    private fun device(address: String): BluetoothDevice? = try {
        BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(address.uppercase())
    } catch (_: Throwable) { null }

    private fun hfpService(ctx: Context): Any? {
        val p = proxy(ctx, HFP_CLIENT) ?: return null
        val m = p.javaClass.getDeclaredMethod("getService").apply { isAccessible = true }
        return m.invoke(p)
    }

    private fun proxy(ctx: Context, id: Int): BluetoothProfile? {
        check(Looper.myLooper() != Looper.getMainLooper()) { "profile binding off the main thread only" }
        synchronized(proxies) { proxies[id]?.let { return it } }
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
        if (!adapter.isEnabled) return null
        val latch = CountDownLatch(1)
        var got: BluetoothProfile? = null
        val asked = adapter.getProfileProxy(ctx.applicationContext, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, p: BluetoothProfile) { got = p; latch.countDown() }
            override fun onServiceDisconnected(profile: Int) { synchronized(proxies) { proxies.remove(id) } }
        }, id)
        if (!asked || !latch.await(4, TimeUnit.SECONDS)) return null
        val p = got ?: return null
        synchronized(proxies) { proxies[id] = p }
        return p
    }

    private fun root(t: Throwable): String {
        var c: Throwable = t
        while (c.cause != null && c.cause !== c) c = c.cause!!
        return c.javaClass.simpleName + (c.message?.let { ": $it" } ?: "")
    }
}
