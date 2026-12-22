package com.shomer.app

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast

/**
 * The same dashboard as on the phone, on the car's own screen, so everything can be set from the car.
 * The car app holds the core token, so it asks the core for a dashboard session (no PIN on the car)
 * and keeps it; a new one is made only when the old one stopped working.
 */
class DashboardActivity : Activity() {
    private lateinit var web: WebView
    private val prefs by lazy { getSharedPreferences("dash", MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                // Only our own dashboard opens here; links (maps, zrok) stay outside.
                override fun shouldOverrideUrlLoading(v: WebView, url: String) = !url.startsWith(BASE)
            }
        }
        setContentView(web)
        val control = CoreControl(applicationContext)
        Thread {
            val id = session(control)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (id == null) Toast.makeText(this, "Shomer לא עונה כרגע", Toast.LENGTH_LONG).show()
                else CookieManager.getInstance().setCookie(BASE, "shomer=$id; Path=/")
                web.loadUrl("$BASE/")
            }
        }.start()
    }

    /** Reuses the saved session if the core still knows it, otherwise asks for a new one. */
    private fun session(control: CoreControl): String? {
        prefs.getString("id", null)?.let { old ->
            if (stillValid(old)) return old
        }
        val id = control.call("/api/session/screen", org.json.JSONObject())?.optString("id")?.takeIf { it.isNotEmpty() }
        if (id != null) prefs.edit().putString("id", id).apply()
        return id
    }

    private fun stillValid(id: String): Boolean = try {
        val c = java.net.URL("$BASE/api/session").openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 3000
        c.setRequestProperty("Cookie", "shomer=$id")
        val ok = c.responseCode == 200 && org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optBoolean("signedIn")
        c.disconnect(); ok
    } catch (_: Exception) { false }

    @Deprecated("Activity back handling on Android 10")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    private companion object { const val BASE = "http://127.0.0.1:8080" }
}
