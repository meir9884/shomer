package com.shomer.app

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.NetworkInterface
import java.util.concurrent.Executors

/**
 * The screen in the car: is Shomer running, what it sees, how loaded the head unit is,
 * and the two buttons that matter (start, stop now). It refreshes only while visible.
 */
class MainActivity : Activity() {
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
    private lateinit var mic: Button
    private var micOn = true
    private lateinit var viewRows: android.widget.LinearLayout
    /** Current camera-view settings: key → selected value ("on"/"off", "side"/"rear"/"off"). */
    private val viewValues = mutableMapOf("reverse" to "on", "guides" to "on", "signal" to "side", "sensors" to "on")
    private val viewButtons = mutableMapOf<String, List<Pair<String, Button>>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        control = CoreControl(applicationContext)
        banner = findViewById(R.id.banner)
        car = findViewById(R.id.car)
        health = findViewById(R.id.health)
        modules = findViewById(R.id.modules)
        hint = findViewById(R.id.hint)

        findViewById<Button>(R.id.start).setOnClickListener { act(R.string.st_starting) { startCore() } }
        findViewById<Button>(R.id.stop).setOnClickListener { act(R.string.st_stopping) { control.stop() } }
        findViewById<Button>(R.id.pin).setOnClickListener { askPin() }
        mic = findViewById(R.id.mic)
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
        mic.setOnClickListener {
            val on = !micOn
            io.execute { control.call("/api/recorder/audio", JSONObject().put("on", on)); main.post { refresh() } }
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
            micOn = r.optBoolean("audio", true)
            mic.setText(if (micOn) R.string.mic_on else R.string.mic_off)
            viewValues["reverse"] = if (r.optBoolean("reverseView", true)) "on" else "off"
            viewValues["signal"] = r.optString("signalView", "side")
            viewValues["guides"] = if (r.optBoolean("guides", true)) "on" else "off"
            viewValues["sensors"] = if (r.optBoolean("sensorView", true)) "on" else "off"
            paintViews()
        }
        val arr = s.optJSONArray("modules")
        modules.text = buildString {
            for (i in 0 until (arr?.length() ?: 0)) {
                val m = arr!!.getJSONObject(i)
                val dot = if (m.optString("state") == "RUNNING") "●" else "○"
                append(dot).append(' ').append(m.optString("id"))
                m.optString("detail").takeIf { it.isNotEmpty() }?.let { append("  ·  ").append(it) }
                if (i < arr.length() - 1) append('\n')
            }
        }
    }

    /** One setting row: a label and large segmented buttons, the chosen one filled. */
    private fun addViewRow(key: String, label: Int, options: List<Pair<String, Int>>) {
        val d = resources.displayMetrics.density
        val title = TextView(this).apply {
            setText(label); textSize = 16f; setTextColor(getColor(R.color.ink))
            setPadding(0, (14 * d).toInt(), 0, (6 * d).toInt())
        }
        val row = android.widget.LinearLayout(this)
        val buttons = options.mapIndexed { i, (value, text) ->
            val b = Button(this, null, 0, R.style.Btn).apply {
                setText(text)
                setOnClickListener { chooseView(key, value) }
            }
            row.addView(b, android.widget.LinearLayout.LayoutParams(0, (56 * d).toInt(), 1f).apply {
                if (i < options.size - 1) marginEnd = (10 * d).toInt()
            })
            value to b
        }
        viewButtons[key] = buttons
        viewRows.addView(title)
        viewRows.addView(row)
        paintViews()
    }

    private fun paintViews() {
        for ((key, buttons) in viewButtons) for ((value, b) in buttons) {
            val on = viewValues[key] == value
            b.setBackgroundResource(if (on) R.drawable.btn_primary else R.drawable.btn_plain)
            b.setTextColor(if (on) 0xFFFFFFFF.toInt() else getColor(R.color.ink))
        }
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
