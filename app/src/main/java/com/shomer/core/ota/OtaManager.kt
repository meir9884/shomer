package com.shomer.core.ota

import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.web.WebModule
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Checks GitHub (or a custom feed), downloads in any gear, verifies SHA-256 and the signing
 * certificate, then installs only when the car is parked. While driving the verified APK waits
 * in [queued_for_park] and installs after P at 0 km/h for about 3 seconds.
 *
 * The 0.18 phone-upload slot ([com.shomer.core.web.UpdateInbox]) is unchanged.
 */
class OtaManager : Module {
    override val id = "ota"

    private lateinit var core: Core
    private lateinit var conf: OtaConf
    private lateinit var dir: File
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "mod-ota").apply { isDaemon = true } }
    private val busy = AtomicBoolean()
    private val hold = ParkHold()
    private var unobserve: (() -> Unit)? = null
    private var holdTick: Thread? = null

    @Volatile private var state = "idle"
    @Volatile private var message = OtaPolicy.statusMessage("idle")
    @Volatile private var progress = 0
    @Volatile private var latest: OtaPolicy.Latest? = null
    @Volatile private var apkUrl = ""
    @Volatile private var verified: File? = null
    @Volatile private var force = false
    @Volatile private var lastGear = ""
    @Volatile private var gearChangedAt = 0L
    @Volatile var currentName = WebModule.VERSION
        private set
    @Volatile var currentCode = 0
        private set

    override fun start(core: Core) {
        this.core = core
        conf = OtaConf(File(core.paths.state, "ota.conf"))
        dir = File(core.paths.root, "updates").apply { mkdirs() }
        core.ota = this
        refreshInstalled()
        restoreQueue()
        lastGear = core.vehicle.value.gear.label
        unobserve = core.vehicle.observe { v ->
            if (v.gear.label != lastGear) {
                lastGear = v.gear.label
                gearChangedAt = System.currentTimeMillis()
            }
            maybeAutoInstall()
        }
        notifyIfUpdated()
    }

    override fun stop() {
        unobserve?.invoke(); unobserve = null
        holdTick?.interrupt(); holdTick = null
        core.ota = null
        io.shutdownNow()
    }

    override fun detail(): String = when (state) {
        "idle" -> currentName
        else -> "$state · $progress%"
    }

    fun snapshot(): JSONObject {
        val l = latest
        return JSONObject()
            .put("state", state)
            .put("message", message)
            .put("progress", progress)
            .put("currentName", currentName)
            .put("currentCode", currentCode)
            .put("latestName", l?.versionName ?: JSONObject.NULL)
            .put("latestCode", l?.versionCode ?: JSONObject.NULL)
            .put("notes", l?.notes ?: "")
            .put("hasToken", conf.hasToken())
            .put("feed", conf.feed())
            .put("canInstall", parkedNow() && gearQuiet())
            .put("queued", state == "queued_for_park")
            .put("newer", l != null && OtaPolicy.newer(currentCode, l.versionCode))
    }

    fun gateJson(): JSONObject {
        val sample = if (core.safeMode) null else core.readPowerCheck()
        val allow = parkedSample(sample) && gearQuiet() && !core.safeMode && !core.paths.stopFlag.exists()
        return JSONObject()
            .put("allow", allow)
            .put("power", sample?.power?.name ?: core.vehicle.value.power.name)
            .put("gear", sample?.gear?.label ?: core.vehicle.value.gear.label)
            .put("speed", sample?.speed ?: core.vehicle.value.speedKmh)
    }

    fun saveConf(feed: String?, token: String?, clearToken: Boolean) {
        conf.apply(feed, token, clearToken)
    }

    fun check(source: String) {
        if (!busy.compareAndSet(false, true)) return
        io.execute {
            try {
                set("checking", 0)
                doCheck()
                val l = latest
                if (l == null) set("failed", 0, "לא נמצאה גרסה")
                else if (!OtaPolicy.newer(currentCode, l.versionCode) && !force)
                    set("up_to_date", 100, "זו הגרסה העדכנית (${currentName})")
                else set("idle", 0, "גרסה ${l.versionName} זמינה")
                log("check", source, true, message)
                if (source == "telegram") tellTelegramCheck()
            } catch (t: Throwable) {
                fail(source, t)
            } finally {
                busy.set(false)
            }
        }
    }

    fun install(source: String, forceReinstall: Boolean = false) {
        force = forceReinstall
        if (!busy.compareAndSet(false, true)) return
        io.execute {
            try {
                if (latest == null || verified == null) {
                    set("checking", 0)
                    doCheck()
                }
                val l = latest ?: throw IllegalStateException("לא נמצאה גרסה")
                if (!OtaPolicy.newer(currentCode, l.versionCode) && !force) {
                    set("up_to_date", 100, "זו הגרסה העדכנית (${currentName})")
                    return@execute
                }
                if (verified == null) downloadAndVerify()
                if (parkedNow() && gearQuiet()) beginInstall(source)
                else queue(source)
            } catch (t: Throwable) {
                fail(source, t)
            } finally {
                busy.set(false)
            }
        }
    }

    private fun doCheck() {
        refreshInstalled()
        val token = conf.token()
        val feed = conf.feed()
        val body = OtaHttp.getText(feed, token)
        val resolved = OtaFeed.resolve(feed, body, token) { url -> OtaHttp.getText(url, token) }
        latest = resolved.latest
        apkUrl = resolved.apkUrl
        Log.i(TAG, "latest ${resolved.latest.versionName} (${resolved.latest.versionCode})")
    }

    private fun downloadAndVerify() {
        val l = latest ?: throw IllegalStateException("אין גרסה להורדה")
        if (apkUrl.isEmpty()) throw IllegalStateException("אין כתובת לקובץ")
        if (dir.usableSpace < OtaPolicy.MAX_APK * 2) throw IllegalStateException("אין מספיק שטח פנוי ברכב")
        set("downloading", 0)
        val dest = File(dir, l.assetName)
        OtaHttp.download(apkUrl, conf.token(), dest, OtaPolicy.MAX_APK) { got, total ->
            progress = if (total > 0) ((got * 100) / total).toInt().coerceIn(0, 99) else 0
            message = "מוריד את העדכון · $progress%"
        }
        set("verifying", 99)
        if (!OtaPolicy.sha256Matches(dest, l.sha256)) {
            dest.delete()
            throw IllegalStateException("הקובץ לא תואם את החתימה של latest.json")
        }
        verifyApk(dest, force)
        val ready = File(dir, "verified.apk")
        if (ready.exists()) ready.delete()
        if (!dest.renameTo(ready)) dest.copyTo(ready, overwrite = true)
        verified = ready
        persistQueue()
        progress = 100
    }

    private fun verifyApk(apk: File, force: Boolean) {
        val next = ApkInspect.archive(apk) ?: throw IllegalStateException("קובץ APK לא תקין או לא חתום")
        val cur = ApkInspect.installed()
        val installedCerts = cur?.certs.orEmpty()
        if (!OtaPolicy.certsOk(installedCerts, next.certs)) {
            apk.delete()
            throw IllegalStateException("חתימת החבילה לא תואמת את Shomer")
        }
        val current = if (currentCode > 0) currentCode else (cur?.versionCode ?: 0)
        if (!OtaPolicy.versionOk(next.packageName, current, next.versionCode, force)) {
            apk.delete()
            throw IllegalStateException("נדרשת גרסה חדשה יותר של Shomer")
        }
        if (next.versionCode != (latest?.versionCode ?: next.versionCode) && latest != null) {
            // Feed and APK must agree so a swapped asset cannot sneak in.
            if (next.versionCode != latest!!.versionCode) {
                apk.delete()
                throw IllegalStateException("מספר הגרסה בקובץ לא תואם את latest.json")
            }
        }
    }

    private fun queue(source: String) {
        set("queued_for_park", 100, OtaPolicy.statusMessage("queued_for_park"))
        persistQueue()
        log("queued", source, true, message)
        core.notifier?.takeIf { it.ready }?.send(message)
        armHold()
    }

    private fun maybeAutoInstall() {
        if (state != "queued_for_park") {
            hold.reset()
            return
        }
        val parked = parkedNow() && gearQuiet()
        if (!parked) {
            hold.reset()
            return
        }
        if (hold.ready(System.currentTimeMillis(), true)) {
            io.execute {
                if (state == "queued_for_park" && parkedNow() && gearQuiet()) {
                    try { beginInstall("auto") } catch (t: Throwable) { fail("auto", t) }
                }
            }
        } else armHold()
    }

    /** One delayed check after the hold window. No loop while the car is off. */
    private fun armHold() {
        if (holdTick?.isAlive == true) return
        holdTick = Thread({
            try {
                Thread.sleep(OtaPolicy.HOLD_MS)
                maybeAutoInstall()
            } catch (_: InterruptedException) {}
        }, "ota-hold").apply { isDaemon = true; start() }
    }

    private fun beginInstall(source: String) {
        val apk = verified ?: throw IllegalStateException("אין קובץ מאומת")
        if (!parkedNow() || !gearQuiet()) {
            queue(source)
            return
        }
        if (core.safeMode || core.paths.stopFlag.exists()) throw IllegalStateException("ההתקנה חסומה במצב זה")
        set("installing", 100)
        log("install", source, true, "מתקין ${latest?.versionName ?: ""}")
        core.notifier?.takeIf { it.ready }?.send("מתקין את Shomer ${latest?.versionName ?: ""}. ההקלטה תיפסק לרגע.")
        File(core.paths.state, "ota-pending").writeText(latest?.versionName ?: currentName)
        // Helper re-checks the parked gate, then prepare-update stops this process cleanly.
        val script = OtaInstall.writeScript(dir, apk, core.paths.root)
        OtaInstall.launch(script)
    }

    private fun parkedNow(): Boolean {
        val sample = try { core.readPowerCheck() } catch (_: Throwable) { null }
        return parkedSample(sample)
    }

    private fun parkedSample(sample: com.shomer.core.vehicle.PowerCheck?): Boolean {
        if (sample == null) return false
        val speed = sample.speed
        return OtaPolicy.canInstall(sample.power.name, sample.gear?.label, speed, fresh = true)
    }

    /** Never close cameras around a gear change: wait 3 s after the last shift. */
    private fun gearQuiet() = System.currentTimeMillis() - gearChangedAt >= OtaPolicy.HOLD_MS || gearChangedAt == 0L

    private fun refreshInstalled() {
        val info = ApkInspect.installed()
        if (info != null) {
            currentName = info.versionName.ifEmpty { WebModule.VERSION }
            currentCode = info.versionCode
        } else {
            currentName = WebModule.VERSION
            currentCode = CURRENT_CODE
        }
    }

    private fun persistQueue() {
        val l = latest ?: return
        val apk = verified ?: return
        File(core.paths.state, "ota-queue").writeText(
            JSONObject().put("versionName", l.versionName).put("versionCode", l.versionCode)
                .put("sha256", l.sha256).put("assetName", l.assetName)
                .put("publishedAt", l.publishedAt).put("notes", l.notes)
                .put("apk", apk.absolutePath).toString(),
        )
    }

    private fun restoreQueue() {
        val f = File(core.paths.state, "ota-queue")
        if (!f.exists()) return
        try {
            val o = JSONObject(f.readText())
            val apk = File(o.optString("apk"))
            val parsed = OtaPolicy.parseLatest(o.toString()) ?: return
            if (!apk.isFile || !OtaPolicy.sha256Matches(apk, parsed.sha256)) {
                f.delete(); return
            }
            latest = parsed
            verified = apk
            if (OtaPolicy.newer(currentCode, parsed.versionCode)) {
                set("queued_for_park", 100)
                armHold()
            } else f.delete()
        } catch (_: Throwable) {
            f.delete()
        }
    }

    private fun notifyIfUpdated() {
        val pending = File(core.paths.state, "ota-pending")
        if (!pending.exists()) return
        val want = pending.readText().trim()
        pending.delete()
        File(core.paths.state, "ota-queue").delete()
        if (want.isNotEmpty() && (currentName == want || currentName == WebModule.VERSION)) {
            val text = "Shomer עודכן לגרסה $currentName"
            log("updated", "core", true, text)
            core.notifier?.takeIf { it.ready }?.send(text)
            set("up_to_date", 100, text)
        }
    }

    private fun set(next: String, pct: Int, msg: String = OtaPolicy.statusMessage(next, latest?.versionName ?: "")) {
        state = next
        progress = pct
        message = msg
    }

    private fun fail(source: String, t: Throwable) {
        val raw = t.message ?: t.javaClass.simpleName
        val msg = OtaConf.redact(raw, conf.token()).take(120)
        set("failed", 0, msg)
        Log.w(TAG, "failed: $msg")
        log("failed", source, false, msg)
        core.notifier?.takeIf { it.ready }?.send("עדכון Shomer נכשל: $msg")
    }

    private fun tellTelegramCheck() {
        val n = core.notifier?.takeIf { it.ready } ?: return
        val l = latest
        if (state == "failed") n.send(message)
        else if (l != null && OtaPolicy.newer(currentCode, l.versionCode)) {
            val text = "מותקן: $currentName\nזמין: ${l.versionName}\n${l.notes}\nלהתקין עכשיו?"
            core.telegram?.offerUpdate(text) ?: n.send(text)
        } else n.send("Shomer $currentName מעודכן")
    }

    private fun log(event: String, source: String, ok: Boolean, detail: String) {
        try { core.activity.append("ota_$event", source, detail = detail, ok = ok) } catch (_: Throwable) {}
        Log.i(TAG, "$event $source $detail")
    }

    companion object {
        private const val TAG = "Ota"
        const val CURRENT_CODE = 25
    }
}
