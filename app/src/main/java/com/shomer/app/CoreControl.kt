package com.shomer.app

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Starts, stops and talks to the core process.
 *
 * Starting is the only place that uses ADB. There is no watchdog script: if the core dies it stays
 * down until the app starts it again (app opened, car booted, app updated), and the core itself
 * refuses to start while the user's stop flag or an update flag is present.
 */
class CoreControl(private val ctx: Context) {
    private val adb = AdbLink(ctx)
    private val prefs = ctx.getSharedPreferences("core", Context.MODE_PRIVATE)

    /** Talks to the running core. Short timeouts: the UI must never hang on it. */
    fun call(path: String, body: JSONObject? = null, timeoutMs: Int = 3000): JSONObject? = try {
        val c = URL("http://127.0.0.1:8080$path").openConnection() as HttpURLConnection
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
        if (isRunning()) return "already"
        val apk = ctx.applicationInfo.sourceDir
        val libs = ctx.applicationInfo.nativeLibraryDir
        val mask = CpuTopology.efficientMask(CpuTopology.read())
        val pin = if (mask != null) "taskset $mask " else ""
        val prep = buildList {
            add("mkdir -p $ROOT/logs $ROOT/state")
            // One-time grants the app needs for the cabin microphone and the reverse-camera window.
            add("(pm grant ${ctx.packageName} android.permission.RECORD_AUDIO; pm grant ${ctx.packageName} android.permission.ACCESS_FINE_LOCATION; pm grant ${ctx.packageName} android.permission.ACCESS_COARSE_LOCATION; pm grant ${ctx.packageName} android.permission.ACCESS_BACKGROUND_LOCATION; APP_UID=\$(pm list packages -U ${ctx.packageName} | sed -n 's/.*uid://p'); [ -n \"\$APP_UID\" ] && cmd appops set --uid \$APP_UID COARSE_LOCATION allow; [ -n \"\$APP_UID\" ] && cmd appops set --uid \$APP_UID FINE_LOCATION allow; appops set ${ctx.packageName} SYSTEM_ALERT_WINDOW allow) >/dev/null 2>&1; true")
            if (userAsked) add("rm -f $ROOT/state/stopped")
            if (afterUpdate || userAsked) add("rm -f $ROOT/state/updating")
        }.joinToString(" && ")
        // System library dirs stay on the path: BYD camera classes load libbmmcamera_jni.so from /system/lib64.
        // Low priority (nice 10) and efficient cores: under load the OS gives the car's own apps the CPU first.
        val cmd = "$prep && " +
            "CP=$apk; [ -f $BMM ] && CP=$BMM:$apk; " +
            "CLASSPATH=\$CP nohup ${pin}nice -n 10 app_process -Djava.library.path=$libs:/system/lib64:/vendor/lib64 " +
            "/system/bin --nice-name=shomer.core com.shomer.core.CoreMain $ROOT " +
            ">> $ROOT/logs/stdout.log 2>&1 &"
        // The first connection waits for the user to approve "Allow debugging?" on the screen.
        val r = adb.run(cmd, timeoutS = 120)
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
            if (!gone) adb.run("mkdir -p $ROOT/state && date > $ROOT/state/updating; P=\$(pidof shomer.core) && kill \$P; true", 30)
            Thread.sleep(1000)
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
        if (call("/api/stop", JSONObject())?.optBoolean("ok") == true) return true
        return adb.run("mkdir -p $ROOT/state && date > $ROOT/state/stopped; pkill -f shomer.core; true").ok
    }

    fun setPin(pin: String): JSONObject? = call("/api/pin", JSONObject().put("pin", pin))

    private fun token(): String? = prefs.getString("token", null)

    /** The core's token as the app last read it (used to check calls from the core). */
    fun currentToken(): String? = token()

    companion object {
        const val ROOT = "/data/local/tmp/shomer"
        /** BYD's camera framework on DiLink 3; on the classpath now so the camera module can use it later. */
        const val BMM = "/system/framework/bmmcamera.jar"
    }
}
