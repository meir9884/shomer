package com.shomer.core.parked

import android.content.Context
import android.net.wifi.WifiManager
import com.shomer.core.Core
import com.shomer.core.CrashRecovery
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.camera.BatteryKeeper
import com.shomer.core.health.Level
import com.shomer.core.security.OwnerFiles
import com.shomer.core.vehicle.CarHal
import com.shomer.core.vehicle.CarContext
import com.shomer.core.vehicle.Power
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Properties

/**
 * Gentle parked networking: optional Wi-Fi / cellular keepalive, zrok public-endpoint probe,
 * and a heartbeat the app uses to restart a dead core. One tick a minute, no shell watchdog.
 */
class ParkedModule : Module {
    override val id = "parked"

    data class Conf(val wifiKeepalive: Boolean = false, val cellKeepalive: Boolean = false)

    private lateinit var core: Core
    private lateinit var confFile: File
    private lateinit var beatFile: File
    @Volatile var conf = Conf()
        private set
    @Volatile private var running = false
    private var thread: Thread? = null
    private val health = com.shomer.core.remote.TunnelHealth()
    private val recovery = CrashRecovery()
    @Volatile private var dataWanted = false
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
        thread = Thread({ loop() }, "mod-parked").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        core.parked = null
        thread?.interrupt(); thread = null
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
        return Conf(p.getProperty("wifi")?.toBoolean() ?: false, p.getProperty("cell")?.toBoolean() ?: false)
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
        if (!parked) { dataWanted = false; return }

        val h = core.health.value
        val minSoc = core.recorder?.sentrySettings?.first ?: 10
        val radiosOk = ParkedNet.radiosAllowed(h.level, CarHal.volt12(), CarHal.soc(), minSoc)
        wifiTick(radiosOk)
        cellTick(radiosOk)
        probeTick(h.level)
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
                Log.i(TAG, "parked cellular keepalive: restoring data that was already on")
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

    private fun wifiManager(): WifiManager? = try {
        CarContext.get()?.applicationContext?.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    } catch (_: Throwable) { null }

    private fun wifiUp(): Boolean = try {
        wifiManager()?.isWifiEnabled == true
    } catch (_: Throwable) { false }

    private fun hotspotOn(): Boolean {
        try {
            val wm = wifiManager()
            val m = wm?.javaClass?.methods?.firstOrNull { it.name == "isWifiApEnabled" && it.parameterTypes.isEmpty() }
            if (m?.invoke(wm) as? Boolean == true) return true
        } catch (_: Throwable) {}
        val names = File("/sys/class/net").list()?.toList().orEmpty()
        return names.any { it == "ap0" || it == "swlan0" || it.startsWith("softap") }
    }

    private fun setWifi(on: Boolean) {
        try { wifiManager()?.isWifiEnabled = on } catch (_: Throwable) {
            try { Runtime.getRuntime().exec(arrayOf("svc", "wifi", if (on) "enable" else "disable")).waitFor() } catch (_: Throwable) {}
        }
    }

    private fun mobileDataOn(): Boolean = try {
        val cr = CarContext.get()?.contentResolver ?: return false
        android.provider.Settings.Global.getInt(cr, "mobile_data", 0) == 1
    } catch (_: Throwable) { false }

    private fun setMobileData(on: Boolean) {
        if (!on) return // never turn data off from here
        try {
            Runtime.getRuntime().exec(arrayOf("svc", "data", "enable")).waitFor()
        } catch (_: Throwable) {}
    }

    /** Used by the recover path: crash-loop guard, never overrides stop. */
    fun recoverDelay(now: Long, crashes: List<Long>, stopped: Boolean) =
        recovery.decide(now, crashes, stopped, parked = true)

    companion object {
        private const val TAG = "Parked"
        const val TICK_MS = 60_000L
        const val HARD_STOP = BatteryKeeper.HARD_STOP
    }
}
