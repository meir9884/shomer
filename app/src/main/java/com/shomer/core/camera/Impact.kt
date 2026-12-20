package com.shomer.core.camera

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import com.shomer.core.Log
import com.shomer.core.vehicle.CarContext
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Knock / bump detection while parked, from the head unit's accelerometer (if it has one).
 * Low rate (~5 Hz, SENSOR_DELAY_NORMAL), so it costs next to nothing. A bump is a jump of more than
 * [THRESHOLD] m/s² from the slowly tracked resting value; the car's own gravity and tilt are ignored.
 * Started only in Sentry and stopped when the car is switched on.
 */
class Impact(private val handler: Handler, private val onBump: (Float) -> Unit) : SensorEventListener {
    private var sm: SensorManager? = null
    private var rest = FloatArray(3)
    private var primed = 0
    private var lastBump = 0L

    fun start(): Boolean {
        return try {
            val m = (CarContext.shell() ?: CarContext.get())!!.getSystemService(android.content.Context.SENSOR_SERVICE) as SensorManager
            val acc = m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return false.also { Log.i(TAG, "no accelerometer") }
            m.registerListener(this, acc, SensorManager.SENSOR_DELAY_NORMAL, handler)
            sm = m; primed = 0
            Log.i(TAG, "watching for bumps")
            true
        } catch (t: Throwable) { Log.w(TAG, "accelerometer unavailable: ${t.message}"); false }
    }

    fun stop() {
        try { sm?.unregisterListener(this) } catch (_: Throwable) {}
        sm = null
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
