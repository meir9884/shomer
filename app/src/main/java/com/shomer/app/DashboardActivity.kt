package com.shomer.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

/**
 * The same dashboard as on the phone, on the car's own screen, so everything can be set from the car.
 * The car app holds the core token, so it asks the core for a dashboard session (no PIN on the car)
 * and keeps it; a new one is made only when the old one stopped working.
 */
class DashboardActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var panel: LivePanel
    private lateinit var clip: ClipPlayer
    private val control by lazy { CoreControl(applicationContext) }
    private val retry = Runnable { open(renew = false) }
    @Volatile private var opening = false
    private var starting = false
    private var waitingText = ""
    private val prefs by lazy { getSharedPreferences("dash", MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            setBackgroundColor(0) // the camera page shows the live picture through itself
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // The page asks for a car session instead of showing the PIN form, and skips the offline cache.
            settings.userAgentString = settings.userAgentString + " ShomerCar"
            webViewClient = object : WebViewClient() {
                // Only our own dashboard opens here; links (maps, zrok) stay outside.
                override fun shouldOverrideUrlLoading(v: WebView, url: String): Boolean {
                    when (url.removeSuffix("/")) {
                        SESSION_URL -> open(renew = true)
                        "shomer://retry" -> open(renew = false)
                        "shomer://start" -> startCore()
                        "shomer://autostart" -> openAutostart()
                        "shomer://system" -> startActivity(Intent(this@DashboardActivity, SystemActivity::class.java))
                    }
                    return !url.startsWith("$BASE/")
                }

                // The core is down or restarting: say so and try again, not a dead browser error page.
                override fun onReceivedError(v: WebView, req: WebResourceRequest, err: WebResourceError) {
                    if (!req.isForMainFrame) return
                    Log.w(TAG, "page failed: ${err.errorCode} ${err.description}")
                    waiting()
                }
            }
            webChromeClient = object : WebChromeClient() {
                // The built-in dialog has a "the page at http://… says" title; ours asks only the question.
                override fun onJsConfirm(v: WebView, url: String, message: String, result: JsResult): Boolean {
                    if (isFinishing) { result.cancel(); return true }
                    AlertDialog.Builder(this@DashboardActivity).setMessage(message)
                        .setPositiveButton("אישור") { _, _ -> result.confirm() }
                        .setNegativeButton("ביטול") { _, _ -> result.cancel() }
                        .setOnCancelListener { result.cancel() }.show()
                    return true
                }

                // A script the car's old WebView cannot run is otherwise a silent, endless "connecting".
                override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                    if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR)
                        Log.w(TAG, "page error: ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                    return true
                }
            }
        }
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()); layoutDirection = View.LAYOUT_DIRECTION_LTR }
        root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        panel = LivePanel(root, control)
        clip = ClipPlayer(root, BASE, { panel.giveWay() }) { CookieManager.getInstance().getCookie(BASE) }
        web.addJavascriptInterface(panel, "ShomerPanel") // only our own pages load here
        web.addJavascriptInterface(clip, "ShomerClip")
        web.addJavascriptInterface(theme, "ShomerTheme")
        setContentView(root)
        Log.i(TAG, "WebView ${WebView.getCurrentWebViewPackage()?.versionName}")
        // An older version's files must not be served from the offline cache after an update.
        val build = BuildStamp.of(this)
        if (prefs.getLong("cacheFor", -1) != build) {
            web.clearCache(true)
            WebStorage.getInstance().deleteAllData()
            prefs.edit().putLong("cacheFor", build).apply()
        }
        RecoverReceiver.schedule(applicationContext)
        open(renew = false)
    }

    /** The start button of the waiting page: the user asks, so an earlier "stop" is cleared. */
    private fun startCore() {
        if (starting) return
        starting = true
        waiting("Shomer מופעל…")
        Thread {
            val r = control.start(userAsked = true)
            runOnUiThread {
                starting = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (r.startsWith("adb")) waiting(getString(R.string.start_failed, r.removePrefix("adb: ")))
                else open(renew = false)
            }
        }.start()
    }

    /** BYD's own "disable autostart" list. After every install it blocks Shomer again, and only the user can change it there. */
    private fun openAutostart() {
        val pkg = "com.byd.appstartmanagement"
        val tries = listOf(
            Intent().setClassName(pkg, "$pkg.frame.AppStartManagement"),
            packageManager.getLaunchIntentForPackage(pkg),
        )
        val opened = tries.filterNotNull().any { i ->
            try { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }
            catch (t: Exception) { Log.w(TAG, "autostart screen: ${t.message}"); false }
        }
        if (opened) Thread { control.call("/api/autostart", org.json.JSONObject()) }.start()
        else android.widget.Toast.makeText(this, "המסך של BYD לא נפתח. חפשו ברכב: ניהול הפעלה אוטומטית", android.widget.Toast.LENGTH_LONG).show()
    }

    /** Gets a car session and loads the dashboard; while the core does not answer, keeps trying. */
    private fun open(renew: Boolean) {
        if (opening) return
        opening = true
        Thread {
            if (renew) prefs.edit().remove("id").apply()
            val id = session(control)
            runOnUiThread {
                opening = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (id == null) { waiting(); return@runOnUiThread }
                CookieManager.getInstance().setCookie(BASE, "shomer=$id; Path=/") { waitingText = ""; web.loadUrl("$BASE/") }
            }
        }.start()
    }

    private fun waiting(text: String = if (starting) "Shomer מופעל…" else "Shomer לא פועל כרגע") {
        // Reloading the same page every few seconds would swallow a press on its button.
        if (text != waitingText) {
            waitingText = text
            web.loadDataWithBaseURL(null, (if (prefs.getBoolean("light", isSystemLight())) WAITING_LIGHT else WAITING).replace("%s", android.text.TextUtils.htmlEncode(text)), "text/html", "utf-8", null)
        }
        web.removeCallbacks(retry)
        web.postDelayed(retry, 4_000)
    }

    /** Reuses the saved session if the core still knows it, otherwise asks for a new one. */
    private fun session(control: CoreControl): String? {
        prefs.getString("id", null)?.let { old ->
            if (stillValid(old)) return old
        }
        var r = control.call("/api/session/screen", org.json.JSONObject())
        // The core answers but does not know our token (it was reinstalled): read it again over ADB.
        if (r?.optInt("_status") == 403 && control.refreshToken()) r = control.call("/api/session/screen", org.json.JSONObject())
        val id = r?.optString("id")?.takeIf { it.isNotEmpty() }
        if (id == null) Log.w(TAG, "no car session: status ${r?.optInt("_status")}")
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

    /** The car's WebView does not know prefers-color-scheme, so the page asks here (theme.js). */
    private val theme = object {
        @android.webkit.JavascriptInterface fun systemLight(): Boolean = isSystemLight()
        @android.webkit.JavascriptInterface fun shown(light: Boolean) {
            if (prefs.getBoolean("light", false) != light || !prefs.contains("light")) prefs.edit().putBoolean("light", light).apply()
        }
    }

    private fun isSystemLight() =
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES

    /** BYD switches day and night by itself; the page follows without reloading. */
    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        web.evaluateJavascript("window.shomerTheme && window.shomerTheme.apply()", null)
    }

    @Deprecated("Activity back handling on Android 10")
    override fun onBackPressed() {
        web.evaluateJavascript("window.carBack ? window.carBack() : false") { if (it != "true") finish() }
    }

    /** Off screen the page stops polling and the cameras are released (document.hidden). */
    override fun onPause() { web.onPause(); super.onPause() }
    override fun onResume() { super.onResume(); web.onResume() }

    override fun onDestroy() {
        web.removeCallbacks(retry)
        web.destroy()
        panel.release()
        clip.release()
        super.onDestroy()
    }

    private object BuildStamp {
        fun of(a: Activity): Long = a.packageManager.getPackageInfo(a.packageName, 0).lastUpdateTime
    }

    private companion object {
        const val TAG = "ShomerDash"
        const val BASE = "http://127.0.0.1:8090"
        /** The page navigates here when its session is gone (see app.js); never leaves the app. */
        const val SESSION_URL = "shomer://session"
        const val WAITING = "<html dir='rtl'><head><style>a{display:inline-block;margin:0 8px;padding:18px 34px;border-radius:18px;" +
            "background:#5fd69b;color:#06231a;font-size:20px;font-weight:600;text-decoration:none}a+a{background:#1b2e24;color:#eaf5ee}</style></head>" +
            "<body style='background:#0b1510;color:#eaf5ee;font-family:sans-serif;display:flex;align-items:center;justify-content:center;" +
            "height:90vh;text-align:center'><div><h2>%s</h2><p style='margin-bottom:30px'>כשהוא יפעל, המסך ייפתח לבד.</p>" +
            "<a href='shomer://start'>הפעלה</a><a href='shomer://system'>מסך תחזוקה</a></div></body></html>"
        val WAITING_LIGHT = WAITING.replace("background:#0b1510;color:#eaf5ee", "background:#dcebe2;color:#12241b")
            .replace("background:#5fd69b;color:#06231a", "background:#12704a;color:#ffffff")
            .replace("background:#1b2e24;color:#eaf5ee", "background:#ffffff;color:#12241b")
    }
}
