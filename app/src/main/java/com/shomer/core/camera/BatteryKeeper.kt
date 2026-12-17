package com.shomer.core.camera

import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.shomer.core.Log
import com.shomer.core.vehicle.CarHal

/**
 * Keeps Sentry running for as long as the car is parked without flattening a battery (OverDrive's model):
 * - The 12V battery: at 12.0V or less the car's controller is woken, which makes the car charge the 12V
 *   from the big battery. Once it reads above 12.5V for 15 minutes the controller is let sleep again.
 *   Nothing is written while the 12V is healthy.
 * - The big battery: at [minSoc]% Sentry stops (0 = never).
 * - Last resort: under 11.6V Sentry stops whatever happens.
 * One reading a minute on its own thread (HAL calls can block), only while Sentry is on.
 */
class BatteryKeeper(private val minSoc: () -> Int, private val onStop: (String) -> Unit) {
    private var t: HandlerThread? = null
    private var h: Handler? = null
    private var woken = false
    private var healthySince = 0L
    private var stopped = false
    @Volatile var lastVolt: Double? = null
        private set
    @Volatile var lastSoc: Double? = null
        private set

    fun start() {
        if (t != null) return
        stopped = false
        val th = HandlerThread("mod-battery").apply { start() }
        t = th
        h = Handler(th.looper).also { it.post(tick) }
    }

    /** Car switched on (it charges everything itself) or Sentry ended. */
    fun stop() {
        val hh = h ?: return
        hh.removeCallbacksAndMessages(null)
        t?.quitSafely(); t = null; h = null
        woken = false; healthySince = 0
    }

    private val tick = object : Runnable {
        override fun run() {
            try { check() } catch (e: Throwable) { Log.w(TAG, "check: ${e.message}") }
            h?.postDelayed(this, 60_000)
        }
    }

    private fun check() {
        val v = CarHal.volt12(); val soc = CarHal.soc()
        lastVolt = v; lastSoc = soc
        val min = minSoc()
        if (!stopped && soc != null && min > 0 && soc <= min) {
            stopped = true; onStop("הסוללה הגדולה ירדה ל-${soc.toInt()}%"); return
        }
        if (v == null) return
        if (!stopped && v < HARD_STOP) { stopped = true; onStop("מצבר ה-12V ירד ל-${"%.1f".format(v)}V"); return }
        if (v <= WAKE_AT && !woken) {
            woken = CarHal.mcuWake(); healthySince = 0
            Log.i(TAG, "12V at ${v}V: woke the controller so the car charges it ($woken)")
        } else if (woken && v > SLEEP_ABOVE) {
            if (healthySince == 0L) healthySince = SystemClock.elapsedRealtime()
            if (SystemClock.elapsedRealtime() - healthySince >= 15 * 60_000L) {
                CarHal.mcuSleep(); woken = false; healthySince = 0
                Log.i(TAG, "12V healthy at ${v}V for 15 min: controller may sleep again")
            }
        } else healthySince = 0
    }

    companion object {
        private const val TAG = "Battery"
        const val WAKE_AT = 12.0
        const val SLEEP_ABOVE = 12.5
        const val HARD_STOP = 11.6
    }
}
