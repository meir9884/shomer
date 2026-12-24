package com.shomer.core.cloud

import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.parked.BydWhitelist
import com.shomer.core.security.OwnerFiles
import com.shomer.core.web.WebModule
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Copies Shomer's own log to the owner's private GitHub repository, so a night that went wrong can be read
 * without the car. Off until the owner pastes a token that may write to that repository only.
 *
 * No loop of its own: it sends after a start (that is how the log of a crash gets out), on car on/off, and
 * about once an hour from [com.shomer.core.parked.ParkedModule]'s existing tick. Private details are removed first ([LogText]).
 */
class CloudLogModule : Module {
    override val id = "cloudlog"
    /** The runs after a crash loop are exactly the ones worth reading. */
    override val essential = true

    private lateinit var core: Core
    private val io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "mod-cloudlog").apply { isDaemon = true } }
    private var unobserve: (() -> Unit)? = null
    @Volatile private var lastTry = 0L
    @Volatile private var lastOk = 0L
    @Volatile private var error = ""
    private var wasOn: Boolean? = null

    private val confFile get() = File(core.paths.state, "cloudlog.conf")
    private val sentFile get() = File(core.paths.state, "cloudlog.sent")
    private val log get() = File(core.paths.logs, "core.log")

    override fun start(core: Core) {
        this.core = core
        core.cloudLog = this
        lastOk = sent().second
        later("start", 45)
        later("after-start", 300) // by now the app has handed over what it saw while the core was down
        unobserve = core.vehicle.observe { v ->
            val on = v.power.on
            if (wasOn != null && wasOn != on) later(if (on) "car-on" else "car-off", 60)
            wasOn = on
        }
    }

    override fun stop() {
        unobserve?.invoke(); unobserve = null
        core.cloudLog = null
        io.shutdownNow()
    }

    override fun detail() = when {
        token().isEmpty() -> "לא הוגדר"
        error.isNotEmpty() -> error
        else -> "פועל"
    }

    fun snapshot(): JSONObject = JSONObject().put("hasToken", token().isNotEmpty()).put("repo", REPO)
        .put("lastOk", lastOk).put("error", error)

    fun setToken(raw: String?): Boolean {
        val t = raw?.trim().orEmpty()
        if (t.isNotEmpty() && !Regex("[A-Za-z0-9_]{20,255}").matches(t)) return false
        OwnerFiles.atomicWrite(confFile, "token=$t\n")
        error = ""
        return true
    }

    /** Sends now and waits for the answer, for the dashboard's button. */
    fun sendNow(): JSONObject {
        if (token().isNotEmpty()) try { io.submit { send("manual", force = true) }.get(40, TimeUnit.SECONDS) } catch (_: Exception) { error = "השליחה לא הסתיימה בזמן" }
        return snapshot().put("ok", token().isNotEmpty() && error.isEmpty())
    }

    /** Called from the parked tick; does something at most once an hour. */
    fun hourly() {
        if (System.currentTimeMillis() - lastTry >= HOUR_MS) { lastTry = System.currentTimeMillis(); later("hourly", 0) }
    }

    private fun later(why: String, seconds: Long) {
        try { io.schedule({ send(why) }, seconds, TimeUnit.SECONDS) } catch (_: Exception) {}
    }

    private fun send(why: String, force: Boolean = false) {
        val token = token()
        if (token.isEmpty()) return
        lastTry = System.currentTimeMillis()
        try {
            val part = LogText.since(log, File(log.path + ".1"), sent().first)
            if (part.text.isBlank() && !force) return
            val body = LogText.redact(header(why) + (if (why == "start") system() else "") + "\n== core.log ==\n" + part.text)
            val now = Date()
            val path = SimpleDateFormat("yyyy-MM-dd/HHmmss", Locale.ROOT).format(now) + "-$why.txt"
            put(path, body, token)
            lastOk = now.time
            error = ""
            OwnerFiles.atomicWrite(sentFile, "offset=${part.next}\nat=$lastOk\n")
        } catch (t: Throwable) {
            // The offset did not move, so the next send carries these lines too.
            val next = if (t is Refused) t.message!! else "אין חיבור לענן"
            if (next != error) Log.w(TAG, "send $why: ${t.javaClass.simpleName} ${t.message}")
            error = next
        }
    }

    private fun header(why: String): String {
        val up = android.os.SystemClock.elapsedRealtime() / 60_000
        val v = core.vehicle.value
        return "Shomer ${WebModule.VERSION} · $why · core up ${(System.currentTimeMillis() - core.startedAt) / 60_000} min · " +
            "head unit up $up min · safe=${core.safeMode} · power=${v.power.name} · late=${core.boot.read().lateMin} min\n"
    }

    /** Only after a start: why the head unit restarted and what Android recorded about Shomer. */
    private fun system(): String = buildString {
        fun cmd(title: String, vararg c: String, keep: Regex? = null, lines: Int = 80) {
            val out = BydWhitelist.runCapture(*c, timeoutMs = 10_000).second.lines()
            append("\n== $title ==\n")
            append((if (keep == null) out else out.filter { keep.containsMatchIn(it) }).takeLast(lines).joinToString("\n")).append('\n')
        }
        cmd("boot reason", "getprop", "sys.boot.reason")
        cmd("runs", "cat", core.paths.crashJournal.path)
        cmd("stdout", "tail", "-n", "60", File(core.paths.logs, "stdout.log").path)
        cmd("crash buffer", "logcat", "-d", "-b", "crash", "-t", "150")
        cmd("system about shomer", "logcat", "-d", "-b", "main,system", "-t", "4000", keep = Regex("(?i)shomer|ssc_skip"))
        cmd("dropbox", "dumpsys", "dropbox", keep = Regex("^\\d{4}-\\d\\d-\\d\\d "), lines = 40)
    }

    private class Refused(m: String) : Exception(m)

    private fun put(path: String, text: String, token: String) {
        val c = URL("https://api.github.com/repos/$REPO/contents/$path").openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false // the token goes to GitHub's API only
            c.connectTimeout = 10_000
            c.readTimeout = 20_000
            c.requestMethod = "PUT"
            c.doOutput = true
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "Shomer-Log")
            val body = JSONObject().put("message", path).put("content", Base64.getEncoder().encodeToString(text.toByteArray()))
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            when (val code = c.responseCode) {
                200, 201 -> {}
                401 -> throw Refused("הטוקן לא תקין או פג")
                403, 404 -> throw Refused("לטוקן אין הרשאת כתיבה למאגר היומנים")
                else -> throw Refused("GitHub ענה $code")
            }
        } finally { c.disconnect() }
    }

    private fun props(f: File) = Properties().apply { try { f.inputStream().use { load(it) } } catch (_: Throwable) {} }
    private fun token() = props(confFile).getProperty("token", "").trim()
    private fun sent(): Pair<Long, Long> = props(sentFile).let {
        (it.getProperty("offset")?.toLongOrNull() ?: 0L) to (it.getProperty("at")?.toLongOrNull() ?: 0L)
    }

    companion object {
        private const val TAG = "CloudLog"
        const val REPO = "meir9884/shomer-logs"
        private const val HOUR_MS = 3_600_000L
    }
}
