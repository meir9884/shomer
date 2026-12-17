package com.shomer.core.remote

import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.vehicle.CarContext
import java.io.File
import java.util.Properties

/**
 * Remote access from anywhere over the car's own internet (OverDrive's "Cloudflared" option).
 *
 * `cloudflared` (Cloudflare's official tunnel, shipped inside the APK as a native lib, checksum-pinned in CI)
 * opens an outgoing encrypted connection; no port is opened on the car and no server of ours is needed.
 * - Free mode: a random https://….trycloudflare.com address, new on every start, sent to the owner's Telegram.
 * - Own-domain mode: a Cloudflare tunnel token (from the owner's free Cloudflare account) gives a fixed address.
 * Security lives in the web server: over the tunnel a login needs the PIN *and* a one-time code sent to
 * Telegram, the car-app token is refused, and every remote login is reported.
 * The process inherits the core's low priority and efficient cores; it restarts with a growing pause.
 */
class TunnelModule : Module {
    override val id = "remote"

    private lateinit var core: Core
    private lateinit var conf: File
    @Volatile private var running = false
    @Volatile private var proc: Process? = null
    private var thread: Thread? = null
    @Volatile var url: String? = null
        private set
    @Volatile var state = "כבוי"
        private set

    override fun start(core: Core) {
        this.core = core
        conf = File(core.paths.state, "remote.conf")
        core.remote = this
        running = true
        thread = Thread({ loop() }, "mod-remote").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        core.remote = null
        proc?.destroy()
        thread?.interrupt(); thread = null
    }

    override fun detail() = url ?: state

    private fun props() = Properties().apply { try { conf.inputStream().use { load(it) } } catch (_: Throwable) {} }
    val enabled get() = props().getProperty("enabled") == "true"
    val hasToken get() = !props().getProperty("token").isNullOrBlank()

    fun set(enabled: Boolean?, token: String?, clearToken: Boolean = false) {
        val p = props()
        enabled?.let { p.setProperty("enabled", it.toString()) }
        if (clearToken) p.remove("token")
        token?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9=_.-]{40,400}")) }?.let { p.setProperty("token", it) }
        conf.outputStream().use { p.store(it, null) }
        conf.setReadable(false, false); conf.setReadable(true, true)
        proc?.destroy() // the loop restarts it with the new settings (or stays off)
        thread?.interrupt()
    }

    private fun binary(): File? = try {
        val dir = CarContext.get()?.packageManager?.getApplicationInfo("com.shomer.app", 0)?.nativeLibraryDir
        dir?.let { File(it, "libcloudflared.so") }?.takeIf { it.exists() }
    } catch (_: Throwable) { null }

    private fun loop() {
        var pause = 5_000L
        while (running) {
            try {
                if (!enabled) { url = null; state = "כבוי"; Thread.sleep(3_600_000); continue }
                val bin = binary() ?: run { state = "חסר רכיב המנהרה בגרסה הזאת"; Thread.sleep(3_600_000); null } ?: continue
                val token = props().getProperty("token")?.takeIf { it.isNotBlank() }
                val cmd = mutableListOf(bin.path, "tunnel", "--no-autoupdate", "--loglevel", "info")
                if (token != null) cmd += listOf("run", "--token", token) else cmd += listOf("--url", "http://127.0.0.1:8080")
                state = "מתחבר…"
                val home = File(core.paths.state, "tunnel").apply { mkdirs() }
                val p = ProcessBuilder(cmd).redirectErrorStream(true).directory(home)
                    .apply { environment()["HOME"] = home.path }.start()
                proc = p
                val started = System.currentTimeMillis()
                p.inputStream.bufferedReader().forEachLine { line ->
                    URL_RE.find(line)?.let { m ->
                        if (url != m.value) {
                            url = m.value
                            Log.i(TAG, "remote address ready")
                            core.notifier?.send("🌐 הכתובת לגישה מרחוק ל-Shomer:\n${m.value}\n(כניסה עם הקוד + קוד שיישלח לכאן)")
                        }
                    }
                    if (token != null && line.contains("Registered tunnel connection")) { state = "מחובר (כתובת קבועה)"; url = null }
                    if (url != null && token == null) state = "מחובר"
                }
                val rc = p.waitFor()
                proc = null; url = null
                if (!running || !enabled) continue
                state = "נותק, מתחבר שוב…"
                Log.w(TAG, "cloudflared exited ($rc)")
                pause = if (System.currentTimeMillis() - started > 600_000) 5_000 else (pause * 2).coerceAtMost(600_000)
                Thread.sleep(pause)
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                Log.w(TAG, "tunnel: ${t.message}"); state = "שגיאה: ${t.message?.take(40)}"
                try { Thread.sleep(60_000) } catch (_: InterruptedException) {}
            }
        }
    }

    companion object {
        private const val TAG = "Remote"
        private val URL_RE = Regex("https://[a-z0-9-]+\\.trycloudflare\\.com")
    }
}
