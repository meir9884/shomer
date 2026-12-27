package com.shomer.core.vehicle

import com.shomer.core.Core
import com.shomer.core.Log
import org.json.JSONObject

/**
 * Car controls through BYD's own device classes (the same calls BYD's apps make), by reflection.
 * Facts (method names, values) were learnt from OverDrive's research of DiLink 3.0; the code is ours.
 *
 * Safety:
 * - Only a fixed list of actions, each with a checked value range.
 * - Mirrors and tailgate only in P at 0 km/h. Windows also while driving, like the car's own buttons, but then
 *   only from inside the car (its screen or a phone on its network) — never remotely or by an automation.
 * - Power on/off only when the car is confirmed off, or on in P at 0 km/h with a fresh reading.
 * - Every call has a deadline (BYD's HAL can hang) and is logged.
 * BYD's return codes: 0 ok, 1 failed, 2 timeout, 3 busy, 4 invalid value.
 */
class Controls(private val core: Core) {

    data class Result(val ok: Boolean, val message: String)

    private val leaving = java.util.concurrent.atomic.AtomicBoolean()
    private val climateBusy = java.util.concurrent.atomic.AtomicBoolean()
    private val devices = java.util.concurrent.ConcurrentHashMap<String, Any>()
    @Volatile private var lastPowerOnAt = 0L
    @Volatile private var lastFindAt = 0L
    /** True when this climate request just powered the car on; HVAC may ignore the first write. */
    @Volatile private var lastClimateWoke = false

    private fun device(cls: String): Any? = devices[cls] ?: run {
        try {
            val c = Class.forName(cls)
            c.getMethod("getInstance", android.content.Context::class.java).invoke(null, CarContext.get())?.also { devices[cls] = it }
        } catch (t: Throwable) { Log.w(TAG, "no $cls: ${t.message}"); null }
    }

    private fun invoke(cls: String, method: String, vararg args: Int): Any? {
        val d = device(cls) ?: return null
        val m = d.javaClass.methods.firstOrNull { it.name == method && it.parameterTypes.size == args.size &&
            it.parameterTypes.all { p -> p == Int::class.javaPrimitiveType } } ?: return null
        return com.shomer.core.Deadline.run(3, "control-$method") { m.invoke(d, *args.toTypedArray()) }
    }

    /** BYD code 3 is busy: wait half a second and try once more. */
    private fun call(cls: String, method: String, vararg args: Int): Any? {
        val first = invoke(cls, method, *args)
        if (code(first) != 3) return first
        try { Thread.sleep(500) } catch (_: InterruptedException) { return first }
        return invoke(cls, method, *args)
    }

    private fun code(r: Any?) = (r as? Int) ?: -99
    private fun ok(r: Any?, what: String): Result {
        val c = code(r)
        return when (c) {
            0 -> Result(true, what)
            3 -> Result(false, "הרכב עסוק, נסו שוב")
            -99 -> Result(false, "הרכב לא ענה")
            else -> Result(false, "הרכב סירב ($c)")
        }
    }

    private fun parkedStill(): Boolean {
        val v = core.vehicle.value
        return v.speedKmh == 0 && (v.gear == Gear.P || !v.power.on)
    }

    private fun livePower(): Power {
        val level = CarHal.powerLevel()
        if (level != null) return Power.of(level)
        return core.vehicle.value.power
    }

    /** AC start/stop/presets need the car actually on. Off or unreadable is refused in Hebrew. */
    private fun requireCarOn(): Result? {
        val p = livePower()
        return when {
            p == Power.ON -> null
            p == Power.OFF || p == Power.ACCESSORY -> Result(false, "הרכב כבוי — הדלק קודם את הרכב מרחוק")
            else -> Result(false, "לא ניתן לקרוא את מצב הרכב")
        }
    }

    /**
     * If AC is asked while the car is off, wake the controller and power on first.
     * Sequence: power-off (9), brief pause, power-on (1), wait up to 15 s for ON, then 2 s for HVAC.
     * A plugged-in Seal U that ignores local power-on is reported as not woken, never as success.
     */
    private fun wakeVehicleIfOff(): Result? {
        if (livePower() == Power.ON) return null
        val sample = core.readPowerCheck()
        PowerRemote.refuseReason(sample, 0)?.let { return Result(false, it) }
        if (sample!!.power == Power.OFF) {
            CarHal.ensureAwake()
            val now = System.currentTimeMillis()
            if (!CarHal.powerOn(true, lastPowerOnAt, now)) return Result(false, ClimateWake.DID_NOT_WAKE)
            lastPowerOnAt = now
            val deadline = android.os.SystemClock.elapsedRealtime() + ClimateWake.TIMEOUT_MS
            val seen = ArrayList<Int>()
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                CarHal.powerLevel()?.let { seen += it }
                if (PowerRemote.confirmed(seen, true)) {
                    lastClimateWoke = true
                    settleAfterWake()
                    return null
                }
                try { Thread.sleep(ClimateWake.POLL_MS) } catch (_: InterruptedException) { break }
            }
            if (livePower() != Power.ON) return Result(false, ClimateWake.DID_NOT_WAKE)
            lastClimateWoke = true
            settleAfterWake()
            return null
        }
        return requireCarOn()
    }

    private fun settleAfterWake() {
        try { Thread.sleep(ClimateWake.SETTLE_MS) } catch (_: InterruptedException) {}
    }

    private fun acAlreadyOn() = code(call(AC, "getAcStartState")) == 1

    /** Counts window commands: the newest one wins over a vent that is still running. */
    private val windowTurn = java.util.concurrent.atomic.AtomicInteger()

    /** 1 open, 2 close. Says the windows move only after a position really changed. */
    private fun moveWindows(open: Boolean): Result {
        fun read() = (1..4).map { CarHal.windowOpenPercent(it) }
        val before = read()
        val state = if (open) 1 else 2
        val sent = ok(call(BODY, "setAllWindowState", state, state, state, state), if (open) "החלונות נפתחים" else "החלונות נסגרים")
        if (!sent.ok || before.any { it == null }) return sent
        if (before.all { it == if (open) 100 else 0 }) return Result(true, if (open) "החלונות כבר פתוחים" else "החלונות כבר סגורים")
        val end = android.os.SystemClock.elapsedRealtime() + 2_500
        while (android.os.SystemClock.elapsedRealtime() < end) {
            try { Thread.sleep(150) } catch (_: InterruptedException) { break }
            if (read() != before) return sent
        }
        return Result(false, "הפקודה נשלחה אבל החלונות לא זזו")
    }

    /** Closed-loop 15% vent. Never sends 5 to the side windows; reports honestly if nothing moved. */
    private fun ventSideWindows(turn: Int): Result = WindowVent.run(
        read = { area -> CarHal.windowOpenPercent(area) },
        // A newer window command took over: end now, and do not send the closing "stop" into its movement.
        write = { lf, rf, lr, rr -> if (windowTurn.get() != turn) 0 else code(call(BODY, "setAllWindowState", lf, rf, lr, rr)) },
        sleep = { ms -> try { Thread.sleep(ms) } catch (_: InterruptedException) {} },
        now = { if (windowTurn.get() != turn) Long.MAX_VALUE else android.os.SystemClock.elapsedRealtime() },
        carOff = livePower() == Power.OFF || !core.vehicle.value.power.on,
        mapWrite = { c, what -> ok(c, what) },
    )

    /** Runs one action. [value] is the action's number (temperature, level, side…) where it has one. */
    fun run(action: String, value: Int = 0, inCar: Boolean = false): Result {
        if (!action.startsWith("ac_")) return execute(action, value, inCar)
        if (!climateBusy.compareAndSet(false, true)) return Result(false, "פעולת מיזוג כבר מתבצעת")
        lastClimateWoke = false
        return try {
            if (action != "ac_preset") execute(action, value)
            else {
                wakeVehicleIfOff()?.let { return it }
                val applied = ClimatePreset.apply(value, {
                    val v = core.vehicle.value
                    !core.safeMode && v.power.on && livePower() == Power.ON
                }, { a, n -> execute(a, n) })
                if (!applied.ok) applied else confirmAc(wantOn = true, fallback = applied.message)
            }
        } finally { climateBusy.set(false) }
    }

    private fun execute(action: String, value: Int, inCar: Boolean = false): Result {
        Log.i(TAG, "control: $action $value")
        // Manual lock/unlock always run: the owner may be sitting inside. Auto walk-away lock is gated elsewhere.
        val windows = action.startsWith("windows_")
        val moving = windows || action in setOf("mirrors_fold", "mirrors_unfold", "tailgate_open", "tailgate_close")
        if (moving && !(windows && inCar) && !parkedStill())
            return Result(false, if (windows) "בנסיעה אפשר להזיז חלונות רק מתוך הרכב" else "רק כשהרכב בחניה (P) ועומד")
        val turn = if (windows) windowTurn.incrementAndGet() else 0
        return try {
            when (action) {
                "ac_on" -> {
                    wakeVehicleIfOff()?.let { return it }
                    // Keep the last confirmed set-point before start(), same order as the presets.
                    climate().optInt("setpoint", -1).takeIf { it in 17..33 }?.let { t ->
                        val unit = code(call(AC, "getTemperatureUnit")).takeIf { it != -99 } ?: 1
                        call(AC, "setAcTemperature", 0, t, 0, unit)
                    }
                    val raw = call(AC, "start", 0)
                    val started = if (code(raw) != 0 && acAlreadyOn()) Result(true, "המזגן הופעל")
                    else ok(raw, "המזגן הופעל")
                    if (!started.ok) started else confirmAc(wantOn = true, fallback = started.message)
                }
                "ac_off" -> {
                    requireCarOn()?.let { return it }
                    val stopped = ok(call(AC, "stop", 0), "המזגן כובה")
                    if (!stopped.ok) stopped else confirmAc(wantOn = false, fallback = stopped.message)
                }
                "ac_temp" -> {
                    if (value !in 17..33) return Result(false, "טמפרטורה בין 17 ל-33")
                    wakeVehicleIfOff()?.let { return it }
                    val unit = code(call(AC, "getTemperatureUnit")).takeIf { it != -99 } ?: 1
                    val write = { ok(call(AC, "setAcTemperature", 0, value, 0, unit), "הטמפרטורה כוונה ל-$value°") }
                    if (lastClimateWoke) {
                        ClimateWake.writeUntilLanded(write, { climate().optInt("setpoint", -1) == value },
                            { ms -> try { Thread.sleep(ms) } catch (_: InterruptedException) {} },
                            "הפקודה נשלחה אבל הטמפרטורה לא השתנתה")
                    } else {
                        val set = write()
                        if (!set.ok) set else confirmTemp(value, set.message)
                    }
                }
                "ac_fan" -> {
                    if (value !in 1..7) return Result(false, "מהירות 1 עד 7")
                    wakeVehicleIfOff()?.let { return it }
                    val write = { ok(call(AC, "setAcWindLevel", 0, value), "מהירות מאוורר $value") }
                    if (lastClimateWoke) {
                        ClimateWake.writeUntilLanded(write, { climate().optInt("fan", -1) == value },
                            { ms -> try { Thread.sleep(ms) } catch (_: InterruptedException) {} },
                            "הפקודה נשלחה אבל מהירות המאוורר לא השתנתה")
                    } else {
                        val set = write()
                        if (!set.ok) set else confirmFan(value, set.message)
                    }
                }
                "seat_heat_driver", "seat_heat_passenger" -> {
                    if (value !in 0..2) return Result(false, "רמה 0 עד 2")
                    val pos = if (action.endsWith("driver")) 1 else 2
                    ok(call(SETTING, "setSeatHeatingState", pos, value + 1), if (value == 0) "חימום מושב כבוי" else "חימום מושב ברמה $value")
                }
                "seat_vent_driver", "seat_vent_passenger" -> {
                    if (value !in 0..2) return Result(false, "רמה 0 עד 2")
                    val pos = if (action.endsWith("driver")) 1 else 2
                    ok(call(SETTING, "setSeatVentilatingState", pos, value + 1), if (value == 0) "אוורור מושב כבוי" else "אוורור מושב ברמה $value")
                }
                "wheel_heat" -> {
                    if (value !in 0..1) return Result(false, "ערך לא תקין")
                    val r = call(SETTING, "setSteeringWheelHeatingState", if (value == 1) 2 else 1)
                    ok(r, if (value == 1) "חימום ההגה הופעל" else "חימום ההגה כובה")
                }
                // setAllWindowState(lf, rf, lr, rr): 1 open, 2 close, 3 stop. 5 is sunroof breath only.
                "windows_open" -> moveWindows(open = true)
                "windows_close" -> moveWindows(open = false)
                "windows_stop" -> ok(call(BODY, "setAllWindowState", 3, 3, 3, 3), "החלונות נעצרו")
                "windows_vent" -> ventSideWindows(turn)
                "mirrors_fold" -> mirrors(fold = true)
                "mirrors_unfold" -> mirrors(fold = false)
                "mirrors_auto" -> if (value in 0..1) mirrorsAuto(value == 1) else Result(false, "ערך לא תקין")
                "tailgate_open" -> {
                    val r = call(SETTING, "voiceCtlBackDoor", 1)
                    if (r == null) Result(false, "הרכב לא ענה")
                    else if (waitTrunk(open = true, 3_000)) Result(true, "תא המטען נפתח")
                    else Result(true, "נשלחה פקודה לפתיחת תא המטען")
                }
                "tailgate_close" -> closeTrunk()
                "lock" -> confirmLock().also { if (it.ok) core.access?.lockedFromApp() }
                "unlock" -> confirmUnlock()
                "flash" -> findOrFlash(CarHal.KEY_FLASH, "האורות מהבהבים")
                "find" -> findOrFlash(CarHal.KEY_FIND, "הרכב צופר ומהבהב")
                "power_on" -> remotePower(wantOn = true)
                "power_off" -> leaveCar()
                else -> Result(false, "פעולה לא מוכרת")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "control $action failed: ${t.message}")
            Result(false, "שגיאה: ${t.message?.take(40)}")
        }
    }

    /** Back door values: 1 open, 2 stop, 3 close. Closing goes through the feature id first, as in OverDrive. */
    private fun closeTrunk(): Result {
        if (CarHal.trunkOpen() == false) return Result(true, "תא המטען כבר סגור")
        val set = CarHal.setRaw(SETTING, BACK_DOOR_SET, 3)
        val sent = (set != null && set >= 0) || code(call(SETTING, "voiceCtlBackDoor", 3)) == 0
        Log.i(TAG, "tailgate close: set=$set sent=$sent")
        if (!sent) return Result(false, "הרכב לא קיבל את הפקודה לסגירת תא המטען")
        return if (waitTrunk(open = false, 15_000)) Result(true, "תא המטען נסגר")
        else Result(false, "הפקודה נשלחה אבל תא המטען עדיין לא נסגר")
    }

    private fun waitTrunk(open: Boolean, ms: Long): Boolean {
        val end = android.os.SystemClock.elapsedRealtime() + ms
        while (android.os.SystemClock.elapsedRealtime() < end) {
            if (CarHal.trunkOpen() == open) return true
            try { Thread.sleep(300) } catch (_: InterruptedException) { return false }
        }
        return false
    }

    private fun findOrFlash(code: Int, okMsg: String): Result {
        val now = System.currentTimeMillis()
        if (FindGuard.blocked(lastFindAt, now)) return Result(false, "המתינו כמה שניות לפני איתור נוסף")
        if (!CarHal.key(code)) return Result(false, "הרכב לא קיבל את הפקודה")
        lastFindAt = now
        return Result(true, okMsg)
    }

    private fun confirmLock(): Result {
        if (CarHal.lock() && CarHal.driverDoor() == 2) return Result(true, "הרכב ננעל")
        return when (CarHal.driverDoor()) {
            2 -> Result(true, "הרכב ננעל")
            1 -> Result(false, "הפקודה נשלחה אבל הרכב לא ננעל")
            else -> Result(false, "הפקודה נשלחה אבל מצב הנעילה לא אומת")
        }
    }

    private fun confirmUnlock(): Result {
        if (CarHal.unlock() && CarHal.driverDoor() == 1) return Result(true, "הרכב נפתח")
        return when (CarHal.driverDoor()) {
            1 -> Result(true, "הרכב נפתח")
            2 -> Result(false, "הפקודה נשלחה אבל הרכב לא נפתח")
            else -> Result(false, "הפקודה נשלחה אבל מצב הנעילה לא אומת")
        }
    }

    /**
     * Mirrors go through BYD's Setting device (1 fold, 2 unfold), from the core and from the app, since
     * the car may honour only one of the two callers. The older bodywork call (1/0) is the fallback.
     */
    private fun mirrors(fold: Boolean): Result {
        val shell = CarHal.setRaw(SETTING, MIRROR_FOLD_SET, if (fold) 1 else 2)
        val token = try { core.paths.tokenFile.readText().trim() } catch (_: Throwable) { "" }
        val app = com.shomer.core.AppBridge.call("mirrors", token,
            android.os.Bundle().apply { putBoolean("fold", fold) }, 5)?.getInt("code", -1)
        val done = if (fold) "נשלחה פקודה לקיפול המראות" else "נשלחה פקודה לפתיחת המראות"
        Log.i(TAG, "mirrors fold=$fold: core=$shell app=$app")
        if (shell == 0 || app == 0) return Result(true, done)
        val old = ok(call(BODY, "setMirrorFoldState", if (fold) 1 else 0), done)
        // OverDrive found the direct command unavailable once this platform is switched off.
        return if (!old.ok && livePower() == Power.OFF)
            Result(false, "המראות לא קיבלו את הפקודה: הרכב כבוי. אפשר להפעיל «מראות אוטומטיות» במסך השליטה") else old
    }

    /**
     * BYD's own setting: the car folds the mirrors when it switches off and opens them when it switches on.
     * Persistent, so only Meir's press on the dashboard ever changes it. Read back to be sure it was kept.
     */
    private fun mirrorsAuto(on: Boolean): Result {
        val want = if (on) 1 else 0
        val r = ok(call(SETTING, "setAutoExternalRearMirrorFollowUpSwitch", want),
            if (on) "מראות אוטומטיות הופעלו" else "מראות אוטומטיות כובו")
        val now = CarHal.getInt(SETTING, "getAutoExternalRearMirrorFollowUpSwitch")
        Log.i(TAG, "automatic mirrors $on: ${r.ok}, reads back $now")
        return if (r.ok && now != null && now != want) Result(false, "הרכב קיבל את הפקודה אבל ההגדרה לא השתנתה") else r
    }

    /** Off, locked, mirrors folded, windows shut: see [LeaveCar]. Refused exactly like a plain power-off. */
    private fun leaveCar(): Result {
        if (core.safeMode) return Result(false, "מצב בטוח: אין שליטה מרחוק")
        if (!leaving.compareAndSet(false, true)) return Result(false, "הכיבוי כבר מתבצע")
        try {
            val sample = core.readPowerCheck()
            PowerRemote.refuseReason(sample, 0)?.let { return Result(false, it) }
            // A car already confirmed off may have gone back to deep sleep.
            if (sample!!.power == Power.OFF) CarHal.ensureAwake()
            val r = LeaveCar.run(object : LeaveCar.Car {
                override fun isOff() = livePower() == Power.OFF
                override fun windowOpen(): Boolean? {
                    val p = (1..4).mapNotNull { CarHal.windowOpenPercent(it) }
                    return if (p.isEmpty()) null else p.any { it > 0 }
                }
                override fun closeWindows() = parkedStill() && code(call(BODY, "setAllWindowState", 2, 2, 2, 2)) == 0
                override fun foldMirrors() = parkedStill() && mirrors(fold = true).ok
                override fun unfoldMirrors() { if (parkedStill()) mirrors(fold = false) }
                override fun powerOff() = remotePower(wantOn = false)
                override fun openingOpen(): Boolean? {
                    val door = CarHal.anyDoorOpen(); val trunk = CarHal.trunkOpen()
                    return if (door == true || trunk == true) true else if (door == null && trunk == null) null else false
                }
                override fun lock() = CarHal.lock()
                override fun locked() = CarHal.driverDoor()?.let { it == 2 }
                override fun sleep(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) {} }
            })
            if (CarHal.driverDoor() == 2) core.access?.lockedFromApp()
            Log.i(TAG, "leave car: ${r.ok} ${r.message}")
            return r
        } finally { leaving.set(false) }
    }

    private fun remotePower(wantOn: Boolean): Result {
        if (core.safeMode) return Result(false, "מצב בטוח: אין שליטה מרחוק")
        // readPowerCheck itself refuses a sample older than 1.5 s; a returned sample is fresh.
        val sample = core.readPowerCheck()
        PowerRemote.refuseReason(sample, 0)?.let { return Result(false, it) }
        val sent = if (wantOn) {
            val now = System.currentTimeMillis()
            val ok = CarHal.powerOn(sample!!.power == Power.OFF, lastPowerOnAt, now)
            lastPowerOnAt = now
            ok
        } else CarHal.powerOff()
        if (!sent) return Result(false, "הרכב לא קיבל את הפקודה")
        return verifyPower(wantOn)
    }

    /** Two consecutive matching power-level reads within 5 s (12 s for off: the car shuts down slowly). Accessory does not count as off. */
    private fun verifyPower(wantOn: Boolean): Result {
        val deadline = android.os.SystemClock.elapsedRealtime() +
            (if (wantOn) PowerRemote.VERIFY_MS else PowerRemote.VERIFY_OFF_MS)
        val seen = ArrayList<Int>()
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            CarHal.powerLevel()?.let { seen += it }
            if (PowerRemote.confirmed(seen, wantOn)) {
                return Result(true, if (wantOn) PowerRemote.CONFIRMED_ON else PowerRemote.CONFIRMED_OFF)
            }
            try { Thread.sleep(250) } catch (_: InterruptedException) { break }
        }
        return Result(false, if (wantOn) PowerRemote.UNCONFIRMED_ON else PowerRemote.UNCONFIRMED_OFF)
    }

    private fun climateLine(c: JSONObject, acOn: Boolean): String {
        if (!acOn) return "המזגן כובה"
        val t = if (c.has("setpoint")) " · ${c.optInt("setpoint")}°" else ""
        val fan = if (c.has("fan")) " · מאוורר ${c.optInt("fan")}" else ""
        return "המזגן הופעל$t$fan"
    }

    private fun confirmAc(wantOn: Boolean, fallback: String): Result {
        val deadline = android.os.SystemClock.elapsedRealtime() + 3_000
        var last = climate()
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            last = climate()
            if (last.has("acOn") && last.optBoolean("acOn") == wantOn) {
                return Result(true, climateLine(last, wantOn))
            }
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
        return if (last.has("acOn") && last.optBoolean("acOn") == wantOn) Result(true, climateLine(last, wantOn))
        else Result(false, "הפקודה נשלחה אבל מצב המזגן לא השתנה")
    }

    private fun confirmTemp(want: Int, fallback: String): Result {
        val deadline = android.os.SystemClock.elapsedRealtime() + 3_000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val c = climate()
            if (c.optInt("setpoint", -1) == want) return Result(true, "הטמפרטורה כוונה ל-$want°")
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
        val now = climate().optInt("setpoint", -1)
        return if (now == want) Result(true, "הטמפרטורה כוונה ל-$want°")
        else Result(false, "הפקודה נשלחה אבל הטמפרטורה לא השתנתה")
    }

    private fun confirmFan(want: Int, fallback: String): Result {
        val deadline = android.os.SystemClock.elapsedRealtime() + 3_000
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val c = climate()
            if (c.optInt("fan", -1) == want) return Result(true, "מהירות מאוורר $want")
            try { Thread.sleep(100) } catch (_: InterruptedException) { break }
        }
        return if (climate().optInt("fan", -1) == want) Result(true, "מהירות מאוורר $want")
        else Result(false, "הפקודה נשלחה אבל מהירות המאוורר לא השתנתה")
    }

    /** Seat getter: BYD stores 1 off / 2 low / 3 high; the UI uses 0 / 1 / 2. */
    private fun seatLevel(method: String, pos: Int): Int? {
        val raw = code(call(SETTING, method, pos))
        return when (raw) {
            0, 1 -> 0
            2 -> 1
            3 -> 2
            else -> null
        }
    }

    /** What the car reports now (whatever it answers; missing fields mean "unknown"). */
    fun climate(): JSONObject {
        val o = JSONObject()
        try {
            call(AC, "getAcStartState")?.let { o.put("acOn", code(it) == 1) }
            call(AC, "getTemprature", 1)?.let { val t = code(it); if (t in 10..40) o.put("setpoint", t) }
            call(AC, "getAcWindLevel")?.let { val f = code(it); if (f in 0..7) o.put("fan", f) }
            CarHal.driverDoor()?.let { o.put("locked", it == 2) }
            CarHal.getInt(SETTING, "getAutoExternalRearMirrorFollowUpSwitch")?.takeIf { it in 0..2 }?.let { o.put("mirrorsAuto", it == 1) }
            val p = livePower()
            if (p != Power.UNKNOWN) {
                o.put("power", p.name)
                o.put("on", p.on)
            }
            seatLevel("getSeatHeatingState", 1)?.let { o.put("heatDriver", it) }
            seatLevel("getSeatHeatingState", 2)?.let { o.put("heatPassenger", it) }
            seatLevel("getSeatVentilatingState", 1)?.let { o.put("ventDriver", it) }
            seatLevel("getSeatVentilatingState", 2)?.let { o.put("ventPassenger", it) }
            call(SETTING, "getSteeringWheelHeatingState")?.let {
                val w = code(it)
                if (w == 1 || w == 2) o.put("wheelHeat", w == 2)
            }
        } catch (_: Throwable) {}
        return o
    }

    companion object {
        private const val TAG = "Controls"
        private const val AC = "android.hardware.bydauto.ac.BYDAutoAcDevice"
        private const val BODY = "android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice"
        /** SET_OUTSIDE_REARVIEW_MIRROR_FOLD_SET on the Setting device. */
        private const val MIRROR_FOLD_SET = 0x4C10A028
        /** SET_VOICE_CTRL_BACK_DOOR_SET on the Setting device. */
        private const val BACK_DOOR_SET = 1125122080
        private const val SETTING = "android.hardware.bydauto.setting.BYDAutoSettingDevice"
    }
}
