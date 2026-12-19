package com.shomer.core.telegram

import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.Notifier
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Properties
import java.util.concurrent.Executors

/**
 * Telegram: alerts to the owner's phone, and a few commands back (status, picture, Sentry on/off, stop).
 *
 * Setup, from the dashboard: the owner makes a bot with @BotFather and pastes its token; Shomer shows a
 * 6-digit code, and the owner sends "/start <code>" to the bot. Only that chat is linked; everything
 * from any other chat is ignored. state/telegram.conf keeps token and chat (readable by the shell user only).
 *
 * Network use: one long-poll request at a time (50 s), so idle costs next to nothing. Nothing runs
 * until a token is set. Sending happens on its own thread and never blocks the caller.
 */
class TelegramModule : Module, Notifier {
    override val id = "telegram"

    private lateinit var core: Core
    private lateinit var file: File
    @Volatile private var token = ""
    @Volatile private var chat = 0L
    @Volatile private var linkCode = ""
    @Volatile private var running = false
    @Volatile private var lastError = ""
    private var poller: Thread? = null
    private val sender = Executors.newSingleThreadExecutor { r -> Thread(r, "mod-telegram-send").apply { isDaemon = true } }
    private var offset = 0L
    @Volatile private var sent = 0

    override val ready get() = token.isNotEmpty() && chat != 0L

    override fun start(core: Core) {
        this.core = core
        file = File(core.paths.state, "telegram.conf")
        load()
        running = true
        poller = Thread({ pollLoop() }, "mod-telegram").apply { isDaemon = true; start() }
        core.notifier = this
        core.telegram = this
    }

    override fun stop() {
        running = false
        core.notifier = null
        core.telegram = null
        poller?.interrupt()
        poller = null
    }

    override fun detail(): String = when {
        token.isEmpty() -> "לא הוגדר"
        chat == 0L -> "ממתין לקישור (קוד $linkCode)"
        lastError.isNotEmpty() -> "מקושר · שגיאה אחרונה: $lastError"
        else -> "מקושר · נשלחו $sent"
    }

    // ---------- setup (from the dashboard) ----------

    /** Sets a new bot token; returns the code to send as "/start <code>", or null if the token is wrong. */
    fun setToken(t: String): String? {
        val tok = t.trim()
        if (!tok.matches(Regex("\\d{5,12}:[A-Za-z0-9_-]{30,50}"))) return null
        val me = try { call(tok, "getMe", emptyMap(), 10_000) } catch (_: Throwable) { null }
        if (me?.optBoolean("ok") != true) return null
        token = tok; chat = 0L; offset = 0
        linkCode = newCode()
        save()
        poller?.interrupt() // restart the long poll with the new token
        return linkCode
    }

    fun unlink() { token = ""; chat = 0L; linkCode = ""; save() }

    val state get() = JSONObject().put("configured", token.isNotEmpty()).put("linked", chat != 0L)
        .put("code", if (token.isNotEmpty() && chat == 0L) linkCode else "")

    // ---------- sending ----------

    override fun send(text: String, jpeg: ByteArray?) {
        if (!ready) return
        sender.execute {
            try {
                if (jpeg != null) sendPhoto(text, jpeg)
                else call(token, "sendMessage", mapOf("chat_id" to chat.toString(), "text" to text), 15_000)
                sent++; lastError = ""
            } catch (t: Throwable) {
                lastError = t.message?.take(60) ?: "שגיאה"
                Log.w(TAG, "send failed: ${t.message}")
            }
        }
    }

    private fun sendPhoto(caption: String, jpeg: ByteArray) {
        val boundary = "shomer" + System.nanoTime()
        val c = URL("https://api.telegram.org/bot$token/sendPhoto").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 30_000; c.doOutput = true
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        c.outputStream.use { o ->
            fun field(name: String, value: String) {
                o.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
            }
            field("chat_id", chat.toString())
            field("caption", caption)
            o.write("--$boundary\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"shomer.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray())
            o.write(jpeg)
            o.write("\r\n--$boundary--\r\n".toByteArray())
        }
        val code = c.responseCode
        c.disconnect()
        if (code != 200) throw IllegalStateException("HTTP $code")
    }

    // ---------- commands ----------

    private fun pollLoop() {
        while (running) {
            val tok = token
            if (tok.isEmpty()) { sleep(30_000); continue }
            try {
                val r = call(tok, "getUpdates", mapOf("timeout" to "50", "offset" to offset.toString(),
                    "allowed_updates" to "[\"message\"]"), 60_000)
                val list = r.optJSONArray("result") ?: continue
                for (i in 0 until list.length()) {
                    val u = list.getJSONObject(i)
                    offset = u.optLong("update_id") + 1
                    val m = u.optJSONObject("message") ?: continue
                    handle(m.optJSONObject("chat")?.optLong("id") ?: 0L, m.optString("text").trim())
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                lastError = t.message?.take(60) ?: "שגיאה"
                sleep(60_000) // no network (car parked underground…): try again in a minute
            }
        }
    }

    private fun handle(from: Long, text: String) {
        if (chat == 0L) {
            if (linkCode.isNotEmpty() && text == "/start $linkCode") {
                chat = from; linkCode = ""; save()
                reply("מחובר ✅ מעכשיו Shomer ישלח לכאן התראות.\nפקודות: /status /snap /lock /unlock /find /sentry_on /sentry_off /ac_on /ac_off /save /stop")
                Log.i(TAG, "linked to the owner's chat")
            }
            return
        }
        if (from != chat) return
        val rec = core.recorder
        when (text.substringBefore('@')) {
            "/status" -> {
                val v = core.vehicle.value; val h = core.health.value
                reply("רכב: ${v.power.name} · ${v.gear.label} · ${v.speedKmh} קמ״ש\n" +
                    "Sentry: ${if (rec?.sentryOn == true) "פעיל" else "כבוי"}\n" +
                    "עומס: ${h.systemCpu}% · ${h.maxTempC}°C\n" +
                    core.host.snapshot().joinToString("\n") { "• ${it.first}: ${it.third}" })
            }
            "/snap" -> if (rec == null) reply("המצלמות לא פעילות עכשיו")
                else rec.snapshot { jpg -> if (jpg != null) send("תמונה עכשיו", jpg) else reply("לא הצלחתי לצלם") }
            "/sentry_on" -> { rec?.setSentry(true); reply("Sentry הופעל") }
            "/sentry_off" -> { rec?.setSentry(false); reply("Sentry כובה") }
            "/remote_off" -> { core.remote?.set(false, null); reply("הגישה מרחוק כובתה. אפשר להדליק שוב רק מהבית או מהרכב.") }
            "/remote" -> reply(core.remote?.url?.let { "הכתובת: $it" } ?: "גישה מרחוק: ${core.remote?.state ?: "לא פעילה"}")
            "/lock" -> reply(tgControl("lock"))
            "/unlock" -> reply(tgControl("unlock"))
            "/find" -> reply(tgControl("find"))
            "/ac_on" -> reply(tgControl("ac_on"))
            "/ac_off" -> reply(tgControl("ac_off"))
            "/save" -> reply(rec?.saveClip() ?: "ההקלטה לא פעילה")
            "/stop" -> {
                reply("עוצר את Shomer. הפעלה חוזרת רק מהמסך ברכב.")
                core.paths.stopFlag.writeText(System.currentTimeMillis().toString())
                Thread({ Thread.sleep(2000); core.shutdown("stopped from Telegram") }, "tg-stop").start()
            }
            else -> reply("פקודות: /status /snap /lock /unlock /find /sentry_on /sentry_off /ac_on /ac_off /save /stop")
        }
    }

    private fun tgControl(action: String): String {
        val res = core.controls.run(action)
        val ev = when (action) { "lock" -> "manual_lock"; "unlock" -> "manual_unlock"; else -> "control" }
        try { core.activity.append(ev, "telegram", detail = res.message, ok = res.ok) } catch (_: Throwable) {}
        return res.message
    }

    private fun reply(t: String) = send(t, null)

    // ---------- plumbing ----------

    private fun call(tok: String, method: String, params: Map<String, String>, timeoutMs: Int): JSONObject {
        val body = params.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val c = URL("https://api.telegram.org/bot$tok/$method").openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = timeoutMs; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { it.write(body.toByteArray()) }
        val stream = if (c.responseCode in 200..299) c.inputStream else c.errorStream
        val out = ByteArrayOutputStream()
        stream?.use { it.copyTo(out) }
        c.disconnect()
        return JSONObject(out.toString("UTF-8").ifEmpty { "{}" })
    }

    private fun load() {
        if (!file.exists()) return
        val p = Properties().apply { try { file.inputStream().use { load(it) } } catch (_: Throwable) {} }
        token = p.getProperty("token", "")
        chat = p.getProperty("chat", "0").toLongOrNull() ?: 0L
        if (token.isNotEmpty() && chat == 0L) linkCode = p.getProperty("code", "").ifEmpty { newCode() }
    }

    private fun save() {
        file.parentFile?.mkdirs()
        file.writeText("token=$token\nchat=$chat\ncode=$linkCode\n")
        file.setReadable(false, false); file.setReadable(true, true)
    }

    private fun newCode() = (100000 + SecureRandom().nextInt(900000)).toString()

    private fun sleep(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}

    companion object { private const val TAG = "Telegram" }
}
