package com.shomer.core.access

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelUuid
import com.shomer.core.Log
import com.shomer.core.ShellSettings
import java.io.File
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

    companion object {
        private const val TAG = "PhoneSignal"

        data class Bonded(val address: String, val name: String, val connected: Boolean)

        data class BondedLookup(val devices: List<Bonded>, val failed: Boolean)

        fun isOn(): Boolean = try {
            val a = BluetoothAdapter.getDefaultAdapter()
            if (a != null) a.isEnabled
            else ShellSettings.getInt("global", "bluetooth_on", 0) == 1
        } catch (_: Throwable) {
            ShellSettings.getInt("global", "bluetooth_on", 0) == 1
        }

        /**
         * Asks the Shomer app to switch the radio on (set by AccessModule with the core's token).
         * On this firmware enable() and `svc bluetooth enable` from the shell core return without
         * changing anything while parked (OverDrive found the same and dispatches to its app).
         */
        @Volatile var viaApp: (() -> Boolean)? = null

        /** Turn the radio on. Never turns it off. */
        fun enable(): Boolean {
            if (isOn()) return true
            try { if (viaApp?.invoke() == true) { bondedCache = null; return true } } catch (_: Throwable) {}
            try {
                @Suppress("DEPRECATION")
                BluetoothAdapter.getDefaultAdapter()?.enable()
            } catch (_: Throwable) {}
            if (!isOn()) ShellSettings.run("svc", "bluetooth", "enable")
            bondedCache = null
            return isOn()
        }

        fun isConnected(addr: String): Boolean = try {
            val d = BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(addr)
            d != null && (d.javaClass.getMethod("isConnected").invoke(d) as? Boolean == true)
        } catch (_: Throwable) { false }

        /**
         * Bonded phones. Android 10's adapter list is empty while Bluetooth is off, so we also
         * ask IBluetooth and, if needed, the bluedroid config the stack already wrote.
         */
        @Volatile private var bondedCache: BondedLookup? = null
        @Volatile private var bondedCacheAt = 0L

        fun bonded(): BondedLookup {
            val now = System.currentTimeMillis()
            bondedCache?.let { if (now - bondedCacheAt < 3_000) return it }
            val got = lookupBonded()
            bondedCache = got
            bondedCacheAt = now
            return got
        }

        private fun lookupBonded(): BondedLookup {
            val seen = LinkedHashMap<String, Bonded>()
            var failed = false
            try {
                BluetoothAdapter.getDefaultAdapter()?.bondedDevices?.forEach { d ->
                    put(seen, d.address, d.name, isConnected(d.address))
                }
            } catch (t: Throwable) {
                failed = true
                Log.w(TAG, "adapter bonded: ${t.message}")
            }
            if (seen.isEmpty()) {
                try {
                    fromService().forEach { put(seen, it.address, it.name, it.connected) }
                } catch (t: Throwable) {
                    failed = true
                    Log.w(TAG, "service bonded: ${t.message}")
                }
            }
            if (seen.isEmpty()) {
                try {
                    fromBtConfig().forEach { put(seen, it.address, it.name, false) }
                } catch (t: Throwable) {
                    failed = true
                    Log.w(TAG, "bt_config bonded: ${t.message}")
                }
            }
            return BondedLookup(seen.values.toList(), failed && seen.isEmpty())
        }

        internal fun parseBtConfig(text: String): List<Bonded> {
            val out = ArrayList<Bonded>()
            var mac: String? = null
            var name: String? = null
            fun flush() {
                val m = AccessConf.mac(mac) ?: return
                out += Bonded(m, name?.trim().orEmpty().ifEmpty { m }, false)
            }
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.startsWith("[") && line.endsWith("]")) {
                    flush()
                    val head = line.substring(1, line.length - 1)
                    mac = AccessConf.mac(head)
                    name = null
                    continue
                }
                if (mac != null && line.startsWith("Name", ignoreCase = true)) {
                    name = line.substringAfter('=').trim()
                }
            }
            flush()
            return out.distinctBy { it.address }
        }

        private fun put(seen: LinkedHashMap<String, Bonded>, address: String?, name: String?, connected: Boolean) {
            val mac = AccessConf.mac(address) ?: return
            if (mac in seen) return
            seen[mac] = Bonded(mac, name?.trim().orEmpty().ifEmpty { mac }, connected)
        }

        private fun fromService(): List<Bonded> {
            val mb = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java).invoke(null, "bluetooth_manager") as? IBinder
                ?: return emptyList()
            val mgr = Class.forName("android.bluetooth.IBluetoothManager\$Stub")
                .getMethod("asInterface", IBinder::class.java).invoke(null, mb) ?: return emptyList()
            val bt = mgr.javaClass.methods.firstOrNull { it.name == "getBluetooth" && it.parameterTypes.isEmpty() }
                ?.invoke(mgr) ?: return emptyList()
            val raw = bt.javaClass.methods.firstOrNull { it.name == "getBondedDevices" && it.parameterTypes.isEmpty() }
                ?.invoke(bt) ?: return emptyList()
            val devices = when (raw) {
                is Array<*> -> raw.toList()
                is Collection<*> -> raw.toList()
                else -> emptyList()
            }
            return devices.mapNotNull { d ->
                val dev = d as? BluetoothDevice ?: return@mapNotNull null
                val mac = AccessConf.mac(dev.address) ?: return@mapNotNull null
                Bonded(mac, dev.name ?: mac, isConnected(mac))
            }
        }

        private fun fromBtConfig(): List<Bonded> {
            val paths = listOf(
                "/data/misc/bluedroid/bt_config.conf",
                "/data/misc/bluetooth/bt_config.conf",
            )
            for (path in paths) {
                val f = File(path)
                val text = try { if (f.canRead()) f.readText() else null } catch (_: Throwable) { null }
                    ?: if (f.exists()) ShellSettings.run("cat", path) else null
                if (!text.isNullOrBlank()) {
                    val parsed = parseBtConfig(text)
                    if (parsed.isNotEmpty()) return parsed
                }
            }
            return emptyList()
        }
    }
}
