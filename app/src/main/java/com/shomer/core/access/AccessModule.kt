package com.shomer.core.access

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.vehicle.CarContext
import com.shomer.core.vehicle.CarHal
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Properties

/**
 * Locks the car when the owner's phone walks away and unlocks it when the phone comes back (OverDrive's
 * "proximity lock"). The phone must be paired with the car (as for calls); nothing is installed on it.
 *
 * - Reads the phone's signal once a second only while it is connected; while it is not, the thread sleeps
 *   until Android says it connected again (no polling).
 * - Acts only with the car switched off and standing, at most once every [COOLDOWN_MS], and only when the
 *   driver's door reads the opposite state (never locks a locked car or unlocks an open one).
 * - Every action is reported on Telegram. Settings in state/access.conf.
 */
class AccessModule : Module {
    override val id = "access"

    data class Conf(val phone: String = "", val autoLock: Boolean = false, val autoUnlock: Boolean = false,
                    val near: Int = -12, val away: Int = -24, val keyLock: Boolean = false, val keyUnlock: Boolean = false)

    private lateinit var core: Core
    private lateinit var file: File
    @Volatile var conf = Conf()
        private set
    @Volatile private var running = false
    private var thread: Thread? = null
    private val wake = Object()
    private var receiver: BroadcastReceiver? = null
    private val prox = Proximity()
    private var signal: PhoneSignal? = null
    private var lastActionAt = 0L
    private val fob = KeyFob()
    private lateinit var fobRx: KeyFobReceiver
    private val fobWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "mod-access-fob").apply { isDaemon = true } }
    private var unsubVehicle: (() -> Unit)? = null
    val fobState get() = if (::fobRx.isInitialized) fobRx.reason else "—"
    val fobLast get() = when (fob.lastMask) { 4 -> "השלט התרחק"; 8 -> "השלט ליד הרכב"; else -> "" }
    @Volatile var lastAction = ""
        private set
    @Volatile var connected = false
        private set

    override fun start(core: Core) {
        this.core = core
        file = File(core.paths.state, "access.conf")
        conf = load()
        core.access = this
        running = true
        fobRx = KeyFobReceiver(File(core.paths.state, "keyfob.marker")) { m -> fobWorker.execute { onFob(m) } }
        fobWorker.execute { fobRx.cleanupLeftover(); fobApply() }
        unsubVehicle = core.vehicle.observe { fobWorker.execute { fobApply() } }
        try {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) { synchronized(wake) { wake.notifyAll() } }
            }
            CarContext.get()?.registerReceiver(r, IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED); addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            })
            receiver = r
        } catch (t: Throwable) { Log.w(TAG, "no Bluetooth broadcasts: ${t.message}") }
        thread = Thread({ loop() }, "mod-access").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        core.access = null
        unsubVehicle?.invoke(); unsubVehicle = null
        fobWorker.execute { fobRx.stop() }
        fobWorker.shutdown()
        try { receiver?.let { CarContext.get()?.unregisterReceiver(it) } } catch (_: Throwable) {}
        thread?.interrupt(); thread = null
        signal?.close(); signal = null
    }

    override fun detail() = when {
        conf.phone.isEmpty() && (conf.keyLock || conf.keyUnlock) -> "שלט: ${fobRx.reason}"
        conf.phone.isEmpty() -> "לא נבחר טלפון"
        !conf.autoLock && !conf.autoUnlock -> "כבוי"
        !connected -> "הטלפון לא מחובר"
        else -> "טלפון ${prox.median ?: "—"}dBm · ${zoneHe()}"
    }

    fun zoneHe() = when (prox.zone) { Proximity.Zone.NEAR -> "קרוב"; Proximity.Zone.AWAY -> "רחוק"; else -> "לא ידוע" }
    val rssi get() = prox.median

    private fun loop() {
        while (running) {
            try {
                val c = conf
                val active = c.phone.isNotEmpty() && (c.autoLock || c.autoUnlock)
                connected = active && isConnected(c.phone)
                if (!active) { sleepUntilWoken(60_000); continue }
                // While the car is on nothing is decided; start fresh at switch-off (the phone is inside then).
                if (core.vehicle.value.power.on) { prox.reset(); signal?.close(); signal = null; sleepUntilWoken(5_000); continue }
                if (!connected) {
                    // Count the loss (that's how a walk-away is seen), then wait for a reconnect broadcast.
                    handle(prox.observe(now(), null))
                    signal?.close(); signal = null
                    sleepUntilWoken(if (prox.zone == Proximity.Zone.NEAR) 1_000 else 30_000)
                    continue
                }
                val s = signal ?: PhoneSignal(c.phone).also { signal = it }
                handle(prox.observe(now(), s.read()))
                Thread.sleep(1_000)
            } catch (_: InterruptedException) {
            } catch (t: Throwable) { Log.w(TAG, "loop: ${t.message}"); try { Thread.sleep(5_000) } catch (_: InterruptedException) {} }
        }
    }

    private fun handle(e: Proximity.Event) {
        if (e == Proximity.Event.NONE) return
        Log.i(TAG, "phone ${if (e == Proximity.Event.ARRIVAL) "arrived" else "left"} (median ${prox.median})")
        val v = core.vehicle.value
        if (v.power.on || v.speedKmh > 0) return
        val t = now()
        if (t - lastActionAt < COOLDOWN_MS) return
        val door = CarHal.driverDoor()
        when (e) {
            Proximity.Event.DEPARTURE -> if (conf.autoLock && door != 2) {
                lastActionAt = t
                val ok = CarHal.lock()
                if (ok) fobWorker.execute { fob.lockedByUs(now()) }
                lastAction = if (ok) "ננעל כשהתרחקת" else "ניסיון נעילה נכשל"
                core.notifier?.send(if (ok) "🔒 הרכב ננעל כשהתרחקת" else "⚠️ ניסיתי לנעול את הרכב כשהתרחקת, והוא לא קיבל את הפקודה")
                core.emit("auto_lock")
            }
            Proximity.Event.ARRIVAL -> if (conf.autoUnlock && door != 1) {
                lastActionAt = t
                val ok = CarHal.unlock()
                lastAction = if (ok) "נפתח כשהתקרבת" else "ניסיון פתיחה נכשל"
                core.notifier?.send(if (ok) "🔓 הרכב נפתח כשהתקרבת" else "⚠️ ניסיתי לפתוח את הרכב כשהתקרבת, והוא לא נפתח")
                core.emit("auto_unlock")
            }
            else -> {}
        }
    }

    // ---------- key fob ----------

    /** Listen to the fob only while the car is off and the owner turned it on (worker thread). */
    private fun fobApply() {
        val want = running && (conf.keyLock || conf.keyUnlock) && !core.vehicle.value.power.on
        if (want && !fobRx.active) { fob.reset(); fobRx.start() }
        else if (!want && fobRx.active) fobRx.stop()
    }

    private fun onFob(mask: Int) {
        val v = core.vehicle.value
        if (v.power.on || v.speedKmh > 0) return
        val t = now()
        val act = fob.observe(t, mask, CarHal.driverDoor())
        Log.i(TAG, "key fob mask $mask → $act")
        val allowed = (act == KeyFob.Action.LOCK && conf.keyLock) || (act == KeyFob.Action.UNLOCK && conf.keyUnlock)
        if (!allowed || t - lastActionAt < COOLDOWN_MS) return
        lastActionAt = t
        if (act == KeyFob.Action.LOCK) {
            val ok = CarHal.lock()
            if (ok) fob.lockedByUs(now())
            lastAction = if (ok) "ננעל כשהמפתח התרחק" else "ניסיון נעילה נכשל"
            core.notifier?.send(if (ok) "🔒 הרכב ננעל כשהמפתח התרחק" else "⚠️ המפתח התרחק אבל הרכב לא קיבל את פקודת הנעילה")
            core.emit("auto_lock")
        } else {
            val ok = CarHal.unlock()
            lastAction = if (ok) "נפתח כשהמפתח התקרב" else "ניסיון פתיחה נכשל"
            core.notifier?.send(if (ok) "🔓 הרכב נפתח כשהמפתח התקרב" else "⚠️ המפתח התקרב אבל הרכב לא נפתח")
            core.emit("auto_unlock")
        }
    }

    private fun sleepUntilWoken(ms: Long) = synchronized(wake) { wake.wait(ms) }
    private fun now() = android.os.SystemClock.elapsedRealtime()

    private fun isConnected(addr: String): Boolean = try {
        val d = BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(addr)
        d != null && (d.javaClass.getMethod("isConnected").invoke(d) as? Boolean == true)
    } catch (_: Throwable) { false }

    /** Phones paired with the car, for the settings list. */
    fun phones(): JSONArray {
        val a = JSONArray()
        try {
            BluetoothAdapter.getDefaultAdapter()?.bondedDevices?.forEach { d ->
                a.put(JSONObject().put("address", d.address).put("name", d.name ?: d.address).put("connected", isConnected(d.address)))
            }
        } catch (t: Throwable) { Log.w(TAG, "paired list: ${t.message}") }
        return a
    }

    fun save(c: Conf) {
        val clean = c.copy(near = c.near.coerceIn(-60, 10), away = c.away.coerceIn(-100, c.near.coerceIn(-60, 10) - 4),
            phone = c.phone.takeIf { Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}").matches(it) }?.uppercase() ?: "")
        if (clean.phone != conf.phone) prox.reset()
        conf = clean
        prox.near = clean.near; prox.away = clean.away
        file.writeText("phone=${clean.phone}\nauto_lock=${clean.autoLock}\nauto_unlock=${clean.autoUnlock}\nnear=${clean.near}\naway=${clean.away}\n" +
            "key_lock=${clean.keyLock}\nkey_unlock=${clean.keyUnlock}\n")
        fobWorker.execute { fobApply() }
        synchronized(wake) { wake.notifyAll() }
    }

    private fun load(): Conf {
        val p = Properties().apply { try { file.inputStream().use { load(it) } } catch (_: Throwable) {} }
        val d = Conf()
        return Conf(p.getProperty("phone") ?: "", p.getProperty("auto_lock")?.toBoolean() ?: d.autoLock,
            p.getProperty("auto_unlock")?.toBoolean() ?: d.autoUnlock,
            p.getProperty("near")?.toIntOrNull() ?: d.near, p.getProperty("away")?.toIntOrNull() ?: d.away,
            p.getProperty("key_lock")?.toBoolean() ?: false, p.getProperty("key_unlock")?.toBoolean() ?: false)
            .also { prox.near = it.near; prox.away = it.away }
    }

    companion object {
        private const val TAG = "Access"
        const val COOLDOWN_MS = 30_000L
    }
}
