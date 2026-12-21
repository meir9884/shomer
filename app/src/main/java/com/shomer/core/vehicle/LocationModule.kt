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
 *
 * Live BYD logs showed the GPS chip locked (~23 satellites, ~4 m) while this process (UID 2000)
 * had every `requestLocationUpdates` refused by appops, once a second. The car app now forwards
 * fixes over `/api/location`. The shell listener stays as a quiet fallback: one attempt, and only
 * when no app fix has arrived.
 */
class LocationModule : Module {
    override val id = "location"

    private lateinit var core: Core
    private var thread: HandlerThread? = null
    private var lm: LocationManager? = null
    private var listening = false
    private var fallbackTried = false
    private var unsubscribe: (() -> Unit)? = null
    private var handler: Handler? = null

    private val listener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            ingest(fromAndroid(l))
        }
        override fun onStatusChanged(p: String?, s: Int, b: Bundle?) {}
        override fun onProviderEnabled(p: String) {}
        override fun onProviderDisabled(p: String) {}
    }

    private val watchApp = object : Runnable {
        override fun run() {
            if (!listening) return
            val current = core.location.value
            // Fresh /api/location fixes already live in memory: skip the last_fix file read.
            if (!LocationIngest.skipDiskRead(current?.fresh() == true)) {
                val fromFile = LocationIngest.restore(core.paths.state)
                if (fromFile != null && (current == null || fromFile.at > current.at)) ingest(fromFile)
            }
            if (core.location.value?.fresh() != true) maybeFallback()
            val at = core.location.value?.at ?: 0L
            if (System.currentTimeMillis() - at > 60_000L) {
                try { com.shomer.core.LocationGrant.apply() } catch (_: Throwable) {}
            }
            handler?.postDelayed(this, 2_000)
        }
    }

    override fun start(core: Core) {
        this.core = core
        instance = this
        val t = HandlerThread("mod-location").apply { start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        restore()
        unsubscribe = core.vehicle.observe { v -> h.post { apply(v.power.on) } }
        h.post { apply(core.vehicle.value.power.on) }
    }

    fun ingest(fix: Fix) {
        core.location.publish(fix)
        LocationIngest.persist(core.paths.state, fix)
    }

    private fun restore() {
        LocationIngest.restore(core.paths.state)?.let { core.location.publish(it) }
    }

    private fun apply(on: Boolean) {
        if (on && !listening) {
            listening = true
            fallbackTried = false
            Log.i(TAG, "GPS on (waiting for the app sidecar)")
            handler?.post(watchApp)
        } else if (!on && listening) {
            stopFallback()
            listening = false
            handler?.removeCallbacks(watchApp)
            Log.i(TAG, "GPS off")
        }
    }

    /** One shell request if the app has not delivered a fresh fix. Never retried every second. */
    private fun maybeFallback() {
        if (fallbackTried) return
        fallbackTried = true
        try {
            val ctx = CarContext.shell() ?: return
            val m = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            lm = m
            if (!m.isProviderEnabled(LocationManager.GPS_PROVIDER)) Log.w(TAG, "GPS provider is off in settings")
            m.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { ingest(fromAndroid(it)) }
            m.requestLocationUpdates(LocationManager.GPS_PROVIDER, 5_000L, 0f, listener, thread!!.looper)
            Log.i(TAG, "GPS fallback: shell listener")
        } catch (t: Throwable) {
            Log.w(TAG, "GPS fallback unavailable: ${t.message}")
        }
    }

    private fun stopFallback() {
        try { lm?.removeUpdates(listener) } catch (_: Throwable) {}
        lm = null
    }

    override fun stop() {
        unsubscribe?.invoke()
        unsubscribe = null
        stopFallback()
        listening = false
        handler?.removeCallbacks(watchApp)
        thread?.quitSafely()
        thread = null
        handler = null
        if (instance === this) instance = null
    }

    override fun detail(): String {
        val f = core.location.value
        return when {
            !listening -> "כבוי (הרכב כבוי)"
            f == null || !f.fresh() -> "מחפש לוויינים…"
            else -> "%.5f, %.5f · ±%dמ׳".format(f.lat, f.lon, f.accuracyM)
        }
    }

    companion object {
        private const val TAG = "Location"
        @Volatile var instance: LocationModule? = null
            private set

        fun fromAndroid(l: Location) = Fix(
            l.latitude, l.longitude, (l.speed * 3.6f).toInt(), l.accuracy.toInt(),
            if (l.time > 0) l.time else System.currentTimeMillis(),
        )

        fun accept(core: Core, fix: Fix) {
            instance?.ingest(fix) ?: run {
                core.location.publish(fix)
                LocationIngest.persist(core.paths.state, fix)
            }
        }
    }
}
