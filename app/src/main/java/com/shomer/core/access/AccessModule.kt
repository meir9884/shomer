package com.shomer.core.access

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.IntentFilter
import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.vehicle.CarHal
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Properties

/**
 * Locks the car when the owner's phones walk away and unlocks when one comes back.
 *
 * - Live RSSI is read whenever at least one phone is selected, even with auto lock/unlock off and
 *   even while the car is on (so the dashboard can calibrate). Actions never run while the car is on
 *   or not standing in P.
 * - Several phones: any near phone can unlock; walk-away lock needs every selected phone away.
 * - Tesla-style guards: open door/trunk blocks lock; GPS safe zone blocks automatic unlock.
 */
class AccessModule : Module {
    override val id = "access"

    data class Conf(
        val phones: List<String> = emptyList(),
        val autoLock: Boolean = false, val autoUnlock: Boolean = false,
        val near: Int = -12, val away: Int = -24,
        val keyLock: Boolean = false, val keyUnlock: Boolean = false,
        val safeZoneEnabled: Boolean = false,
        val safeZoneLat: Double = 0.0, val safeZoneLon: Double = 0.0, val safeZoneRadiusM: Int = 100,
        val approachMirrors: Boolean = false, val approachFlash: Boolean = false, val approachTelegram: Boolean = true,
        val leaveMirrors: Boolean = false, val leaveWindows: Boolean = false, val leaveSentry: Boolean = false,
        val leaveTelegram: Boolean = true,
    ) {
        val phone: String get() = phones.firstOrNull() ?: ""
        val watching: Boolean get() = phones.isNotEmpty()
        val acting: Boolean get() = watching && (autoLock || autoUnlock)
    }

    private lateinit var core: Core
    private lateinit var file: File
    @Volatile var conf = Conf()
        private set
    @Volatile private var running = false
    private var thread: Thread? = null
    private val wake = Object()
    private var receiver: com.shomer.core.SystemBroadcasts? = null
    private val fleet = PhoneFleet()
    private val signals = HashMap<String, PhoneSignal>()
    private val cool = Cooldowns(COOLDOWN_MS)
    private val fob = KeyFob()
    private lateinit var fobRx: KeyFobReceiver
    private val fobWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "mod-access-fob").apply { isDaemon = true } }
    private var unsubVehicle: (() -> Unit)? = null
    private var lastPowerOn: Boolean? = null
    @Volatile private var pendingLock = false
    /** A door opened since the car was switched off (someone got out). Reset whenever the car is on. */
    @Volatile private var exitSeen = false
    @Volatile private var pendingLockSource = "phone"
    val fobState get() = if (::fobRx.isInitialized) fobRx.reason else "—"
    val fobLast get() = when (fob.lastMask) { 4 -> "השלט התרחק"; 8 -> "השלט ליד הרכב"; else -> "" }
    @Volatile var lastAction = ""
        private set
    @Volatile var connected = false
        private set
    @Volatile var rawRssi: Int? = null
        private set

    override fun start(core: Core) {
        this.core = core
        file = File(core.paths.state, "access.conf")
        conf = load()
        fleet.sync(conf.phones, conf.near, conf.away)
        core.access = this
        running = true
        fobRx = KeyFobReceiver(File(core.paths.state, "keyfob.marker")) { m, buf -> fobWorker.execute { onFob(m, buf) } }
        fobWorker.execute { fobRx.cleanupLeftover(); fobApply() }
        unsubVehicle = core.vehicle.observe { v ->
            fobWorker.execute { fobApply() }
            val on = v.power.on
            val was = lastPowerOn
            lastPowerOn = on
            if (was == true && !on) {
                fleet.carryNear(now())
                Log.i(TAG, "car off: carrying NEAR for ${Proximity.CARRY_MS / 1000}s if a phone was here")
            }
            synchronized(wake) { wake.notifyAll() }
        }
        try {
            receiver = com.shomer.core.SystemBroadcasts(IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED); addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            }) { synchronized(wake) { wake.notifyAll() } }
        } catch (t: Throwable) { Log.w(TAG, "no Bluetooth broadcasts: ${t.message}") }
        thread = Thread({ loop() }, "mod-access").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        core.access = null
        unsubVehicle?.invoke(); unsubVehicle = null
        fobWorker.execute { fobRx.stop() }
        fobWorker.shutdown()
        receiver?.close(); receiver = null
        thread?.interrupt(); thread = null
        closeSignals()
    }

    override fun detail() = when {
        !conf.watching && (conf.keyLock || conf.keyUnlock) -> "שלט: ${fobRx.reason}"
        !conf.watching -> "לא נבחר טלפון"
        !connected -> "הטלפון לא מחובר"
        else -> "טלפון ${fleet.median ?: "—"}dBm · ${zoneHe()}"
    }

    fun zoneHe() = when (fleet.zone) { Proximity.Zone.NEAR -> "קרוב"; Proximity.Zone.AWAY -> "רחוק"; else -> "לא ידוע" }
    val rssi get() = fleet.median

    fun snapshot(): JSONObject {
        val c = conf
        val doors = CarHal.anyDoorOpen()
        val trunk = CarHal.trunkOpen()
        val v = core.vehicle.value
        val phones = JSONArray()
        for ((addr, zone, med) in fleet.status()) {
            phones.put(JSONObject().put("address", addr).put("connected", isConnected(addr))
                .put("zone", zoneHe(zone)).put("medianRssi", med ?: JSONObject.NULL)
                .put("rawRssi", signals[addr]?.last ?: JSONObject.NULL))
        }
        return JSONObject()
            .put("phone", c.phone).put("phonesSelected", JSONArray(c.phones))
            .put("autoLock", c.autoLock).put("autoUnlock", c.autoUnlock)
            .put("near", c.near).put("away", c.away)
            .put("connected", connected).put("rssi", rssi)
            .put("rawRssi", rawRssi ?: JSONObject.NULL).put("medianRssi", rssi ?: JSONObject.NULL)
            .put("zone", zoneHe()).put("last", lastAction)
            .put("carPower", v.power.on).put("gear", v.gear.label).put("speed", v.speedKmh)
            .put("doorsClosed", doors?.not() ?: JSONObject.NULL)
            .put("trunkClosed", trunk?.not() ?: JSONObject.NULL)
            .put("inSafeZone", inSafeZone())
            .put("safeZoneEnabled", c.safeZoneEnabled)
            .put("safeZoneLat", c.safeZoneLat).put("safeZoneLon", c.safeZoneLon)
            .put("safeZoneRadiusM", c.safeZoneRadiusM)
            .put("phones", phones()).put("phoneStatus", phones)
            .put("keyLock", c.keyLock).put("keyUnlock", c.keyUnlock)
            .put("fob", fobState).put("fobLast", fobLast)
            .put("approachMirrors", c.approachMirrors).put("approachFlash", c.approachFlash)
            .put("approachTelegram", c.approachTelegram)
            .put("leaveMirrors", c.leaveMirrors).put("leaveWindows", c.leaveWindows)
            .put("leaveSentry", c.leaveSentry).put("leaveTelegram", c.leaveTelegram)
    }

    private fun zoneHe(z: Proximity.Zone) = when (z) {
        Proximity.Zone.NEAR -> "קרוב"; Proximity.Zone.AWAY -> "רחוק"; else -> "לא ידוע"
    }

    private fun loop() {
        while (running) {
            try {
                val c = conf
                if (!c.watching) {
                    connected = false; rawRssi = null
                    closeSignals()
                    sleepUntilWoken(60_000)
                    continue
                }
                var anyConn = false
                var lastRaw: Int? = null
                var event = Proximity.Event.NONE
                val t = now()
                for (addr in c.phones) {
                    val conn = isConnected(addr)
                    if (conn) anyConn = true
                    val rssi = if (conn) {
                        val s = signals.getOrPut(addr) { PhoneSignal(addr) }
                        s.read().also { if (it != null) lastRaw = it }
                    } else {
                        signals.remove(addr)?.close()
                        null
                    }
                    val e = fleet.observe(addr, t, rssi)
                    if (e != Proximity.Event.NONE) event = e
                }
                connected = anyConn
                rawRssi = lastRaw
                val carOn = core.vehicle.value.power.on
                if (carOn) exitSeen = false
                else if (!exitSeen && CarHal.anyDoorOpen() == true) { exitSeen = true; Log.i(TAG, "door opened after switch-off: walk-away lock armed") }
                if (!carOn) {
                    if (event != Proximity.Event.NONE) handle(event)
                    retryPendingLock()
                }
                if (!anyConn && fleet.zone != Proximity.Zone.NEAR && !carOn) sleepUntilWoken(if (c.acting) 5_000 else 2_000)
                else Thread.sleep(1_000)
            } catch (_: InterruptedException) {
            } catch (t: Throwable) { Log.w(TAG, "loop: ${t.message}"); try { Thread.sleep(5_000) } catch (_: InterruptedException) {} }
        }
    }

    private fun handle(e: Proximity.Event) {
        if (e == Proximity.Event.NONE) return
        val approach = e == Proximity.Event.ARRIVAL
        Log.i(TAG, "phones ${if (approach) "arrived" else "left"} (median ${fleet.median})")
        log(if (approach) "approach" else "leave", "phone", fleet.median, zoneHe())
        val v = core.vehicle.value
        if (!AccessGuard.carReady(v.power, v.gear, v.speedKmh)) {
            if (!approach) skipAutoLock("phone", AccessGuard.autoLockSkip(v.power, v.gear, v.speedKmh, false, false) ?: "blocked_inside")
            return
        }
        if (approach) doApproach("phone") else doLeave("phone")
    }

    private fun doApproach(source: String) {
        val t = now()
        val kind = if (source == "fob") Cooldowns.Kind.FOB_UNLOCK else Cooldowns.Kind.PHONE_UNLOCK
        if (!cool.ready(kind, t)) return
        val c = conf
        val wantUnlock = if (source == "fob") c.keyUnlock else c.autoUnlock
        if (wantUnlock && inSafeZone()) {
            log("blocked_safe_zone", source, fleet.median, "באזור הבטוח לא פותחים אוטומטית")
            lastAction = "הפתיחה נחסמה: הרכב באזור הבטוח"
        } else if (wantUnlock && CarHal.driverDoor() != 1) {
            cool.mark(kind, t)
            val ok = CarHal.unlock()
            lastAction = if (ok) (if (source == "fob") "נפתח כשהמפתח התקרב" else "נפתח כשהתקרבת") else "ניסיון פתיחה נכשל"
            log("auto_unlock", source, fleet.median, lastAction, ok)
            if (c.approachTelegram) core.notifier?.send(
                if (ok) "🔓 הרכב נפתח כשהתקרבת" else "⚠️ ניסיתי לפתוח את הרכב כשהתקרבת, והוא לא נפתח")
            if (ok) core.emit("auto_unlock")
        }
        extrasApproach()
    }

    private fun doLeave(source: String) {
        if (source == "phone" && !fleet.allAway()) return
        if (source == "fob" && fleet.anyNear()) {
            log("leave", "fob", fleet.median, "הטלפון עדיין ליד הרכב — לא נועלים")
            return
        }
        val t = now()
        val kind = if (source == "fob") Cooldowns.Kind.FOB_LOCK else Cooldowns.Kind.PHONE_LOCK
        if (!cool.ready(kind, t)) return
        val v = core.vehicle.value
        val doorsKnown = CarHal.doorsFullyKnown()
        val doors = if (doorsKnown) CarHal.anyDoorOpen() else null
        val trunk = CarHal.trunkOpen()
        val skip = AccessGuard.autoLockSkip(v.power, v.gear, v.speedKmh, doors, trunk)
        if (skip != null) {
            skipAutoLock(source, skip)
            if (skip == "blocked_door_open" || skip == "blocked_door_unknown") {
                pendingLock = true
                pendingLockSource = source
            }
            return
        }
        if (!AccessGuard.exitObserved(exitSeen)) {
            // Still sitting inside (or the link just dropped at switch-off): wait for a door to open and close.
            skipAutoLock(source, "blocked_no_exit")
            pendingLock = true
            pendingLockSource = source
            return
        }
        val c = conf
        val wantLock = if (source == "fob") c.keyLock else c.autoLock
        if (wantLock && CarHal.driverDoor() != 2) {
            cool.mark(kind, t)
            val ok = CarHal.lock()
            if (ok) fobWorker.execute { fob.lockedByUs(now()) }
            lastAction = if (ok) (if (source == "fob") "ננעל כשהמפתח התרחק" else "ננעל כשהתרחקת") else "ניסיון נעילה נכשל"
            log("auto_lock", source, fleet.median, lastAction, ok)
            val tg = if (source == "fob") true else c.leaveTelegram
            if (tg) core.notifier?.send(if (ok) "🔒 הרכב ננעל כשהתרחקת" else "⚠️ ניסיתי לנעול את הרכב כשהתרחקת, והוא לא קיבל את הפקודה")
            if (ok) core.emit("auto_lock")
        }
        extrasLeave()
        pendingLock = false
    }

    private fun retryPendingLock() {
        if (!pendingLock) return
        val v = core.vehicle.value
        val doors = if (CarHal.doorsFullyKnown()) CarHal.anyDoorOpen() else null
        val skip = AccessGuard.autoLockSkip(v.power, v.gear, v.speedKmh, doors, CarHal.trunkOpen())
        if (skip == "blocked_inside") { pendingLock = false; return }
        if (skip != null) return
        if (!exitSeen) return
        if (pendingLockSource == "phone" && !fleet.allAway()) { pendingLock = false; return }
        if (pendingLockSource == "fob" && fleet.anyNear()) { pendingLock = false; return }
        doLeave(pendingLockSource)
    }

    private fun skipAutoLock(source: String, reason: String) {
        val he = AccessGuard.autoLockSkipHe(reason)
        log(reason, source, fleet.median, he)
        lastAction = "הנעילה האוטומטית דולגה: $he"
    }

    private fun extrasApproach() {
        if (!parked()) return
        val c = conf
        if (c.approachMirrors) runCtrl("mirrors_unfold", "phone")
        if (c.approachFlash) runCtrl("flash", "phone")
    }

    private fun extrasLeave() {
        if (!parked()) return
        val c = conf
        if (c.leaveMirrors) runCtrl("mirrors_fold", "phone")
        if (c.leaveWindows) runCtrl("windows_close", "phone")
        if (c.leaveSentry) {
            core.recorder?.setSentry(true)
            log("control", "phone", fleet.median, "Sentry הופעל")
        }
    }

    private fun runCtrl(action: String, source: String) {
        val res = core.controls.run(action)
        log("control", source, fleet.median, res.message, res.ok)
    }

    private fun parked(): Boolean {
        val v = core.vehicle.value
        return AccessGuard.carReady(v.power, v.gear, v.speedKmh)
    }

    private fun inSafeZone(): Boolean {
        val c = conf
        val f = core.location.value
        return AccessGuard.inSafeZone(c.safeZoneEnabled, c.safeZoneLat, c.safeZoneLon, c.safeZoneRadiusM, f?.lat, f?.lon)
    }

    // ---------- key fob ----------

    /** Listen while the car is off and any access feature that needs CAN 384 is on. */
    private fun fobApply() {
        val want = running && !core.vehicle.value.power.on &&
            (conf.keyLock || conf.keyUnlock || conf.acting)
        if (want && !fobRx.active) { fob.reset(); fobRx.start() }
        else if (!want && fobRx.active) fobRx.stop()
    }

    private fun onFob(mask: Int, frame: ByteArray?) {
        when (KeyFob.ownerUnlock(frame)) {
            KeyFob.OwnerUnlock.HANDLE -> log("handle_unlock", "handle", null, "פתיחה בידית הדלת")
            KeyFob.OwnerUnlock.KEY_BUTTON -> log("key_button_unlock", "key_button", null, "פתיחה בכפתור השלט")
            null -> {}
        }
        if (mask == 4) log("fob_away", "fob", null, "השלט התרחק")
        if (mask == 8) log("fob_near", "fob", null, "השלט ליד הרכב")
        val v = core.vehicle.value
        if (!AccessGuard.carReady(v.power, v.gear, v.speedKmh)) {
            if (mask == 4) skipAutoLock("fob", "blocked_inside")
            return
        }
        val t = now()
        val act = fob.observe(t, mask, CarHal.driverDoor())
        Log.i(TAG, "key fob mask $mask → $act")
        when (act) {
            KeyFob.Action.LOCK -> doLeave("fob")
            KeyFob.Action.UNLOCK -> doApproach("fob")
            else -> {}
        }
    }

    private fun log(event: String, source: String, rssi: Int?, detail: String, ok: Boolean = true) {
        try { core.activity.append(event, source, rssi, detail, ok) } catch (_: Throwable) {}
    }

    private fun sleepUntilWoken(ms: Long) = synchronized(wake) { wake.wait(ms) }
    private fun now() = android.os.SystemClock.elapsedRealtime()

    private fun isConnected(addr: String): Boolean = try {
        val d = BluetoothAdapter.getDefaultAdapter()?.getRemoteDevice(addr)
        d != null && (d.javaClass.getMethod("isConnected").invoke(d) as? Boolean == true)
    } catch (_: Throwable) { false }

    private fun closeSignals() {
        signals.values.forEach { try { it.close() } catch (_: Throwable) {} }
        signals.clear()
    }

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
        val mac = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")
        val phones = c.phones.map { it.uppercase() }.filter { mac.matches(it) }.distinct()
        val near = c.near.coerceIn(-60, 10)
        val clean = c.copy(
            phones = phones, near = near, away = c.away.coerceIn(-100, near - 4),
            safeZoneRadiusM = c.safeZoneRadiusM.coerceIn(20, 2_000),
        )
        if (clean.phones != conf.phones) fleet.reset()
        conf = clean
        fleet.sync(clean.phones, clean.near, clean.away)
        file.writeText(buildString {
            append("phone=${clean.phone}\n")
            append("phones=${clean.phones.joinToString(",")}\n")
            append("auto_lock=${clean.autoLock}\nauto_unlock=${clean.autoUnlock}\n")
            append("near=${clean.near}\naway=${clean.away}\n")
            append("key_lock=${clean.keyLock}\nkey_unlock=${clean.keyUnlock}\n")
            append("safe_zone=${clean.safeZoneEnabled}\n")
            append("safe_lat=${clean.safeZoneLat}\nsafe_lon=${clean.safeZoneLon}\nsafe_radius=${clean.safeZoneRadiusM}\n")
            append("approach_mirrors=${clean.approachMirrors}\napproach_flash=${clean.approachFlash}\n")
            append("approach_telegram=${clean.approachTelegram}\n")
            append("leave_mirrors=${clean.leaveMirrors}\nleave_windows=${clean.leaveWindows}\n")
            append("leave_sentry=${clean.leaveSentry}\nleave_telegram=${clean.leaveTelegram}\n")
        })
        fobWorker.execute { fobApply() }
        synchronized(wake) { wake.notifyAll() }
    }

    /** Capture the current median into near or away. */
    fun calibrate(which: String): Boolean {
        val m = fleet.median ?: return false
        val c = conf
        save(if (which == "away") c.copy(away = m) else c.copy(near = m))
        return true
    }

    fun setSafeZoneHere(): Boolean {
        val f = core.location.value ?: return false
        save(conf.copy(safeZoneEnabled = true, safeZoneLat = f.lat, safeZoneLon = f.lon))
        return true
    }

    /** Dashboard POST: missing keys keep the current value. */
    fun apply(b: JSONObject) {
        val c = conf
        val phones = when {
            b.has("phones") -> {
                val a = b.optJSONArray("phones") ?: JSONArray()
                (0 until a.length()).map { a.optString(it) }
            }
            b.has("phone") -> listOfNotNull(b.optString("phone").takeIf { it.isNotEmpty() })
            else -> c.phones
        }
        save(c.copy(
            phones = phones,
            autoLock = b.optBoolean("autoLock", c.autoLock),
            autoUnlock = b.optBoolean("autoUnlock", c.autoUnlock),
            near = b.optInt("near", c.near), away = b.optInt("away", c.away),
            keyLock = b.optBoolean("keyLock", c.keyLock), keyUnlock = b.optBoolean("keyUnlock", c.keyUnlock),
            safeZoneEnabled = b.optBoolean("safeZoneEnabled", c.safeZoneEnabled),
            safeZoneLat = b.optDouble("safeZoneLat", c.safeZoneLat),
            safeZoneLon = b.optDouble("safeZoneLon", c.safeZoneLon),
            safeZoneRadiusM = b.optInt("safeZoneRadiusM", c.safeZoneRadiusM),
            approachMirrors = b.optBoolean("approachMirrors", c.approachMirrors),
            approachFlash = b.optBoolean("approachFlash", c.approachFlash),
            approachTelegram = b.optBoolean("approachTelegram", c.approachTelegram),
            leaveMirrors = b.optBoolean("leaveMirrors", c.leaveMirrors),
            leaveWindows = b.optBoolean("leaveWindows", c.leaveWindows),
            leaveSentry = b.optBoolean("leaveSentry", c.leaveSentry),
            leaveTelegram = b.optBoolean("leaveTelegram", c.leaveTelegram),
        ))
    }

    private fun load(): Conf {
        val p = Properties().apply { try { file.inputStream().use { load(it) } } catch (_: Throwable) {} }
        val d = Conf()
        val listed = p.getProperty("phones")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val single = p.getProperty("phone") ?: ""
        val phones = (listed.ifEmpty { listOfNotNull(single.takeIf { it.isNotEmpty() }) }).map { it.uppercase() }
        return Conf(
            phones = phones,
            autoLock = p.getProperty("auto_lock")?.toBoolean() ?: d.autoLock,
            autoUnlock = p.getProperty("auto_unlock")?.toBoolean() ?: d.autoUnlock,
            near = p.getProperty("near")?.toIntOrNull() ?: d.near,
            away = p.getProperty("away")?.toIntOrNull() ?: d.away,
            keyLock = p.getProperty("key_lock")?.toBoolean() ?: false,
            keyUnlock = p.getProperty("key_unlock")?.toBoolean() ?: false,
            safeZoneEnabled = p.getProperty("safe_zone")?.toBoolean() ?: false,
            safeZoneLat = p.getProperty("safe_lat")?.toDoubleOrNull() ?: 0.0,
            safeZoneLon = p.getProperty("safe_lon")?.toDoubleOrNull() ?: 0.0,
            safeZoneRadiusM = p.getProperty("safe_radius")?.toIntOrNull() ?: 100,
            approachMirrors = p.getProperty("approach_mirrors")?.toBoolean() ?: false,
            approachFlash = p.getProperty("approach_flash")?.toBoolean() ?: false,
            approachTelegram = p.getProperty("approach_telegram")?.toBoolean() ?: true,
            leaveMirrors = p.getProperty("leave_mirrors")?.toBoolean() ?: false,
            leaveWindows = p.getProperty("leave_windows")?.toBoolean() ?: false,
            leaveSentry = p.getProperty("leave_sentry")?.toBoolean() ?: false,
            leaveTelegram = p.getProperty("leave_telegram")?.toBoolean() ?: true,
        )
    }

    companion object {
        private const val TAG = "Access"
        const val COOLDOWN_MS = 30_000L
    }
}
