package com.shomer.core.access

import com.shomer.core.Deadline
import com.shomer.core.Log
import com.shomer.core.vehicle.CarContext
import com.shomer.core.vehicle.CarHal
import java.io.File
import java.lang.reflect.Proxy

/**
 * Subscribes to the car's key-fob frames (facts from OverDrive's research of DiLink 3/4):
 * - a listener on BYDAutoOtaDevice for the dynamic report 0x9900001e (frames arrive in `bufferDataValue`),
 * - and the car is asked to forward CAN 384 with `setBuffer(1048, 0xAA000020, ADD)`; REMOVE undoes it.
 * Active only while the car is switched off. A marker file makes sure the forward is removed after a crash.
 */
class KeyFobReceiver(private val marker: File, private val onFrame: (Int, ByteArray?) -> Unit) {
    private var listener: Any? = null
    private var ota: Any? = null
    @Volatile var active = false
        private set
    @Volatile var reason = "כבוי"
        private set

    fun start(): Boolean {
        if (active) return true
        return try {
            val dev = CarHal.device(OTA_CLS) ?: error("no OTA device")
            val type = Class.forName("android.hardware.IBYDAutoListener")
            val l = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, m, args ->
                when (m.name) {
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    "toString" -> "ShomerKeyFob"
                    "onDataEventChanged" -> {
                        if (args != null && args.size == 2 && args[0] == DYNAMIC_REPORT) {
                            val buf = try { args[1]?.javaClass?.getField("bufferDataValue")?.get(args[1]) as? ByteArray } catch (_: Throwable) { null }
                            val mask = KeyFob.mask(buf)
                            if (mask >= 0) onFrame(mask, buf)
                        }
                        null
                    }
                    else -> null
                }
            }
            if (!safeToRegister(dev)) error("another app filters this device")
            Deadline.run(3, "fob-listen") { dev.javaClass.getMethod("registerListener", type, IntArray::class.java).invoke(dev, l, intArrayOf(DYNAMIC_REPORT)) }
            listener = l; ota = dev
            marker.writeText("1")
            if (table(ADD) != 0) { stop(); error("the car refused the key-fob forward") }
            active = true; reason = "מאזין לשלט"
            Log.i(TAG, "listening for the key fob")
            true
        } catch (t: Throwable) {
            reason = "לא זמין: ${t.message?.take(50)}"
            Log.w(TAG, "key fob: ${t.message}")
            false
        }
    }

    fun stop() {
        val l = listener; val d = ota
        if (l != null && d != null) try {
            Deadline.run(3, "fob-unlisten") { d.javaClass.methods.first { it.name == "unregisterListener" && it.parameterTypes.size == 1 }.invoke(d, l) }
        } catch (_: Throwable) {}
        listener = null; ota = null
        if (active || marker.exists()) { if (table(REMOVE) == 0) marker.delete() }
        active = false; reason = "כבוי"
    }

    /** After a crash: take back a forward we left behind. */
    fun cleanupLeftover() { if (marker.exists() && !active && table(REMOVE) == 0) marker.delete() }

    private fun table(cmd: ByteArray): Int? = Deadline.run(3, "fob-table") {
        val mgr = CarContext.get()?.getSystemService("auto") ?: return@run null
        mgr.javaClass.getMethod("setBuffer", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, ByteArray::class.java)
            .invoke(mgr, 1048, 0xAA000020.toInt(), cmd) as? Int
    }

    /** Registering a narrow filter can replace other clients' filters; only do it when that cannot happen. */
    private fun safeToRegister(dev: Any): Boolean = try {
        var c: Class<*>? = dev.javaClass
        var f: java.lang.reflect.Field? = null
        while (c != null && f == null) { f = c.declaredFields.firstOrNull { it.name == "mIBYDAutoListenerMap" }; c = c.superclass }
        val map = f?.apply { isAccessible = true }?.get(dev) ?: return true
        val empty = map.javaClass.getMethod("isListenerEmpty").apply { isAccessible = true }.invoke(map) == true
        val allEmpty = map.javaClass.getMethod("isListenerAllIdsEmpty").apply { isAccessible = true }.invoke(map) == true
        empty || !allEmpty
    } catch (_: Throwable) { true }

    companion object {
        private const val TAG = "KeyFob"
        private const val OTA_CLS = "android.hardware.bydauto.ota.BYDAutoOtaDevice"
        const val DYNAMIC_REPORT = 0x9900001e.toInt()
        private val ADD = byteArrayOf(0, 0, 1, 0x80.toByte(), 0, 0, 1, 1)
        private val REMOVE = byteArrayOf(0, 0, 1, 0x80.toByte(), 0, 0, 1, 2)
    }
}
