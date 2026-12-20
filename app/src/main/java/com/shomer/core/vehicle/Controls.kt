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
 * - Anything that moves (windows, mirrors, tailgate) only in P at 0 km/h.
 * - Every call has a deadline (BYD's HAL can hang) and is logged.
 * BYD's return codes: 0 ok, 1 failed, 2 timeout, 3 busy, 4 invalid value.
 */
class Controls(private val core: Core) {

    data class Result(val ok: Boolean, val message: String)

    private val climateBusy = java.util.concurrent.atomic.AtomicBoolean()
    private val devices = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun device(cls: String): Any? = devices[cls] ?: run {
        try {
            val c = Class.forName(cls)
            c.getMethod("getInstance", android.content.Context::class.java).invoke(null, CarContext.get())?.also { devices[cls] = it }
        } catch (t: Throwable) { Log.w(TAG, "no $cls: ${t.message}"); null }
    }

    private fun call(cls: String, method: String, vararg args: Int): Any? {
        val d = device(cls) ?: return null
        val m = d.javaClass.methods.firstOrNull { it.name == method && it.parameterTypes.size == args.size &&
            it.parameterTypes.all { p -> p == Int::class.javaPrimitiveType } } ?: return null
        return com.shomer.core.Deadline.run(3, "control-$method") { m.invoke(d, *args.toTypedArray()) }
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

    private fun parkedStill(action: String): Boolean {
        // A stop must remain available under the existing policy even if a fresh read fails.
        if (action != "windows_stop") return !core.safeMode && core.readPowerCheck()?.ready == true
        val v = core.vehicle.value
        return v.speedKmh == 0 && (v.gear == Gear.P || !v.power.on)
    }

    /** Runs one action. [value] is the action's number (temperature, level, side…) where it has one. */
    fun run(action: String, value: Int = 0): Result {
        if (!action.startsWith("ac_")) return execute(action, value)
        if (!climateBusy.compareAndSet(false, true)) return Result(false, "פעולת מיזוג כבר מתבצעת")
        return try {
            if (action != "ac_preset") execute(action, value)
            else ClimatePreset.apply(value, {
                val v = core.vehicle.value
                !core.safeMode && v.power == Power.ON && v.gear == Gear.P && v.speedKmh == 0
            }, ::execute)
        } finally { climateBusy.set(false) }
    }

    private fun execute(action: String, value: Int): Result {
        Log.i(TAG, "control: $action $value")
        // Manual lock/unlock always run: the owner may be sitting inside. Auto walk-away lock is gated elsewhere.
        val moving = action in setOf("windows_open", "windows_close", "windows_stop", "windows_vent", "mirrors_fold", "mirrors_unfold", "tailgate_open")
        if (moving && !parkedStill(action)) return Result(false, "נדרשת קריאה חיה של רכב דולק בחניה (P) ובמהירות אפס")
        return try {
            when (action) {
                "ac_on" -> ok(call(AC, "start", 0), "המזגן הופעל")
                "ac_off" -> ok(call(AC, "stop", 0), "המזגן כובה")
                "ac_temp" -> {
                    if (value !in 17..33) return Result(false, "טמפרטורה בין 17 ל-33")
                    val unit = code(call(AC, "getTemperatureUnit")).takeIf { it != -99 } ?: 1
                    ok(call(AC, "setAcTemperature", 0, value, 0, unit), "הטמפרטורה כוונה ל-$value°")
                }
                "ac_fan" -> if (value !in 1..7) Result(false, "מהירות 1 עד 7") else ok(call(AC, "setAcWindLevel", 0, value), "מהירות מאוורר $value")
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
                // setAllWindowState(lf, rf, lr, rr): 1 open, 2 close, 3 stop, 5 vent (a small gap).
                "windows_open" -> ok(call(BODY, "setAllWindowState", 1, 1, 1, 1), "החלונות נפתחים")
                "windows_close" -> ok(call(BODY, "setAllWindowState", 2, 2, 2, 2), "החלונות נסגרים")
                "windows_stop" -> ok(call(BODY, "setAllWindowState", 3, 3, 3, 3), "החלונות נעצרו")
                "windows_vent" -> ok(call(BODY, "setAllWindowState", 5, 5, 5, 5), "החלונות נפתחים לאוורור")
                "mirrors_fold" -> ok(call(BODY, "setMirrorFoldState", 1), "המראות מתקפלות")
                "mirrors_unfold" -> ok(call(BODY, "setMirrorFoldState", 0), "המראות נפתחות")
                "tailgate_open" -> {
                    val r = call(SETTING, "voiceCtlBackDoor", 1)
                    if (r != null) Result(true, "תא המטען נפתח") else Result(false, "הרכב לא ענה")
                }
                "lock" -> if (CarHal.lock()) Result(true, "הרכב ננעל") else Result(false, "הרכב לא קיבל את הפקודה")
                "unlock" -> if (CarHal.unlock()) Result(true, "הרכב נפתח") else Result(false, "הרכב לא נפתח")
                "flash" -> if (CarHal.key(CarHal.KEY_FLASH)) Result(true, "האורות מהבהבים") else Result(false, "הרכב לא קיבל את הפקודה")
                "find" -> if (CarHal.key(CarHal.KEY_FIND)) Result(true, "הרכב צופר ומהבהב") else Result(false, "הרכב לא קיבל את הפקודה")
                else -> Result(false, "פעולה לא מוכרת")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "control $action failed: ${t.message}")
            Result(false, "שגיאה: ${t.message?.take(40)}")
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
        } catch (_: Throwable) {}
        return o
    }

    companion object {
        private const val TAG = "Controls"
        private const val AC = "android.hardware.bydauto.ac.BYDAutoAcDevice"
        private const val BODY = "android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice"
        private const val SETTING = "android.hardware.bydauto.setting.BYDAutoSettingDevice"
    }
}
