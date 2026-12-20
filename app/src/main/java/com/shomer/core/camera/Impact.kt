package com.shomer.core.camera

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import com.shomer.core.Log
import com.shomer.core.vehicle.CarContext
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Knock / bump detection while parked, from the head unit's accelerometer (if it has one).
 * Low rate (~5 Hz, SENSOR_DELAY_NORMAL), so it costs next to nothing. A bump is a jump of more than
 * [THRESHOLD] m/s² from the slowly tracked resting value; the car's own gravity and tilt are ignored.
 * Started only in Sentry and stopped when the car is switched on.
 *
 * Runs on its own looper thread, guarded: on this head unit the sensor framework reads Settings while
 * delivering an event, which throws SecurityException in a non-app process (2026-12-20: it took the recorder
 * and then the whole core down at switch-off). Here a throw is caught; after 3 the accelerometer is given up.
 */
class Impact(private val onBump: (Float) -> Unit) : SensorEventListener {
    private var sm: SensorManager? = null
    private var rest = FloatArray(3)
    private var primed = 0
    private var lastBump = 0L

    @Volatile private var thread: Thread? = null
    @Volatile private var looper: Looper? = null

    fun start(): Boolean {
        val ready = java.util.concurrent.CountDownLatch(1)
        var ok = false
        val t = Thread({
            Looper.prepare()
            looper = Looper.myLooper()
            try {
                val m = (CarContext.shell() ?: CarContext.get())!!.getSystemService(android.content.Context.SENSOR_SERVICE) as SensorManager
                val acc = m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
                if (acc == null) Log.i(TAG, "no accelerometer")
                else { m.registerListener(this, acc, SensorManager.SENSOR_DELAY_NORMAL, Handler(Looper.myLooper()!!)); sm = m; primed = 0; ok = true }
            } catch (t: Throwable) { Log.w(TAG, "accelerometer unavailable: ${t.message}") }
            ready.countDown()
            if (!ok) return@Thread
            Log.i(TAG, "watching for bumps")
            var fails = 0
            while (sm != null) {
                try { Looper.loop(); break } catch (t: Throwable) {
                    fails++
                    if (fails == 1) Log.w(TAG, "sensor delivery failed (${t.javaClass.simpleName}); retrying")
                    if (fails >= 3) { Log.w(TAG, "giving up the accelerometer: ${t.message}"); stop(); break }
                }
            }
        }, "impact").apply { isDaemon = true }
        thread = t
        t.start()
        ready.await(3, java.util.concurrent.TimeUnit.SECONDS)
        return ok
    }

    fun stop() {
        try { sm?.unregisterListener(this) } catch (_: Throwable) {}
        sm = null
        looper?.quitSafely(); looper = null
        thread = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        if (primed < 10) { for (i in 0..2) rest[i] = if (primed == 0) v[i] else rest[i] * 0.8f + v[i] * 0.2f; primed++; return }
        val dx = v[0] - rest[0]; val dy = v[1] - rest[1]; val dz = v[2] - rest[2]
        val jump = sqrt(dx * dx + dy * dy + dz * dz)
        for (i in 0..2) rest[i] = rest[i] * 0.98f + v[i] * 0.02f
        val now = System.currentTimeMillis()
        if (jump > THRESHOLD && now - lastBump > 10_000 && abs(jump) < 60) { lastBump = now; onBump(jump) }
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    companion object {
        private const val TAG = "Impact"
        const val THRESHOLD = 2.5f
    }
}
