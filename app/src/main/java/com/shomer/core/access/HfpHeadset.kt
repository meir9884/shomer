package com.shomer.core.access

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context
import com.shomer.core.Log
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Hands-free client on the head unit (BluetoothProfile.HEADSET_CLIENT = 16).
 *
 * The car is the HFP client and the phone is the gateway. DiLink 3.0 does not reconnect a
 * phone by itself after ACC-OFF, so we take the hidden [connect] on that profile proxy.
 * The public adapter has no connect() for this profile; the method exists on the device build.
 */
class HfpHeadset(private val context: () -> Context?) {
    @Volatile private var proxy: BluetoothProfile? = null
    @Volatile private var connectM: Method? = null
    @Volatile private var ctx: Context? = null
    private var listener: BluetoothProfile.ServiceListener? = null
    private val gate = Any()

    fun connect(address: String): Boolean {
        val mac = AccessConf.mac(address) ?: return false
        val adapter = adapter() ?: return false
        val ready = ensure(adapter) ?: return false
        val dev = try { adapter.getRemoteDevice(mac) } catch (_: Throwable) { return false }
        val method = connectM ?: return false
        return try {
            method.invoke(ready, dev) as? Boolean ?: false
        } catch (t: Throwable) {
            Log.w(TAG, "hfp connect $mac: ${t.message}")
            false
        }
    }

    fun connectedAddresses(): Set<String> {
        val p = proxy ?: return emptySet()
        return try {
            p.connectedDevices.mapNotNull { AccessConf.mac(it.address) }.toSet()
        } catch (_: Throwable) { emptySet() }
    }

    fun close() {
        val p = proxy
        proxy = null
        connectM = null
        listener = null
        if (p == null) return
        try { adapter()?.closeProfileProxy(HEADSET_CLIENT, p) } catch (_: Throwable) {}
    }

    private fun ensure(adapter: BluetoothAdapter): BluetoothProfile? {
        proxy?.let { if (connectM != null) return it }
        val c = ctx ?: context()?.also { ctx = it } ?: return null
        synchronized(gate) {
            proxy?.let { if (connectM != null) return it }
            val latch = CountDownLatch(1)
            val ear = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, p: BluetoothProfile) {
                    connectM = findConnect(p)
                    proxy = p
                    latch.countDown()
                }
                override fun onServiceDisconnected(profile: Int) {
                    proxy = null
                    connectM = null
                }
            }
            listener = ear
            val ok = try { adapter.getProfileProxy(c, ear, HEADSET_CLIENT) } catch (t: Throwable) {
                Log.w(TAG, "hfp proxy: ${t.message}")
                false
            }
            if (!ok) return null
            latch.await(4, TimeUnit.SECONDS)
            return proxy?.takeIf { connectM != null }
        }
    }

    private fun adapter(): BluetoothAdapter? = try {
        BluetoothAdapter.getDefaultAdapter()
    } catch (_: Throwable) { null }

    companion object {
        private const val TAG = "Hfp"
        /** BluetoothProfile.HEADSET_CLIENT. Hidden constant; the value is stable since API 21. */
        const val HEADSET_CLIENT = 16

        private fun findConnect(proxy: Any): Method? {
            val all = proxy.javaClass.methods.asList() + proxy.javaClass.declaredMethods.asList()
            return all.firstOrNull { m ->
                m.name == "connect" && m.parameterTypes.size == 1 &&
                    BluetoothDevice::class.java.isAssignableFrom(m.parameterTypes[0])
            }?.apply { isAccessible = true }
        }
    }
}
