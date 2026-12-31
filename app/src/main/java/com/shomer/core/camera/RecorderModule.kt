package com.shomer.core.camera

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import com.shomer.core.AppBridge
import com.shomer.core.Core
import com.shomer.core.Deadline
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.health.Health
import com.shomer.core.health.Level
import com.shomer.core.telegram.AlertPrefs
import com.shomer.core.telegram.NotificationGate
import com.shomer.core.telegram.Severity
import com.shomer.core.telegram.SeverityClassifier
import com.shomer.core.vehicle.Gear
import com.shomer.core.vehicle.Turn
import com.shomer.core.vehicle.VehicleState
import java.io.File
import kotlin.math.abs
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Drive recording: while the car is on, the four surround cameras are recorded as one 2x2 grid,
 * in back-to-back segments, with time/speed/gear/GPS burned in, cabin audio, and a per-second
 * data file beside each clip. In R it also shows the full, uncropped rear camera over the car's
 * own reverse picture (the reverse view).
 *
 * The car comes first:
 * - It records only while the car is on, and stops when it turns off.
 * - The camera is never closed in R or within [QUIET_MS] of a gear change: closing it while the car
 *   opens its own reverse view crashed BYD's camera service on this car (black reverse screen).
 *   The service serves both clients at once, so recording simply continues through R.
 * - The reverse view is drawn from frames we already have (no second camera client), its window stays
 *   invisible until a frame arrives, and the app hides it by itself if frames stop.
 * - When the head unit is under strain the frame rate drops to 10; when critical to 5, and it pauses only if that does not help (StrainGate).
 * Camera and GPU work runs on this module's thread; encoder output, audio and app calls on others.
 */
class RecorderModule : Module, RecorderControl {
    override val id = "recorder"

    private lateinit var core: Core
    @Volatile private lateinit var config: RecorderConfig
    private lateinit var configFile: File
    private var storage: Storage? = null
    private var thread: HandlerThread? = null
    private var h: Handler? = null
    private val ui = Executors.newSingleThreadExecutor { r -> Thread(r, "mod-recorder-app").apply { isDaemon = true } }
    private var audio: AudioIngest? = null
    private var token = ""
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
        var audioAskedAt = 0L
    }

    @Volatile private var session: Session? = null
    private var pendingStart: Runnable? = null
    private var lastGear = Gear.UNKNOWN
    private var gearChangedAt = 0L
    private val retryDecide = Runnable { decide() }
    @Volatile private var status = "ממתין"
    private var sessionsStarted = 0


    // Saving clips: the last closed segment, and files to move to "saved" once they close.
    @Volatile private var lastClosed: File? = null
    private val saveWhenClosed = java.util.Collections.synchronizedSet(HashSet<File>())
    @Volatile private var liveTap: com.shomer.core.stream.BitstreamTap? = null

    override fun start(core: Core) {
        this.core = core
        configFile = File(core.paths.state, "recorder.conf")
        config = RecorderConfig.load(configFile)
        token = try { core.paths.tokenFile.readText().trim() } catch (_: Throwable) { "" }
        storage = Storage()
        Gallery.token = token
        Gallery.allowed = { storage?.cardAllowed == true && core.vehicle.value.power.on }
        storage?.let { Gallery.catchUp(it) }
        val t = HandlerThread("mod-recorder").apply { start() }
        thread = t
        val handler = Handler(t.looper)
        h = handler
        audio = try {
            AudioIngest(token) { session?.encoder }.also { it.start() }
        } catch (e: Throwable) {
            Log.w(TAG, "audio link unavailable: ${e.message}"); null
        }
        core.recorder = this
        steerRunning = true
        steerThread = Thread({ steerLoop() }, "mod-recorder-steer").apply { isDaemon = true; start() }
        unsubscribe += core.vehicle.observe { handler.post { decide() } }
        unsubscribe += core.health.observe { handler.post { decide() } }
        unsubscribe += core.stats.observe { handler.post { decide() } }
        handler.post { decide() }
    }

    override fun stop() {
        keeper.stop()
        core.recorder = null
        steerRunning = false
        steerThread?.interrupt()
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
        audio?.stop()
        audio = null
        thread?.quitSafely()
        thread = null
    }

    override fun detail(): String = status

    // ---------- control (any thread) ----------

    override val audioOn get() = config.audio
    override val reverseViewOn get() = config.reverseView

    override val cameras get() = CameraSwitch.state(config.enabled, session != null)

    /** Sentry's own setting is kept, so switching the cameras on again brings everything back as it was. */
    override fun setCameras(on: Boolean) {
        config = config.copy(enabled = on).also { it.save(configFile) }
        Log.i(TAG, "cameras switched ${if (on) "on" else "off"} by the user")
        h?.post {
            if (on) { cameraLost = false; batteryStop = null }
            decide()
        }
    }

    override fun setAudio(on: Boolean) {
        config = config.copy(audio = on).also { it.save(configFile) }
        h?.post {
            val s = session ?: return@post
            s.encoder.audioWanted = on
            if (on) askAudio(s) else stopAudio()
            s.encoder.rotate() // the new choice applies from a fresh file, right away
        }
    }

    override fun setReverseView(on: Boolean) {
        config = config.copy(reverseView = on).also { it.save(configFile) }
        h?.post { updateView(core.vehicle.value) }
    }

    override fun saveClip(): String {
        val st = storage ?: return "ההקלטה לא פעילה"
        if (!config.enabled) return "המצלמות כבויות ב-Shomer"
        val handler = h
        if (handler == null) return saveClipNow(st)
        val done = java.util.concurrent.CountDownLatch(1)
        var msg = "אין עדיין הקלטה לשמור"
        handler.post { msg = saveClipNow(st); done.countDown() }
        done.await(2, java.util.concurrent.TimeUnit.SECONDS)
        return msg
    }

    private fun saveClipNow(st: Storage): String {
        val prev = lastClosed
        val cur = session?.encoder?.currentFile
        var n = 0
        if (prev != null && prev.exists()) { if (moveToSaved(prev, st)) n++ }
        if (cur != null) { saveWhenClosed += cur; n++ }
        Log.i(TAG, "save clip: ${prev?.name} + ${cur?.name}")
        return if (n == 0) "אין עדיין הקלטה לשמור" else "נשמר: ${n} קטעים (כ-${n * config.segmentSeconds / 60} דקות)"
    }

    private fun moveToSaved(f: File, st: Storage): Boolean = moveTo(f, st.saved).also { if (it) mirrorKept() }

    override fun mirrorKept() {
        val st = storage ?: return
        Thread({ try { st.mirrorSaved() } catch (_: Throwable) {} }, "mirror-kept").apply { isDaemon = true }.start()
    }

    private val eventWhenClosed = java.util.Collections.synchronizedSet(HashSet<File>())

    private fun moveTo(f: File, dir: File): Boolean {
        dir.mkdirs()
        val dest = File(dir, f.parentFile?.name + "_" + f.name)
        val ok = f.renameTo(dest)
        File(f.path.removeSuffix(".mp4") + ".jsonl").renameTo(File(dest.path.removeSuffix(".mp4") + ".jsonl"))
        Gallery.changed(f, dest)
        return ok
    }

    // ---------- decisions ----------

    private val strain = StrainGate()
    private val driveInputs = com.shomer.core.vehicle.DriveInputs()

    private fun wanted(v: VehicleState, health: Health): Boolean =
        config.enabled &&
        // While stopped, wait for the load to pass; while recording, ride out a short peak.
        !(if (session == null) health.level == Level.CRITICAL else strain.mustStop(health, SystemClock.elapsedRealtime())) &&
            (v.power.on || sentryWanted(v))

    // ---------- Sentry (parked) ----------

    /** When the car was switched off (0 = it is on or unknown). */
    private var parkedSince = 0L
    /** The car powered the cameras down while parked: wait for the next switch-on. */
    private var cameraLost = false
    @Volatile private var eventUntil = 0L
    @Volatile private var eventCam = ""
    private var lastAlertAt = 0L
    /** Highest sentry tier seen in the open event; starts at NOTICE and never falls. */
    private var eventPeak = Severity.NOTICE
    private var eventMotionAt = 0L
    private var eventSent: Severity? = null
    private var lastProbeAt = 0L
    private var motion: Motion? = null
    private var motionReader: ImageReader? = null
    private var motionProbe: GridRenderer.Probe? = null
    private var motionThread: HandlerThread? = null
    private val snapWaiters = java.util.concurrent.CopyOnWriteArrayList<(ByteArray?) -> Unit>()
    private var snapProbe: GridRenderer.Probe? = null
    private var snapReader: ImageReader? = null
    private var snapNeeded = false

    private fun parked(v: VehicleState) = v.power == com.shomer.core.vehicle.Power.OFF || v.power == com.shomer.core.vehicle.Power.ACCESSORY

    private fun sentryWanted(v: VehicleState): Boolean =
        config.enabled && config.sentry && parked(v) && !cameraLost && parkedSince != 0L && batteryStop == null && schedule.matchesNow()

    private val schedule get() = SentrySchedule.parse(config.sentrySchedule)

    /** With a schedule, look again each minute while parked so windows open and close on time. */
    private val scheduleTick = Runnable { decide() }

    /** Why Sentry stopped to protect a battery (latched until the next switch-on), or null. */
    @Volatile private var batteryStop: String? = null
    private val keeper = BatteryKeeper({ config.sentryMinSoc }) { why ->
        h?.post {
            batteryStop = why
            Log.w(TAG, "sentry: stopping to protect the battery ($why)")
            core.emit("low_12v")
            core.notifier?.send("🔋 $why. Sentry נעצר כדי לשמור על הרכב, ויחזור בנסיעה הבאה.")
            decide()
        }
    }

    private fun inEvent() = SystemClock.elapsedRealtime() < eventUntil

    /**
     * ACC-OFF: close the driving MP4 and its JSONL on this thread, then keep Sentry quiet in memory.
     * Must not wait for the next camera frame or the 1 s tick.
     */
    private fun releaseParkedSd() {
        val s = session ?: return
        s.encoder.holding = true
        s.encoder.closeSegmentNow()
        s.data = ParkedIo.dropSidecar(s.data)
        s.file = null
        Log.i(TAG, "parked: closed recording files so the SD card can unmount")
    }

    private var movedOnce = false // also when the core starts with the car already on

    private fun trackPower(v: VehicleState) {
        if (parked(v)) {
            storage?.cardAllowed = false
            if (parkedSince == 0L) {
                parkedSince = SystemClock.elapsedRealtime()
                // Instant: vold unmounts the SD ~5 s later and SIGINTs whoever still holds a file there.
                releaseParkedSd()
                if (config.enabled && config.sentry) core.notifier?.send("🅿️ הרכב כבוי. Sentry שומר על הרכב.")
            }
        } else if (v.power.on) {
            storage?.cardAllowed = true
            if (parkedSince != 0L || !movedOnce) storage?.let { st -> movedOnce = true; Thread({ try { st.migrateParked(); st.mirrorSaved() } catch (_: Throwable) {} }, "migrate-events").start() }
            parkedSince = 0L; cameraLost = false; eventUntil = 0L; batteryStop = null
            eventPeak = Severity.NOTICE; eventMotionAt = 0L; eventSent = null
        }
        if (sentryWanted(v)) keeper.start() else keeper.stop()
        h?.removeCallbacks(scheduleTick)
        if (config.enabled && config.sentry && parked(v) && !schedule.always) h?.postDelayed(scheduleTick, 60_000)
    }

    /** Parked and quiet → nothing to disk (memory pre-roll only); an event → write. */
    private fun applyHold(s: Session) {
        val hold = parked(core.vehicle.value) && (!inEvent() || storage?.parkedWritable() == false)
        s.encoder.preRollUs = config.preSeconds * 1_000_000L
        if (s.encoder.holding != hold) {
            s.encoder.holding = hold
            Log.i(TAG, if (hold) "sentry: quiet, holding in memory" else "sentry: writing the event")
        }
    }

    private var impact: Impact? = null

    private fun startMotion(s: Session) {
        if (motionReader != null) return
        impact = Impact { g -> h?.post { onBump(g) } }.takeIf { it.start() }
        val t = HandlerThread("mod-recorder-motion").apply { start() }
        motionThread = t
        val m = Motion(); motion = m
        val reader = ImageReader.newInstance(Motion.W, Motion.H, PixelFormat.RGBA_8888, 2)
        val luma = IntArray(Motion.W * Motion.H)
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Throwable) { null } ?: return@setOnImageAvailableListener
            try {
                val pl = img.planes[0]; val buf = pl.buffer; val rs = pl.rowStride; val ps = pl.pixelStride
                for (y in 0 until Motion.H) for (x in 0 until Motion.W) {
                    val o = y * rs + x * ps
                    val rr = buf.get(o).toInt() and 255; val gg = buf.get(o + 1).toInt() and 255; val bb = buf.get(o + 2).toInt() and 255
                    luma[y * Motion.W + x] = (rr * 77 + gg * 150 + bb * 29) shr 8
                }
            } finally { img.close() }
            val look = m.look(luma)
            if (look.cam >= 0) h?.post { onMotion(look.cam, look.share[look.cam]) }
        }, Handler(t.looper))
        motionReader = reader
        motionProbe = GridRenderer.Probe(reader.surface, Motion.W, Motion.H)
        Log.i(TAG, "sentry: watching for motion")
    }

    /** A knock on the car while parked: always an event; Telegram only if CRITICAL is enabled. */
    private fun onBump(g: Float) {
        val s = session ?: return
        if (!parked(core.vehicle.value)) return
        eventUntil = SystemClock.elapsedRealtime() + config.eventSeconds * 1000L
        eventCam = "מכה"
        eventPeak = Severity.max(eventPeak, SeverityClassifier.impact())
        applyHold(s)
        core.emit("impact")
        Log.i(TAG, "sentry: bump ${"%.1f".format(g)} m/s²")
        val now = SystemClock.elapsedRealtime()
        val when_ = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        // Keep the existing 60 s parked-impact cooldown; the tier switch is extra.
        if (now - lastAlertAt > IMPACT_ALERT_GAP_MS && allowsTelegram(Severity.CRITICAL)) {
            lastAlertAt = now
            eventSent = Severity.CRITICAL
            snapshot { jpg -> core.notifier?.send("💥 מכה ברכב · $when_ · עוצמה ${"%.1f".format(g)}", jpg, Severity.CRITICAL) }
        }
    }

    private fun stopMotion(s: Session?) {
        impact?.stop(); impact = null
        motionProbe?.let { p -> try { s?.renderer?.releaseProbe(p) } catch (_: Throwable) {} }
        motionProbe = null
        try { motionReader?.close() } catch (_: Throwable) {}
        motionReader = null
        motionThread?.quitSafely(); motionThread = null
        motion = null
    }

    /** Motion confirmed on one camera (module thread). */
    private fun onMotion(tile: Int, share: Float) {
        val s = session ?: return
        if (!parked(core.vehicle.value)) return
        val now = SystemClock.elapsedRealtime()
        val name = Motion.TILE_NAMES[tile]
        val fresh = !inEvent()
        if (fresh) {
            eventPeak = Severity.NOTICE
            eventMotionAt = now
            eventSent = null
        }
        eventUntil = now + config.eventSeconds * 1000L
        val dwell = core.telegram?.alerts?.criticalDwellMs ?: AlertPrefs().criticalDwellMs
        eventPeak = Severity.max(eventPeak, SeverityClassifier.motion(share, now - eventMotionAt, dwell))
        if (fresh) {
            eventCam = name
            applyHold(s)
            core.emit("sentry_event")
            Log.i(TAG, "sentry event: motion at the $name camera (${"%.1f".format(share * 100)}%) · ${eventPeak}")
        }
        maybeTelegramMotion(name, now)
    }

    /** Send when the open event first reaches a Telegram tier the owner asked for, or rises past the last send. */
    private fun maybeTelegramMotion(name: String, now: Long) {
        if (!allowsTelegram(eventPeak)) return
        val sent = eventSent
        if (sent != null && sent.ordinal >= eventPeak.ordinal) return
        if (sent == null && now - lastAlertAt <= ALERT_GAP_MS) return
        lastAlertAt = now
        eventSent = eventPeak
        val when_ = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        val text = when (eventPeak) {
            Severity.CRITICAL -> "🚨 קירבה מיידית ליד הרכב · מצלמה $name · $when_"
            Severity.ALERT -> "🚨 התקרבות לרכב · מצלמה $name · $when_"
            Severity.NOTICE -> "תנועה ליד הרכב · מצלמה $name · $when_"
        }
        snapshot { jpg -> core.notifier?.send(text, jpg, eventPeak) }
    }

    private fun allowsTelegram(severity: Severity): Boolean {
        val prefs = core.telegram?.alerts ?: AlertPrefs()
        return NotificationGate.shouldTelegram(severity, prefs)
    }

    private fun decide() {
        try { decideNow() } catch (t: Throwable) {
            Log.w(TAG, "decide: ${t.message}")
        }
    }

    private fun decideNow() {
        val handler = h ?: return
        val v = core.vehicle.value
        val health = core.health.value
        trackPower(v)
        if (v.gear != lastGear) { lastGear = v.gear; gearChangedAt = SystemClock.elapsedRealtime() }
        updateView(v)
        val want = wanted(v, health)
        when {
            want && session == null && pendingStart == null -> {
                // Short settle time after switching on, so a quick flip does not churn the camera.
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
                // Never close AVMCamera in R, and never within 3 s of a gear change.
                if (session != null && (v.reversing || quietFor < QUIET_MS)) {
                    handler.removeCallbacks(retryDecide)
                    handler.postDelayed(retryDecide, QUIET_MS - quietFor.coerceAtMost(QUIET_MS) + 100)
                    return
                }
                if (session != null && !config.enabled && !CameraSwitch.mayClose(v.power.on, v.gear.label, v.speedKmh, quietFor)) {
                    // Switched off by the user: the camera goes on until the car stands in P. A car event looks again.
                    if (v.power.on && v.gear == Gear.P && v.speedKmh == 0 || !v.power.on) {
                        handler.removeCallbacks(retryDecide)
                        handler.postDelayed(retryDecide, QUIET_MS)
                    }
                    return
                }
                if (session != null) {
                    endSession(when {
                        !config.enabled -> "cameras switched off"
                        v.reversing -> "reverse"
                        health.level == Level.CRITICAL -> "strain"
                        else -> "car off"
                    })
                }
                status = when {
                    !config.enabled -> "כבוי בהגדרות"
                    !v.power.on && cameraLost -> "חונה: הרכב כיבה את המצלמות"
                    !v.power.on && batteryStop != null -> "Sentry נעצר: $batteryStop"
                    !v.power.on && config.sentry && !schedule.matchesNow() -> "Sentry ממתין לשעות שנקבעו"
                    !v.power.on -> "ממתין (הרכב כבוי)"
                    v.reversing -> "מושהה ברוורס"
                    else -> "מושהה: עומס על המערכת"
                }
            }
        }
    }

    // ---------- camera view (reverse, turn signal, parking sensors) ----------

    /** Why a view is wanted; the driver's dismissal (X / double tap) lasts until the reason ends. */
    private data class Want(val reason: String, val cam: Cam)

    private var viewShown: Want? = null
    private var viewAsked = false
    private var dismissed: String? = null
    /** "Show me" from the settings page (P only) ends at this time. */
    @Volatile private var tryUntil = 0L

    /** What the screen should show now, by priority: R, then the turn signal, then a near obstacle. */
    private fun wantedView(v: VehicleState): Want? {
        val c = config
        if (!v.power.on) return null
        if (v.gear == Gear.P && android.os.SystemClock.elapsedRealtime() < tryUntil) return Want("try", Cam.REAR)
        if (v.reversing) return if (c.reverseView) Want("R", Cam.REAR) else null
        if (c.signalView != "off" && (v.turn == Turn.LEFT || v.turn == Turn.RIGHT)) {
            val cam = if (c.signalView == "rear") Cam.REAR else if (v.turn == Turn.LEFT) Cam.LEFT else Cam.RIGHT
            return Want("turn-${v.turn}", cam)
        }
        // Only while manoeuvring (not parked in P: a wall or pole next to a parked car is not news).
        if (c.sensorView && v.near.isNotEmpty() && v.gear != Gear.P && v.speedKmh <= 15) {
            // The closest (red before yellow) sensor decides which camera looks at it.
            val zone = v.near.maxByOrNull { it.value }!!.key
            val cam = when (zone) { 0, 1, 6, 7 -> Cam.FRONT; 2, 3 -> Cam.REAR; 4 -> Cam.LEFT; 5 -> Cam.RIGHT; else -> Cam.FRONT }
            return Want("near", cam)
        }
        return null
    }

    private fun updateView(v: VehicleState) {
        val w = wantedView(v)
        if (dismissed != null && w?.reason != dismissed) dismissed = null // the reason ended: next time shows again
        val target = w?.takeIf { it.reason != dismissed }
        val s = session
        if (target == null || s == null) { if (viewAsked || viewShown != null) hideView(); return }
        val shown = viewShown
        if (shown != null) {
            if (shown.cam != target.cam) {
                s.renderer.overlayCamera = target.cam
                s.renderer.overlayMirror = target.cam == Cam.REAR
                ui.execute { AppBridge.call("overlayLabel", token, Bundle().apply { putString("label", label(target.cam)) }) }
            }
            viewShown = target
            return
        }
        if (viewAsked) return
        viewAsked = true
        val c = config
        val (boxW, boxH) = c.window.box(c.overlayW, c.overlayH)
        ui.execute {
            val extras = Bundle().apply {
                putInt("x", c.overlayX); putInt("y", c.overlayY); putInt("w", boxW); putInt("h", boxH)
                if (c.window.small) { putString("place", c.window.place); putInt("x", c.window.x); putInt("y", c.window.y) }
                putString("label", label(target.cam))
            }
            val r = AppBridge.call("overlayShow", token, extras)
            @Suppress("DEPRECATION")
            val surface = r?.getParcelable<Surface>("surface")
            h?.post {
                val now = session
                val still = wantedView(core.vehicle.value)
                if (surface == null || now == null || still == null || !viewAsked) {
                    if (surface == null) Log.w(TAG, "camera view: the app gave no window")
                    if (surface != null) hideView()
                    viewAsked = false
                    return@post
                }
                try {
                    now.renderer.overlayCamera = still.cam
                    now.renderer.overlayMirror = still.cam == Cam.REAR
                    now.renderer.attachOverlay(surface, boxW, boxH)
                    viewShown = still
                    Log.i(TAG, "camera view on: ${still.reason} → ${still.cam}")
                } catch (t: Throwable) {
                    Log.w(TAG, "camera view failed: ${Deadline.rootCause(t)}")
                }
            }
        }
    }

    private fun label(cam: Cam) = if (config.window.small) cam.label else "Shomer · מצלמה ${cam.label} · תמונה מלאה"

    private fun hideView() {
        val wasAsked = viewAsked || viewShown != null
        viewAsked = false
        if (viewShown != null) {
            viewShown = null
            session?.renderer?.detachOverlay()
            Log.i(TAG, "camera view off")
        }
        if (wasAsked) ui.execute { AppBridge.call("overlayHide", token) }
    }

    // ---------- live picture on the dashboard's camera page (car screen) ----------

    private var panelWanted = false
    @Volatile private var panelView = PanelView()

    override fun panel(on: Boolean?, view: PanelView?): Long {
        if (view != null) panelView = view
        if (on != null) h?.post {
            panelWanted = on
            if (on) askPanel() else session?.renderer?.detachPanel()
        }
        return session?.renderer?.panelFrames ?: 0
    }

    /** Fetches the app's surface and draws into it. Module thread; also after a new session started. */
    private fun askPanel() = ui.execute {
        val r = AppBridge.call("panelSurface", token)
        @Suppress("DEPRECATION")
        val surface = r?.getParcelable<Surface>("surface")
        h?.post {
            val s = session
            if (r == null || surface == null || s == null || !panelWanted) return@post
            try { s.renderer.attachPanel(surface, r.getInt("w"), r.getInt("h")) }
            catch (t: Throwable) { Log.w(TAG, "live panel failed: ${Deadline.rootCause(t)}") }
        }
    }

    /** Settings from the app or the dashboard, applied right away. */
    override fun setViews(reverse: Boolean?, signal: String?, sensors: Boolean?, guides: Boolean?) {
        var c = config
        if (guides != null) c = c.copy(guides = guides)
        if (reverse != null) c = c.copy(reverseView = reverse)
        if (signal != null && signal in listOf("side", "rear", "off")) c = c.copy(signalView = signal)
        if (sensors != null) c = c.copy(sensorView = sensors)
        config = c.also { it.save(configFile) }
        h?.post { updateView(core.vehicle.value) }
    }

    override val views get() = Triple(config.reverseView, config.signalView, config.sensorView)
    override val guidesOn get() = config.guides

    override val viewWindow get() = config.window

    override fun setViewWindow(size: String?, place: String?, x: Int?, y: Int?) {
        val old = config.window
        val new = old.change(size, place, x, y)
        if (new == old) return
        config = config.copy(window = new).also { it.save(configFile) }
        // A drag already moved the window. A new size or corner needs a new one.
        if (new.size != old.size || new.place != "free") h?.post {
            if (viewShown != null) { hideView(); updateView(core.vehicle.value) }
        }
    }

    override fun tryView(): Boolean {
        val v = core.vehicle.value
        if (session == null || !v.power.on || v.gear != Gear.P) return false
        tryUntil = android.os.SystemClock.elapsedRealtime() + TRY_MS
        h?.post { if (dismissed == "try") dismissed = null; updateView(core.vehicle.value) }
        h?.postDelayed({ updateView(core.vehicle.value) }, TRY_MS + 100)
        return true
    }

    // ---------- guide lines: steering read 10 times a second, only while the rear view is on screen ----------

    @Volatile private var steerRunning = false
    private var steerThread: Thread? = null
    /** [time, wheel angle] while manoeuvring, saved next to the clip: the guide lines are calibrated from real driving. */
    private val steerLog = java.util.concurrent.ConcurrentLinkedQueue<String>()

    private fun drainSteer(): String {
        val rows = generateSequence { steerLog.poll() }.toList()
        return if (rows.isEmpty()) "" else ",\"steer\":[${rows.joinToString(",")}]"
    }

    private fun steerLoop() {
        val dev = try {
            val ctx = com.shomer.core.vehicle.CarContext.get()
            val c = Class.forName("android.hardware.bydauto.bodywork.BYDAutoBodyworkDevice")
            val d = c.getMethod("getInstance", android.content.Context::class.java).invoke(null, ctx)
            d to c.getMethod("getSteeringWheelValue", Int::class.javaPrimitiveType)
        } catch (t: Throwable) { Log.w(TAG, "steering unavailable: ${t.message}"); null }
        // Three bitmaps in turn: the one the GPU thread may still be uploading is never repainted.
        val bufs = Array(3) { android.graphics.Bitmap.createBitmap(GuidePainter.W, GuidePainter.H_PX, android.graphics.Bitmap.Config.ARGB_8888) }
        var next = 0
        var shown = Double.NaN
        var loggedAt = 0L
        while (steerRunning) {
            val s = session
            val showRear = viewShown?.cam == Cam.REAR && config.guides
            val v = core.vehicle.value
            val log = dev != null && s?.data != null && v.power.on && v.gear.label != "P" && v.speedKmh < STEER_LOG_KMH
            if (log && SystemClock.elapsedRealtime() - loggedAt >= 95) {
                loggedAt = SystemClock.elapsedRealtime()
                val a = try { dev!!.second.invoke(dev.first, 1) as Double } catch (_: Throwable) { Double.NaN }
                if (!a.isNaN() && abs(a) < 800 && steerLog.size < 50) steerLog.add("[${System.currentTimeMillis()},$a]")
            }
            if (s != null) {
                if (!showRear || dev == null) { s.renderer.guideImage = null; shown = Double.NaN }
                else {
                    val a = try { (dev.second.invoke(dev.first, 1) as Double) } catch (_: Throwable) { Double.NaN }
                    if (!a.isNaN() && abs(a) < 800 && (shown.isNaN() || abs(a - shown) >= 0.5)) {
                        val b = bufs[next]; next = (next + 1) % bufs.size
                        GuidePainter.paint(b, a)
                        s.renderer.guideImage = b
                        shown = a
                    }
                }
            }
            try { Thread.sleep(if (showRear) 50 else if (log) 100 else if (s == null) 1_000 else 400) } catch (_: InterruptedException) { break }
        }
    }


    // ---------- audio ----------

    private fun askAudio(s: Session) {
        if (audio == null || !config.audio) return
        s.audioAskedAt = SystemClock.elapsedRealtime()
        ui.execute { AppBridge.call("audioStart", token) }
    }

    private fun stopAudio() {
        audio?.disconnect()
        ui.execute { AppBridge.call("audioStop", token) }
    }

    // ---------- session ----------

    /** Started while parked the card is not mounted, so recordings went to internal storage: move to the card once it is. */
    private fun useCardIfBack() {
        val st = storage ?: return
        if (st.isCard || !core.vehicle.value.power.on || !Storage.cardMounted()) return
        val now = try { Storage() } catch (_: Throwable) { return }
        if (now.isCard) { now.cardAllowed = true; storage = now; mirrorKept() }
    }

    private fun beginSession() {
        useCardIfBack()
        if (storage == null) return
        val handler = h ?: return
        try {
            if (!parked(core.vehicle.value)) storage?.makeRoom(maxGb = config.maxGb, keepDays = config.keepDays, protectSaved = config.protectSaved)
            val encoder = SegmentEncoder(
                GridRenderer.GRID_W, GridRenderer.GRID_H, config.fps, config.bitrateMbps * 1_000_000,
                nextFile = {
                    val p = parked(core.vehicle.value)
                    useCardIfBack()
                    val st = storage!!
                    if (p) st.makeParkedRoom()
                    if (!p) {
                        st.makeRoom(maxGb = config.maxGb, keepDays = config.keepDays, protectSaved = config.protectSaved)
                        // Parked events left behind (e.g. the head unit rebooted while parked) go to the card now.
                        if (st.parkedWaiting() > 0) Thread({ try { st.migrateParked() } catch (_: Throwable) {} }, "migrate-events").start()
                    }
                    var f = st.newSegment(parked = p)
                    // Parked (or ACC-OFF) must never open /storage/<UUID>: vold kills us for that.
                    if (p && Storage.isExternalSd(f.path)) {
                        Log.w(TAG, "parked: refused SD path ${f.path}")
                        f = st.newSegment(parked = true)
                    }
                    if (p) eventWhenClosed += f
                    f
                },
                onClosed = { f, n -> segmentClosed(f, n) },
            )
            encoder.audioWanted = config.audio && audio != null
            encoder.tap = liveTap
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
            Log.i(TAG, "recording started in ${SystemClock.elapsedRealtime() - t0}ms → ${storage?.base} (${encoder.mime})")
            askAudio(s)
            handler.post(tick)
            updateView(core.vehicle.value)
            if (panelWanted) askPanel()
        } catch (t: Throwable) {
            Log.e(TAG, "could not start recording: ${Deadline.rootCause(t)}", t)
            endSession("start failed")
            core.host.fail(id, "ההקלטה לא התחילה: ${Deadline.rootCause(t)}", t)
        }
    }

    private fun segmentClosed(f: File, frames: Int) {
        Log.i(TAG, "saved ${f.name}: $frames frames, ${f.length() / 1024 / 1024}MB")
        val st = storage
        if (st != null && eventWhenClosed.remove(f)) {
            moveTo(f, if (f.path.startsWith(st.parkedBase.path + "/")) st.parkedEvents else st.events)
            Log.i(TAG, "kept ${f.name} in events/")
        } else if (st != null && saveWhenClosed.remove(f)) {
            moveToSaved(f, st)
            Log.i(TAG, "kept ${f.name} in saved/")
        } else {
            lastClosed = f
            Gallery.changed(f)
        }
    }

    private fun endSession(reason: String) {
        val s = session ?: return
        hideView()
        stopMotion(s)
        finishSnapshot(s, null)
        session = null
        h?.removeCallbacks(tick)
        val t0 = SystemClock.elapsedRealtime()
        s.camera.stop()
        val released = SystemClock.elapsedRealtime() - t0
        s.texture.setOnFrameAvailableListener(null)
        stopAudio()
        s.encoder.finish()
        s.drain.join(4_000)
        if (s.drain.isAlive) s.drain.interrupt()
        s.data = ParkedIo.dropSidecar(s.data)
        try { s.renderer.release() } catch (_: Throwable) {}
        s.cameraSurface.release()
        s.texture.release()
        Log.i(TAG, "recording stopped ($reason): camera closed in ${released}ms, " +
            "${s.drawn} frames, slowest GPU pass ${s.renderer.slowestMs}ms")
    }

    /** A camera frame arrived (module thread). Encode it only if it is time for the next recorded frame. */
    private fun onFrame() {
        val s = session ?: return
        val now = System.nanoTime()
        val fps = currentFps()
        val interval = 1_000_000_000L / fps
        // Steady budget: the next frame is due one interval after the last one was due (not after it was
        // drawn), so picking from the camera's ~25 fps averages exactly the target rate.
        val draw = now >= s.lastDrawNs
        if (draw) s.lastDrawNs = maxOf(s.lastDrawNs + interval, now - interval)
        try {
            val probes = ArrayList<GridRenderer.Probe>(2)
            if (parked(core.vehicle.value)) {
                if (motionReader == null) startMotion(s)
                val t = SystemClock.elapsedRealtime()
                if (t - lastProbeAt >= PROBE_MS) { lastProbeAt = t; motionProbe?.let { probes += it } }
            } else if (motionReader != null) stopMotion(s)
            if (snapNeeded) { snapNeeded = false; snapProbe?.let { probes += it } }
            s.renderer.panelView = panelView
            s.renderer.panelFull = core.health.value.level.let { it != Level.STRAINED && it != Level.CRITICAL }
            val overlayOk = s.renderer.frame(s.texture, draw, now, probes)
            val shown = viewShown
            if (!overlayOk && shown != null) {
                // Closed with X or a double tap: stays closed until its reason ends (leaving R, signal off).
                viewShown = null
                viewAsked = false
                dismissed = shown.reason
                Log.i(TAG, "camera view closed by the driver (${shown.reason})")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "GPU pass failed", t)
            endSession("gpu error")
            core.host.fail(id, "שגיאת GPU: ${Deadline.rootCause(t)}", t)
            return
        }
        s.lastFrameAt = SystemClock.elapsedRealtime()
        if (draw) s.drawn++
    }

    /** Once a second: burned-in line, data file, segment rotation, audio and stall checks, status. */
    private val tick = object : Runnable {
        override fun run() {
            val s = session ?: return
            val now = System.currentTimeMillis()
            val v = core.vehicle.value
            val fix = core.location.value?.takeIf { it.fresh(now) }

            // Pedals, lights and belts: about 5 ms, and only while the car is on.
            val drive = if (v.power.on) driveInputs.read() else com.shomer.core.vehicle.DriveState()

            if (config.burnIn) {
                val gps = if (fix != null) "   %.5f %.5f".format(Locale.US, fix.lat, fix.lon) else ""
                s.renderer.setText("${STAMP.format(Date(now))}   ${"%3d".format(v.speedKmh)} km/h   ${v.gear.label}$gps", drive.stamp())
            }

            val parkedNow = parked(v)
            var f = s.encoder.currentFile
            if (f != null && parkedNow && Storage.isExternalSd(f.path)) {
                s.encoder.closeSegmentNow()
                s.data = ParkedIo.dropSidecar(s.data)
                s.file = null
                f = null
            }
            if (f == null && s.data != null) {
                // Holding (Sentry quiet): the video file is closed, so close its data file too — an open file on
                // the SD card when BYD unmounts it gets the whole core killed.
                s.data = ParkedIo.dropSidecar(s.data)
                s.file = null
            }
            if (f != null && f != s.file) {
                s.data = ParkedIo.dropSidecar(s.data)
                s.file = f
                s.fileStartedAt = SystemClock.elapsedRealtime()
                s.rotating = false
                val jsonl = ParkedIo.sidecar(f)
                s.data = if (ParkedIo.mayOpen(jsonl.path, parkedNow)) {
                    try { FileWriter(jsonl) } catch (_: Throwable) { null }
                } else {
                    Log.w(TAG, "parked: refused SD sidecar ${jsonl.path}")
                    null
                }
            }
            try {
                s.data?.apply {
                    val turn = if (v.turn == com.shomer.core.vehicle.Turn.NONE) "" else ",\"turn\":\"${v.turn.name}\""
                    val loc = if (fix != null) ",\"lat\":${fix.lat},\"lon\":${fix.lon},\"acc\":${fix.accuracyM}" else ""
                    write("{\"t\":$now,\"speed\":${v.speedKmh},\"gear\":\"${v.gear.label}\",\"power\":\"${v.power.name}\"$loc${drive.json()}$turn${drainSteer()}}\n")
                    flush()
                }
            } catch (_: Throwable) {}

            if (!s.rotating && s.file != null &&
                SystemClock.elapsedRealtime() - s.fileStartedAt >= config.segmentSeconds * 1000L) {
                s.rotating = true
                s.encoder.rotate()
            }

            // The app's audio service may have been stopped by the system: ask again, at most every 30 s.
            val a = audio
            if (config.audio && a != null && !a.connected &&
                SystemClock.elapsedRealtime() - s.audioAskedAt > 30_000) askAudio(s)

            if (SystemClock.elapsedRealtime() - s.lastFrameAt > 10_000 && parked(v)) {
                // The car powers its cameras down some time after switch-off: that's normal, not a fault.
                Log.i(TAG, "sentry: the car stopped the cameras while parked")
                cameraLost = true
                core.notifier?.send("Sentry נעצר: הרכב כיבה את המצלמות בחניה.")
                endSession("cameras off while parked")
                decide()
                return
            }
            if (SystemClock.elapsedRealtime() - s.lastFrameAt > 10_000) {
                Log.w(TAG, "no camera frames for 10s")
                endSession("camera stalled")
                core.host.fail(id, "המצלמה הפסיקה לשלוח תמונה", null)
                return
            }

            val mins = (SystemClock.elapsedRealtime() - s.startedAt) / 60_000
            val fps = currentFps()
            s.encoder.setBitrate(if (parked(v) && !inEvent()) config.bitrateMbps * 250_000 else config.bitrateMbps * 1_000_000)
            applyHold(s)
            val mic = when {
                !config.audio -> "בלי קול"
                a?.connected == true && System.currentTimeMillis() - a.lastSampleAt < 3_000 -> "עם קול"
                else -> "קול: מתחבר"
            }
            status = if (parked(v)) {
                val bat = keeper.lastVolt?.let { " · 12V ${"%.1f".format(it)}" } ?: ""
                if (inEvent()) "Sentry: אירוע במצלמה $eventCam · מקליט ${fps}fps" else "Sentry: שומר$bat"
            } else "מקליט ${mins}ד׳ · ${fps}fps · $mic · ${if (storage?.isCard == true) "כרטיס" else "פנימי"} ${storage?.freeGb()}GB פנוי"
            h?.postDelayed(this, 1000)
        }
    }

    private fun currentFps(): Int {
        val v = core.vehicle.value
        if (parked(v) && !inEvent()) return 2
        return StrainGate.fps(core.health.value.level, config.fps)
    }

    // ---------- Sentry control (any thread) ----------

    override val sentryOn get() = config.sentry
    override val storageBase get() = storage?.let { st ->
        if (parked(core.vehicle.value)) st.parkedBase else st.base
    }
    override val storageRoots get() = storage?.let { st ->
        listOf(st.parkedBase, st.base).distinctBy { it.absolutePath }
    } ?: emptyList()

    override fun setLiveTap(tap: com.shomer.core.stream.BitstreamTap?) {
        liveTap = tap
        h?.post { session?.encoder?.tap = tap }
    }

    override val writing: File? get() = session?.encoder?.currentFile

    override fun migrateParkedIfReady(): Int {
        val st = storage ?: return 0
        // Parked writes stay on internal storage; this only moves already-closed event files.
        if (parked(core.vehicle.value)) {
            val f = session?.encoder?.currentFile
            if (f != null && Storage.isExternalSd(f.path)) {
                session?.encoder?.closeSegmentNow()
                session?.let { s -> s.data = ParkedIo.dropSidecar(s.data); s.file = null }
            }
        }
        return try { st.migrateParked() } catch (_: Throwable) { 0 }
    }

    override fun setSentry(on: Boolean) {
        config = config.copy(sentry = on).also { it.save(configFile) }
        h?.post { if (on) { cameraLost = false; batteryStop = null; if (parked(core.vehicle.value)) parkedSince = SystemClock.elapsedRealtime() }; decide() }
    }

    override val quality get() = Triple(config.fps, config.bitrateMbps, config.segmentSeconds)

    /** Same ranges as RecorderConfig.load. fps applies on the next frame, bitrate now, length from a fresh file. */
    override fun setQuality(fps: Int?, mbps: Int?, segmentSeconds: Int?) {
        config = config.copy(
            fps = (fps ?: config.fps).coerceIn(5, 25),
            bitrateMbps = (mbps ?: config.bitrateMbps).coerceIn(2, 16),
            segmentSeconds = (segmentSeconds ?: config.segmentSeconds).coerceIn(30, 600),
        ).also { it.save(configFile) }
        Log.i(TAG, "quality: ${config.fps} fps, ${config.bitrateMbps} Mbps, ${config.segmentSeconds}s files")
        h?.post {
            val s = session ?: return@post
            val v = core.vehicle.value
            s.encoder.setBitrate(if (parked(v) && !inEvent()) config.bitrateMbps * 250_000 else config.bitrateMbps * 1_000_000)
            s.encoder.rotate()
        }
    }

    override val recordingFile: String? get() = session?.encoder?.currentFile?.let { (if (Storage.isExternalSd(it.path)) "sd:" else "in:") + it.name }

    override val retention get() = config.maxGb to config.keepDays
    override fun setRetention(maxGb: Int?, keepDays: Int?, protectSaved: Boolean?) {
        config = config.copy(
            maxGb = (maxGb ?: config.maxGb).coerceIn(0, 2048),
            keepDays = (keepDays ?: config.keepDays).coerceIn(0, 365),
            protectSaved = protectSaved ?: config.protectSaved,
        ).also { it.save(configFile) }
        Log.i(TAG, "retention: max ${config.maxGb}GB, keep ${config.keepDays} days")
    }

    override fun storageInfo(): org.json.JSONObject? {
        val st = storage ?: return null
        return org.json.JSONObject()
            .put("where", if (st.isCard) "sd" else "internal")
            .put("path", st.base.path)
            .put("freeGb", st.freeBytes() / 1e9).put("totalGb", st.totalBytes() / 1e9)
            .put("recGb", st.recBytes() / 1e9)
            .put("parkedWaiting", st.parkedWaiting())
            .put("maxGb", config.maxGb).put("keepDays", config.keepDays).put("protectSaved", config.protectSaved)
    }

    override val sentrySettings get() = Triple(config.sentryMinSoc, config.preSeconds, config.eventSeconds)
    override val sentryScheduleText get() = config.sentrySchedule
    override fun setSentrySchedule(text: String) {
        config = config.copy(sentrySchedule = SentrySchedule.parse(text).format()).also { it.save(configFile) }
        h?.post { decide() }
    }

    override fun setSentrySettings(minSoc: Int?, pre: Int?, post: Int?) {
        config = config.copy(
            sentryMinSoc = (minSoc ?: config.sentryMinSoc).coerceIn(0, 30),
            preSeconds = (pre ?: config.preSeconds).coerceIn(0, 15),
            eventSeconds = (post ?: config.eventSeconds).coerceIn(5, 120),
        ).also { it.save(configFile) }
    }

    override val sentryState: String get() = when {
        !config.enabled -> "כבוי: המצלמות כבויות ב-Shomer"
        !config.sentry -> "כבוי"
        !parked(core.vehicle.value) -> "יופעל כשהרכב ייכבה"
        inEvent() -> "אירוע: מצלמה $eventCam"
        session != null -> "שומר"
        cameraLost -> "נעצר: המצלמות כבויות"
        batteryStop != null -> "נעצר: $batteryStop"
        !schedule.matchesNow() -> "מחוץ לשעות שנקבעו"
        else -> "מתחיל…"
    }

    override fun events(limit: Int): List<RecEvent> {
        val st = storage ?: return emptyList()
        // Parked clips wait on internal storage until migrateParked(); list both so the badge is honest.
        val dirs = listOf(st.parkedEvents, st.events).distinctBy { it.absolutePath }
        return dirs.flatMap { dir -> dir.listFiles { f -> f.name.endsWith(".mp4") }.orEmpty().toList() }
            .sortedByDescending { ClipTime.of(it) }.take(limit)
            .map { RecEvent(it.name, ClipTime.of(it), "", Storage.location(it.absolutePath)) }
    }

    override fun snapshot(done: (ByteArray?) -> Unit) {
        val handler = h ?: return done(null)
        snapWaiters += done
        handler.post {
            val s = session ?: return@post finishSnapshot(null, null)
            if (snapReader != null) return@post // one already on its way
            val reader = ImageReader.newInstance(SNAP_W, SNAP_H, PixelFormat.RGBA_8888, 1)
            val t = HandlerThread("mod-recorder-snap").apply { start() }
            reader.setOnImageAvailableListener({ r ->
                val jpg = try {
                    r.acquireLatestImage()?.use { img ->
                        val pl = img.planes[0]
                        val padded = pl.rowStride / pl.pixelStride
                        val bmp = Bitmap.createBitmap(padded, SNAP_H, Bitmap.Config.ARGB_8888)
                        bmp.copyPixelsFromBuffer(pl.buffer)
                        val crop = Bitmap.createBitmap(bmp, 0, 0, SNAP_W, SNAP_H)
                        java.io.ByteArrayOutputStream().also { o -> crop.compress(Bitmap.CompressFormat.JPEG, 82, o); bmp.recycle(); crop.recycle() }.toByteArray()
                    }
                } catch (e: Throwable) { Log.w(TAG, "snapshot failed: ${e.message}"); null }
                h?.post { finishSnapshot(session, jpg) }
                t.quitSafely()
            }, Handler(t.looper))
            snapReader = reader
            snapProbe = GridRenderer.Probe(reader.surface, SNAP_W, SNAP_H)
            snapNeeded = true
            handler.postDelayed({ if (snapReader === reader) finishSnapshot(session, null) }, 5_000)
        }
    }

    private fun finishSnapshot(s: Session?, jpg: ByteArray?) {
        snapProbe?.let { p -> try { (s ?: session)?.renderer?.releaseProbe(p) } catch (_: Throwable) {} }
        snapProbe = null; snapNeeded = false
        try { snapReader?.close() } catch (_: Throwable) {}
        snapReader = null
        val waiting = snapWaiters.toList(); snapWaiters.clear()
        if (waiting.isNotEmpty()) ui.execute { waiting.forEach { try { it(jpg) } catch (_: Throwable) {} } }
    }

    companion object {
        private const val TRY_MS = 30_000L
        private const val PROBE_MS = 333L
        private const val ALERT_GAP_MS = 120_000L
        private const val IMPACT_ALERT_GAP_MS = 60_000L
        private const val SNAP_W = 1280
        private const val SNAP_H = 960
        private const val STEER_LOG_KMH = 20
        private const val TAG = "Recorder"
        private const val QUIET_MS = CameraSwitch.QUIET_MS
        private val STAMP = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    }
}
