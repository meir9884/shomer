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
        // Ask on the vehicle thread only for updates. Normal parked speed data can be stale.
        core.updateParked = {
            val reply = java.util.concurrent.CompletableFuture<Boolean>()
            h.post {
                val ok = running && state.power.on &&
                    guarded { body?.powerLevel }?.let { Power.of(it).on } == true &&
                    guarded { gearbox?.gearboxAutoModeType } == Gear.P.code &&
                    guarded { speedDev?.currentSpeed }?.toDouble() == 0.0
                reply.complete(ok)
            }
            try { reply.get(1200, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) { false }
        }

        // No extra timer. Coalesce concurrent checks and expire queued calls on timeout.
        val checking = java.util.concurrent.atomic.AtomicBoolean()
        core.readPowerCheck = checkNow@{
            if (!running || !checking.compareAndSet(false, true)) return@checkNow null
            val reply = java.util.concurrent.CompletableFuture<PowerCheck?>()
            val started = SystemClock.elapsedRealtime()
            if (!h.post {
                try {
                    val sample = if (running && SystemClock.elapsedRealtime() - started < 1000)
                        PowerCheck.read({ guarded { body?.powerLevel } },
                            { guarded { gearbox?.gearboxAutoModeType } },
                            { guarded { speedDev?.currentSpeed }?.toDouble() })
                    else null
                    reply.complete(if (running && SystemClock.elapsedRealtime() - started < 1500) sample else null)
                } finally { checking.set(false) }
            }) { checking.set(false); return@checkNow null }
            try { reply.get(1500, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
        }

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
        core?.updateParked = { false }
        core?.readPowerCheck = { null }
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
            readSignals()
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

    // ---- turn indicator and parking sensors (camera views) ----
    // Their classes have no stubs here, so they are reached by reflection, methods looked up once.
    private var light: Any? = null
    private var radar: Any? = null
    private var turnGetter: java.lang.reflect.Method? = null
    private var radarGetter: java.lang.reflect.Method? = null
    private var signalsReady = false
    private var turnSeen = Turn.NONE
    private var turnSeenAt = 0L

    private fun initSignals() {
        signalsReady = true
        val ctx = CarContext.get() ?: return
        try {
            val c = Class.forName("android.hardware.bydauto.light.BYDAutoLightDevice")
            light = c.getMethod("getInstance", android.content.Context::class.java).invoke(null, ctx)
            turnGetter = c.getMethod("getTurnLightFlashState")
        } catch (t: Throwable) { Log.w(TAG, "turn indicator unavailable: ${t.message}") }
        try {
            val c = Class.forName("android.hardware.bydauto.radar.BYDAutoRadarDevice")
            radar = c.getMethod("getInstance", android.content.Context::class.java).invoke(null, ctx)
            radarGetter = c.getMethod("getAllRadarProbeStates")
        } catch (t: Throwable) { Log.w(TAG, "parking sensors unavailable: ${t.message}") }
    }

    /** Called with the gear read, 4 times a second while the car is on. Cheap: two getters. */
    private fun readSignals() {
        if (!signalsReady) initSignals()
        val now = android.os.SystemClock.elapsedRealtime()
        // Flash state: 1 off, 2/3 left, 4/5 right, 6/7 hazard. Held 1.2 s so the blink's dark phase
        // and short gaps between flashes don't close and reopen the camera view.
        val raw = guarded { turnGetter?.invoke(light) as? Int }
        val t = when (raw) { 2, 3 -> Turn.LEFT; 4, 5 -> Turn.RIGHT; 6, 7 -> Turn.HAZARD; else -> Turn.NONE }
        if (t != Turn.NONE) { turnSeen = t; turnSeenAt = now }
        val turn = if (now - turnSeenAt < 1_200) turnSeen else Turn.NONE
        val states = guarded { radarGetter?.invoke(radar) as? IntArray }
        val near = HashMap<Int, Int>()
        states?.forEachIndexed { i, st -> if (i < 8 && (st == 3 || st == 4)) near[i] = st }
        if (turn != state.turn || near != state.near) apply(state.copy(turn = turn, near = near))
    }

    private fun applyPower(p: Power) {
        if (p == Power.UNKNOWN) return // bogus reading: keep what we know
        val wasOn = state.power.on
        apply(if (p.on) state.copy(power = p) else state.copy(power = p, gear = Gear.P, speedKmh = 0, turn = Turn.NONE, near = emptyMap()))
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
