package com.shomer.core.access

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelUuid
import com.shomer.core.Log
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Signal strength (RSSI, dBm) of a phone that is already connected to the car over Bluetooth.
 * Android has no public call for a classic link, so this registers a GATT client with the Bluetooth
 * service and asks `readRemoteRssi`, which reads the existing link: it never scans, pairs or connects.
 * (Approach learnt from OverDrive; Android 10 layout, which is DiLink 3.0.)
 */
class PhoneSignal(private val address: String) : AutoCloseable {
    private var gatt: Any? = null
    private var readM: Method? = null
    private var unregM: Method? = null
    @Volatile private var clientId = -1
    @Volatile private var regLatch = CountDownLatch(1)
    @Volatile private var rssiLatch: CountDownLatch? = null
    @Volatile private var lastRssi: Int? = null
    @Volatile var last: Int? = null
        private set

    private val descriptor = "android.bluetooth.IBluetoothGattCallback"
    private var txReg = -1
    private var txRssi = -1

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) { reply?.writeString(descriptor); return true }
            if (code == txReg) {
                data.enforceInterface(descriptor)
                val status = data.readInt(); val id = data.readInt()
                if (status == 0) clientId = id
                regLatch.countDown(); return true
            }
            if (code == txRssi) {
                data.enforceInterface(descriptor)
                val addr = data.readString(); val v = data.readInt(); val status = data.readInt()
                if (status == 0 && addr.equals(address, true)) { lastRssi = v; last = v }
                rssiLatch?.countDown(); return true
            }
            if (code in 1..40) { try { data.enforceInterface(descriptor) } catch (_: Throwable) {}; return true }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private fun register() {
        val stub = Class.forName("$descriptor\$Stub")
        txReg = stub.getDeclaredField("TRANSACTION_onClientRegistered").apply { isAccessible = true }.getInt(null)
        txRssi = stub.getDeclaredField("TRANSACTION_onReadRemoteRssi").apply { isAccessible = true }.getInt(null)
        val mb = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "bluetooth_manager") as IBinder
        val mgr = Class.forName("android.bluetooth.IBluetoothManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, mb)
        val g = mgr.javaClass.getMethod("getBluetoothGatt").invoke(mgr) ?: error("no Bluetooth GATT service")
        val cbType = Class.forName(descriptor)
        val gattType = g.javaClass
        val reg = gattType.getMethod("registerClient", ParcelUuid::class.java, cbType)
        readM = gattType.getMethod("readRemoteRssi", Int::class.javaPrimitiveType, String::class.java)
        unregM = gattType.getMethod("unregisterClient", Int::class.javaPrimitiveType)
        val cb = Proxy.newProxyInstance(cbType.classLoader, arrayOf(cbType)) { proxy, m, args ->
            when (m.name) {
                "asBinder" -> binder
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.getOrNull(0)
                "toString" -> "ShomerSignal"
                else -> null
            }
        }
        gatt = g
        regLatch = CountDownLatch(1)
        reg.invoke(g, ParcelUuid(UUID.randomUUID()), cb)
        if (!regLatch.await(3, TimeUnit.SECONDS) || clientId < 0) { close(); error("Bluetooth did not register us") }
    }

    /** One reading in dBm, or null when the phone did not answer (not connected / out of range). */
    fun read(): Int? {
        if (clientId < 0) try { register() } catch (t: Throwable) { Log.w(TAG, "rssi register: ${t.message}"); return null }
        val l = CountDownLatch(1); rssiLatch = l; lastRssi = null
        return try {
            readM!!.invoke(gatt, clientId, address)
            if (l.await(3, TimeUnit.SECONDS)) lastRssi else { close(); null }
        } catch (t: Throwable) { close(); null }
    }

    override fun close() {
        val id = clientId
        clientId = -1
        if (id >= 0) try { unregM?.invoke(gatt, id) } catch (_: Throwable) {}
    }

    companion object { private const val TAG = "PhoneSignal" }
}
