package com.shomer.core.auto

import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.vehicle.Gear
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executors

/**
 * "When this happens, do that" — the owner's own rules, kept in state/rules.json.
 *
 * Triggers (events, never polling): car_on, car_off, gear_r, gear_d, gear_p, sentry_event, low_12v,
 * charge_start, charge_end, trip_end, speed_over (value = km/h).
 * Optional condition: only between two hours ("from"/"to", 0..23, may wrap past midnight).
 * Actions: any car control (ac_on, ac_temp…, see Controls), notify (text), save_clip, sentry_on, sentry_off.
 * Each rule runs at most once a minute, actions run in order on one worker thread, and moving-part
 * controls keep their own P-only check, so a rule can never move a window while driving.
 */
class AutomationModule : Module {
    override val id = "auto"

    private lateinit var core: Core
    private lateinit var file: File
    @Volatile private var rules = JSONArray()
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "mod-auto").apply { isDaemon = true } }
    private val unsub = mutableListOf<() -> Unit>()
    private val lastRun = HashMap<Int, Long>()
    private var lastPower: Boolean? = null
    private var lastGear = Gear.UNKNOWN
    private var wasOver = false
    @Volatile private var ran = 0

    override fun start(core: Core) {
        this.core = core
        file = File(core.paths.state, "rules.json")
        rules = try { JSONArray(file.readText()) } catch (_: Throwable) { JSONArray() }
        core.automations = this
        unsub += core.vehicle.observe { v ->
            val on = v.power.on
            if (lastPower != null && on != lastPower) fire(if (on) "car_on" else "car_off")
            lastPower = on
            if (v.gear != lastGear) {
                when (v.gear) { Gear.R -> fire("gear_r"); Gear.D -> fire("gear_d"); Gear.P -> fire("gear_p"); else -> {} }
                lastGear = v.gear
            }
            val limit = rules.let { r -> (0 until r.length()).mapNotNull { i -> r.optJSONObject(i)?.takeIf { it.optString("when") == "speed_over" }?.optInt("value") }.minOrNull() }
            if (limit != null) {
                val over = v.speedKmh > limit
                if (over && !wasOver) fire("speed_over", v.speedKmh)
                wasOver = over
            }
        }
        unsub += core.events.observe { e -> if (e != null) fire(e.first) }
    }

    override fun stop() {
        core.automations = null
        unsub.forEach { it() }; unsub.clear()
        worker.shutdownNow()
    }

    override fun detail() = "${rules.length()} כללים · הופעלו $ran"

    fun list(): JSONArray = rules

    /** Replaces all rules (the dashboard sends the full list). Invalid rules are dropped. */
    fun save(list: JSONArray): Int {
        val clean = JSONArray()
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (r.optString("when") !in TRIGGERS) continue
            val acts = r.optJSONArray("do") ?: continue
            if (acts.length() == 0 || acts.length() > 10) continue
            clean.put(r)
        }
        rules = clean
        file.writeText(clean.toString(1))
        return clean.length()
    }

    private fun fire(trigger: String, value: Int = 0) {
        val list = rules
        for (i in 0 until list.length()) {
            val r = list.optJSONObject(i) ?: continue
            if (r.optString("when") != trigger || !r.optBoolean("on", true)) continue
            if (trigger == "speed_over" && value <= r.optInt("value")) continue
            if (!inHours(r)) continue
            val now = System.currentTimeMillis()
            if (now - (lastRun[i] ?: 0) < 60_000) continue
            lastRun[i] = now
            ran++
            Log.i(TAG, "rule \"${r.optString("name")}\" ($trigger)")
            worker.execute { runActions(r) }
        }
    }

    private fun inHours(r: JSONObject): Boolean {
        if (!r.has("from") || !r.has("to")) return true
        val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        val a = r.optInt("from"); val b = r.optInt("to")
        return if (a <= b) h in a until b else h >= a || h < b
    }

    private fun runActions(r: JSONObject) {
        val acts = r.optJSONArray("do") ?: return
        for (i in 0 until acts.length()) {
            val a = acts.optJSONObject(i) ?: continue
            val what = a.optString("a")
            try {
                when (what) {
                    "notify" -> core.notifier?.send("⚙️ ${a.optString("text").ifEmpty { r.optString("name") }}")
                    "save_clip" -> core.recorder?.saveClip()
                    "sentry_on" -> { core.recorder?.setSentry(true); note("control", "Sentry הופעל", true) }
                    "sentry_off" -> { core.recorder?.setSentry(false); note("control", "Sentry כובה", true) }
                    "wait" -> Thread.sleep(a.optLong("value").coerceIn(0, 600) * 1000)
                    else -> {
                        val res = core.controls.run(what, a.optInt("value"))
                        val ev = when (what) { "lock" -> "manual_lock"; "unlock" -> "manual_unlock"; else -> "control" }
                        note(ev, res.message, res.ok)
                        if (!res.ok) Log.w(TAG, "rule action $what: ${res.message}")
                    }
                }
            } catch (t: Throwable) { Log.w(TAG, "rule action $what failed: ${t.message}") }
        }
    }

    private fun note(event: String, detail: String, ok: Boolean) {
        try { core.activity.append(event, "automation", detail = detail, ok = ok) } catch (_: Throwable) {}
    }

    companion object {
        private const val TAG = "Auto"
        val TRIGGERS = setOf("car_on", "car_off", "gear_r", "gear_d", "gear_p", "sentry_event", "low_12v",
            "charge_start", "charge_end", "trip_end", "speed_over", "impact", "auto_lock", "auto_unlock")
    }
}
