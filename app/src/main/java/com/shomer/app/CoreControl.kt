package com.shomer.app

import android.content.Context
import com.shomer.core.CoreWatchdog
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Starts, stops and talks to the core process.
 *
 * Starting is the only place that uses ADB. A lightweight shell watchdog relaunches
 * `shomer.core` if it dies, unless the user pressed stop or an update is installing.
 */
class CoreControl(private val ctx: Context) {
    private val adb = AdbLink(ctx)
    private val prefs = EarlyStore.prefs(ctx)

    /** Talks to the running core. Short timeouts: the UI must never hang on it. */
    fun call(path: String, body: JSONObject? = null, timeoutMs: Int = 3000): JSONObject? = try {
        val c = URL("http://127.0.0.1:8090$path").openConnection() as HttpURLConnection
        c.connectTimeout = 1500
        c.readTimeout = timeoutMs
        token()?.let { c.setRequestProperty("X-Shomer-Token", it) }
        if (body != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val stream = if (c.responseCode < 400) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: "{}"
        JSONObject(text).put("_status", c.responseCode)
    } catch (_: Exception) {
        null
    }

    fun isRunning() = call("/api/session") != null

    /**
     * Starts the core if it is not running. [userAsked] clears the user's stop flag; a boot never does,
     * so "stop" really means stopped until the user says otherwise.
     */
    fun start(userAsked: Boolean, afterUpdate: Boolean = false): String {
        val r = launch(userAsked, afterUpdate)
        if (r != "already") AppLog.add(ctx, "core was down, start(user=$userAsked, update=$afterUpdate): $r")
        AppLog.handOver(ctx, this)
        return r
    }

    private fun launch(userAsked: Boolean, afterUpdate: Boolean): String {
        if (isRunning()) {
            adb.run(CoreWatchdog.writeAndLaunchCmd(ROOT, pinPrefix()), 15)
            return "already"
        }
        val mask = CpuTopology.efficientMask(CpuTopology.read())
        val pin = if (mask != null) "taskset $mask " else ""
        val prep = buildList {
            add("mkdir -p $ROOT/logs $ROOT/state")
            if (userAsked) add("rm -f $ROOT/state/stopped")
            if (afterUpdate || userAsked) add("rm -f $ROOT/state/updating")
        }.joinToString(" && ")
        // Watchdog owns the app_process launch so a later vold kill is recovered without the app.
        // It goes first: after a restart while parked BYD kills this app within seconds, the core survives that.
        // Then the one-time grants for the cabin microphone and the reverse-camera window.
        val grants = "(pm grant ${ctx.packageName} android.permission.RECORD_AUDIO; pm grant ${ctx.packageName} android.permission.ACCESS_FINE_LOCATION; pm grant ${ctx.packageName} android.permission.ACCESS_COARSE_LOCATION; pm grant ${ctx.packageName} android.permission.ACCESS_BACKGROUND_LOCATION; APP_UID=\$(pm list packages -U ${ctx.packageName} | sed -n 's/.*uid://p'); [ -n \"\$APP_UID\" ] && cmd appops set --uid \$APP_UID COARSE_LOCATION allow; [ -n \"\$APP_UID\" ] && cmd appops set --uid \$APP_UID FINE_LOCATION allow; appops set ${ctx.packageName} SYSTEM_ALERT_WINDOW allow) >/dev/null 2>&1 &"
        val cmd = "$prep && ${CoreWatchdog.writeAndLaunchCmd(ROOT, pin)}\n$grants\ntrue"
        // Asked from the screen: wait for the user to approve "Allow debugging?". On its own: retry instead (Revive).
        val r = adb.run(cmd, timeoutS = if (userAsked || afterUpdate) 120 else 25)
        if (!r.ok) return "adb: ${r.output}"
        for (i in 0 until 20) {
            Thread.sleep(500)
            if (refreshToken()) break
        }
        return if (isRunning()) "started" else "starting"
    }

    /**
     * After the app was updated: the running core still uses the old APK. Ask it to shut down for the
     * update (it keeps no stop flag), wait for it to go, then start the new one.
     */
    fun restartAfterUpdate(): String {
        if (isRunning()) {
            call("/api/prepare-update", JSONObject())
            var gone = false
            for (i in 0 until 20) {
                Thread.sleep(500)
                if (!isRunning()) { gone = true; break }
            }
            // The token may be missing right after a reinstall; then the core is stopped over ADB instead.
            if (!gone) adb.run(
                "mkdir -p $ROOT/state && date > $ROOT/state/updating; ${CoreWatchdog.stopCmd(ROOT)}; P=\$(pidof shomer.core) && kill \$P; true",
                30,
            )
            Thread.sleep(1000)
        } else {
            // A core from before 0.41 answers on another port, so it looks as if none runs. Its APK is gone after
            // the update: that is how it is told apart from the new core that the update script may have started.
            adb.run("mkdir -p $ROOT/state && date > $ROOT/state/updating; ${CoreWatchdog.stopCmd(ROOT)}; $STOP_STALE", 15)
        }
        return start(userAsked = false, afterUpdate = true)
    }

    /** Reads the core's local token over ADB (it is created on the core's first start). */
    fun refreshToken(): Boolean {
        val t = adb.run("cat $ROOT/state/token", 5)
        if (!t.ok || t.output.trim().length < 32) return false
        prefs.edit().putString("token", t.output.trim()).apply()
        return true
    }

    /** True when the core answers but rejects our token (first run, or token changed). */
    fun needsToken(): Boolean = token() == null || call("/api/status")?.optInt("_status") == 401

    /** Stops the core. Uses the API first; if the core does not answer, sets the flag and kills it over ADB. */
    fun stop(): Boolean {
        val api = call("/api/stop", JSONObject())?.optBoolean("ok") == true
        adb.run("mkdir -p $ROOT/state && date > $ROOT/state/stopped; ${CoreWatchdog.stopCmd(ROOT)}", 15)
        if (api) return true
        return adb.run("P=\$(pidof shomer.core) && kill \$P; true", 15).ok
    }

    fun setPin(pin: String): JSONObject? = call("/api/pin", JSONObject().put("pin", pin))

    private fun token(): String? = prefs.getString("token", null)

    /** The core's token as the app last read it (used to check calls from the core). */
    fun currentToken(): String? = token()

    private fun pinPrefix(): String {
        val mask = CpuTopology.efficientMask(CpuTopology.read())
        return if (mask != null) "taskset $mask " else ""
    }

    companion object {
        const val ROOT = "/data/local/tmp/shomer"
        /** Ends a core whose APK no longer exists. */
        const val STOP_STALE = "P=\$(pidof shomer.core); if [ -n \"\$P\" ]; then " +
            "A=\$(tr '\\0' '\\n' < /proc/\$P/environ | sed -n 's/^CLASSPATH=.*:\\(.*\\.apk\\)\$/\\1/p'); " +
            "[ -n \"\$A\" ] && [ ! -f \"\$A\" ] && kill \$P && sleep 2; fi; true"
        /** BYD's camera framework on DiLink 3; on the classpath now so the camera module can use it later. */
        const val BMM = "/system/framework/bmmcamera.jar"
    }
}
