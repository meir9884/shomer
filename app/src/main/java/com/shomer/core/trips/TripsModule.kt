package com.shomer.core.trips

import com.shomer.core.Core
import com.shomer.core.Deadline
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.Topic
import com.shomer.core.vehicle.CarContext
import com.shomer.core.vehicle.Gear
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Battery, range, odometer, 12V and tyres as the car reports them (NaN / -1 = the car did not answer). */
data class CarStats(
    val socPct: Double = Double.NaN,
    val evRangeKm: Int = -1,
    val fuelPct: Int = -1,
    val odometerKm: Double = Double.NaN,
    val volt12: Double = Double.NaN,
    val tyres: List<Int> = emptyList(),
    val at: Long = 0,
)

/**
 * Trips and charging, from the car's own numbers (odometer and battery %), not from integrating speed.
 * - Reads every 30 s while the car is on, every 5 min while off (a handful of Binder calls, no polling loops
 *   in between). Also publishes the 12V voltage, which Sentry uses to stop before the battery runs low.
 * - A trip: from leaving P to switching off. Saved: times, km, battery % and fuel % used, top/average speed, start/end place.
 * - A charge: battery % rising while parked. Saved: times, % added, estimated kWh and cost (configurable tariff).
 * Files: state/trips.jsonl, state/charges.jsonl (one JSON per line; small: ~200 bytes each).
 */
class TripsModule : Module {
    override val id = "trips"

    private lateinit var core: Core
    private lateinit var tripsFile: File
    private lateinit var chargesFile: File
    private lateinit var confFile: File
    private lateinit var parksFile: File
    private lateinit var parkNowFile: File
    /** The parking in progress (persisted so a core restart does not lose it). */
    @Volatile private var park: JSONObject? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    private val unsub = mutableListOf<() -> Unit>()

    private var trip: JSONObject? = null
    @Volatile var chargingNow = false
        private set
    private var tripMax = 0
    private var tripSpeedSum = 0L
    private var tripSpeedN = 0
    private var charge: JSONObject? = null
    private var lastSocRise = 0L
    @Volatile private var detail = "ממתין"

    override fun start(core: Core) {
        this.core = core
        tripsFile = File(core.paths.state, "trips.jsonl")
        chargesFile = File(core.paths.state, "charges.jsonl")
        confFile = File(core.paths.state, "energy.conf")
        parksFile = File(core.paths.state, "parks.jsonl")
        parkNowFile = File(core.paths.state, "park_now.json")
        park = try { if (parkNowFile.exists()) JSONObject(parkNowFile.readText()) else null } catch (_: Throwable) { null }
        running = true
        unsub += core.vehicle.observe { v ->
            if (v.power.on && v.gear != Gear.P && v.gear != Gear.UNKNOWN && trip == null) thread?.interrupt() // read now: a trip starts
            if (!v.power.on && trip != null) thread?.interrupt()
            if (v.power.on && park != null) thread?.interrupt() // close the parking with the numbers from before the start
            if (!v.power.on && park == null && trip == null) thread?.interrupt()
            if (trip != null && v.speedKmh > 0) { tripMax = maxOf(tripMax, v.speedKmh); tripSpeedSum += v.speedKmh; tripSpeedN++ }
        }
        core.trips = this
        thread = Thread({ loop() }, "mod-trips").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        core.trips = null
        unsub.forEach { it() }; unsub.clear()
        thread?.interrupt(); thread = null
    }

    override fun detail() = detail

    private fun loop() {
        while (running) {
            try { step() } catch (t: Throwable) { Log.w(TAG, "step failed: ${t.message}") }
            val on = core.vehicle.value.power.on
            try { Thread.sleep(if (on || charge != null) 30_000 else 300_000) } catch (_: InterruptedException) {}
        }
    }

    private fun step() {
        val s = Deadline.run(5, "stats") { read() } ?: return
        core.stats.publish(s)
        val v = core.vehicle.value
        val now = System.currentTimeMillis()
        val fix = core.location.value?.takeIf { it.fresh(now) }

        // ---- trips
        if (trip == null && v.power.on && v.gear != Gear.P && v.gear != Gear.UNKNOWN && !s.odometerKm.isNaN()) {
            trip = JSONObject().put("start", now).put("odo0", s.odometerKm).put("soc0", s.socPct.orNull()).put("fuel0", s.fuelPct.takeIf { it >= 0 })
                .put("path", org.json.JSONArray())
                .also { o -> fix?.let { o.put("lat0", it.lat).put("lon0", it.lon); TripPath.append(o.getJSONArray("path"), it.lat, it.lon) } }
            tripMax = 0; tripSpeedSum = 0; tripSpeedN = 0
            Log.i(TAG, "trip started at ${s.odometerKm} km")
        }
        val t = trip
        if (t != null) {
            val path = t.optJSONArray("path") ?: org.json.JSONArray().also { t.put("path", it) }
            fix?.let { TripPath.append(path, it.lat, it.lon) }
        }
        if (t != null && !v.power.on) {
            trip = null
            val km = if (s.odometerKm.isNaN()) 0.0 else s.odometerKm - t.getDouble("odo0")
            if (km >= 0.2) {
                t.put("end", now).put("km", round1(km)).put("soc1", s.socPct.orNull()).put("fuel1", s.fuelPct.takeIf { it >= 0 })
                    .put("maxKmh", tripMax).put("avgKmh", if (tripSpeedN > 0) (tripSpeedSum / tripSpeedN).toInt() else 0)
                fix?.let { t.put("lat1", it.lat).put("lon1", it.lon); t.optJSONArray("path")?.let { p -> TripPath.append(p, it.lat, it.lon) } }
                append(tripsFile, t)
                core.emit("trip_end")
                Log.i(TAG, "trip saved: ${round1(km)} km")
            }
        }

        // ---- charging: battery % rising while parked
        val soc = s.socPct
        if (!soc.isNaN() && v.gear != Gear.D && v.speedKmh == 0) {
            val c = charge
            if (c == null) {
                val last = lastSoc
                if (!last.isNaN() && soc >= last + 1.0) {
                    charge = JSONObject().put("start", now).put("soc0", last)
                        .also { o -> fix?.let { o.put("lat", it.lat).put("lon", it.lon) } }
                    lastSocRise = now
                    core.emit("charge_start")
                    Log.i(TAG, "charging detected from $last%")
                }
            } else {
                if (soc > c.optDouble("socMax", c.getDouble("soc0"))) { c.put("socMax", soc); lastSocRise = now }
                if (now - lastSocRise > 20 * 60_000L) finishCharge(c, now)
            }
        } else charge?.let { finishCharge(it, now) }
        if (!soc.isNaN()) lastSoc = soc
        chargingNow = charge != null

        parkStep(v.power.on, s, now, core.location.value?.takeIf { now - it.at < 30 * 60_000L })

        detail = buildString {
            if (!s.socPct.isNaN()) append("סוללה ${s.socPct.toInt()}%")
            if (s.evRangeKm >= 0) append(" · ${s.evRangeKm} ק״מ חשמלי")
            if (!s.volt12.isNaN()) append(" · 12V: ${"%.1f".format(s.volt12)}")
            if (trip != null) append(" · בנסיעה")
            if (charge != null) append(" · בטעינה")
        }.ifEmpty { "אין נתונים מהרכב" }
    }

    private var lastSoc = Double.NaN

    // ---- parking energy: from switching off to switching on
    private fun parkStep(on: Boolean, s: CarStats, now: Long, fix: com.shomer.core.vehicle.Fix?) {
        val soc = s.socPct.takeIf { !it.isNaN() }
        val volt = s.volt12.takeIf { !it.isNaN() }
        val p = park
        if (!on && p == null) {
            if (soc == null && volt == null) return
            park = ParkLog.start(now, soc, volt, s.fuelPct.takeIf { it >= 0 }, fix?.lat, fix?.lon)
            savePark(); Log.i(TAG, "parking started: soc=$soc volt=$volt"); return
        }
        if (p == null) return
        if (!p.has("lat")) fix?.let { p.put("lat", it.lat).put("lon", it.lon) }
        if (!on) {
            val awake = core.parked?.holdingNow == true
            val st = core.recorder?.sentryState ?: ""
            ParkLog.sample(p, now, soc, volt, awake, sentry = st == "שומר" || st.startsWith("אירוע"))
            savePark(); return
        }
        park = null
        try { parkNowFile.delete() } catch (_: Throwable) {}
        val (cap, price) = conf()
        val done = ParkLog.finish(p, now, soc, volt, cap, price)
        if (now - done.getLong("start") < 5 * 60_000L) return // a quick stop is not a parking
        append(parksFile, done)
        core.emit("park_end")
        Log.i(TAG, "parking saved: ${(now - done.getLong("start")) / 60_000} min, used ${done.opt("usedPct")}%, 12V ${done.opt("volt0")}→${done.opt("volt1")}")
    }

    private fun savePark() {
        val p = park ?: return
        try { parkNowFile.parentFile?.mkdirs(); parkNowFile.writeText(p.toString()) } catch (_: Throwable) {}
    }

    /** Parkings newest first, and the one in progress (null when the car is on). */
    fun parks(limit: Int = 60): JSONObject = JSONObject()
        .put("parks", tail(parksFile, limit)).put("now", park?.let { JSONObject(it.toString()) } ?: JSONObject.NULL)
        .put("battery_kwh", conf().first).put("price_kwh", conf().second)

    private fun finishCharge(c: JSONObject, now: Long) {
        charge = null
        val added = c.optDouble("socMax", c.getDouble("soc0")) - c.getDouble("soc0")
        if (added < 2) return
        val conf = conf()
        val kwh = added / 100.0 * conf.first
        c.put("end", now).put("addedPct", round1(added)).put("kwh", round1(kwh)).put("cost", round1(kwh * conf.second))
        append(chargesFile, c)
        core.emit("charge_end")
        Log.i(TAG, "charge saved: +${round1(added)}%")
    }

    /** (usable battery kWh, price per kWh in ₪). Seal U DM-i: 26.6 kWh; home tariff about 0.64 ₪ incl. VAT. */
    fun conf(): Pair<Double, Double> {
        val p = java.util.Properties().apply { try { confFile.inputStream().use { load(it) } } catch (_: Throwable) {} }
        return (p.getProperty("battery_kwh")?.toDoubleOrNull() ?: 26.6) to (p.getProperty("price_kwh")?.toDoubleOrNull() ?: 0.64)
    }

    fun setConf(kwh: Double?, price: Double?) {
        val (k, pr) = conf()
        confFile.writeText("battery_kwh=${(kwh ?: k).coerceIn(5.0, 150.0)}\nprice_kwh=${(price ?: pr).coerceIn(0.0, 10.0)}\n")
    }

    /** Latest trips and charges, newest first. */
    fun history(limit: Int = 100): JSONObject = JSONObject()
        .put("trips", tail(tripsFile, limit)).put("charges", tail(chargesFile, limit))
        .put("battery_kwh", conf().first).put("price_kwh", conf().second)

    private fun tail(f: File, limit: Int): JSONArray {
        val a = JSONArray()
        if (!f.exists()) return a
        f.readLines().takeLast(limit).asReversed().forEach { l -> try { a.put(JSONObject(l)) } catch (_: Throwable) {} }
        return a
    }

    private fun append(f: File, o: JSONObject) {
        f.parentFile?.mkdirs()
        f.appendText(o.toString() + "\n")
        if (f.length() > 2_000_000) { val keep = f.readLines().takeLast(5000); f.writeText(keep.joinToString("\n", postfix = "\n")) }
    }

    // ---------- reading the car ----------

    private val devices = HashMap<String, Any?>()
    private fun dev(cls: String) = devices.getOrPut(cls) {
        try { Class.forName(cls).getMethod("getInstance", android.content.Context::class.java).invoke(null, CarContext.get()) } catch (_: Throwable) { null }
    }
    private fun get(cls: String, m: String, vararg a: Int): Number? {
        val d = dev(cls) ?: return null
        val meth = d.javaClass.methods.firstOrNull { it.name == m && it.parameterTypes.size == a.size } ?: return null
        return try { meth.invoke(d, *a.toTypedArray()) as? Number } catch (_: Throwable) { null }
    }

    private fun read(): CarStats {
        val soc = get(STAT, "getElecPercentageValue")?.toDouble()?.takeIf { it in 0.0..100.0 } ?: Double.NaN
        val range = get(STAT, "getElecDrivingRangeValue")?.toInt()?.takeIf { it in 0..1500 } ?: -1
        val fuel = get(STAT, "getFuelPercentageValue")?.toInt()?.takeIf { it in 0..100 } ?: -1
        val odo = get(STAT, "getTotalMileageValue")?.toDouble()?.takeIf { it in 0.0..2_000_000.0 } ?: Double.NaN
        val volt = get(OTA, "getBatteryPowerVoltage")?.toDouble()?.takeIf { it in 0.1..20.0 } ?: Double.NaN
        val tyres = (1..4).map { get(TYRE, "getTyrePressureValue", it)?.toInt() ?: -1 }
        return CarStats(soc, range, fuel, odo, volt, tyres, System.currentTimeMillis())
    }

    private fun Double.orNull(): Double? = if (isNaN()) null else round1(this)
    private fun round1(d: Double) = Math.round(d * 10) / 10.0

    companion object {
        private const val TAG = "Trips"
        private const val STAT = "android.hardware.bydauto.statistic.BYDAutoStatisticDevice"
        private const val OTA = "android.hardware.bydauto.ota.BYDAutoOtaDevice"
        private const val TYRE = "android.hardware.bydauto.tyre.BYDAutoTyreDevice"
    }
}
