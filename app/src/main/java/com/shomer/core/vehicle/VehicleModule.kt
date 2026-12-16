package com.shomer.core.vehicle

import android.hardware.bydauto.bodywork.AbsBYDAutoBodyworkListener
import android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice
import android.hardware.bydauto.gearbox.BYDAutoGearboxDevice
import android.hardware.bydauto.speed.BYDAutoSpeedDevice
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module

/**
 * Car state: power, gear, speed. Reads only what the current situation needs:
 * - Power: BYD's event when it fires, plus a cheap confirming read (10 s on, 30 s off),
 *   because a missed ignition event must never leave us thinking the car is off.
 * - Gear: read 4 times a second, and only while the car is on. When it is off the gear is P,
 *   so nothing runs. (BYD's gear listener crashes in a shell process, so it is not used.)
 * - Speed: once a second, only while the car is on and out of P.
 * Every BYD call runs on this module's thread under a watchdog: if BYD hangs, the module
 * restarts instead of anything else waiting on it.
 */
class VehicleModule : Module {
    override val id = "vehicle"

    private var core: Core? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var body: BYDAutoBodyworkDevice? = null
    private var gearbox: BYDAutoGearboxDevice? = null
    private var speedDev: BYDAutoSpeedDevice? = null
    private var listener: AbsBYDAutoBodyworkListener? = null
    private var watchdog: Thread? = null

    @Volatile private var busySince = 0L
    @Volatile private var running = false
    private var state = VehicleState.UNKNOWN
    private var reads = 0L

    override fun start(core: Core) {
        this.core = core
        val ctx = CarContext.get() ?: throw IllegalStateException("אין גישה לשירותי הרכב")
        body = BYDAutoBodyworkDevice.getInstance(ctx)
        gearbox = BYDAutoGearboxDevice.getInstance(ctx)
        speedDev = try { BYDAutoSpeedDevice.getInstance(ctx) } catch (t: Throwable) { null }

        val t = HandlerThread("mod-vehicle").apply { start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        running = true

        listener = object : AbsBYDAutoBodyworkListener() {
            override fun onPowerLevelChanged(level: Int) {
                h.post { applyPower(Power.of(level)) }
            }
        }.also { l ->
            try {
                body?.registerListener(l)
            } catch (e: Throwable) {
                Log.w(TAG, "power listener unavailable, using reads only", e)
            }
        }

        h.post(powerTick)
        startWatchdog()
    }

    override fun stop() {
        running = false
        try {
            listener?.let { body?.unregisterListener(it) }
        } catch (_: Throwable) {}
        handler?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        watchdog?.interrupt()
        thread = null; handler = null; listener = null; watchdog = null
    }

    override fun detail(): String = "${state.power} · ${state.gear.label} · ${state.speedKmh} קמ״ש · $reads קריאות"

    private val powerTick = object : Runnable {
        override fun run() {
            if (!running) return
            guarded { body?.powerLevel }?.let { applyPower(Power.of(it)) }
            handler?.postDelayed(this, if (state.power.on) 10_000 else 30_000)
        }
    }

    private val gearTick = object : Runnable {
        override fun run() {
            if (!running || !state.power.on) return
            guarded { gearbox?.gearboxAutoModeType }?.let { apply(state.copy(gear = Gear.of(it))) }
            handler?.postDelayed(this, 250)
        }
    }

    private val speedTick = object : Runnable {
        override fun run() {
            if (!running || !state.driving) return
            guarded { speedDev?.currentSpeed }?.let { apply(state.copy(speedKmh = it.toInt().coerceAtLeast(0))) }
            handler?.postDelayed(this, 1_000)
        }
    }

    private fun applyPower(p: Power) {
        if (p == Power.UNKNOWN) return // bogus reading: keep what we know
        val wasOn = state.power.on
        apply(if (p.on) state.copy(power = p) else state.copy(power = p, gear = Gear.P, speedKmh = 0))
        if (p.on && !wasOn) {
            handler?.removeCallbacks(gearTick)
            handler?.post(gearTick)
        }
    }

    private fun apply(next: VehicleState) {
        val prevDriving = state.driving
        state = next.copy(updatedAt = System.currentTimeMillis())
        if (state.driving && !prevDriving) {
            handler?.removeCallbacks(speedTick)
            handler?.post(speedTick)
        }
        // Publish without the timestamp so observers wake only on real changes.
        core?.vehicle?.publish(state.copy(updatedAt = 0))
    }

    private inline fun <T> guarded(call: () -> T?): T? {
        busySince = SystemClock.elapsedRealtime()
        return try {
            reads++
            call()
        } catch (t: Throwable) {
            Log.w(TAG, "BYD read failed", t)
            null
        } finally {
            busySince = 0
        }
    }

    private fun startWatchdog() {
        watchdog = Thread({
            try {
                while (running) {
                    Thread.sleep(5_000)
                    val since = busySince
                    if (since != 0L && SystemClock.elapsedRealtime() - since > 5_000) {
                        core?.host?.fail(id, "שירות הרכב לא עונה")
                        return@Thread
                    }
                }
            } catch (_: InterruptedException) {}
        }, "vehicle-watchdog").apply { isDaemon = true; start() }
    }

    private companion object {
        const val TAG = "Vehicle"
    }
}
