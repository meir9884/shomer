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

    data class Conf(val wifiKeepalive: Boolean = true, val cellKeepalive: Boolean = true)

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
        conf.wifiKeepalive || conf.cellKeepalive -> "שומר רשת"
        else -> "פועל"
    }

    fun save(c: Conf) {
        conf = c
        OwnerFiles.atomicWrite(confFile, "wifi=${c.wifiKeepalive}\ncell=${c.cellKeepalive}\n")
    }

    private fun load(): Conf {
        val p = Properties().apply { try { confFile.inputStream().use { load(it) } } catch (_: Throwable) {} }
        return Conf(p.getProperty("wifi")?.toBoolean() ?: true, p.getProperty("cell")?.toBoolean() ?: true)
    }

    private fun loop() {
        while (running) {
            try { tick() } catch (t: Throwable) { Log.w(TAG, "tick: ${t.message}") }
            try { Thread.sleep(TICK_MS) } catch (_: InterruptedException) {}
        }
    }

    private fun tick() {
        val parked = parked()
        writeBeat(parked)
        if (!parked) {
            dataWanted = false
            wasParked = false
            wake.acquire()
            return
        }

        val h = core.health.value
        val minSoc = core.recorder?.sentrySettings?.first ?: 10
        val volt = CarHal.volt12()
        val soc = CarHal.soc()
        val radiosOk = ParkedNet.radiosAllowed(h.level, volt, soc, minSoc)
        if (!radiosOk && hardStop(volt, soc, minSoc)) {
            wake.release()
            Log.w(TAG, "wake lock released: battery hard-stop")
        } else wake.acquire()

        if (!wasParked) onAccOff(radiosOk)
        wasParked = true
        wifiTick(radiosOk)
        cellTick(radiosOk)
        probeTick(h.level)
    }

    /** Immediate ACC-OFF path: wake the MCU, restore radios BYD just dropped, bounce the tunnel. */
    private fun onAccOff(radiosOk: Boolean) {
        Log.i(TAG, "ACC-OFF: keeping radios and remote access up")
        try { CarHal.mcuWake() } catch (_: Throwable) {}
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
