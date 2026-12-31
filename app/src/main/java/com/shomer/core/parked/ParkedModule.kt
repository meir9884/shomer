package com.shomer.core.parked

import android.content.Context
import android.net.wifi.WifiManager
import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.OutboundNet
import com.shomer.core.PermissionBypassContext
import com.shomer.core.ShellSettings
import com.shomer.core.camera.BatteryKeeper
import com.shomer.core.health.Level
import com.shomer.core.telegram.SeverityClassifier
import com.shomer.core.remote.TunnelBackoff
import com.shomer.core.security.OwnerFiles
import com.shomer.core.vehicle.CarContext
import com.shomer.core.vehicle.CarHal
import com.shomer.core.vehicle.Power
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL
import java.util.Properties

/**
 * Parked networking and 24/7 keep-alive. Defaults keep Wi-Fi and mobile data up after ACC-OFF,
 * still cutting radios when 12V or SoC is in BatteryKeeper's stop zone.
 * Settings are read with `settings get`, never ContentResolver (UID 2000).
 */
class ParkedModule : Module {
    override val id = "parked"

    /** [hold]: keep Shomer (and the head unit) awake while the car is off — Sentry, proximity, Telegram, remote. */
    data class Conf(
        val wifiKeepalive: Boolean = true,
        val cellKeepalive: Boolean = true,
        val hold: Boolean = true,
        /** Re-assert the USB/SD rail while parked (OverDrive keepUsbPower). Default on. */
        val keepUsbPower: Boolean = true,
    )

    private lateinit var core: Core
    private lateinit var confFile: File
    private lateinit var beatFile: File
    @Volatile var conf = Conf()
        private set
    @Volatile private var running = false
    private var thread: Thread? = null
    private val health = com.shomer.core.remote.TunnelHealth()
    private val wake = ParkWake()
    private var unobserve: (() -> Unit)? = null
    @Volatile private var dataWanted = false
    @Volatile private var wasParked = false
    @Volatile var lastWifi = ""
        private set
    @Volatile var lastCell = ""
        private set
    @Volatile var lastProbe = ""
        private set
    @Volatile var lastHold = ""
        private set
    /** True while Shomer keeps the head unit awake after ACC-OFF (the parking energy log counts this time). */
    @Volatile var holdingNow = false
        private set
    @Volatile private var parkTick = 0L
    @Volatile private var railsOn = false
    @Volatile private var pokeOk = 0L
    @Volatile private var urlNullSince = 0L
    @Volatile private var parkedSinceElapsed = 0L
    @Volatile private var lastFullElapsed = -1L
    @Volatile private var lastTransport = ""
    @Volatile private var lastDiag = ""
    private var lastDoor: ParkAlert.Sample? = null
    private var lastDoorAlertAt = 0L
    private var holdStopTold = false
    private val radioBurstsDone = mutableSetOf<Long>()
    @Volatile private var sdWasPresent = false
    @Volatile private var sdWasUnmounted = false
    @Volatile private var usbBackoff = 0
    @Volatile private var lastUsbRecoverElapsed = -1L
    @Volatile private var lastUsbPeriodicElapsed = -1L
    @Volatile private var sdSeenWhileOn = false

    override fun start(core: Core) {
        this.core = core
        confFile = File(core.paths.state, "parked.conf")
        beatFile = File(core.paths.state, "heartbeat")
        conf = load()
        core.parked = this
        running = true
        applyWhitelistAsync()
        wake.acquire()
        unobserve = core.vehicle.observe { v ->
            val parked = v.power == Power.OFF || v.power == Power.ACCESSORY
            if (parked && !wasParked) thread?.interrupt() // ACC-OFF: do not wait out the 60 s sleep
        }
        thread = Thread({ loop() }, "mod-parked").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        unobserve?.invoke(); unobserve = null
        core.parked = null
        thread?.interrupt(); thread = null
        handBack(restoreScreen = false)
        wake.release()
    }

    override fun detail() = when {
        !parked() -> "רק בחניה"
        lastHold.isNotEmpty() -> lastHold
        conf.wifiKeepalive || conf.cellKeepalive -> "שומר רשת"
        else -> "פועל"
    }

    fun save(c: Conf) {
        conf = c
        OwnerFiles.atomicWrite(confFile, "wifi=${c.wifiKeepalive}\ncell=${c.cellKeepalive}\nhold=${c.hold}\nusb=${c.keepUsbPower}\n")
        thread?.interrupt()
    }

    private fun load(): Conf {
        val p = Properties().apply { try { confFile.inputStream().use { load(it) } } catch (_: Throwable) {} }
        return Conf(
            p.getProperty("wifi")?.toBoolean() ?: true,
            p.getProperty("cell")?.toBoolean() ?: true,
            p.getProperty("hold")?.toBoolean() ?: true,
            p.getProperty("usb")?.toBoolean() ?: true,
        )
    }

    private fun loop() {
        while (running) {
            try { tick() } catch (t: Throwable) { Log.w(TAG, "tick: ${t.message}") }
            val elapsed = parkedElapsedMs()
            try { Thread.sleep(AccOffRecovery.sleepMs(parked(), elapsed, TICK_MS)) } catch (_: InterruptedException) {}
        }
    }

    private fun tick() {
        val parked = parked()
        if (!parked) {
            if (sdMounted() || sdExist().equals("true", ignoreCase = true)) sdSeenWhileOn = true
            if (wasParked) onAccOn()
            writeBeat(false)
            holdingNow = false
            dataWanted = false
            wasParked = false
            parkTick = 0
            parkedSinceElapsed = 0L
            lastFullElapsed = -1L
            lastTransport = ""
            urlNullSince = 0L
            try { OutboundNet.applyProcessBind(wifiDead = false) } catch (_: Throwable) {}
            lastDoor = null
            holdStopTold = false
            radioBurstsDone.clear()
            lastWifiFixElapsed = -1L
            lastBtFixElapsed = -1L
            lastGateElapsed = -1L
            resetUsbKeep()
            wake.acquire()
            return
        }

        val h = core.health.value
        val minSoc = core.recorder?.sentrySettings?.first ?: 10
        val volt = CarHal.volt12()
        val soc = CarHal.soc()
        // Switched off by the user: another app may be the one that keeps the car awake, so touch nothing.
        val radiosOk = conf.hold && ParkedNet.radiosAllowed(h.level, volt, soc, minSoc)
        val stop = hardStop(volt, soc, minSoc)
        val holding = conf.hold && !stop
        holdingNow = holding

        if (!wasParked) {
            parkTick = 0
            parkedSinceElapsed = android.os.SystemClock.elapsedRealtime()
            lastFullElapsed = -1L
            onAccOff(radiosOk, holding)
        }
        wasParked = true
        val elapsed = parkedElapsedMs()
        maybeRadioBursts(elapsed, radiosOk)
        val full = AccOffRecovery.shouldFullKeepAlive(elapsed, lastFullElapsed)
        if (!full) {
            if (holding) wake.acquireWifiLock()
            if (radiosOk) fastRadioTick(radiosOk)
            return
        }
        lastFullElapsed = elapsed
        val step = ParkHold.step(parkTick, holding)
        parkTick++

        if (holding) {
            wake.acquire()
            wake.acquireWifiLock()
            if (step.poke && wake.poke()) pokeOk++
            if (step.poke) wake.setBacklight(false)
            if (step.isp) CarHal.ispVote()
            if (step.cycle && !conf.keepUsbPower) keepAwakeCycle("8 min") // usbTick has the same cadence
            usbTick()
            lastHold = "ער בחניה · ${parkTick * ParkHold.TICK_MS / 60_000} דק׳"
        } else {
            // Battery stop or user choice: hand everything back and let the car sleep normally.
            handBack(restoreScreen = false)
            wake.release() // taken again at the next switch-on, or when the setting is turned back on
            lastHold = if (stop) "הרכב ישן: הגנת סוללה" else "הרכב ישן: כבוי בהגדרות"
            if (step.net) Log.i(TAG, "not holding the head unit (${if (stop) "battery" else "setting"})")
            if (stop && conf.hold && !holdStopTold) {
                holdStopTold = true
                val why = ParkAlert.holdStopReason(volt, soc, minSoc, BatteryKeeper.HARD_STOP)
                    ?: "מצב החניה נעצר כדי לשמור על הסוללה"
                try { core.notifier?.send("🔋 $why. Shomer מפסיק להחזיק את הרכב ער.") } catch (_: Throwable) {}
            }
        }
        watchLockedOpen()
        wakeGateTick(elapsed)

        if (step.radios) {
            wifiTick(radiosOk)
            cellTick(radiosOk)
            fallbackIfWifiDead()
            noteNetworkAndNudge(radioRestored = false)
            logAccOffDiag()
        }
        if (step.net) {
            writeBeat(true)
            if (holding) bluetoothTick()
            probeTick(h.level)
            if (radiosOk) core.cloudLog?.hourly()
        }
    }

    /**
     * Proximity needs Bluetooth: BYD turns the radio off at ACC-OFF (`bluetooth_on=0`).
     * keepBluetoothParked (default on) brings it back even before a phone is saved, so the
     * dashboard can still list paired phones. If that setting is off, we still restore the
     * radio when a phone is selected. Only turning it on, never off.
     */
    private fun bluetoothTick() {
        val access = core.access
        val keep = conf.hold && access?.conf?.keepBluetoothParked ?: true
        val watching = access?.conf?.watching == true
        // Like OverDrive's shared keep-alive: whenever BYD has switched the radio off while parked, switch
        // it back on (they check at 1 Hz). The access loop does it within ~3 s; this 10 s tick is the backstop. Without it the phone cannot connect and
        // proximity unlock is impossible (Meir, 22.12). The 0.25.8 ten-minute throttle broke exactly that.
        val e = parkedElapsedMs()
        if ((keep || watching) && !com.shomer.core.access.PhoneSignal.isOn() && (lastBtFixElapsed < 0 || e - lastBtFixElapsed >= 10_000L)) {
            lastBtFixElapsed = e
            Log.i(TAG, "parked: Bluetooth was off, turning it on for proximity")
            com.shomer.core.access.PhoneSignal.enable()
        }
        // Wake the sampler on the parked cadence so a phone that just linked is read at once,
        // and a saved phone can be asked back onto HFP without waiting out a long sleep.
        access?.poke()
    }

    /**
     * USB/SD rail: BYD drops it ~5 s after ACC-OFF. After 30 s, if the card was present and is now
     * unmounted, re-wake the MCU and re-assert the rails (backoff 30 s → 8 min). Also every 8 min.
     * Parked clips stay on internal storage (Fix #1); migrate only when the volume is healthy again.
     */
    private fun usbTick() {
        val exist = sdExist()
        val mounted = sdMounted()
        val elapsed = parkedElapsedMs()
        if (KeepUsb.sdHealthy(exist, mounted)) {
            if (sdWasUnmounted) {
                Log.i(TAG, "parked: SD card is back, moving parked files")
                try { core.recorder?.migrateParkedIfReady() } catch (_: Throwable) {}
            }
            sdWasUnmounted = false
            usbBackoff = 0
            lastUsbRecoverElapsed = -1L
        } else if (KeepUsb.sdUnmounted(exist, mounted)) {
            sdWasUnmounted = true
        }
        if (KeepUsb.shouldRecover(conf.keepUsbPower, sdWasPresent, KeepUsb.sdUnmounted(exist, mounted),
                elapsed, lastUsbRecoverElapsed, usbBackoff)) {
            lastUsbRecoverElapsed = elapsed
            usbBackoff = KeepUsb.nextBackoffIndex(usbBackoff)
            Log.i(TAG, "parked: SD/USB rail down, re-waking controller and rails (backoff ${KeepUsb.backoffMs(usbBackoff)}ms)")
            keepAwakeCycle("SD rail")
        }
        if (KeepUsb.shouldPeriodic(conf.keepUsbPower, elapsed, lastUsbPeriodicElapsed)) {
            lastUsbPeriodicElapsed = elapsed
            keepAwakeCycle("USB 8 min")
        }
    }

    private fun sdExist(): String? = ShellSettings.run("getprop", "sys.byd.isSDExist")?.trim()

    private fun sdMounted(): Boolean {
        val cards = java.io.File("/storage").listFiles { f ->
            f.isDirectory && f.name.matches(Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}"))
        }.orEmpty()
        return cards.any { it.isDirectory && it.canRead() }
    }

    private fun snapshotSdAtPark() {
        val exist = sdExist()
        val mounted = sdMounted()
        val configured = mounted || exist.equals("true", ignoreCase = true)
        sdWasPresent = sdSeenWhileOn || KeepUsb.sdWasPresent(exist, mounted, configured)
        sdWasUnmounted = KeepUsb.sdUnmounted(exist, mounted)
        usbBackoff = 0
        lastUsbRecoverElapsed = -1L
        lastUsbPeriodicElapsed = -1L
    }

    private fun resetUsbKeep() {
        sdWasPresent = false
        sdWasUnmounted = false
        usbBackoff = 0
        lastUsbRecoverElapsed = -1L
        lastUsbPeriodicElapsed = -1L
    }

    /** OverDrive's 8-min DiLink 3.0 AP keep-awake: MCU (only when it is not awake), rails, wakeUp, backlight stays dark. */
    private fun keepAwakeCycle(why: String) {
        try { CarHal.ensureAwake() } catch (_: Throwable) {}
        try { railsOn = CarHal.setParkedRails(true) > 0 || railsOn } catch (_: Throwable) {}
        wake.systemWakeUp()
        wake.setBacklight(false)
        Log.i(TAG, "parked keep-awake cycle ($why)")
    }

    /** ACC on: give the rails back and light the cabin display. */
    private fun onAccOn() {
        handBack(restoreScreen = ParkWake.restoreBacklightOnAccOn())
        lastHold = ""
        urlNullSince = 0L
        Log.i(TAG, "ACC-ON after ${parkTick * ParkHold.TICK_MS / 60_000} min parked, sleep-timer pokes ok=$pokeOk")
        pokeOk = 0
    }

    private fun handBack(restoreScreen: Boolean) {
        if (railsOn) { try { CarHal.parkedRails(false) } catch (_: Throwable) {}; railsOn = false }
        wake.releaseWifiLock()
        if (restoreScreen) {
            try { wake.setBacklight(true) } catch (_: Throwable) {}
        }
    }

    /** Immediate ACC-OFF path: wake the MCU, keep the AP alive, restore radios, then nudge the tunnel. */
    private fun onAccOff(radiosOk: Boolean, holding: Boolean) {
        snapshotSdAtPark()
        Log.i(TAG, "ACC-OFF: ${if (holding) "holding the head unit awake" else "letting the car sleep"}")
        // Core is UID 2000 / app_process: BYD force-stopping com.shomer.app must not take it down.
        Log.i(TAG, "ACC-OFF: shomer.core independent of com.shomer.app uid=${android.os.Process.myUid()} pid=${android.os.Process.myPid()}")
        if (holding) {
            try { CarHal.mcuWake(); railsOn = CarHal.parkedRails(true) > 0 } catch (_: Throwable) {}
            wake.systemWakeUp()
            wake.setBacklight(false)
            wake.acquireWifiLock()
            // Wi-Fi never sleeps with the screen off (OverDrive applies the same setting).
            ShellSettings.run("settings", "put", "global", "wifi_sleep_policy", "2")
        }
        AccOffPath.enter(
            startWhitelistAsync = { if (holding) applyWhitelistAsync() },
            restoreRadios = { restoreRadiosNow(radiosOk) },
        )
        radioBurstsDone += 0L
        logAccOffDiag()
        try { core.remote?.nudgeIfDown() } catch (_: Throwable) {}
        try { core.telegram?.onNetworkChanged() } catch (_: Throwable) {}
    }

    /** BYD HAL drops STA Wi-Fi ~1 s after ACC-OFF; bring radios back without waiting on whitelist. */
    private fun restoreRadiosNow(radiosOk: Boolean) {
        if (!radiosOk) return
        ShellSettings.run("settings", "put", "global", "mobile_data_always_on", "1")
        if (conf.wifiKeepalive && !hotspotOn()) {
            setWifi(true)
            reconnectWifi()
        }
        if (conf.cellKeepalive) {
            dataWanted = true
            setMobileData(true)
        }
    }

    private fun maybeRadioBursts(elapsed: Long, radiosOk: Boolean) {
        val due = AccOffPath.dueBursts(elapsed, radioBurstsDone)
        if (due.isEmpty()) return
        radioBurstsDone += due
        Log.i(TAG, "ACC-OFF: radio keepalive at ${due.joinToString()}ms")
        restoreRadiosNow(radiosOk)
    }

    private fun applyWhitelistAsync() {
        Thread({
            try { BydWhitelist.apply() } catch (t: Throwable) { Log.w(TAG, "whitelist: ${t.message}") }
        }, "byd-whitelist").apply { isDaemon = true; start() }
    }

    /** BYD kills apps at switch-off, and a killed app loses its place in Android's list: look a minute later, then every 8 min. */
    private fun wakeGateTick(elapsed: Long) {
        if (elapsed < 60_000L || (lastGateElapsed >= 0 && elapsed - lastGateElapsed < 480_000L)) return
        lastGateElapsed = elapsed
        Thread({
            try { WakeGate.ensure() } catch (t: Throwable) { Log.w(TAG, "wake gate: ${t.message}") }
        }, "wake-gate").apply { isDaemon = true; start() }
    }
    @Volatile private var lastGateElapsed = -1L

    /** First 60 s after ACC-OFF: restore Wi-Fi / cellular without waiting for the 10 s keep-alive. */
    private fun fastRadioTick(radiosOk: Boolean) {
        wifiTick(radiosOk)
        cellTick(radiosOk)
        fallbackIfWifiDead()
        noteNetworkAndNudge(radioRestored = false)
        logAccOffDiag()
    }

    @Volatile private var lastWifiFixElapsed = -1L
    @Volatile private var lastBtFixElapsed = -1L

    /**
     * Don't fight BYD all night. On 2026-12-22 a 12 s Wi-Fi reconnect + Bluetooth re-enable loop ran for
     * 12 min and then the head unit rebooted (`reboot,bydcloud`); OverDrive on the same car held the unit
     * all night with neither (only the cellular keep-alive). So: fix freely in the first 2 min after
     * ACC-OFF, then at most once every 10 min.
     */
    private fun quietAllows(last: Long): Boolean {
        val e = parkedElapsedMs()
        if (e < QUIET_AFTER_MS) return true
        return last < 0 || e - last >= QUIET_EVERY_MS
    }

    private fun parkedElapsedMs(): Long {
        if (!wasParked || parkedSinceElapsed == 0L) return 0L
        return (android.os.SystemClock.elapsedRealtime() - parkedSinceElapsed).coerceAtLeast(0L)
    }

    private fun hardStop(volt: Double?, soc: Double?, minSoc: Int): Boolean {
        if (volt != null && volt < BatteryKeeper.HARD_STOP) return true
        if (soc != null && minSoc > 0 && soc <= minSoc) return true
        return false
    }

    private fun wifiTick(radiosOk: Boolean) {
        val up = wifiUp()
        val hot = hotspotOn()
        val radioOn = AccOffRecovery.radioEnabled(wifiState())
        when (AccOffRecovery.wifiAction(conf.wifiKeepalive, radioOn, up, hot, radiosOk)) {
            AccOffRecovery.WifiAction.ENABLE -> {
                setWifi(true)
                lastWifi = "Wi-Fi הופעל מחדש"
                Log.i(TAG, "parked wifi keepalive: enabling wifi")
                noteNetworkAndNudge(radioRestored = true)
            }
            AccOffRecovery.WifiAction.RECONNECT -> {
                if (!quietAllows(lastWifiFixElapsed)) return
                lastWifiFixElapsed = parkedElapsedMs()
                reconnectWifi()
                lastWifi = "Wi-Fi מתחבר מחדש"
                Log.i(TAG, "parked wifi keepalive: reconnect (radio on, STA down)")
                noteNetworkAndNudge(radioRestored = true)
            }
            AccOffRecovery.WifiAction.NONE -> lastWifi = when {
                !conf.wifiKeepalive -> "כבוי"
                hot -> "מדולג: נקודת גישה פעילה"
                !radiosOk -> "מדולג: עומס או סוללה"
                up -> "Wi-Fi פעיל"
                else -> "—"
            }
        }
    }

    /**
     * Parked away from the phone hotspot: STA may stay associated with no route/DNS and
     * block cellular. Drop that association (radio stays on) so the default network can move.
     */
    private fun fallbackIfWifiDead() {
        val ifaces = OutboundNet.defaultIfaces()
        val associated = wifiUp()
        val wifiRoute = AccOffRecovery.wifiHasDefaultRoute(ifaces)
        val cellRoute = AccOffRecovery.cellHasDefaultRoute(ifaces)
        val dnsOk = if (wifiRoute) OutboundNet.dnsOk() else true
        if (AccOffRecovery.shouldDropDeadWifi(associated, wifiRoute, dnsOk, cellRoute)) {
            Log.w(TAG, "ACC-OFF: Wi-Fi has no DNS/route, falling back to cellular")
            disconnectWifiSta()
            if (conf.cellKeepalive) setMobileData(true)
            OutboundNet.applyProcessBind(wifiDead = true)
            noteNetworkAndNudge(radioRestored = true)
        } else if (!wifiRoute && cellRoute) {
            OutboundNet.applyProcessBind(wifiDead = true)
        } else if (wifiRoute && dnsOk) {
            OutboundNet.applyProcessBind(wifiDead = false)
        }
    }

    private fun noteNetworkAndNudge(radioRestored: Boolean) {
        val transport = OutboundNet.transport()
        val changed = lastTransport.isNotEmpty() && transport != lastTransport
        if (changed) {
            Log.i(TAG, "ACC-OFF: network transport $lastTransport → $transport")
            try { core.telegram?.onNetworkChanged() } catch (_: Throwable) {}
            try { core.remote?.onNetworkChanged() } catch (_: Throwable) {}
        }
        lastTransport = transport
        nudgeTunnelIfNeeded(radioRestored = radioRestored || changed)
    }

    private fun logAccOffDiag() {
        val line = AccOffRecovery.diagLine(
            wifiLockHeld = wake.wifiLockHeld(),
            transport = OutboundNet.transport(),
            wifiRadio = AccOffRecovery.radioEnabled(wifiState()),
            wifiAssociated = wifiUp(),
            cellData = mobileDataOn(),
            dnsOk = OutboundNet.dnsOk(),
        )
        if (line != lastDiag) {
            lastDiag = line
            Log.i(TAG, line)
        }
    }

    private fun cellTick(radiosOk: Boolean) {
        val on = mobileDataOn()
        if (on) dataWanted = true
        when (ParkedNet.cell(true, conf.cellKeepalive, dataWanted, on, radiosOk)) {
            ParkedNet.Cell.RESTORE -> {
                setMobileData(true)
                lastCell = "נתונים סלולריים הוחזרו"
                Log.i(TAG, "parked cellular keepalive: restoring data")
                nudgeTunnelIfNeeded(radioRestored = true)
            }
            ParkedNet.Cell.NONE -> lastCell = when {
                !conf.cellKeepalive -> "כבוי"
                !dataWanted -> "לא הופעלו נתונים — לא מדליקים מאפס"
                !radiosOk -> "מדולג: עומס או סוללה"
                on -> "נתונים פעילים"
                else -> "—"
            }
        }
    }

    private fun nudgeTunnelIfNeeded(radioRestored: Boolean) {
        val tun = core.remote ?: return
        if (!tun.enabled) { urlNullSince = 0L; return }
        val url = tun.url
        val now = System.currentTimeMillis()
        if (url != null) urlNullSince = 0L
        else if (urlNullSince == 0L) urlNullSince = now
        val missing = if (url == null && urlNullSince > 0L) now - urlNullSince else 0L
        if (TunnelBackoff.shouldNudge(url, missing, radioRestored)) {
            try { tun.nudgeIfDown() } catch (_: Throwable) {}
        }
    }

    private fun probeTick(level: Level) {
        val tun = core.remote ?: return
        if (!tun.enabled) { health.reset(); lastProbe = "גישה מרחוק כבויה"; return }
        val url = tun.url ?: run { lastProbe = tun.state; return }
        if (level == Level.CRITICAL) { lastProbe = "מדולג: עומס קריטי"; return }
        val now = System.currentTimeMillis()
        if (!health.due(now)) return
        val ok = probe("$url/api/session")
        lastProbe = if (ok) "הכתובת הציבורית עונה" else "הכתובת הציבורית לא ענתה"
        if (health.onProbe(now, ok)) {
            Log.w(TAG, "remote public probe failed twice: restarting tunnel")
            tun.restartShare()
        }
    }

    private fun probe(url: String): Boolean = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8_000
        c.readTimeout = 8_000
        c.instanceFollowRedirects = true
        c.requestMethod = "GET"
        val code = c.responseCode
        c.disconnect()
        code in 200..499
    } catch (_: Throwable) { false }

    private fun parked(): Boolean {
        val p = core.vehicle.value.power
        return p == Power.OFF || p == Power.ACCESSORY
    }

    private fun writeBeat(parked: Boolean) {
        try {
            OwnerFiles.atomicWrite(beatFile, "${System.currentTimeMillis()} ${if (parked) "parked" else "drive"}\n")
        } catch (_: Throwable) {}
    }

    /**
     * Do not trust `wifi_on`. Require WifiManager ENABLED/ENABLING and a live wlan0
     * (operstate up, or an IPv4 address on that interface).
     */
    internal fun wifiUp(): Boolean {
        val state = wifiState()
        val oper = try { File("/sys/class/net/wlan0/operstate").readText().trim() } catch (_: Throwable) { "" }
        return ParkedNet.wifiReallyUp(state, oper, wlanIpv4())
    }

    private fun wifiState(): Int = try {
        val ctx = CarContext.shell() ?: CarContext.get()
        val wrapped = ctx?.let { PermissionBypassContext.wrap(it) }
        val wm = wrapped?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wm?.wifiState ?: -1
    } catch (_: Throwable) { -1 }

    private fun wlanIpv4(): Boolean {
        return try {
            val ni = NetworkInterface.getByName("wlan0") ?: return false
            ni.inetAddresses.toList().any { it is Inet4Address && !it.isLoopbackAddress }
        } catch (_: Throwable) { false }
    }

    private fun hotspotOn(): Boolean {
        val names = File("/sys/class/net").list()?.toList().orEmpty()
        return names.any { it == "ap0" || it == "swlan0" || it.startsWith("softap") }
    }

    private fun setWifi(on: Boolean) {
        ShellSettings.run("svc", "wifi", if (on) "enable" else "disable")
    }

    private fun reconnectWifi() {
        ShellSettings.run("svc", "wifi", "reconnect")
        try {
            val ctx = CarContext.shell() ?: CarContext.get() ?: return
            val wm = PermissionBypassContext.wrap(ctx).getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wm?.reconnect()
        } catch (_: Throwable) {}
    }

    private fun disconnectWifiSta() {
        try {
            val ctx = CarContext.shell() ?: CarContext.get() ?: return
            val wm = PermissionBypassContext.wrap(ctx).getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            wm?.disconnect()
        } catch (_: Throwable) {}
    }

    private fun mobileDataOn(): Boolean = ShellSettings.getInt("global", "mobile_data", 0) == 1

    private fun setMobileData(on: Boolean) {
        if (!on) return
        ShellSettings.run("svc", "data", "enable")
    }

    /**
     * Uses the existing 10 s parked tick — no extra loop. Alerts only on a closed→open edge
     * while locked, with a snapshot from the recorder that is already running.
     */
    private fun watchLockedOpen() {
        val sample = ParkAlert.Sample(
            parked = true,
            locked = CarHal.driverDoor()?.let { it == 2 },
            anyDoorOpen = CarHal.anyDoorOpen(),
            trunkOpen = CarHal.trunkOpen(),
        )
        val prev = lastDoor
        lastDoor = sample
        val now = System.currentTimeMillis()
        if (!ParkAlert.openedWhileLocked(prev, sample) || !ParkAlert.cooledDown(lastDoorAlertAt, now)) return
        lastDoorAlertAt = now
        val what = when {
            sample.trunkOpen == true && sample.anyDoorOpen == true -> "דלת ותא מטען נפתחו"
            sample.trunkOpen == true -> "תא המטען נפתח"
            else -> "דלת נפתחה"
        }
        val text = "🚨 $what ברכב נעול בחניה"
        val rec = core.recorder
        val sev = SeverityClassifier.lockedOpen()
        if (rec == null) {
            try { core.notifier?.send(text, null, sev) } catch (_: Throwable) {}
        } else {
            rec.snapshot { jpg ->
                try { core.notifier?.send(text, jpg, sev) } catch (_: Throwable) {}
            }
        }
    }

    companion object {
        private const val QUIET_AFTER_MS = 120_000L
        private const val QUIET_EVERY_MS = 600_000L
        private const val TAG = "Parked"
        const val TICK_MS = 60_000L
        const val HARD_STOP = BatteryKeeper.HARD_STOP
        const val ACC_OFF_SETTLE_MS = 0L
    }
}
