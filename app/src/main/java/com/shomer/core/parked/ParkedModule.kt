package com.shomer.core.parked

import com.shomer.core.Core
import com.shomer.core.CrashRecovery
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.ShellSettings
import com.shomer.core.camera.BatteryKeeper
import com.shomer.core.health.Level
import com.shomer.core.security.OwnerFiles
import com.shomer.core.vehicle.CarHal
import com.shomer.core.vehicle.Power
import java.io.File
import java.net.HttpURLConnection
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
    data class Conf(val wifiKeepalive: Boolean = true, val cellKeepalive: Boolean = true, val hold: Boolean = true)

    private lateinit var core: Core
    private lateinit var confFile: File
    private lateinit var beatFile: File
    @Volatile var conf = Conf()
        private set
    @Volatile private var running = false
    private var thread: Thread? = null
    private val health = com.shomer.core.remote.TunnelHealth()
    private val recovery = CrashRecovery()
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
    @Volatile private var parkTick = 0L
    @Volatile private var railsOn = false
    @Volatile private var pokeOk = 0L

    override fun start(core: Core) {
        this.core = core
        confFile = File(core.paths.state, "parked.conf")
        beatFile = File(core.paths.state, "heartbeat")
        conf = load()
        core.parked = this
        running = true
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
        OwnerFiles.atomicWrite(confFile, "wifi=${c.wifiKeepalive}\ncell=${c.cellKeepalive}\nhold=${c.hold}\n")
        thread?.interrupt()
    }

    private fun load(): Conf {
        val p = Properties().apply { try { confFile.inputStream().use { load(it) } } catch (_: Throwable) {} }
        return Conf(p.getProperty("wifi")?.toBoolean() ?: true, p.getProperty("cell")?.toBoolean() ?: true,
            p.getProperty("hold")?.toBoolean() ?: true)
    }

    private fun loop() {
        while (running) {
            try { tick() } catch (t: Throwable) { Log.w(TAG, "tick: ${t.message}") }
            try { Thread.sleep(if (parked()) ParkHold.TICK_MS else TICK_MS) } catch (_: InterruptedException) {}
        }
    }

    private fun tick() {
        val parked = parked()
        if (!parked) {
            if (wasParked) onAccOn()
            writeBeat(false)
            dataWanted = false
            wasParked = false
            parkTick = 0
            wake.acquire()
            return
        }

        val h = core.health.value
        val minSoc = core.recorder?.sentrySettings?.first ?: 10
        val volt = CarHal.volt12()
        val soc = CarHal.soc()
        val radiosOk = ParkedNet.radiosAllowed(h.level, volt, soc, minSoc)
        val stop = hardStop(volt, soc, minSoc)
        val holding = conf.hold && !stop

        if (!wasParked) { parkTick = 0; onAccOff(radiosOk, holding) }
        wasParked = true
        val step = ParkHold.step(parkTick, holding)
        parkTick++

        if (holding) {
            wake.acquire()
            if (step.poke && wake.poke()) pokeOk++
            if (step.isp) CarHal.ispVote()
            if (step.mcu) { CarHal.mcuWake(); CarHal.parkedRails(true); railsOn = true }
            sdTick()
            lastHold = "ער בחניה · ${parkTick * ParkHold.TICK_MS / 60_000} דק׳"
        } else {
            // Battery stop or user choice: hand everything back and let the car sleep normally.
            if (railsOn) { CarHal.parkedRails(false); railsOn = false }
            wake.release()
            lastHold = if (stop) "הרכב ישן: הגנת סוללה" else "הרכב ישן: כבוי בהגדרות"
            if (step.net) Log.i(TAG, "not holding the head unit (${if (stop) "battery" else "setting"})")
        }

        if (step.net) {
            writeBeat(true)
            if (holding) bluetoothTick()
            wifiTick(radiosOk)
            cellTick(radiosOk)
            probeTick(h.level)
        }
    }

    /**
     * Proximity needs Bluetooth: some BYD firmware turns the radio off at ACC-OFF. Only when a phone is selected,
     * and only turning it on (never off). Same idea as OverDrive's parked Bluetooth keep-alive.
     */
    private fun bluetoothTick() {
        if (core.access?.conf?.watching != true) return
        val bt = try { android.bluetooth.BluetoothAdapter.getDefaultAdapter() } catch (_: Throwable) { null } ?: return
        if (bt.isEnabled) return
        Log.i(TAG, "parked: Bluetooth was off, turning it on for proximity")
        val ok = try { @Suppress("DEPRECATION") bt.enable() } catch (_: Throwable) { false }
        if (!ok) ShellSettings.run("svc", "bluetooth", "enable")
    }

    @Volatile private var sdBackoff = 3L
    @Volatile private var sdLastTry = -100L
    /**
     * The SD card's power rail often drops at switch-off (sys.byd.isSDExist=false). Like OverDrive: when the card is
     * gone, re-wake the controller and the rails, backing off 30 s → 1 → 2 → 4 → 8 min; reset when it is back.
     */
    private fun sdTick() {
        if (parkTick < 3) return
        val sd = ShellSettings.run("getprop", "sys.byd.isSDExist")?.trim()
        if (sd != "false") { sdBackoff = 3; return }
        if (parkTick - sdLastTry < sdBackoff) return
        sdLastTry = parkTick
        sdBackoff = (sdBackoff * 2).coerceAtMost(ParkHold.MCU_EVERY.toLong())
        Log.i(TAG, "parked: SD card is gone, re-waking the controller and rails")
        CarHal.mcuWake(); CarHal.parkedRails(true); railsOn = true
    }

    /** ACC on: give the rails back to the car exactly as its own Sentry app does on exit. */
    private fun onAccOn() {
        if (railsOn) { try { CarHal.parkedRails(false) } catch (_: Throwable) {}; railsOn = false }
        lastHold = ""
        Log.i(TAG, "ACC-ON after ${parkTick * ParkHold.TICK_MS / 60_000} min parked, sleep-timer pokes ok=$pokeOk")
        pokeOk = 0
    }

    /** Immediate ACC-OFF path: wake the MCU, restore radios BYD just dropped, bounce the tunnel. */
    private fun onAccOff(radiosOk: Boolean, holding: Boolean) {
        Log.i(TAG, "ACC-OFF: ${if (holding) "holding the head unit awake" else "letting the car sleep"}")
        if (holding) {
            try { CarHal.mcuWake(); railsOn = CarHal.parkedRails(true) > 0 } catch (_: Throwable) {}
            // Wi-Fi never sleeps with the screen off (OverDrive applies the same setting).
            ShellSettings.run("settings", "put", "global", "wifi_sleep_policy", "2")
            ShellSettings.run("dumpsys", "deviceidle", "whitelist", "+com.shomer.app")
        }
        if (radiosOk) {
            if (conf.wifiKeepalive && !hotspotOn()) setWifi(true)
            if (conf.cellKeepalive) {
                dataWanted = true
                setMobileData(true)
            }
        }
        try { core.remote?.restartShare() } catch (_: Throwable) {}
    }

    private fun hardStop(volt: Double?, soc: Double?, minSoc: Int): Boolean {
        if (volt != null && volt < BatteryKeeper.HARD_STOP) return true
        if (soc != null && minSoc > 0 && soc <= minSoc) return true
        return false
    }

    private fun wifiTick(radiosOk: Boolean) {
        val up = wifiUp()
        val hot = hotspotOn()
        when (ParkedNet.wifi(true, conf.wifiKeepalive, up, hot, radiosOk)) {
            ParkedNet.Wifi.ENABLE -> {
                setWifi(true)
                lastWifi = "Wi-Fi הופעל מחדש"
                Log.i(TAG, "parked wifi keepalive: enabling wifi")
            }
            ParkedNet.Wifi.NONE -> lastWifi = when {
                !conf.wifiKeepalive -> "כבוי"
                hot -> "מדולג: נקודת גישה פעילה"
                !radiosOk -> "מדולג: עומס או סוללה"
                up -> "Wi-Fi פעיל"
                else -> "—"
            }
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

    private fun wifiUp(): Boolean {
        if (ShellSettings.getInt("global", "wifi_on", 0) == 1) return true
        val state = try { File("/sys/class/net/wlan0/operstate").readText().trim() } catch (_: Throwable) { "" }
        return state == "up"
    }

    private fun hotspotOn(): Boolean {
        val names = File("/sys/class/net").list()?.toList().orEmpty()
        return names.any { it == "ap0" || it == "swlan0" || it.startsWith("softap") }
    }

    private fun setWifi(on: Boolean) {
        ShellSettings.run("svc", "wifi", if (on) "enable" else "disable")
    }

    private fun mobileDataOn(): Boolean = ShellSettings.getInt("global", "mobile_data", 0) == 1

    private fun setMobileData(on: Boolean) {
        if (!on) return
        ShellSettings.run("svc", "data", "enable")
    }

    fun recoverDelay(now: Long, crashes: List<Long>, stopped: Boolean) =
        recovery.decide(now, crashes, stopped, parked = true)

    companion object {
        private const val TAG = "Parked"
        const val TICK_MS = 60_000L
        const val HARD_STOP = BatteryKeeper.HARD_STOP
    }
}
