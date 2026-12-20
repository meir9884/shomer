package com.shomer.core.remote

import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.vehicle.CarContext
import java.io.File
import java.security.SecureRandom
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * Remote access from anywhere over the car's own internet, with zrok (as OverDrive does).
 *
 * zrok v2 (official build, inside the APK as libzrok.so, checksum-pinned in CI) opens an outgoing encrypted
 * connection; no port is opened on the car. The address is fixed: https://<name>.shares.zrok.io, where <name>
 * is a random "shomer…" name reserved once in the owner's free zrok account.
 * Steps, each done once and remembered: `enable <account token>` (zrok counts devices, so never repeated),
 * `create name -n public <name>`, then `share public http://127.0.0.1:8081 -n public:<name> --headless`.
 * The live URL is taken from zrok's own output (`share` / `list names` / `overview`); the fallback is the
 * v2 public namespace. Security lives in the web server: over the tunnel a login needs the PIN *and* a
 * one-time Telegram code.
 */
class TunnelModule : Module {
    override val id = "remote"

    private lateinit var core: Core
    private lateinit var conf: File
    private lateinit var home: File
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
        home = File(core.paths.state, "zrok").apply { mkdirs() }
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
    private fun save(p: Properties) {
        conf.outputStream().use { p.store(it, null) }
        conf.setReadable(false, false); conf.setReadable(true, true)
    }
    val enabled get() = props().getProperty("enabled") == "true"
    val hasToken get() = !props().getProperty("token").isNullOrBlank()
    val name: String? get() = props().getProperty("name")

    fun set(enabled: Boolean?, token: String?, clearToken: Boolean = false) {
        val p = props()
        enabled?.let { p.setProperty("enabled", it.toString()) }
        val newToken = token?.trim()?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{8,128}")) }
        if (clearToken || (newToken != null && newToken != p.getProperty("token"))) {
            // Another account: forget this device's registration and name.
            proc?.destroy()
            if (p.getProperty("enabled_env") == "true") run("disable")
            home.deleteRecursively(); home.mkdirs()
            p.remove("token"); p.remove("enabled_env"); p.remove("name"); p.remove("notified")
        }
        newToken?.let { p.setProperty("token", it) }
        save(p)
        proc?.destroy()
        thread?.interrupt()
    }

    /** Health probe asked for a clean restart after consecutive public-endpoint failures. */
    fun restartShare() {
        proc?.destroy()
        thread?.interrupt()
    }

    private fun binary(): File? = try {
        val dir = CarContext.get()?.packageManager?.getApplicationInfo("com.shomer.app", 0)?.nativeLibraryDir
        dir?.let { File(it, "libzrok.so") }?.takeIf { it.exists() }
    } catch (_: Throwable) { null }

    private fun builder(vararg args: String): ProcessBuilder {
        val bin = binary() ?: error("missing zrok")
        return ProcessBuilder(listOf(bin.path) + args).redirectErrorStream(true).directory(home)
            .apply { environment()["HOME"] = home.path }
    }

    /** A short zrok command; (exit code, output). */
    private fun run(vararg args: String): Pair<Int, String> = try {
        val p = builder(*args).start()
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
                if (!enabled) { url = null; state = "כבוי"; Thread.sleep(3_600_000); continue }
                if (binary() == null) { state = "חסר רכיב zrok בגרסה הזאת"; Thread.sleep(3_600_000); continue }
                val token = p.getProperty("token")
                if (token.isNullOrBlank()) { state = "צריך טוקן של חשבון zrok"; Thread.sleep(3_600_000); continue }

                if (p.getProperty("enabled_env") != "true") {
                    state = "רושם את הרכב בחשבון zrok…"
                    val (rc, out) = run("enable", token, "--headless", "-d", "Shomer car")
                    if (rc != 0 && !out.contains("already", true)) {
                        Log.w(TAG, "zrok enable failed ($rc): ${out.take(200)}")
                        state = "הרישום ל-zrok נכשל: ${out.lines().lastOrNull { it.isNotBlank() }?.take(60) ?: rc}"
                        Thread.sleep(600_000); continue
                    }
                    p.setProperty("enabled_env", "true"); save(p)
                }

                var nm = p.getProperty("name")
                if (nm == null) {
                    state = "שומר שם קבוע…"
                    val candidate = "shomer" + randomPart()
                    val (rc, out) = run("create", "name", "-n", "public", candidate)
                    if (rc != 0) {
                        Log.w(TAG, "zrok create name failed ($rc): ${out.take(200)}")
                        state = "לא הצליח לשמור שם: ${out.lines().lastOrNull { it.isNotBlank() }?.take(60) ?: rc}"
                        Thread.sleep(300_000); continue
                    }
                    nm = candidate
                    p.setProperty("name", nm); save(p)
                }

                state = "מתחבר…"
                val shareName = nm ?: continue
                val sp = builder("share", "public", "http://127.0.0.1:8081", "-n", "public:$shareName", "--headless", "--force-local").start()
                proc = sp
                val started = System.currentTimeMillis()
                val tail = ArrayDeque<String>()
                fun publish(u: String) {
                    url = u; state = "מחובר"; announce(u)
                }
                // The share is up once it has run a few seconds without exiting. Prefer the URL
                // zrok itself printed; otherwise ask list names / overview, then the v2 fallback.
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
                if (!running || !enabled) continue
                // Keep share names and IDs from CLI diagnostics out of exported logs.
                val retryStatus = ZrokUrl.retryStatus(tail)
                Log.w(TAG, "zrok share exited ($rc): $retryStatus")
                state = retryStatus
                pause = if (System.currentTimeMillis() - started > 600_000) 10_000 else (pause * 2).coerceAtMost(600_000)
                Thread.sleep(pause)
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                Log.w(TAG, "tunnel: ${t.message}"); state = "שגיאה: ${t.message?.take(40)}"
                try { Thread.sleep(60_000) } catch (_: InterruptedException) {}
            }
        }
    }

    /** URL from zrok's tables when share output had none; v2 public namespace if both are silent. */
    private fun lookupUrl(name: String, shareOut: String): String {
        ZrokUrl.parse(shareOut, name)?.let { return it }
        val listed = run("list", "names").second
        ZrokUrl.parse(listed, name)?.let { return it }
        val overview = run("overview").second
        return ZrokUrl.resolve(name, overview)
    }

    /** Tells the owner the address. Re-sends when the URL changes (e.g. the old .share.zrok.io host). */
    private fun announce(u: String) {
        val p = props()
        if (!ZrokUrl.shouldNotify(p.getProperty("notified"), u)) return
        p.setProperty("notified", u); save(p)
        Log.i(TAG, "remote address ready")
        core.notifier?.send("🌐 הכתובת הקבועה לגישה מרחוק ל-Shomer:\n$u\n(כניסה עם הקוד + קוד שיישלח לכאן)")
    }

    private fun randomPart(): String {
        val a = "abcdefghijkmnpqrstuvwxyz23456789"; val r = SecureRandom()
        return (1..8).map { a[r.nextInt(a.length)] }.joinToString("")
    }

    companion object { private const val TAG = "Remote" }
}
