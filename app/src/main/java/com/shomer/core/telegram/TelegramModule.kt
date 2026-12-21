package com.shomer.core.telegram

import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.Notifier
import com.shomer.core.OutboundNet
import com.shomer.core.vehicle.CarHal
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
 * Telegram: alerts to the owner's phone, Hebrew reply-keyboard buttons, and a few commands.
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
    @Volatile private var commandsFor = ""
    @Volatile var alerts = AlertPrefs()
        private set

    private val sink = object : TelegramSink {
        override fun sendText(chatId: Long, text: String, inline: JSONObject?) {
            enqueue {
                val p = mutableMapOf("chat_id" to chatId.toString(), "text" to text)
                p["reply_markup"] = (inline ?: TelegramUi.replyKeyboard()).toString()
                call(token, "sendMessage", p, 15_000)
            }
        }
        override fun sendPhoto(chatId: Long, caption: String, jpeg: ByteArray) {
            enqueue { sendPhotoNow(chatId, caption, jpeg) }
        }
        override fun sendLocation(chatId: Long, lat: Double, lon: Double) {
            enqueue {
                call(token, "sendLocation", mapOf(
                    "chat_id" to chatId.toString(),
                    "latitude" to lat.toString(),
                    "longitude" to lon.toString(),
                    "reply_markup" to TelegramUi.replyKeyboard().toString(),
                ), 15_000)
            }
        }
        override fun answerCallback(queryId: String, text: String?) {
            enqueue {
                val p = mutableMapOf("callback_query_id" to queryId)
                if (!text.isNullOrEmpty()) p["text"] = text
                call(token, "answerCallbackQuery", p, 10_000)
            }
        }
        override fun editText(chatId: Long, messageId: Int, text: String) {
            enqueue {
                call(token, "editMessageText", mapOf(
                    "chat_id" to chatId.toString(),
                    "message_id" to messageId.toString(),
                    "text" to text,
                ), 15_000)
            }
        }
    }

    private val car = object : TelegramCar {
        override fun statusText() = buildStatus()
        override fun snapshot(done: (ByteArray?) -> Unit) {
            val rec = core.recorder
            if (rec == null) done(null) else rec.snapshot(done)
        }
        override fun location(): Triple<Double, Double, Long>? {
            val f = core.location.value ?: return null
            return Triple(f.lat, f.lon, f.at)
        }
        override fun lock() = tgControl("lock")
        override fun unlock() = tgControl("unlock")
        override fun openTrunk() = tgControl("tailgate_open")
        override fun climateText(): String {
            val c = try { core.controls.climate() } catch (_: Throwable) { JSONObject() }
            val on = when {
                !c.has("acOn") -> "לא ידוע"
                c.optBoolean("acOn") -> "דולק"
                else -> "כבוי"
            }
            val t = if (c.has("setpoint")) " · ${c.optInt("setpoint")}°" else ""
            val fan = if (c.has("fan")) " · מאוורר ${c.optInt("fan")}" else ""
            return "מזגן: $on$t$fan"
        }
        override fun acOn() = tgControl("ac_on")
        override fun acOff() = tgControl("ac_off")
        override fun acTemp(c: Int): String {
            val res = core.controls.run("ac_temp", c)
            try { core.activity.append("control", "telegram", detail = res.message, ok = res.ok) } catch (_: Throwable) {}
            return res.message
        }
        override fun powerOn() = tgControl("power_on")
        override fun powerOff() = tgControl("power_off")
        override fun sentryText(): String {
            val rec = core.recorder ?: return "מצב שמירה: ההקלטה לא פעילה"
            return "מצב שמירה: ${rec.sentryState}"
        }
        override fun setSentry(on: Boolean): String {
            val rec = core.recorder ?: return "ההקלטה לא פעילה"
            rec.setSentry(on)
            return if (on) "Sentry הופעל" else "Sentry כובה"
        }
        override fun remoteUrl() = core.remote?.url
        override fun remoteState() = core.remote?.state ?: "לא פעילה"
        override fun find() = tgControl("find")
        override fun saveClip() = core.recorder?.saveClip() ?: "ההקלטה לא פעילה"
        override fun remoteOff(): String {
            core.remote?.set(false, null)
            return "הגישה מרחוק כובתה. אפשר להדליק שוב מהדשבורד אחרי כניסה."
        }
        override fun stop() {
            core.paths.stopFlag.writeText(System.currentTimeMillis().toString())
            Thread({ Thread.sleep(2000); core.shutdown("stopped from Telegram") }, "tg-stop").start()
        }
        override fun otaCheck(): String {
            val ota = core.ota ?: return "עדכון מרחוק לא פעיל"
            ota.check("telegram")
            return "בודק אם יש גרסה חדשה…"
        }
        override fun otaInstall(): String {
            val ota = core.ota ?: return "עדכון מרחוק לא פעיל"
            ota.install("telegram")
            return "מוריד ומתקין עכשיו."
        }
        override fun otaNeedsConfirm(): Boolean = false
        override fun vr(text: String) = com.shomer.core.vehicle.BydVoiceAssistant.applyCommand(text)
        override fun alerts(text: String): String {
            val (next, reply) = AlertPrefs.applyCommand(alerts, text)
            if (next != alerts) setAlerts(next)
            return reply
        }
    }

    private lateinit var bot: TelegramBot

    override val ready get() = token.isNotEmpty() && chat != 0L

    override fun start(core: Core) {
        this.core = core
        file = File(core.paths.state, "telegram.conf")
        load()
        bot = TelegramBot(sink, car, { chat }, { linkCode }) { id ->
            chat = id; linkCode = ""; save()
            Log.i(TAG, "linked to the owner's chat")
            registerCommands()
        }
        running = true
        poller = Thread({ pollLoop() }, "mod-telegram").apply { isDaemon = true; start() }
        core.notifier = this
        core.telegram = this
        if (token.isNotEmpty()) sender.execute { registerCommands() }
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
        commandsFor = ""
        save()
        poller?.interrupt() // restart the long poll with the new token
        sender.execute { registerCommands() }
        return linkCode
    }

    fun unlink() { token = ""; chat = 0L; linkCode = ""; commandsFor = ""; save() }

    fun setAlerts(next: AlertPrefs) {
        alerts = next
        save()
    }

    fun setAlerts(body: JSONObject) = setAlerts(AlertPrefs.applyJson(alerts, body))

    /** ACC-OFF radio restore: drop the 60 s "no network" wait and retry now. */
    fun onNetworkChanged() {
        poller?.interrupt()
    }

    fun offerUpdate(text: String) {
        if (!ready) return
        sink.sendText(chat, text, TelegramUi.updateConfirmKeyboard())
    }

    val state get() = JSONObject().put("configured", token.isNotEmpty()).put("linked", chat != 0L)
        .put("code", if (token.isNotEmpty() && chat == 0L) linkCode else "")
        .put("notifyNotice", alerts.notifyNotice)
        .put("notifyAlert", alerts.notifyAlert)
        .put("notifyCritical", alerts.notifyCritical)
        .put("criticalDwellMs", alerts.criticalDwellMs)
        .put("alertPreset", alerts.preset())

    // ---------- sending ----------

    override fun send(text: String, jpeg: ByteArray?) = send(text, jpeg, null)

    override fun send(text: String, jpeg: ByteArray?, severity: Severity?) {
        if (!ready) return
        if (!NotificationGate.shouldTelegram(severity, alerts)) {
            Log.i(TAG, "telegram: held back ${severity ?: "unclassified"} alert")
            return
        }
        sender.execute {
            try {
                if (jpeg != null) sendPhotoNow(chat, text, jpeg)
                else call(token, "sendMessage", mapOf(
                    "chat_id" to chat.toString(),
                    "text" to text,
                    "reply_markup" to TelegramUi.replyKeyboard().toString(),
                ), 15_000)
                sent++; lastError = ""
            } catch (t: Throwable) {
                lastError = t.message?.take(60) ?: "שגיאה"
                Log.w(TAG, "send failed: ${t.message}")
            }
        }
    }

    private fun sendPhotoNow(chatId: Long, caption: String, jpeg: ByteArray) {
        val boundary = "shomer" + System.nanoTime()
        val c = OutboundNet.open(URL("https://api.telegram.org/bot$token/sendPhoto"))
        c.connectTimeout = 10_000; c.readTimeout = 30_000; c.doOutput = true
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        c.outputStream.use { o ->
            fun field(name: String, value: String) {
                o.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
            }
            field("chat_id", chatId.toString())
            field("caption", caption)
            field("reply_markup", TelegramUi.replyKeyboard().toString())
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
                val r = call(tok, "getUpdates", mapOf(
                    "timeout" to "50",
                    "offset" to offset.toString(),
                    "allowed_updates" to TelegramUi.ALLOWED_UPDATES,
                ), 60_000)
                val list = r.optJSONArray("result") ?: continue
                for (i in 0 until list.length()) {
                    val u = list.getJSONObject(i)
                    offset = u.optLong("update_id") + 1
                    val q = u.optJSONObject("callback_query")
                    if (q != null) {
                        val from = q.optJSONObject("message")?.optJSONObject("chat")?.optLong("id")
                            ?: q.optJSONObject("from")?.optLong("id") ?: 0L
                        bot.onCallback(
                            from,
                            q.optString("id"),
                            q.optString("data"),
                            q.optJSONObject("message")?.optInt("message_id") ?: 0,
                        )
                        continue
                    }
                    val m = u.optJSONObject("message") ?: continue
                    bot.onMessage(m.optJSONObject("chat")?.optLong("id") ?: 0L, m.optString("text").trim())
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                lastError = t.message?.take(60) ?: "שגיאה"
                val dns = t.message.orEmpty().contains("Unable to resolve host", ignoreCase = true) ||
                    t.message.orEmpty().contains("UnknownHost", ignoreCase = true)
                sleep(if (dns) 2_000 else 15_000)
            }
        }
    }

    private fun tgControl(action: String): String {
        val res = core.controls.run(action)
        val ev = when (action) { "lock" -> "manual_lock"; "unlock" -> "manual_unlock"; else -> "control" }
        try { core.activity.append(ev, "telegram", detail = res.message, ok = res.ok) } catch (_: Throwable) {}
        return res.message
    }

    private fun buildStatus(): String {
        val v = core.vehicle.value
        val h = core.health.value
        val st = core.stats.value
        val rec = core.recorder
        val sb = StringBuilder()
        sb.append("רכב: ${v.power.name} · ${v.gear.label} · ${v.speedKmh} קמ״ש\n")
        if (!st.socPct.isNaN()) sb.append("סוללה: ${st.socPct.toInt()}%")
        if (st.evRangeKm >= 0) sb.append(if (!st.socPct.isNaN()) " · " else "").append("טווח: ${st.evRangeKm} ק״מ")
        if (!st.socPct.isNaN() || st.evRangeKm >= 0) sb.append('\n')
        if (st.fuelPct >= 0) sb.append("דלק: ${st.fuelPct}%\n")
        sb.append("דלתות: ${openLabel(CarHal.anyDoorOpen())} · תא מטען: ${openLabel(CarHal.trunkOpen())}")
        CarHal.driverDoor()?.let { sb.append(if (it == 2) " · נעול" else " · פתוח לנעילה") }
        sb.append('\n')
        if (h.maxTempC >= 0) sb.append("חום היחידה: ${h.maxTempC}°C\n")
        sb.append("הקלטה: ${if (rec != null) "פעילה" else "כבויה"}\n")
        sb.append("Sentry: ${rec?.sentryState ?: "כבוי"}\n")
        val url = core.remote?.url
        sb.append(if (url != null) "אתר: $url" else "אתר: ${core.remote?.state ?: "לא פעיל"}")
        return sb.toString()
    }

    private fun openLabel(v: Boolean?) = when (v) {
        true -> "פתוח"
        false -> "סגור"
        null -> "לא ידוע"
    }

    private fun registerCommands() {
        val tok = token
        if (tok.isEmpty() || commandsFor == tok) return
        try {
            call(tok, "setMyCommands", mapOf("commands" to TelegramUi.myCommandsPayload()), 15_000)
            commandsFor = tok
        } catch (t: Throwable) {
            Log.w(TAG, "setMyCommands failed: ${t.message}")
        }
    }

    private fun enqueue(block: () -> Unit) {
        if (token.isEmpty()) return
        sender.execute {
            try {
                block(); sent++; lastError = ""
            } catch (t: Throwable) {
                lastError = t.message?.take(60) ?: "שגיאה"
                Log.w(TAG, "send failed: ${t.message}")
            }
        }
    }

    // ---------- plumbing ----------

    private fun call(tok: String, method: String, params: Map<String, String>, timeoutMs: Int): JSONObject {
        val body = params.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val c = OutboundNet.open(URL("https://api.telegram.org/bot$tok/$method"))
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
        alerts = AlertPrefs.from(p)
    }

    private fun save() {
        file.parentFile?.mkdirs()
        file.writeText(buildString {
            append("token=$token\nchat=$chat\ncode=$linkCode\n")
            append("notify_notice=${alerts.notifyNotice}\n")
            append("notify_alert=${alerts.notifyAlert}\n")
            append("notify_critical=${alerts.notifyCritical}\n")
            append("critical_dwell_ms=${alerts.criticalDwellMs}\n")
        })
        file.setReadable(false, false); file.setReadable(true, true)
    }

    private fun newCode() = (100000 + SecureRandom().nextInt(900000)).toString()

    private fun sleep(ms: Long) = try { Thread.sleep(ms) } catch (_: InterruptedException) {}

    companion object { private const val TAG = "Telegram" }
}
