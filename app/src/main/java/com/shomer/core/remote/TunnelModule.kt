package com.shomer.core.remote

import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.vehicle.CarContext
import com.shomer.core.vehicle.Power
import java.io.File
import java.security.SecureRandom
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * Remote access from anywhere over the car's own internet.
 *
 * Default remains zrok v2 (official Android build as libnet1.so): fixed
 * `https://<name>.shares.zrok.io`. Optional Cloudflare Tunnel uses the official
 * linux-arm64 `cloudflared` packaged as libnet2.so (neutral names: OverDrive kills every process named after its own tunnels). Both forward only to
 * `http://127.0.0.1:8081`, where the web server treats every request as remote
 * (PIN + one-time Telegram code). Tokens never leave [remote.conf] except as
 * process argv for the child, and are stripped from logs and API replies.
 */
class TunnelModule : Module {
    override val id = "remote"

    private lateinit var core: Core
    private lateinit var store: RemoteConf
    private lateinit var zrokHome: File
    private lateinit var cfHome: File
    @Volatile private var running = false
    @Volatile private var proc: Process? = null
    private var thread: Thread? = null
    private val staleShare = ZrokStaleShare.Limiter()
    @Volatile var url: String? = null
        private set
    @Volatile var state = "כבוי"
        private set
    @Volatile private var urlNullSince = 0L

    override fun start(core: Core) {
        this.core = core
        store = RemoteConf(File(core.paths.state, "remote.conf"))
        zrokHome = File(core.paths.state, "zrok").apply { mkdirs() }
        cfHome = File(core.paths.state, "net2").apply { mkdirs() }
        core.remote = this
        running = true
        thread = Thread({ loop() }, "mod-remote").apply { isDaemon = true; start() }
    }

    override fun stop() {
        running = false
        core.remote = null
        stopProc()
        thread?.interrupt(); thread = null
    }

    override fun detail() = url ?: state

    private val confLock = Any()
    private fun props() = synchronized(confLock) { store.load() }
    /** Reload, change, save: a long zrok enable/share must not write back a stale provider. */
    private fun mutate(block: (Properties) -> Unit) {
        synchronized(confLock) {
            val p = store.load()
            block(p)
            store.save(p)
        }
    }

    val enabled get() = RemoteConf.enabled(props())
    val provider get() = RemoteConf.provider(props())
    val hasToken get() = RemoteConf.hasZrokToken(props())
    val hasCfToken get() = RemoteConf.hasCfToken(props())
    val cfMode get() = RemoteConf.cfMode(props())
    val cfUrl: String? get() = props().getProperty("cf_url")?.takeIf { it.isNotBlank() }
    val name: String? get() = props().getProperty("name")

    fun set(
        enabled: Boolean?,
        token: String?,
        clearToken: Boolean = false,
        provider: String? = null,
        cfToken: String? = null,
        cfUrl: String? = null,
        cfMode: String? = null,
        clearCfToken: Boolean = false,
        clearCfUrl: Boolean = false,
    ) {
        var disableZrok = false
        mutate { p ->
            enabled?.let { p.setProperty("enabled", it.toString()) }
            RemoteConf.validProvider(provider)?.let { p.setProperty("provider", it) }
            RemoteConf.validCfMode(cfMode)?.let { p.setProperty("cf_mode", it) }

            val newToken = RemoteConf.validZrokToken(token)
            if (clearToken || (newToken != null && newToken != p.getProperty("token"))) {
                disableZrok = p.getProperty("enabled_env") == "true"
                p.remove("token"); p.remove("enabled_env"); p.remove("name"); p.remove("notified")
            }
            newToken?.let { p.setProperty("token", it) }

            val newCf = RemoteConf.validCfToken(cfToken)
            if (clearCfToken) {
                p.remove("cf_token"); p.remove("cf_notified")
            }
            newCf?.let {
                if (it != p.getProperty("cf_token")) p.remove("cf_notified")
                p.setProperty("cf_token", it)
            }
            if (clearCfUrl) {
                p.remove("cf_url")
            } else if (cfUrl != null) {
                val named = CloudflareUrl.normalizeNamed(cfUrl)
                if (named != null) p.setProperty("cf_url", named)
                else if (cfUrl.isBlank()) p.remove("cf_url")
            }
        }
        if (disableZrok || RemoteConf.validZrokToken(token) != null || clearToken) {
            stopProc()
            if (disableZrok) runZrok("disable")
            zrokHome.deleteRecursively(); zrokHome.mkdirs()
        }
        stopProc()
        thread?.interrupt()
    }

    /** Health probe asked for a clean restart after consecutive public-endpoint failures. */
    fun restartShare() {
        stopProc()
        thread?.interrupt()
    }

    /**
     * Wake a sleeping reconnect wait. A healthy share is left running: ACC-OFF and radio
     * restore must not bounce zrok while the public URL is still answering.
     */
    fun nudgeIfDown() {
        if (!enabled) return
        val missing = url == null
        if (missing && urlNullSince == 0L) urlNullSince = System.currentTimeMillis()
        val waited = if (missing && urlNullSince > 0L) System.currentTimeMillis() - urlNullSince else 0L
        if (!missing && proc?.isAlive == true) return
        if (missing || proc?.isAlive != true) {
            Log.i(TAG, "nudge tunnel (url=${url != null} alive=${proc?.isAlive == true} missing=${waited}ms)")
            thread?.interrupt()
        }
    }

    /**
     * Default network moved (Wi-Fi ↔ cellular). A live share can stay bound to the dead
     * interface, so tear it down and let the loop reconnect on the new route.
     */
    fun onNetworkChanged() {
        if (!enabled) return
        Log.i(TAG, "network changed: reconnecting tunnel")
        stopProc()
        thread?.interrupt()
    }

    private fun nativeLib(name: String): File? = try {
        val dir = CarContext.get()?.packageManager?.getApplicationInfo("com.shomer.app", 0)?.nativeLibraryDir
        dir?.let { File(it, name) }?.takeIf { it.exists() }
    } catch (_: Throwable) { null }

    private fun zrokBinary(): File? = nativeLib("libnet1.so")
    private fun cfBinary(): File? = nativeLib("libnet2.so")

    private fun zrokBuilder(vararg args: String): ProcessBuilder {
        val bin = zrokBinary() ?: error("missing zrok")
        return ProcessBuilder(listOf(bin.path) + args).redirectErrorStream(true).directory(zrokHome)
            .apply { environment()["HOME"] = zrokHome.path }
    }

    private fun cfBuilder(args: List<String>): ProcessBuilder {
        val official = cfBinary() ?: error("missing cloudflared")
        cfHome.mkdirs()
        CloudflaredDns.writeResolv(cfHome, CloudflaredDns.androidNameservers())
        // Refresh resolv on each start so a Wi-Fi→cellular switch is not stuck on dead STA DNS.
        val bin = CloudflaredDns.prepareExecutable(official, cfHome)
        return ProcessBuilder(listOf(bin.path) + args).redirectErrorStream(true).directory(cfHome)
            .apply { CloudflaredDns.applyEnv(environment(), cfHome) }
    }

    /** A short zrok command; (exit code, output). */
    private fun runZrok(vararg args: String): Pair<Int, String> = try {
        val p = zrokBuilder(*args).start()
        val out = StringBuilder()
        val reader = Thread { p.inputStream.bufferedReader().forEachLine { if (out.length < 16_000) out.appendLine(it) } }.apply { start() }
        if (!p.waitFor(60, TimeUnit.SECONDS)) { p.destroy(); -1 to "timeout" }
        else { reader.join(2000); p.exitValue() to out.toString() }
    } catch (t: Throwable) { -1 to (t.message ?: "error") }

    private fun loop() {
        var pause = 10_000L
        while (running) {
            try {
                val p = props()
                if (!enabled) { url = null; urlNullSince = 0L; state = "כבוי"; Thread.sleep(3_600_000); continue }
                pause = if (RemoteConf.provider(p) == RemoteConf.CLOUDFLARE) cloudflareSession(p, pause) else zrokSession(p, pause)
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                Log.w(TAG, "tunnel: ${RemoteConf.redact(t.message ?: "", props().getProperty("token"), props().getProperty("cf_token"))}")
                state = "שגיאה: ${t.message?.take(40)}"
                sleepBackoff(TunnelBackoff.capWait(60_000, parked(), online()))
            }
        }
    }

    /** @return next backoff pause */
    private fun zrokSession(p: Properties, pauseIn: Long): Long {
        var pause = pauseIn
        if (zrokBinary() == null) { state = "חסר רכיב zrok בגרסה הזאת"; Thread.sleep(3_600_000); return pause }
        val token = p.getProperty("token")
        if (token.isNullOrBlank()) { state = "צריך טוקן של חשבון zrok"; sleepBackoff(5_000); return pause }

        if (p.getProperty("enabled_env") != "true") {
            state = "רושם את הרכב בחשבון zrok…"
            val (rc, out) = runZrok("enable", token, "--headless", "-d", "Shomer car")
            if (rc != 0 && !out.contains("already", true)) {
                Log.w(TAG, "zrok enable failed ($rc): ${RemoteConf.redact(out.take(200), token)}")
                state = "הרישום ל-zrok נכשל: ${out.lines().lastOrNull { it.isNotBlank() }?.take(60) ?: rc}"
                sleepBackoff(TunnelBackoff.capWait(600_000, parked(), online())); return pause
            }
            mutate { it.setProperty("enabled_env", "true") }
        }

        var nm = p.getProperty("name")
        if (nm == null) {
            state = "שומר שם קבוע…"
            val candidate = "shomer" + randomPart()
            val (rc, out) = runZrok("create", "name", "-n", "public", candidate)
            if (rc != 0) {
                Log.w(TAG, "zrok create name failed ($rc): ${out.take(200)}")
                state = "לא הצליח לשמור שם: ${out.lines().lastOrNull { it.isNotBlank() }?.take(60) ?: rc}"
                sleepBackoff(TunnelBackoff.capWait(300_000, parked(), online())); return pause
            }
            nm = candidate
            mutate { it.setProperty("name", nm) }
        }

        state = "מתחבר…"
        val shareName = nm ?: return pause
        val sp = zrokBuilder("share", "public", "http://127.0.0.1:8081", "-n", "public:$shareName", "--headless", "--force-local").start()
        proc = sp
        urlNullSince = System.currentTimeMillis()
        val started = System.currentTimeMillis()
        val tail = ArrayDeque<String>()
        fun publish(u: String) {
            url = u; urlNullSince = 0L; state = "מחובר"; announce(u, zrok = true)
        }
        val watcher = Thread {
            try {
                Thread.sleep(8_000)
                if (sp.isAlive) {
                    val fromShare = synchronized(tail) { tail.joinToString("\n") }
                    publish(url ?: lookupUrl(shareName, fromShare))
                }
            } catch (_: InterruptedException) {}
        }.apply { isDaemon = true; start() }
        sp.inputStream.bufferedReader().forEachLine { line ->
            synchronized(tail) {
                tail.addLast(line); if (tail.size > 20) tail.removeFirst()
            }
            ZrokUrl.parse(line, shareName)?.let { publish(it) }
        }
        val rc = sp.waitFor()
        watcher.interrupt()
        proc = null; url = null
        if (urlNullSince == 0L) urlNullSince = System.currentTimeMillis()
        if (!running || !enabled || provider != RemoteConf.ZROK) return pause
        val dump = RemoteConf.redact(tail.joinToString(" | ").take(400), token)
        val staleId = ZrokStaleShare.idFrom(dump)
        if (staleId != null && staleShare.allow()) {
            Log.w(TAG, "zrok share name busy; releasing stale share $staleId")
            val (delRc, delOut) = runZrok("delete", "share", staleId)
            if (delRc != 0) Log.w(TAG, "zrok delete share failed ($delRc): ${RemoteConf.redact(delOut.take(200), token)}")
            state = "משחרר שם תפוס, מתחבר שוב…"
            return pause
        }
        Log.w(TAG, "zrok share exited ($rc): $dump")
        state = "נותק, מתחבר שוב…"
        pause = TunnelBackoff.next(pause, System.currentTimeMillis() - started, parked(), online())
        sleepBackoff(pause)
        return pause
    }

    private fun cloudflareSession(p: Properties, pauseIn: Long): Long {
        var pause = pauseIn
        if (cfBinary() == null) { state = "חסר רכיב Cloudflare בגרסה הזאת"; Thread.sleep(3_600_000); return pause }
        val mode = RemoteConf.cfMode(p)
        val token = p.getProperty("cf_token")
        if (mode == RemoteConf.NAMED && token.isNullOrBlank()) {
            state = "צריך טוקן של Cloudflare Tunnel"; sleepBackoff(5_000); return pause
        }
        val args = if (mode == RemoteConf.QUICK) CloudflareCmd.quick() else CloudflareCmd.named(token!!)
        state = "מתחבר…"
        val sp = cfBuilder(args).start()
        proc = sp
        urlNullSince = System.currentTimeMillis()
        val started = System.currentTimeMillis()
        val tail = ArrayDeque<String>()
        val namedUrl = CloudflareUrl.normalizeNamed(p.getProperty("cf_url"))
        fun publish(u: String) {
            url = u; urlNullSince = 0L; state = "מחובר"; announce(u, zrok = false)
        }
        val watcher = Thread {
            try {
                Thread.sleep(8_000)
                if (sp.isAlive && mode == RemoteConf.NAMED && namedUrl != null) publish(namedUrl)
                if (sp.isAlive && url == null) state = "מחובר"
            } catch (_: InterruptedException) {}
        }.apply { isDaemon = true; start() }
        sp.inputStream.bufferedReader().forEachLine { line ->
            val safe = RemoteConf.redact(line, token)
            synchronized(tail) {
                tail.addLast(safe); if (tail.size > 20) tail.removeFirst()
            }
            if (mode == RemoteConf.QUICK) CloudflareUrl.parseQuick(line)?.let { publish(it) }
            if (mode == RemoteConf.NAMED && namedUrl != null && CloudflareCmd.registered(line)) publish(namedUrl)
        }
        val rc = sp.waitFor()
        watcher.interrupt()
        proc = null; url = null
        if (urlNullSince == 0L) urlNullSince = System.currentTimeMillis()
        if (!running || !enabled || provider != RemoteConf.CLOUDFLARE) return pause
        Log.w(TAG, "cloudflared exited ($rc): ${tail.joinToString(" | ").take(400)}")
        state = "נותק, מתחבר שוב…"
        pause = TunnelBackoff.next(pause, System.currentTimeMillis() - started, parked(), online())
        sleepBackoff(pause)
        return pause
    }

    /** URL from zrok's tables when share output had none; v2 public namespace if both are silent. */
    private fun lookupUrl(name: String, shareOut: String): String {
        ZrokUrl.parse(shareOut, name)?.let { return it }
        val listed = runZrok("list", "names").second
        ZrokUrl.parse(listed, name)?.let { return it }
        val overview = runZrok("overview").second
        return ZrokUrl.resolve(name, overview)
    }

    /** Tells the owner the address. Re-sends when the URL changes. */
    private fun announce(u: String, zrok: Boolean) {
        val p = props()
        val key = if (zrok) "notified" else "cf_notified"
        val changed = if (zrok) ZrokUrl.shouldNotify(p.getProperty(key), u) else CloudflareUrl.shouldNotify(p.getProperty(key), u)
        if (!changed) return
        mutate { it.setProperty(key, u) }
        Log.i(TAG, "remote address ready")
        core.notifier?.send("🌐 הכתובת לגישה מרחוק ל-Shomer:\n$u\n(כניסה עם הקוד + קוד שיישלח לכאן)")
    }

    private fun parked(): Boolean {
        val p = core.vehicle.value.power
        return p == Power.OFF || p == Power.ACCESSORY
    }

    /** Radios look usable: parked keep-alive counts as "trying to be online". */
    private fun online(): Boolean = parked() || url != null

    private fun sleepBackoff(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    private fun stopProc() {
        val p = proc ?: return
        try { p.destroy() } catch (_: Throwable) {}
        try {
            if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
            p.waitFor(2, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            try { p.destroyForcibly() } catch (_: Throwable) {}
        }
        proc = null
    }

    private fun randomPart(): String {
        val a = "abcdefghijkmnpqrstuvwxyz23456789"; val r = SecureRandom()
        return (1..8).map { a[r.nextInt(a.length)] }.joinToString("")
    }

    companion object { private const val TAG = "Remote" }
}
