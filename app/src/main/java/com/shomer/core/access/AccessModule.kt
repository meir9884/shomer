package com.shomer.core.access

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.IntentFilter
import com.shomer.core.vehicle.Gear
import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.vehicle.CarHal
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Result of a dashboard action (connect, calibrate) that the UI shows in Hebrew. */
data class AccessReply(val ok: Boolean, val message: String)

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
    private var lastRadioTry = -1L
    /** A real walk-away happened since the car was switched off: only then may an approach unlock. */
    @Volatile private var leftSinceOff = false
    /** No switch-on seen yet by this core: it may have started in the middle of a parking. */
    private var startedWhileOff = true
    private var lastReconnectLog = -1L
    private var lastReconnectWait = 0L
    private var radioBackAt = 0L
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
    /** An approach that came inside the unlock cooldown; done as soon as it ends if a phone is still near. */
    @Volatile private var pendingUnlock = false
    @Volatile private var lockTries = 0
    /** The car was locked after switch-off, by anyone: the owner is outside even if no door was seen opening. */
    @Volatile private var lockedSinceOff = false
    private var seenUnlocked = false
    private var offAt = -1L
    private var unlockTries = 0
    /** A saved phone was on the link since the car was last switched on. */
    @Volatile private var phoneSeen = false
    val fobState get() = if (::fobRx.isInitialized) fobRx.reason else "—"
    val fobLast get() = when (fob.lastMask) { 4 -> "השלט התרחק"; 8 -> "השלט ליד הרכב"; else -> "" }
    @Volatile var lastAction = ""
        private set
    @Volatile var connected = false
        private set
    @Volatile var rawRssi: Int? = null
        private set
    @Volatile private var focusMac: String? = null
    @Volatile private var focusMed: Int? = null
    @Volatile private var focusConnected = false
    @Volatile private var requestedFocus: String? = null
    @Volatile var connectMessage: String = ""
        private set
    @Volatile private var live: Map<String, Live> = emptyMap()
    private val trace = RssiTrace()
    private val preview = Proximity()
    private val reconnect = PhoneReconnect()
    private val hfp = HfpHeadset(::btContext)

    private data class Live(val connected: Boolean, val raw: Int?, val med: Int?)

    override fun start(core: Core) {
        this.core = core
        file = File(core.paths.state, "access.conf")
        PhoneSignal.viaApp = { app("bluetoothOn")?.getBoolean("ok") == true }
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
            if (was == false && on) phoneSeen = false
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
        hfp.close()
    }

    /** Parked tick and Bluetooth broadcasts wake the sampler so RSSI starts as soon as a phone links. */
    fun poke() = synchronized(wake) { wake.notifyAll() }

    override fun detail() = when {
        !conf.watching && (conf.keyLock || conf.keyUnlock) -> "שלט: ${fobRx.reason}"
        !conf.watching && conf.saved.isNotEmpty() -> "הטלפון השמור כבוי לקרבה"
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
                .put("rawRssi", live[addr]?.raw ?: JSONObject.NULL))
        }
        val btOn = PhoneSignal.isOn()
        val lookup = PhoneSignal.bonded()
        val paired = JSONArray()
        for (d in lookup.devices) {
            val lv = live[d.address]
            val conn = d.connected || lv?.connected == true
            paired.put(JSONObject().put("address", d.address).put("mac", d.address)
                .put("name", d.name).put("connected", conn)
                .put("rssi", lv?.raw ?: JSONObject.NULL)
                .put("medianRssi", lv?.med ?: JSONObject.NULL))
        }
        val saved = JSONArray()
        val status = fleet.status().associateBy { it.first }
        for (p in c.saved) {
            val st = status[p.mac]
            val lv = live[p.mac]
            val rssiNow = lv?.raw ?: st?.third
            val conn = lv?.connected == true || isConnected(p.mac)
            saved.put(JSONObject()
                .put("mac", p.mac).put("address", p.mac).put("name", p.name)
                .put("enabled", p.enabled)
                .put("connected", conn)
                .put("near", st?.second == Proximity.Zone.NEAR)
                .put("rssi", rssiNow ?: JSONObject.NULL)
                .put("medianRssi", (lv?.med ?: st?.third) ?: JSONObject.NULL)
                .put("zone", st?.let { zoneHe(it.second) } ?: "לא ידוע"))
        }
        val shownMed = focusMed ?: rssi
        val shownRaw = rawRssi
        return JSONObject()
            .put("phone", c.phone).put("phonesSelected", JSONArray(c.phones))
            .put("autoLock", c.autoLock).put("autoUnlock", c.autoUnlock)
            .put("near", c.near).put("away", c.away)
            .put("connected", connected || focusConnected).put("rssi", shownMed ?: JSONObject.NULL)
            .put("rawRssi", shownRaw ?: JSONObject.NULL).put("medianRssi", shownMed ?: JSONObject.NULL)
            .put("zone", zoneHe())
            .put("signalZone", SignalZone.of(focusConnected, focusMed, c.near, c.away))
            .put("focus", focusMac ?: JSONObject.NULL)
            .put("rssiHistory", trace.toJson())
            .put("connectMessage", connectMessage)
            .put("thresholdWarning", AccessConf.thresholdWarning(c.near, c.away) ?: JSONObject.NULL)
            .put("last", lastAction)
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
                val sleep = tick()
                if (sleep <= 1_000L) Thread.sleep(sleep) else sleepUntilWoken(sleep)
            } catch (_: InterruptedException) {
            } catch (t: Throwable) { Log.w(TAG, "loop: ${t.message}"); try { Thread.sleep(5_000) } catch (_: InterruptedException) {} }
        }
    }

    /**
     * One sample. Saved phones feed the lock decision. Any connected paired phone is also
     * read, even before it is saved, so the chart has a signal as soon as the link is up.
     * Returns how long to wait before the next sample.
     */
    private fun tick(): Long {
        val c = conf
        val t = now()
        val wall = System.currentTimeMillis()
        val v = core.vehicle.value
        val bonded = try { PhoneSignal.bonded().devices } catch (_: Throwable) { emptyList() }
        val paired = bonded.mapNotNull { AccessConf.mac(it.address) }.toSet()
        val connectedNow = LinkedHashSet<String>()
        for (d in bonded) if (d.connected) AccessConf.mac(d.address)?.let { connectedNow += it }
        for (p in c.saved) if (isConnected(p.mac)) connectedNow += p.mac
        try { hfp.connectedAddresses().forEach { connectedNow += it } } catch (_: Throwable) {}

        autoPick(c, v.power.on, bonded, connectedNow)

        phoneAudioTick(c, v.power.on, connectedNow, t)

        val allow = PhoneReconnect.autoAllowed(v.power.on, v.gear == Gear.P, v.speedKmh)
        if (c.phones.isNotEmpty()) {
            val d = reconnect.decide(t, c.phones, connectedNow, allow, explicit = null)
            when (d.action) {
                PhoneReconnect.Action.ATTEMPT -> {
                    val addr = d.address
                    if (addr != null) {
                        val ok = try {
                            app("phoneConnect", android.os.Bundle().apply { putString("address", addr) })?.getBoolean("ok") == true ||
                                hfp.connect(addr)
                        } catch (e: Throwable) {
                            Log.w(TAG, "reconnect: ${e.message}"); false
                        }
                        val wait = reconnect.noteAttempt(t)
                        if (wait != lastReconnectWait || t - lastReconnectLog >= RECONNECT_LOG_MS) {
                            lastReconnectWait = wait; lastReconnectLog = t
                            Log.i(TAG, "hfp reconnect $addr -> $ok (next ${wait}ms)")
                        }
                        if (ok) requestedFocus = addr
                    }
                }
                PhoneReconnect.Action.ALREADY -> reconnect.noteConnected()
                else -> {}
            }
        }

        val rssiNow = HashMap<String, Int?>()
        for (addr in connectedNow) rssiNow[addr] = readRssi(addr)
        for (k in signals.keys.filter { it.uppercase() !in connectedNow }) signals.remove(k)?.close()

        // BYD switches the radio off at ACC-OFF. Switch it straight back on (OverDrive re-checks every
        // second) so the phone can re-link for the walk-away lock and the unlock on return. While the
        // radio is off or just came back, a silent phone means "no radio", not "walked away".
        val radioOn = PhoneSignal.isOn()
        if (!radioOn) {
            radioBackAt = -1L
            if (!v.power.on && (c.keepBluetoothParked && core.parked?.conf?.hold != false || c.watching) && (lastRadioTry < 0 || t - lastRadioTry >= RADIO_RETRY_MS)) {
                lastRadioTry = t
                Log.i(TAG, "car switched Bluetooth off: turning it back on")
                PhoneSignal.enable()
            }
        } else if (radioBackAt < 0) radioBackAt = t
        val radioSettling = !radioOn || t - radioBackAt < RADIO_GRACE_MS

        var anySaved = false
        var event = Proximity.Event.NONE
        for (addr in c.phones) {
            val on = addr in connectedNow
            if (on) anySaved = true
            if (!on && radioSettling) { fleet.radioDown(addr); continue }
            val e = fleet.observe(addr, t, if (on) rssiNow[addr] else null)
            if (e != Proximity.Event.NONE) event = e
        }
        connected = anySaved
        if (anySaved) phoneSeen = true

        val focus = pickFocus(c, connectedNow, paired)
        if (focus != focusMac) {
            focusMac = focus
            trace.clear()
            preview.reset()
        }
        val focusOn = focus != null && focus in connectedNow
        val savedFocus = focus != null && c.phones.any { it == focus }
        if (focus != null && !savedFocus) {
            preview.near = c.near
            preview.away = c.away
            preview.observe(t, if (focusOn) rssiNow[focus] else null)
        }
        val med = when {
            focus == null || !focusOn -> null
            savedFocus -> fleet.status().firstOrNull { it.first == focus }?.third
            else -> preview.median
        }
        val raw = if (focus != null && focus in connectedNow) rssiNow[focus] else null
        focusMed = med
        focusConnected = focusOn
        rawRssi = raw
        if (focus != null) trace.add(wall, raw, med)

        val next = HashMap<String, Live>()
        for (addr in connectedNow) {
            val m = when {
                addr == focus && savedFocus -> med
                addr == focus -> preview.median
                else -> null
            }
            next[addr] = Live(true, rssiNow[addr], m)
        }
        for (p in c.saved) if (p.mac !in next) next[p.mac] = Live(false, null, null)
        live = next

        val carOn = v.power.on
        if (carOn) { startedWhileOff = false; exitSeen = false; leftSinceOff = false; lockedSinceOff = false; seenUnlocked = false; offAt = -1L; pendingUnlock = false }
        else if (!exitSeen && CarHal.anyDoorOpen() == true) {
            exitSeen = true
            Log.i(TAG, "door opened after switch-off: walk-away lock armed")
        }
        if (!carOn) {
            if (offAt < 0) offAt = t
            val door = CarHal.driverDoor()
            if (door == 1) { seenUnlocked = true; lockedSinceOff = false }
            if (!lockedSinceOff && AccessGuard.lockedSinceOff(seenUnlocked, door)) {
                lockedSinceOff = true
                Log.i(TAG, "locked after switch-off: the next approach unlocks")
            }
        }
        if (!carOn && c.watching) {
            if (AccessGuard.resumeAway(startedWhileOff, v.power, fleet.allAway(), CarHal.driverDoor())) {
                startedWhileOff = false
                exitSeen = true
                leftSinceOff = true
                Log.i(TAG, "started while parked: locked and no phone here, approach will unlock")
            }
            if (event != Proximity.Event.NONE) handle(event)
            retryPendingLock()
            retryPendingUnlock()
            if (lockedSinceOff && fleet.allAway()) { leftSinceOff = true; pendingLock = false }
            if (!pendingLock && AccessGuard.lockWithoutDeparture(exitSeen, fleet.allAway(), phoneSeen, leftSinceOff)) {
                log("leave", "phone", fleet.median, "רחוק")
                lockTries = 0
                doLeave("phone")
            }
        }
        // 1 s only while a phone is actually on the link (or the car is on). A parked car with nobody
        // around must not spin a 1 s binder loop all night: 3 s matches the reconnect base, and the
        // Bluetooth broadcasts / parked tick wake us early anyway (poke()).
        // Right after switch-off keep looking every second: a door that opens and shuts between two 5 s looks
        // was missed, and then neither the lock nor the next unlock happened.
        val needFast = focusOn || anySaved || (!carOn && !exitSeen && offAt >= 0 && t - offAt < EXIT_WATCH_MS)
        return when {
            !radioOn && !carOn && (c.keepBluetoothParked || c.watching) -> 1_000L
            needFast || (c.watching && carOn) -> 1_000L
            c.watching && !carOn -> if (c.acting) 5_000L else 3_000L
            carOn && PhoneSignal.isOn() -> 2_000L
            else -> 15_000L
        }
    }

    private fun pickFocus(c: AccessConf.Conf, connectedNow: Set<String>, paired: Set<String>): String? {
        val want = requestedFocus
        if (want != null && (want in connectedNow || want in paired || c.saved.any { it.mac == want })) return want
        c.phones.firstOrNull { it in connectedNow }?.let { return it }
        connectedNow.firstOrNull()?.let { return it }
        return c.phones.firstOrNull()
    }

    private fun readRssi(addr: String): Int? = try {
        val key = AccessConf.mac(addr) ?: return null
        signals.getOrPut(key) { PhoneSignal(key) }.read()
    } catch (t: Throwable) {
        Log.w(TAG, "rssi: ${t.message}")
        null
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
        lockTries = 0
        unlockTries = 0
        if (approach) doApproach("phone") else doLeave("phone")
    }

    /** A confirmed lock from the dashboard, Telegram or an automation. While the car is on the next look clears it. */
    fun lockedFromApp() {
        lockedSinceOff = true; pendingLock = false; poke()
    }

    private fun doApproach(source: String) {
        // Still in (or next to) the car since switch-off: nothing to open, nothing to announce (Meir, 22.12).
        if (source == "phone" && !AccessGuard.approachMayUnlock(leftSinceOff, lockedSinceOff, CarHal.driverDoor())) {
            Log.i(TAG, "approach ignored: no walk-away since switch-off")
            return
        }
        val t = now()
        val kind = if (source == "fob") Cooldowns.Kind.FOB_UNLOCK else Cooldowns.Kind.PHONE_UNLOCK
        if (!cool.ready(kind, t)) {
            if (source == "phone") pendingUnlock = true
            return
        }
        pendingUnlock = false
        val c = conf
        val wantUnlock = if (source == "fob") c.keyUnlock else c.autoUnlock
        if (wantUnlock && inSafeZone()) {
            log("blocked_safe_zone", source, fleet.median, "באזור הבטוח לא פותחים אוטומטית")
            lastAction = "הפתיחה נחסמה: הרכב באזור הבטוח"
        } else if (wantUnlock) {
            // Always send: on 22.12 12:54 the door read "unlocked" right after our confirmed lock, the
            // unlock was skipped and Meir reported it did not open. A second unlock frame is harmless.
            if (CarHal.driverDoor() == 1) Log.i(TAG, "door already reads unlocked; unlocking anyway")
            cool.mark(kind, t)
            val ok = CarHal.unlock()
            lastAction = if (ok) (if (source == "fob") "נפתח כשהמפתח התקרב" else "נפתח כשהתקרבת") else "ניסיון פתיחה נכשל"
            log("auto_unlock", source, fleet.median, lastAction, ok)
            if (!ok && source == "phone" && ++unlockTries < MAX_LOCK_TRIES) {
                // Try again on the next look instead of leaving the owner in front of a locked door.
                cool.clear(kind)
                pendingUnlock = true
                return
            }
            if (c.approachTelegram) core.notifier?.send(
                if (ok) if (source == "fob") "🔓 נפתח אוטומטית: השלט התקרב" else "🔓 נפתח אוטומטית: הטלפון התקרב (בלוטות')" else "⚠️ ניסיתי לפתוח את הרכב כשהתקרבת, והוא לא נפתח")
            if (ok) {
                // The owner came from outside to a car we opened: leaving again must lock it, door or no door.
                if (source == "phone") exitSeen = true
                core.emit("auto_unlock")
            }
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
        if (source == "phone" && AccessGuard.exitObserved(exitSeen)) leftSinceOff = true
        if (!cool.ready(kind, t)) {
            // Came back and left again within the cooldown. On 22.12 this was dropped and the car stayed open.
            pendingLock = true
            pendingLockSource = source
            return
        }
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
        if (!AccessGuard.exitObserved(exitSeen) && !lockedSinceOff) {
            // Still sitting inside (or the link just dropped at switch-off): wait for a door to open and close.
            skipAutoLock(source, "blocked_no_exit")
            pendingLock = true
            pendingLockSource = source
            return
        }
        leftSinceOff = true
        pendingUnlock = false
        val c = conf
        val wantLock = if (source == "fob") c.keyLock else c.autoLock
        if (wantLock && CarHal.driverDoor() != 2) {
            cool.mark(kind, t)
            val ok = CarHal.lock()
            if (ok) fobWorker.execute { fob.lockedByUs(now()) }
            lastAction = if (ok) (if (source == "fob") "ננעל כשהמפתח התרחק" else "ננעל כשהתרחקת") else "ניסיון נעילה נכשל"
            log("auto_lock", source, fleet.median, lastAction, ok)
            val tg = if (source == "fob") true else c.leaveTelegram
            if (!ok && ++lockTries < MAX_LOCK_TRIES) {
                pendingLock = true
                pendingLockSource = source
                return
            }
            if (tg) core.notifier?.send(if (ok) if (source == "fob") "🔒 ננעל אוטומטית: השלט התרחק" else "🔒 ננעל אוטומטית: הטלפון התרחק (בלוטות')" else "⚠️ ניסיתי לנעול את הרכב כשהתרחקת, והוא לא ננעל. נעלו אותו ידנית")
            if (ok) {
                cool.clear(if (source == "fob") Cooldowns.Kind.FOB_UNLOCK else Cooldowns.Kind.PHONE_UNLOCK)
                core.emit("auto_lock")
            }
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
        if (!exitSeen && !lockedSinceOff) return
        if (pendingLockSource == "phone" && !fleet.allAway()) { pendingLock = false; return }
        if (pendingLockSource == "fob" && fleet.anyNear()) { pendingLock = false; return }
        doLeave(pendingLockSource)
    }

    private fun retryPendingUnlock() {
        if (!pendingUnlock) return
        val v = core.vehicle.value
        if (fleet.allAway() || !AccessGuard.carReady(v.power, v.gear, v.speedKmh)) { pendingUnlock = false; return }
        if (fleet.anyNear()) doApproach("phone")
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

    private fun app(method: String, extras: android.os.Bundle? = null, timeoutS: Long = 8): android.os.Bundle? {
        val token = try { core.paths.tokenFile.readText().trim() } catch (_: Throwable) { "" }
        return com.shomer.core.AppBridge.call(method, token, extras, timeoutS)
    }

    // ---- parked phone audio: the link stays for proximity, calls and music stay on the phone ----
    private val audioWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "mod-access-audio").apply { isDaemon = true } }
    private val audioAt = HashMap<String, Long>()
    private var audioCarOn: Boolean? = null

    /**
     * Car off: hold call audio and drop media for every connected saved phone (again every
     * [AUDIO_REPEAT_MS], since media re-links when the phone reconnects). Car on: give it all back.
     */
    private fun phoneAudioTick(c: AccessConf.Conf, carOn: Boolean, connected: Set<String>, t: Long) {
        if (audioCarOn != carOn) {
            audioCarOn = carOn
            audioAt.clear()
            if (carOn) for (mac in c.phones) audioWorker.execute { phoneAudio(mac, park = false) }
        }
        if (carOn || !c.watching) return
        for (mac in c.phones) {
            if (mac !in connected) { audioAt.remove(mac); continue }
            val last = audioAt[mac]
            if (last != null && t - last < AUDIO_REPEAT_MS) continue
            audioAt[mac] = t
            audioWorker.execute { phoneAudio(mac, park = true) }
        }
    }

    private fun phoneAudio(mac: String, park: Boolean) {
        val r = app("phoneAudio", android.os.Bundle().apply { putString("address", mac); putBoolean("park", park) })
        Log.i(TAG, "phone audio ${if (park) "kept on the phone" else "back to the car"} $mac: ${r?.getString("status") ?: "app did not answer"}")
    }

    /**
     * Auto lock / unlock is on but no phone was ever chosen: the logic had nothing to watch and silently
     * did nothing (Meir, 22.12). While the car is on, the paired phone connected to it is the driver's —
     * save it once. The marker keeps a deliberate "no phones" choice from being undone.
     */
    private fun autoPick(c: AccessConf.Conf, carOn: Boolean, bonded: List<PhoneSignal.Companion.Bonded>, connected: Set<String>) {
        if (c.saved.isNotEmpty() || !(c.autoLock || c.autoUnlock) || !carOn) return
        val marker = File(core.paths.state, "access.autopicked")
        if (marker.exists()) return
        val here = bonded.filter { AccessConf.mac(it.address) in connected }
        if (here.size != 1) return
        val d = here[0]
        val mac = AccessConf.mac(d.address) ?: return
        save(c.copy(saved = listOf(AccessConf.SavedPhone(mac, d.name, true))))
        try { marker.writeText(mac) } catch (_: Throwable) {}
        Log.i(TAG, "auto-picked the connected phone ${d.name} for proximity")
        log("phone_auto", "system", null, "נבחר אוטומטית לנעילה לפי קרבה: ${d.name}")
    }

    fun save(c: AccessConf.Conf) {
        val clean = AccessConf.sanitize(c)
        if (clean.phones != conf.phones) fleet.reset()
        conf = clean
        fleet.sync(clean.phones, clean.near, clean.away)
        AccessConf.save(file, clean)
        if (::fobRx.isInitialized) fobWorker.execute { fobApply() }
        synchronized(wake) { wake.notifyAll() }
    }

    /**
     * Store the live median of the connected saved phone, or of a paired phone the dashboard
     * named. A disconnected phone gets a Hebrew reason instead of a silent failure.
     */
    fun calibrate(which: String, address: String? = null): AccessReply {
        val mac = AccessConf.mac(address) ?: requestedFocus ?: focusMac ?: conf.phones.firstOrNull()
            ?: conf.saved.firstOrNull()?.mac
        if (mac == null) return AccessReply(false, Calibration.DISCONNECTED)
        requestedFocus = mac
        val on = isConnected(mac) || live[mac]?.connected == true
        val med = medianFor(mac, on)
        val why = Calibration.reject(on, med)
        if (why != null || med == null) return AccessReply(false, why ?: Calibration.NO_SIGNAL)
        val c = conf
        val next = if (which == "away") c.copy(away = med) else c.copy(near = med)
        val warn = AccessConf.thresholdWarning(next.near, next.away)
        save(next)
        val stored = if (which == "away") conf.away else conf.near
        val label = if (which == "away") "רחוק" else "קרוב"
        val msg = "נשמר סף $label: $stored dBm"
        return AccessReply(true, if (warn != null) "$msg. $warn" else msg)
    }

    private fun medianFor(mac: String, on: Boolean): Int? {
        if (!on) return null
        if (conf.phones.any { it == mac }) return fleet.status().firstOrNull { it.first == mac }?.third ?: focusMed
        if (focusMac == mac) return preview.median ?: focusMed ?: live[mac]?.med ?: live[mac]?.raw
        return live[mac]?.med ?: live[mac]?.raw
    }

    /**
     * Hands-free reconnect for one paired or saved phone. Never disconnects a different phone
     * that is already on the link.
     */
    fun connectPhone(address: String): AccessReply {
        val mac = AccessConf.mac(address) ?: return AccessReply(false, "כתובת הבלוטות׳ לא תקינה")
        if (!PhoneSignal.isOn()) {
            PhoneSignal.enable()
            if (!PhoneSignal.isOn()) {
                val msg = "הבלוטות׳ של הרכב כבוי. לחצו על «הדלק בלוטות׳»"
                connectMessage = msg
                return AccessReply(false, msg)
            }
        }
        val known = try {
            PhoneSignal.bonded().devices.mapNotNull { AccessConf.mac(it.address) }.toSet()
        } catch (_: Throwable) { emptySet() }
        if (known.isNotEmpty() && mac !in known && conf.saved.none { it.mac == mac }) {
            val msg = "הטלפון לא מצומד לרכב"
            connectMessage = msg
            return AccessReply(false, msg)
        }
        requestedFocus = mac
        val connectedNow = LinkedHashSet<String>()
        try {
            PhoneSignal.bonded().devices.filter { it.connected }
                .forEach { AccessConf.mac(it.address)?.let { m -> connectedNow += m } }
        } catch (_: Throwable) {}
        if (isConnected(mac)) connectedNow += mac
        try { hfp.connectedAddresses().forEach { connectedNow += it } } catch (_: Throwable) {}
        val d = reconnect.decide(now(), emptyList(), connectedNow, parkedOrOff = true, explicit = mac)
        val reply = when (d.action) {
            PhoneReconnect.Action.ALREADY -> {
                reconnect.noteConnected()
                AccessReply(true, "הטלפון כבר מחובר")
            }
            PhoneReconnect.Action.OTHER_PHONE -> AccessReply(false, "טלפון אחר כבר מחובר. לא מנתקים אותו")
            PhoneReconnect.Action.ATTEMPT -> {
                val ok = try { hfp.connect(mac) } catch (t: Throwable) {
                    Log.w(TAG, "connect now: ${t.message}"); false
                }
                reconnect.noteAttempt(now())
                if (ok) AccessReply(true, "נשלחה בקשת חיבור. האות יופיע כשהטלפון יתחבר")
                else AccessReply(false, "החיבור נכשל. ודאו שהטלפון קרוב והבלוטות׳ בטלפון דלוק")
            }
            PhoneReconnect.Action.BAD_ADDRESS -> AccessReply(false, "כתובת הבלוטות׳ לא תקינה")
            else -> AccessReply(false, "לא ניתן לחבר עכשיו")
        }
        connectMessage = reply.message
        poke()
        return reply
    }

    fun setSafeZoneHere(): Boolean {
        val f = core.location.value ?: return false
        save(conf.copy(safeZoneEnabled = true, safeZoneLat = f.lat, safeZoneLon = f.lon))
        return true
    }

    /**
     * Dashboard POST: missing keys keep the current value. phones/phone never wipe saved phones.
     * Returns a Hebrew warning when the posted near/away pair was inverted or closer than 4 dB
     * (the stored pair is still separated so a blip cannot lock the car).
     */
    fun apply(b: JSONObject): String? {
        val warn = if (b.has("near") || b.has("away")) {
            val n = if (b.has("near")) b.optInt("near") else conf.near
            val a = if (b.has("away")) b.optInt("away") else conf.away
            AccessConf.thresholdWarning(n, a)
        } else null
        save(AccessConf.merge(conf, b))
        return warn
    }

    private fun btContext(): Context? = try {
        if (android.os.Looper.getMainLooper() == null) null
        else com.shomer.core.vehicle.CarContext.shell() ?: com.shomer.core.vehicle.CarContext.get(3)
    } catch (_: Throwable) { null }

    companion object {
        private const val TAG = "Access"
        const val EXIT_WATCH_MS = 600_000L
        const val COOLDOWN_MS = 30_000L
        private const val RECONNECT_LOG_MS = 600_000L
        /** Lock attempts for one walk-away, a cooldown apart, before Meir is told it failed. */
        const val MAX_LOCK_TRIES = 3
        /** Radio off while parked: try to switch it back on this often. */
        const val RADIO_RETRY_MS = 3_000L
        /** After the radio comes back, give the phone this long to re-link before silence means "away". */
        const val RADIO_GRACE_MS = 20_000L
        /** While parked, re-check that a connected phone's media/call audio is still kept on the phone. */
        const val AUDIO_REPEAT_MS = 60_000L
    }
}
