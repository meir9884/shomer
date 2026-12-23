package com.shomer.app

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.NetworkInterface
import java.util.concurrent.Executors

/**
 * Maintenance screen, opened from the dashboard (settings → system) or when the core is down: is Shomer running, what it sees, how loaded the head unit is,
 * and the two buttons that matter (start, stop now). It refreshes only while visible.
 */
class SystemActivity : Activity() {
    private lateinit var control: CoreControl
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var visible = false
    private var busy = false

    private lateinit var banner: TextView
    private lateinit var car: TextView
    private lateinit var health: TextView
    private lateinit var modules: TextView
    private lateinit var hint: TextView
    private lateinit var mic: Switch
    private lateinit var sentry: Switch
    private lateinit var sentryState: TextView
    private lateinit var vrAssistant: Switch
    private lateinit var vrState: TextView
    private lateinit var viewRows: LinearLayout
    private lateinit var otaNow: TextView
    private lateinit var otaLatest: TextView
    private lateinit var otaStatus: TextView
    private lateinit var otaProgress: android.widget.ProgressBar
    private lateinit var otaAction: Button
    private lateinit var otaBanner: android.view.View
    private lateinit var otaBannerText: TextView
    private lateinit var cardCore: TextView
    private lateinit var cardRec: TextView
    private lateinit var cardPark: TextView
    private lateinit var cardLink: TextView
    private lateinit var cardBatt: TextView
    /** Current camera-view settings: key → selected value ("on"/"off", "side"/"rear"/"off"). */
    private val viewValues = mutableMapOf("reverse" to "on", "guides" to "on", "signal" to "side", "sensors" to "on")
    private val viewSwitches = mutableMapOf<String, Switch>()
    private val viewButtons = mutableMapOf<String, List<Pair<String, TextView>>>()
    /** True while the screen is being filled from the car's state, so switches do not send it back. */
    private var painting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        control = CoreControl(applicationContext)
        RecoverReceiver.schedule(applicationContext)
        banner = findViewById(R.id.banner)
        car = findViewById(R.id.car)
        health = findViewById(R.id.health)
        modules = findViewById(R.id.modules)
        hint = findViewById(R.id.hint)

        findViewById<Button>(R.id.start).setOnClickListener { act(R.string.st_starting) { startCore() } }
        findViewById<Button>(R.id.stop).setOnClickListener { act(R.string.st_stopping) { control.stop() } }
        findViewById<Button>(R.id.pin).setOnClickListener { askPin() }
        findViewById<Button>(R.id.dashboard).setOnClickListener { finish() }
        for ((id, action) in listOf(R.id.qLock to "lock", R.id.qUnlock to "unlock", R.id.qAcOn to "ac_on", R.id.qAcOff to "ac_off"))
            findViewById<Button>(id).setOnClickListener { carAction(it, action) }
        val update = LocalUpdate(this, control)
        findViewById<Button>(R.id.checkUpdate).setOnClickListener { update.check(it) }
        otaNow = findViewById(R.id.otaNow)
        otaLatest = findViewById(R.id.otaLatest)
        otaStatus = findViewById(R.id.otaStatus)
        otaProgress = findViewById(R.id.otaProgress)
        otaAction = findViewById(R.id.otaAction)
        otaAction.setOnClickListener { tapOta() }
        otaBanner = findViewById(R.id.otaBanner)
        otaBannerText = findViewById(R.id.otaBannerText)
        findViewById<Button>(R.id.otaBannerGo).setOnClickListener { tapOta() }
        cardCore = findViewById(R.id.cardCore)
        cardRec = findViewById(R.id.cardRec)
        cardPark = findViewById(R.id.cardPark)
        cardLink = findViewById(R.id.cardLink)
        cardBatt = findViewById(R.id.cardBatt)
        findViewById<Button>(R.id.otaToken).setOnClickListener { askOtaToken() }
        mic = findViewById(R.id.mic)
        sentry = findViewById(R.id.sentry)
        sentryState = findViewById(R.id.sentryState)
        vrAssistant = findViewById(R.id.vrAssistant)
        vrState = findViewById(R.id.vrState)
        viewRows = findViewById(R.id.views)
        addViewRow("reverse", R.string.v_reverse, listOf("on" to R.string.o_on, "off" to R.string.o_off))
        addViewRow("guides", R.string.v_guides, listOf("on" to R.string.o_on, "off" to R.string.o_off))
        addViewRow("signal", R.string.v_signal, listOf("side" to R.string.o_side, "rear" to R.string.o_rear, "off" to R.string.o_off))
        addViewRow("sensors", R.string.v_sensors, listOf("on" to R.string.o_on, "off" to R.string.o_off))
        findViewById<Button>(R.id.save).setOnClickListener {
            io.execute {
                val r = control.call("/api/recorder/save", JSONObject())
                main.post { toast(r?.optString("message")?.takeIf { it.isNotEmpty() } ?: r?.optString("error") ?: getString(R.string.pin_failed)) }
            }
        }
        mic.setOnCheckedChangeListener { _, on ->
            if (!painting) io.execute { control.call("/api/recorder/audio", JSONObject().put("on", on)); main.post { refresh() } }
        }

        sentry.setOnCheckedChangeListener { _, on ->
            if (!painting) io.execute { control.call("/api/sentry", JSONObject().put("on", on)); main.post { refresh() } }
        }
        vrAssistant.setOnCheckedChangeListener { _, on ->
            if (painting) return@setOnCheckedChangeListener
            vrAssistant.isEnabled = false
            vrState.text = if (on) "מדליק…" else "מכבה…"
            io.execute {
                val r = control.call("/api/system/vr-assistant", JSONObject().put("enabled", on), timeoutMs = 25_000)
                main.post {
                    vrAssistant.isEnabled = true
                    if (r == null) {
                        painting = true
                        vrAssistant.isChecked = !on
                        painting = false
                        toast("אין חיבור לליבה")
                    } else if (r.optBoolean("ok")) {
                        paintVr(r)
                    } else {
                        painting = true
                        vrAssistant.isChecked = r.optBoolean("enabled", !on)
                        painting = false
                        toast(r.optString("error").ifEmpty { "השינוי לא אומת" })
                    }
                    refresh()
                }
            }
        }

        localIp()?.let { hint.text = getString(R.string.dashboard_hint, it) }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        refresh()
    }

    override fun onPause() {
        super.onPause()
        visible = false
        main.removeCallbacksAndMessages(null)
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdownNow()
    }

    /** The last start failure stays on screen until the next attempt, so it is never missed. */
    @Volatile private var lastError: String? = null

    private fun startCore() {
        lastError = null
        val r = control.start(userAsked = true)
        if (r.startsWith("adb")) lastError = getString(R.string.start_failed, r.removePrefix("adb: "))
        else if (r == "starting") lastError = getString(R.string.start_slow)
    }

    /** A car command from the main screen. On its own thread: a wake-up for climate can take ~20 s. */
    private fun carAction(button: android.view.View, action: String) {
        button.isEnabled = false
        Thread {
            val r = control.call("/api/control", JSONObject().put("action", action), timeoutMs = 40_000)
            main.post {
                button.isEnabled = true
                if (visible) toast(r?.optString("message")?.takeIf { it.isNotEmpty() }
                    ?: r?.optString("error")?.takeIf { it.isNotEmpty() } ?: "Shomer לא עונה כרגע")
            }
        }.start()
    }

    private fun act(label: Int, work: () -> Unit) {
        if (busy) return
        busy = true
        banner.setText(label)
        io.execute {
            try { work() } finally {
                main.post { busy = false; refresh() }
            }
        }
    }

    private fun refresh() {
        if (!visible) return
        io.execute {
            if (control.isRunning() && control.needsToken()) control.refreshToken()
            val s = control.call("/api/status")
            main.post {
                if (!busy) render(s)
                if (visible) main.postDelayed({ refresh() }, 2000)
            }
        }
    }

    private fun render(s: JSONObject?) {
        if (s == null || s.optInt("_status") != 200) {
            banner.text = lastError ?: getString(R.string.st_off)
            car.text = "—"; health.text = "—"; modules.text = "—"
            cardCore.text = "ליבה\nכבויה"; cardRec.text = "הקלטה\n—"; cardPark.text = "חניה 24/7\n—"
            cardLink.text = "מנהרה · טלגרם\n—"; cardBatt.text = "סוללה · חום\n—"
            otaBanner.visibility = android.view.View.GONE
            return
        }
        lastError = null
        banner.setText(if (s.optBoolean("safeMode")) R.string.st_safe else R.string.st_running)
        val v = s.optJSONObject("vehicle") ?: JSONObject()
        val power = when {
            v.optString("power") == "UNKNOWN" -> getString(R.string.power_unknown)
            v.optBoolean("on") -> getString(R.string.power_on)
            else -> getString(R.string.power_off)
        }
        car.text = "$power · ${v.optString("gear", "?")} · ${getString(R.string.kmh, v.optInt("speed"))}"
        val h = s.optJSONObject("health") ?: JSONObject()
        health.text = if (h.optInt("systemCpu", -1) < 0) "—"
        else "${h.optInt("systemCpu")}% · ${h.optInt("tempC")}°C"
        s.optJSONObject("recorder")?.let { r ->
            painting = true
            mic.isChecked = r.optBoolean("audio", true)
            sentry.isChecked = r.optBoolean("sentry", false)
            painting = false
            sentryState.text = r.optString("sentryState", "—")
            viewValues["reverse"] = if (r.optBoolean("reverseView", true)) "on" else "off"
            viewValues["signal"] = r.optString("signalView", "side")
            viewValues["guides"] = if (r.optBoolean("guides", true)) "on" else "off"
            viewValues["sensors"] = if (r.optBoolean("sensorView", true)) "on" else "off"
            paintViews()
        }
        val arr = s.optJSONArray("modules")
        val sb = android.text.SpannableStringBuilder()
        for (i in 0 until (arr?.length() ?: 0)) {
            val m = arr!!.getJSONObject(i)
            val state = m.optString("state")
            val color = when (state) {
                "RUNNING" -> 0xFF16A34A.toInt()
                "FAILED_OFF", "WAITING_RETRY" -> 0xFFDC2626.toInt()
                else -> getColor(R.color.switch_off)
            }
            val start = sb.length
            sb.append("●  ")
            sb.setSpan(android.text.style.ForegroundColorSpan(color), start, start + 1, 0)
            sb.append(NAMES[m.optString("id")] ?: m.optString("id"))
            m.optString("detail").takeIf { it.isNotEmpty() }?.let {
                val d0 = sb.length
                sb.append("  ·  ").append(it)
                sb.setSpan(android.text.style.ForegroundColorSpan(getColor(R.color.muted)), d0, sb.length, 0)
                sb.setSpan(android.text.style.RelativeSizeSpan(0.87f), d0, sb.length, 0)
            }
            if (i < arr.length() - 1) sb.append('\n')
        }
        modules.text = sb
        paintOta(s.optJSONObject("ota"))
        paintVr(s.optJSONObject("vrAssistant"))
        paintCards(s)
    }

    private fun paintVr(v: JSONObject?) {
        painting = true
        if (v == null) {
            vrAssistant.isEnabled = false
            vrState.text = "הליבה לא מדווחת על המסייע"
        } else {
            vrAssistant.isEnabled = v.optBoolean("installed", true)
            vrAssistant.isChecked = v.optBoolean("enabled")
            vrState.text = when {
                !v.optBoolean("installed", true) -> "לא מותקן ברכב הזה"
                v.optString("detail").isNotBlank() -> v.optString("detail")
                v.optBoolean("enabled") -> "דולק · כיבוי מפנה מעבד ל־CarPlay"
                else -> "כבוי · אפשר להדליק שוב בכל רגע"
            }
        }
        painting = false
    }

    private fun paintCards(s: JSONObject) {
        cardCore.text = "ליבה\n" + if (s.optBoolean("safeMode")) "מצב בטוח" else "פועלת · ${s.optString("version")}"
        val rec = s.optJSONObject("recorder")
        cardRec.text = "הקלטה\n" + if (rec != null) (rec.optString("sentryState").ifEmpty { "פעילה" }) else "כבויה"
        val parked = s.optJSONObject("parked")
        cardPark.text = "חניה 24/7\n" + (parked?.optString("holdState")?.ifEmpty { null } ?: "—")
        val mods = s.optJSONArray("modules")
        fun detail(id: String): String {
            if (mods == null) return "—"
            for (i in 0 until mods.length()) {
                val m = mods.getJSONObject(i)
                if (m.optString("id") == id) return m.optString("detail").ifEmpty { m.optString("state") }
            }
            return "—"
        }
        cardLink.text = "מנהרה · טלגרם\n${detail("remote")} · ${detail("telegram")}"
        val carStats = s.optJSONObject("car") ?: JSONObject()
        val h = s.optJSONObject("health") ?: JSONObject()
        val bits = mutableListOf<String>()
        if (!carStats.isNull("soc")) bits += "${carStats.optDouble("soc").toInt()}%"
        if (!carStats.isNull("volt12")) bits += "${"%.1f".format(carStats.optDouble("volt12"))}V"
        if (h.optInt("tempC", -1) >= 0) bits += "${h.optInt("tempC")}°C"
        cardBatt.text = "סוללה · חום\n" + bits.joinToString(" · ").ifEmpty { "—" }
    }

    private fun paintOta(o: JSONObject?) {
        if (o == null) {
            otaNow.text = "גרסה נוכחית —"
            otaLatest.text = "גרסה זמינה —"
            otaStatus.text = "הליבה לא מדווחת על עדכון"
            return
        }
        otaNow.text = "גרסה נוכחית " + o.optString("currentName", "—")
        val latest = o.optString("latestName")
        otaLatest.text = if (latest.isNotEmpty() && latest != "null") "גרסה זמינה $latest" else "גרסה זמינה —"
        otaStatus.text = o.optString("message", "מוכן לבדיקה")
        otaProgress.progress = o.optInt("progress")
        val busy = o.optString("state") in setOf("checking", "downloading", "verifying", "installing")
        otaAction.isEnabled = !busy
        otaAction.text = if (o.optBoolean("newer")) "התקן עדכון" else "בדוק עדכון"
        val newer = o.optBoolean("newer")
        otaBanner.visibility = if (newer) android.view.View.VISIBLE else android.view.View.GONE
        if (newer) otaBannerText.text = "יש עדכון ${o.optString("latestName")} · התקנה בלחיצה"
    }

    private fun tapOta() {
        otaAction.isEnabled = false
        io.execute {
            val s = control.call("/api/ota")
            val path = if (s?.optBoolean("newer") == true)
                "/api/ota/install" else "/api/ota/check"
            val r = control.call(path, JSONObject())
            main.post {
                if (r != null) paintOta(r)
                else toast("אין חיבור לליבה")
                otaAction.isEnabled = true
            }
        }
    }

    private fun askOtaToken() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = "טוקן לקריאה בלבד"
        }
        AlertDialog.Builder(this)
            .setTitle("אסימון GitHub")
            .setMessage("נדרש רק אם המאגר פרטי. הטוקן נשמר ברכב ולא מוצג שוב.")
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val token = input.text.toString().trim()
                io.execute {
                    val body = if (token.isEmpty()) JSONObject().put("clearToken", true)
                    else JSONObject().put("token", token)
                    val r = control.call("/api/ota/conf", body)
                    main.post { toast(if (r?.optBoolean("ok") == true) "נשמר" else (r?.optString("error") ?: "לא נשמר")) }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton("מחיקה") { _, _ ->
                io.execute {
                    control.call("/api/ota/conf", JSONObject().put("clearToken", true))
                    main.post { toast("האסימון נמחק") }
                }
            }
            .show()
    }

    /**
     * One setting row. On/off settings are a label with a switch; a choice of several is a label above a
     * segmented control (the chosen one white and raised), as in the house style.
     */
    private fun addViewRow(key: String, label: Int, options: List<Pair<String, Int>>) {
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        if (viewRows.childCount > 0) viewRows.addView(android.view.View(this).apply {
            setBackgroundResource(R.drawable.divider)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(1)).apply { topMargin = px(6); bottomMargin = px(6) })
        val title = TextView(this, null, 0, R.style.Body).apply { setText(label) }
        if (options.map { it.first } == listOf("on", "off")) {
            val row = LinearLayout(this).apply { gravity = android.view.Gravity.CENTER_VERTICAL; minimumHeight = px(60) }
            row.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val sw = Switch(this, null, 0, R.style.SwitchBig).apply {
                setOnCheckedChangeListener { _, on -> if (!painting) chooseView(key, if (on) "on" else "off") }
            }
            row.addView(sw)
            viewSwitches[key] = sw
            viewRows.addView(row)
        } else {
            title.setPadding(0, px(10), 0, px(8))
            viewRows.addView(title)
            val seg = LinearLayout(this).apply { setBackgroundResource(R.drawable.seg_bg); setPadding(px(4), px(4), px(4), px(4)) }
            val buttons = options.map { (value, text) ->
                val b = TextView(this).apply {
                    setText(text); textSize = 15f; gravity = android.view.Gravity.CENTER
                    typeface = resources.getFont(R.font.heebo_medium)
                    isClickable = true; isFocusable = true
                    setOnClickListener { chooseView(key, value) }
                }
                seg.addView(b, LinearLayout.LayoutParams(0, px(48), 1f))
                value to b
            }
            viewButtons[key] = buttons
            viewRows.addView(seg, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(8) })
        }
        paintViews()
    }

    private fun paintViews() {
        painting = true
        for ((key, sw) in viewSwitches) sw.isChecked = viewValues[key] == "on"
        for ((key, buttons) in viewButtons) for ((value, b) in buttons) {
            val on = viewValues[key] == value
            b.setBackgroundResource(if (on) R.drawable.seg_on else R.drawable.seg_off)
            b.setTextColor(getColor(if (on) R.color.ink else R.color.muted))
        }
        painting = false
    }

    private fun chooseView(key: String, value: String) {
        viewValues[key] = value
        paintViews()
        val body = JSONObject().apply {
            when (key) {
                "reverse" -> put("reverse", value == "on")
                "signal" -> put("signal", value)
                "sensors" -> put("sensors", value == "on")
                "guides" -> put("guides", value == "on")
            }
        }
        io.execute { control.call("/api/recorder/views", body); main.post { refresh() } }
    }

    private fun askPin() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = getString(R.string.pin_hint)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.pin_title)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val pin = input.text.toString()
                io.execute {
                    val r = control.setPin(pin)
                    val msg = when {
                        r?.optBoolean("ok") == true -> getString(R.string.pin_saved)
                        r?.has("error") == true -> r.optString("error")
                        else -> getString(R.string.pin_failed)
                    }
                    main.post { toast(msg) }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private companion object {
        val NAMES = mapOf("vehicle" to "נתוני רכב", "health" to "שומר בריאות", "web" to "דשבורד",
            "recorder" to "הקלטה ומצלמות", "location" to "מיקום", "ota" to "עדכון גרסה")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /** The head unit's Wi-Fi address, for the dashboard hint. */
    private fun localIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is java.net.Inet4Address }
            ?.hostAddress
    } catch (_: Exception) {
        null
    }
}
