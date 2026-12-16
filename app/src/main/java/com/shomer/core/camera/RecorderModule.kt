package com.shomer.core.camera

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import com.shomer.core.Core
import com.shomer.core.Deadline
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.health.Health
import com.shomer.core.health.Level
import com.shomer.core.vehicle.VehicleState
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Drive recording: while the car is on, the four surround cameras are recorded as one 2x2 grid,
 * in back-to-back segments, with time/speed/gear burned in and a per-second data file beside each clip.
 *
 * The car comes first:
 * - It records only while the car is on, and stops at once when it turns off.
 * - The camera is never closed in R or within [QUIET_MS] of a gear change: closing it while the car
 *   opens its own reverse view crashed BYD's camera service on this car (black reverse screen).
 *   The service serves both clients at once, so recording simply continues through R.
 * - When the head unit is under strain the frame rate drops to 10; when critical, recording pauses.
 * All camera and GPU work runs on this module's own thread; encoder output on a second one.
 */
class RecorderModule : Module {
    override val id = "recorder"

    private lateinit var core: Core
    private lateinit var config: RecorderConfig
    private var storage: Storage? = null
    private var thread: HandlerThread? = null
    private var h: Handler? = null
    private val unsubscribe = mutableListOf<() -> Unit>()

    // One recording session (null when idle). Touched only on the module thread.
    private class Session(
        val camera: AvmCamera,
        val encoder: SegmentEncoder,
        val renderer: GridRenderer,
        val texture: SurfaceTexture,
        val cameraSurface: Surface,
        val drain: Thread,
        val startedAt: Long,
    ) {
        /** When the next recorded frame is due (System.nanoTime). */
        var lastDrawNs = 0L
        var lastFrameAt = SystemClock.elapsedRealtime()
        var drawn = 0L
        var file: File? = null
        var fileStartedAt = 0L
        var rotating = false
        var data: FileWriter? = null
    }

    private var session: Session? = null
    private var pendingStart: Runnable? = null
    private var lastGear = com.shomer.core.vehicle.Gear.UNKNOWN
    private var gearChangedAt = 0L
    private val retryDecide = Runnable { decide() }
    @Volatile private var status = "ממתין"
    private var sessionsStarted = 0

    override fun start(core: Core) {
        this.core = core
        config = RecorderConfig.load(File(core.paths.state, "recorder.conf"))
        if (!config.enabled) { status = "כבוי בהגדרות"; return }
        storage = Storage()
        val t = HandlerThread("mod-recorder").apply { start() }
        thread = t
        val handler = Handler(t.looper)
        h = handler
        unsubscribe += core.vehicle.observe { handler.post { decide() } }
        unsubscribe += core.health.observe { handler.post { decide() } }
        handler.post { decide() }
    }

    override fun stop() {
        unsubscribe.forEach { it() }
        unsubscribe.clear()
        val handler = h ?: return
        h = null
        // Close the session on its own thread, but never wait more than a few seconds for it.
        Deadline.run(6, "recorder-stop") {
            val done = java.util.concurrent.CountDownLatch(1)
            handler.post { endSession("stop"); done.countDown() }
            done.await()
        }
        thread?.quitSafely()
        thread = null
    }

    override fun detail(): String = status

    // ---------- decisions ----------

    private fun wanted(v: VehicleState, health: Health): Boolean =
        v.power.on && !(config.releaseOnReverse && v.reversing) && health.level != Level.CRITICAL

    private fun decide() {
        val handler = h ?: return
        val v = core.vehicle.value
        val health = core.health.value
        if (v.gear != lastGear) { lastGear = v.gear; gearChangedAt = SystemClock.elapsedRealtime() }
        val want = wanted(v, health)
        when {
            want && session == null && pendingStart == null -> {
                // Short settle time after switching on or leaving R, so a quick flip does not churn the camera.
                val delay = if (sessionsStarted == 0) 2_000L else 800L
                val r = Runnable { pendingStart = null; if (wanted(core.vehicle.value, core.health.value)) beginSession() }
                pendingStart = r
                handler.postDelayed(r, delay)
                status = "מתחיל להקליט…"
            }
            !want -> {
                pendingStart?.let { handler.removeCallbacks(it) }
                pendingStart = null
                // Don't close the camera while the car may be opening or closing its own camera view.
                val quietFor = SystemClock.elapsedRealtime() - gearChangedAt
                if (session != null && (v.reversing && !config.releaseOnReverse || quietFor < QUIET_MS)) {
                    handler.removeCallbacks(retryDecide)
                    handler.postDelayed(retryDecide, QUIET_MS - quietFor.coerceAtMost(QUIET_MS) + 100)
                    return
                }
                if (session != null) {
                    endSession(when {
                        v.reversing -> "reverse"
                        health.level == Level.CRITICAL -> "strain"
                        else -> "car off"
                    })
                }
                status = when {
                    !v.power.on -> "ממתין (הרכב כבוי)"
                    v.reversing -> "מושהה ברוורס"
                    else -> "מושהה: עומס על המערכת"
                }
            }
        }
    }

    // ---------- session ----------

    private fun beginSession() {
        val st = storage ?: return
        val handler = h ?: return
        try {
            st.makeRoom()
            val encoder = SegmentEncoder(
                GridRenderer.GRID_W, GridRenderer.GRID_H, config.fps, config.bitrateMbps * 1_000_000,
                nextFile = { st.makeRoom(); st.newSegment() },
                onClosed = { f, n -> Log.i(TAG, "saved ${f.name}: $n frames, ${f.length() / 1024 / 1024}MB") },
            )
            val renderer = GridRenderer(encoder.inputSurface)
            val texture = SurfaceTexture(renderer.cameraTexture).apply {
                setDefaultBufferSize(AvmCamera.STRIP_W, AvmCamera.STRIP_H)
            }
            val cameraSurface = Surface(texture)
            val drain = Thread({ encoder.drainLoop() }, "mod-recorder-enc").apply { start() }
            val camera = AvmCamera(0)
            val s = Session(camera, encoder, renderer, texture, cameraSurface, drain, SystemClock.elapsedRealtime())
            session = s
            texture.setOnFrameAvailableListener({ onFrame() }, handler)
            val t0 = SystemClock.elapsedRealtime()
            camera.start(cameraSurface)
            sessionsStarted++
            Log.i(TAG, "recording started in ${SystemClock.elapsedRealtime() - t0}ms → ${st.base} (${encoder.mime})")
            handler.post(tick)
        } catch (t: Throwable) {
            Log.e(TAG, "could not start recording: ${Deadline.rootCause(t)}", t)
            endSession("start failed")
            core.host.fail(id, "ההקלטה לא התחילה: ${Deadline.rootCause(t)}", t)
        }
    }

    private fun endSession(reason: String) {
        val s = session ?: return
        session = null
        h?.removeCallbacks(tick)
        val t0 = SystemClock.elapsedRealtime()
        s.camera.stop() // first: the car gets its cameras back before anything else is tidied up
        val released = SystemClock.elapsedRealtime() - t0
        s.texture.setOnFrameAvailableListener(null)
        s.encoder.finish()
        s.drain.join(4_000)
        if (s.drain.isAlive) s.drain.interrupt()
        try { s.data?.close() } catch (_: Throwable) {}
        try { s.renderer.release() } catch (_: Throwable) {}
        s.cameraSurface.release()
        s.texture.release()
        Log.i(TAG, "recording stopped ($reason): cameras released in ${released}ms, " +
            "${s.drawn} frames, slowest GPU pass ${s.renderer.slowestMs}ms")
    }

    /** A camera frame arrived (module thread). Encode it only if it is time for the next recorded frame. */
    private fun onFrame() {
        val s = session ?: return
        val now = System.nanoTime()
        val fps = if (core.health.value.level == Level.STRAINED) minOf(config.fps, 10) else config.fps
        val interval = 1_000_000_000L / fps
        // Steady budget: the next frame is due one interval after the last one was due (not after it was
        // drawn), so picking from the camera's ~25 fps averages exactly the target rate.
        val draw = now >= s.lastDrawNs
        if (draw) s.lastDrawNs = maxOf(s.lastDrawNs + interval, now - interval)
        try {
            s.renderer.frame(s.texture, draw, now)
        } catch (t: Throwable) {
            Log.e(TAG, "GPU pass failed", t)
            endSession("gpu error")
            core.host.fail(id, "שגיאת GPU: ${Deadline.rootCause(t)}", t)
            return
        }
        s.lastFrameAt = SystemClock.elapsedRealtime()
        if (draw) s.drawn++
    }

    /** Once a second: burned-in line, data file, segment rotation, stall check, status. */
    private val tick = object : Runnable {
        override fun run() {
            val s = session ?: return
            val now = System.currentTimeMillis()
            val v = core.vehicle.value

            if (config.burnIn) {
                s.renderer.setText("${STAMP.format(Date(now))}   ${"%3d".format(v.speedKmh)} km/h   ${v.gear.label}")
            }

            val f = s.encoder.currentFile
            if (f != null && f != s.file) {
                try { s.data?.close() } catch (_: Throwable) {}
                s.file = f
                s.fileStartedAt = SystemClock.elapsedRealtime()
                s.rotating = false
                s.data = try { FileWriter(File(f.path.removeSuffix(".mp4") + ".jsonl")) } catch (_: Throwable) { null }
            }
            try {
                s.data?.apply {
                    write("{\"t\":$now,\"speed\":${v.speedKmh},\"gear\":\"${v.gear.label}\",\"power\":\"${v.power.name}\"}\n")
                    flush()
                }
            } catch (_: Throwable) {}

            if (!s.rotating && s.file != null &&
                SystemClock.elapsedRealtime() - s.fileStartedAt >= config.segmentSeconds * 1000L) {
                s.rotating = true
                s.encoder.rotate()
            }

            if (SystemClock.elapsedRealtime() - s.lastFrameAt > 10_000) {
                Log.w(TAG, "no camera frames for 10s")
                endSession("camera stalled")
                core.host.fail(id, "המצלמה הפסיקה לשלוח תמונה", null)
                return
            }

            val mins = (SystemClock.elapsedRealtime() - s.startedAt) / 60_000
            val fps = if (core.health.value.level == Level.STRAINED) minOf(config.fps, 10) else config.fps
            status = "מקליט ${mins}ד׳ · ${fps}fps · ${if (storage?.isCard == true) "כרטיס" else "פנימי"} ${storage?.freeGb()}GB פנוי"
            h?.postDelayed(this, 1000)
        }
    }

    companion object {
        private const val TAG = "Recorder"
        private const val QUIET_MS = 3_000L
        private val STAMP = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    }
}
