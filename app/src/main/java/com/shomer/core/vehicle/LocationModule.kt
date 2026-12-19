package com.shomer.core.vehicle

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module

/** One GPS reading. [at] is wall-clock ms; a fix older than a few seconds should not be burned in. */
data class Fix(val lat: Double, val lon: Double, val speedKmh: Int, val accuracyM: Int, val at: Long) {
    fun fresh(now: Long = System.currentTimeMillis()) = now - at < 5_000
}

/**
 * GPS position while the car is on (off = no updates at all, nothing runs).
 * Uses the system's shell package as the caller: the core runs as the shell user, and that package
 * holds the location permission for it, so no tricks with other packages are needed.
 */
class LocationModule : Module {
    override val id = "location"

    private lateinit var core: Core
    private var thread: HandlerThread? = null
    private var lm: LocationManager? = null
    private var listening = false
    private var unsubscribe: (() -> Unit)? = null
    private var fixes = 0L

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            fixes++
            val fix = Fix(l.latitude, l.longitude, (l.speed * 3.6f).toInt(), l.accuracy.toInt(), System.currentTimeMillis())
            core.location.publish(fix)
            persist(fix)
        }
        override fun onStatusChanged(p: String?, s: Int, b: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    override fun start(core: Core) {
        this.core = core
        val ctx = CarContext.shell() ?: throw IllegalStateException("אין גישה לשירות המיקום")
        lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val t = HandlerThread("mod-location").apply { start() }
        thread = t
        val h = Handler(t.looper)
        restore()
        unsubscribe = core.vehicle.observe { v -> h.post { apply(v.power.on) } }
        h.post { apply(core.vehicle.value.power.on) }
    }

    /** Last fix survives a restart while parked (GPS is off then), for the proximity safe zone. */
    private fun persist(f: Fix) {
        try {
            java.io.File(core.paths.state, "last_fix").writeText("${f.lat} ${f.lon} ${f.accuracyM} ${f.at}")
        } catch (_: Throwable) {}
    }

    private fun restore() {
        try {
            val p = java.io.File(core.paths.state, "last_fix").readText().trim().split(' ')
            if (p.size >= 4) core.location.publish(Fix(p[0].toDouble(), p[1].toDouble(), 0, p[2].toInt(), p[3].toLong()))
        } catch (_: Throwable) {}
    }

    private fun apply(on: Boolean) {
        val m = lm ?: return
        if (on && !listening) {
            if (!m.isProviderEnabled(LocationManager.GPS_PROVIDER)) Log.w(TAG, "GPS provider is off in settings")
            m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, thread!!.looper)
            listening = true
            Log.i(TAG, "GPS on")
        } else if (!on && listening) {
            m.removeUpdates(listener)
            listening = false
            Log.i(TAG, "GPS off")
        }
    }

    override fun stop() {
        unsubscribe?.invoke()
        unsubscribe = null
        try { lm?.removeUpdates(listener) } catch (_: Throwable) {}
        listening = false
        thread?.quitSafely()
        thread = null
    }

    override fun detail(): String {
        val f = core.location.value
        return when {
            !listening -> "כבוי (הרכב כבוי)"
            f == null || !f.fresh() -> "מחפש לוויינים…"
            else -> "%.5f, %.5f · ±%dמ׳".format(f.lat, f.lon, f.accuracyM)
        }
    }

    companion object { private const val TAG = "Location" }
}
