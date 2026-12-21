package com.shomer.core.access

import android.bluetooth.BluetoothDevice
import android.content.IntentFilter
import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.vehicle.CarHal
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Locks the car when the owner's phones walk away and unlocks when one comes back.
 *
 * - Live RSSI is read whenever at least one phone is selected, even with auto lock/unlock off and
 *   even while the car is on (so the dashboard can calibrate). Actions never run while the car is on
 *   or not standing in P.
 * - Several phones: any near phone can unlock; walk-away lock needs every selected phone away.
 * - Tesla-style guards: open door/trunk blocks lock; GPS safe zone blocks automatic unlock.
 * - Saved phones live in access.conf (name + enabled). Bluetooth being off does not hide or wipe them.
 */
class AccessModule : Module {
    override val id = "access"

    private lateinit var core: Core
    private lateinit var file: File
    @Volatile var conf = AccessConf.Conf()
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
        conf = AccessConf.load(file)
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
        val btOn = PhoneSignal.isOn()
        val lookup = PhoneSignal.bonded()
        val paired = JSONArray()
        for (d in lookup.devices) {
            paired.put(JSONObject().put("address", d.address).put("mac", d.address)
                .put("name", d.name).put("connected", d.connected))
        }
        val saved = JSONArray()
        val status = fleet.status().associateBy { it.first }
        for (p in c.saved) {
            val st = status[p.mac]
            val rssiNow = st?.third ?: signals[p.mac]?.last
            saved.put(JSONObject()
                .put("mac", p.mac).put("address", p.mac).put("name", p.name)
                .put("enabled", p.enabled)
                .put("connected", p.enabled && isConnected(p.mac))
                .put("near", st?.second == Proximity.Zone.NEAR)
                .put("rssi", rssiNow ?: JSONObject.NULL)
                .put("zone", st?.let { zoneHe(it.second) } ?: "לא ידוע"))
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
            .put("phones", paired).put("pairedPhones", paired).put("phoneStatus", phones)
            .put("savedPhones", saved)
            .put("bluetoothOn", btOn)
            .put("pairedUnavailable", !btOn || lookup.failed)
            .put("keepBluetoothParked", c.keepBluetoothParked)
            .put("events", AccessConf.proximityEvents(core.activity))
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

    private fun isConnected(addr: String): Boolean = PhoneSignal.isConnected(addr)

    private fun closeSignals() {
        signals.values.forEach { try { it.close() } catch (_: Throwable) {} }
        signals.clear()
    }

    /** Phones paired with the car, for the settings list. Empty when Bluetooth is off. */
    fun phones(): JSONArray {
        val a = JSONArray()
        for (d in PhoneSignal.bonded().devices) {
            a.put(JSONObject().put("address", d.address).put("name", d.name).put("connected", d.connected))
        }
        return a
    }

    fun enableBluetooth(): Boolean = PhoneSignal.enable()

    fun save(c: AccessConf.Conf) {
        val clean = AccessConf.sanitize(c)
        if (clean.phones != conf.phones) fleet.reset()
        conf = clean
        fleet.sync(clean.phones, clean.near, clean.away)
        AccessConf.save(file, clean)
        if (::fobRx.isInitialized) fobWorker.execute { fobApply() }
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

    /** Dashboard POST: missing keys keep the current value. phones/phone never wipe saved phones. */
    fun apply(b: JSONObject) {
        save(AccessConf.merge(conf, b))
    }

    companion object {
        private const val TAG = "Access"
        const val COOLDOWN_MS = 30_000L
    }
}
