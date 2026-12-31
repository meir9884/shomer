package com.shomer.core.web

import com.shomer.core.Core
import com.shomer.core.Log
import com.shomer.core.Module
import com.shomer.core.ModuleHost
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/**
 * The dashboard and API on port 8090. Small and bounded: 4 worker threads from the start
 * (a clip download must not sit in front of /api/status), a short queue, 10 s read timeouts,
 * capped request sizes. The page itself is read straight from the APK,
 * so there is nothing to unpack or keep in sync on disk.
 */
class WebModule : Module {
    override val id = "web"
    override val essential = true

    private var core: Core? = null
    private var server: ServerSocket? = null
    /** The internet tunnel's own door (localhost only): everything through it counts as remote. */
    private var tunnelServer: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var pool: ThreadPoolExecutor? = null
    private lateinit var auth: Auth
    private lateinit var bio: com.shomer.core.web.WebAuthn
    private var live: com.shomer.core.stream.LiveHub? = null
    private lateinit var departure: DepartureReminder
    private lateinit var updates: UpdateInbox
    private var served = 0L

    override fun start(core: Core) {
        this.core = core
        updates = UpdateInbox(core.paths.state)
        departure = DepartureReminder {
            core.notifier?.takeIf { it.ready }?.send("יוצאים בעוד 10 דקות. אפשר לפתוח את לוח הרכב ולבחור מצב מיזוג. המזגן לא הופעל אוטומטית.")
        }
        auth = Auth(core.paths.tokenFile, core.paths.pinFile, sessionsFile = java.io.File(core.paths.state, "sessions"))
        bio = com.shomer.core.web.WebAuthn(
            java.io.File(core.paths.state, "webauthn"),
            java.io.File(core.paths.state, "webauthn.conf"),
        )
        live = com.shomer.core.stream.LiveHub(core).also { it.start() }
        // One pm read at start; later /api/status polls use the 60 s cache.
        Thread({
            try { com.shomer.core.vehicle.BydVoiceAssistant.refresh() } catch (_: Throwable) {}
        }, "vr-cache").apply { isDaemon = true; start() }
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(PORT), 16)
        server = s
        // core == max: ThreadPoolExecutor otherwise keeps a single worker until the queue is full,
        // so one 77 MB download would stall every dashboard call behind it.
        pool = ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16), ModuleHost.named("web-worker"))
            .apply { allowCoreThreadTimeOut(true) }
        acceptThread = Thread({ acceptLoop(s, false) }, "mod-web").apply { isDaemon = true; start() }
        val t = ServerSocket()
        t.reuseAddress = true
        // IPv4 only: DiLink's getLoopbackAddress() is ::1, but zrok, cloudflared and the relay dial 127.0.0.1:8081.
        t.bind(InetSocketAddress(TUNNEL_LOOPBACK, TUNNEL_PORT), 16)
        tunnelServer = t
        Thread({ acceptLoop(t, true) }, "mod-web-tunnel").apply { isDaemon = true; start() }
    }

    override fun stop() {
        if (::departure.isInitialized) departure.close()
        try { server?.close() } catch (_: Exception) {}
        try { tunnelServer?.close() } catch (_: Exception) {}
        tunnelServer = null
        live?.stop(); live = null
        pool?.shutdownNow()
        server = null; pool = null; acceptThread = null
    }

    override fun detail() = "פורט $PORT · $served בקשות"

    private fun acceptLoop(s: ServerSocket, tunnel: Boolean) {
        while (!s.isClosed) {
            val c = try { s.accept() } catch (_: Exception) { break }
            try {
                pool?.execute { serve(c, tunnel) } ?: c.close()
            } catch (_: RejectedExecutionException) {
                c.close() // busy: drop rather than queue without limit
            }
        }
    }

    private fun serve(c: Socket, tunnel: Boolean) {
        var hold = false
        try {
            c.soTimeout = 10_000
            val remoteHost = if (tunnel) Auth.TUNNEL else c.inetAddress.hostAddress ?: ""
            val inp = java.io.BufferedInputStream(c.getInputStream())
            val parsed = Http.parse(inp, remoteHost)
            if (parsed.path == "/api/live" && parsed.headers["upgrade"]?.equals("websocket", true) == true) {
                val req = parsed.request()
                if (!auth.allowed(req)) {
                    Http.write(c.getOutputStream(), Response.error(401, "נדרשת התחברות"))
                    return
                }
                val key = req.header("sec-websocket-key")
                if (key.isNullOrBlank()) {
                    Http.write(c.getOutputStream(), Response.error(400, "bad request"))
                    return
                }
                hold = true
                Thread({
                    try { live?.serve(c, key) } finally { try { c.close() } catch (_: Exception) {} }
                }, "live-viewer").apply { isDaemon = true; start() }
                return
            }
            val resp = try {
                if (parsed.method == "POST" && parsed.path == "/api/ota/upload") {
                    c.soTimeout = 120_000
                    handleOtaUpload(parsed, inp)
                } else {
                    val limit = Http.bodyLimit(parsed.method, parsed.path)
                    if (parsed.contentLength < 0 || parsed.contentLength > limit) throw Http.BadRequest("body too large")
                    val body = ByteArray(parsed.contentLength)
                    var off = 0
                    while (off < parsed.contentLength) {
                        val n = inp.read(body, off, parsed.contentLength - off)
                        if (n < 0) throw Http.BadRequest("short body")
                        off += n
                    }
                    handle(parsed.request(body))
                }
            } catch (e: Http.BadRequest) {
                Response.error(400, e.message ?: "bad request")
            } catch (t: Throwable) {
                Log.w(TAG, "request failed", t)
                Response.error(500, "שגיאה פנימית")
            }
            served++
            try { Http.write(c.getOutputStream(), resp) } catch (_: Exception) {}
        } catch (e: Http.BadRequest) {
            try { Http.write(c.getOutputStream(), Response.error(400, e.message ?: "bad request")) } catch (_: Exception) {}
        } catch (t: Throwable) {
            Log.w(TAG, "request failed", t)
        } finally {
            if (!hold) try { c.close() } catch (_: Exception) {}
        }
    }

    private fun handle(r: Request): Response {
        val core = core ?: return Response.error(503, "לא מוכן")
        return when {
            r.method == "GET" && !r.path.startsWith("/api/") -> asset(core, r.path)

            r.path == "/api/session" -> {
                val signed = auth.allowed(r)
                Response.json(
                    JSONObject().put("signedIn", signed).put("hasPin", auth.hasPin).put("shomer", true)
                        .put("https", BioGate.https(auth.isRemote(r), r.header("x-forwarded-proto")))
                        .put("bio", if (::bio.isInitialized) bio.enabled else false).toString(),
                    headers = if (signed) auth.renewCookie(r)?.let { mapOf("Set-Cookie" to it) } ?: emptyMap() else emptyMap(),
                )
            }

            r.path == "/api/login" && r.method == "POST" && auth.isRemote(r) -> {
                val b = jsonBody(r)
                val tg = core.notifier
                when {
                    tg == null || !tg.ready -> Response.error(403, "כניסה מרחוק דורשת טלגרם מחובר. חברו אותו קודם מהבית.")
                    !auth.limiter.mayTry() -> Response.error(429, "יותר מדי ניסיונות. נסו שוב בעוד ${auth.limiter.waitSeconds()} שניות")
                    b.optString("code").isNotEmpty() -> {
                        val id = auth.remoteLogin(b.optString("code"), SessionStore.deviceLabel(r.header("user-agent")))
                        if (id != null) {
                            tg.send("🌐 נכנסו ל-Shomer מרחוק (${r.header("x-forwarded-for")?.substringBefore(',')?.trim() ?: "?"}). אם זה לא אתה — כבה גישה מרחוק ב-/remote_off.")
                            Response.json("{\"ok\":true}", headers = mapOf("Set-Cookie" to auth.cookieHeader(id, remote = true)))
                        } else Response.error(401, "הקוד מטלגרם שגוי או שפג תוקפו")
                    }
                    auth.checkPin(b.optString("pin")) -> {
                        tg.send("🔑 קוד כניסה מרחוק ל-Shomer: ${auth.newRemoteCode()}\nתקף ל-5 דקות. אם לא ניסית להיכנס — מישהו יודע את הקוד שלך.")
                        Response(401, "application/json; charset=utf-8", "{\"need\":\"code\",\"error\":\"שלחתי קוד לטלגרם\"}".toByteArray())
                    }
                    else -> Response.error(401, "קוד שגוי")
                }
            }

            r.path == "/api/login" && r.method == "POST" -> {
                val pin = jsonBody(r).optString("pin")
                val id = auth.login(pin, SessionStore.deviceLabel(r.header("user-agent")))
                if (id != null) Response.json("{\"ok\":true}", headers = mapOf("Set-Cookie" to auth.cookieHeader(id)))
                else if (!auth.limiter.mayTry()) Response.error(429, "יותר מדי ניסיונות. נסו שוב בעוד ${auth.limiter.waitSeconds()} שניות")
                else Response.error(401, "קוד שגוי")
            }

            // The car app opens the full dashboard on the head unit without a PIN.
            r.path == "/api/session/screen" && r.method == "POST" ->
                if (!auth.isAppCall(r)) Response.error(403, "רק מהמסך ברכב")
                else Response.json(JSONObject().put("ok", true).put("id", auth.screenSession()).toString())

            // Setting the PIN is only possible from the app in the car.
            r.path == "/api/pin" && r.method == "POST" ->
                if (!auth.isAppCall(r)) Response.error(403, "אפשר לקבוע קוד רק מהמסך ברכב")
                else if (auth.setPin(jsonBody(r).optString("pin"))) Response.json("{\"ok\":true}")
                else Response.error(400, "הקוד צריך להיות 4 עד 8 ספרות")

            r.method != "GET" && r.path != "/api/login" && r.path != "/api/pin" && !auth.browserWrite(r) ->
                Response.error(403, "בקשה לא תקינה")

            r.path == "/api/logout" && r.method == "POST" -> {
                auth.logout(r)
                Response.json("{\"ok\":true}")
            }

            !auth.allowed(r) -> Response.error(401, "נדרשת התחברות")

            r.path == "/api/power/check" && r.method == "POST" -> {
                val sample = if (core.safeMode) null else core.readPowerCheck()
                if (sample == null) return Response.error(503, "לא התקבלה קריאה יציבה מהרכב")
                Response.json(JSONObject().put("power", sample.power.name)
                    .put("gear", sample.gear?.label ?: JSONObject.NULL)
                    .put("speed", sample.speed ?: JSONObject.NULL)
                    .put("ready", sample.ready).toString(), headers = mapOf("Cache-Control" to "no-store"))
            }

            r.path.startsWith("/api/update/") -> {
                val local = r.remote == "127.0.0.1" && auth.isAppCall(r)
                updates.handle(r, local) {
                    !core.safeMode && !core.paths.stopFlag.exists()
                }
            }

            r.path == "/api/ota" && r.method == "GET" -> {
                val ota = core.ota ?: return Response.error(409, "עדכון מרחוק לא פעיל")
                Response.json(ota.snapshot().toString(), headers = mapOf("Cache-Control" to "no-store"))
            }

            r.path == "/api/ota/gate" && r.method == "GET" -> {
                val ota = core.ota ?: return Response.error(409, "עדכון מרחוק לא פעיל")
                Response.json(ota.gateJson().toString(), headers = mapOf("Cache-Control" to "no-store"))
            }

            r.path == "/api/ota/check" && r.method == "POST" -> {
                val ota = core.ota ?: return Response.error(409, "עדכון מרחוק לא פעיל")
                ota.check(auth.source(r))
                Response.json(ota.snapshot().put("ok", true).toString())
            }

            r.path == "/api/ota/install" && r.method == "POST" -> {
                val ota = core.ota ?: return Response.error(409, "עדכון מרחוק לא פעיל")
                val force = jsonBody(r).optBoolean("force")
                ota.install(auth.source(r), force)
                Response.json(ota.snapshot().put("ok", true).toString())
            }

            r.path == "/api/ota/conf" && r.method == "POST" -> {
                val ota = core.ota ?: return Response.error(409, "עדכון מרחוק לא פעיל")
                val b = jsonBody(r)
                ota.saveConf(
                    if (b.has("feed")) b.optString("feed") else null,
                    b.optString("token").ifEmpty { null },
                    b.optBoolean("clearToken"),
                )
                Response.json(ota.snapshot().put("ok", true).toString())
            }

            r.path == "/api/system/vr-assistant" && r.method == "POST" -> {
                val b = jsonBody(r)
                if (!b.has("enabled")) return Response.error(400, "חסר enabled")
                val result = com.shomer.core.vehicle.BydVoiceAssistant.setEnabled(b.optBoolean("enabled"))
                try {
                    core.activity.append(
                        "vr_assistant",
                        auth.source(r),
                        detail = result.detail.ifBlank { if (result.enabled) "המסייע הקולי הודלק" else "המסייע הקולי כובה" },
                        ok = result.ok,
                    )
                } catch (_: Throwable) {}
                if (result.ok) Response.json(result.json().toString())
                else Response.json(result.json().toString(), status = 409)
            }

            r.path == "/api/status" -> Response.json(status(core).toString())

            r.path == "/api/vehicle" -> Response.json(vehicle(core).toString(), headers = mapOf("Cache-Control" to "no-store"))

            // What the app saw while the core was down (boot, failed starts): into the same log.
            r.path == "/api/applog" && r.method == "POST" -> {
                if (!auth.isAppCall(r)) return Response.error(403, "מהאפליקציה בלבד")
                jsonBody(r).optString("text").lines().filter { it.isNotBlank() }.takeLast(200).forEach { Log.i("App", it.take(300)) }
                Response.json("{\"ok\":true}")
            }

            r.path == "/api/autostart" && r.method == "POST" -> {
                if (!auth.isAppCall(r)) return Response.error(403, "רק מהמסך ברכב")
                core.autostart.asked()
                Response.json("{\"ok\":true}")
            }

            r.path == "/api/cloudlog" && r.method == "GET" -> {
                val c = core.cloudLog ?: return Response.error(409, "היומן בענן לא פעיל")
                Response.json(c.snapshot().toString(), headers = mapOf("Cache-Control" to "no-store"))
            }

            r.path == "/api/cloudlog" && r.method == "POST" -> {
                val c = core.cloudLog ?: return Response.error(409, "היומן בענן לא פעיל")
                val b = jsonBody(r)
                if (b.has("token") && !c.setToken(b.optString("token"))) return Response.error(400, "הטוקן לא נראה תקין")
                Response.json(c.sendNow().toString())
            }

            r.path == "/api/location" && r.method == "POST" -> {
                if (!auth.isAppCall(r)) return Response.error(403, "מיקום מהאפליקציה בלבד")
                val b = jsonBody(r)
                val fix = com.shomer.core.vehicle.LocationIngest.parse(
                    b.optDouble("lat", Double.NaN),
                    b.optDouble("lon", Double.NaN),
                    b.optInt("speedKmh"),
                    b.optInt("acc", 99),
                    b.optLong("at", System.currentTimeMillis()),
                ) ?: return Response.error(400, "מיקום לא תקין")
                com.shomer.core.vehicle.LocationModule.accept(core, fix)
                Response.json("{\"ok\":true}")
            }

            r.path.startsWith("/api/recorder/") && r.method == "POST" -> {
                val rec = core.recorder ?: return Response.error(409, "ההקלטה לא פעילה")
                when (r.path) {
                    "/api/recorder/save" -> Response.json(JSONObject().put("ok", true).put("message", rec.saveClip()).toString())
                    "/api/recorder/cameras" -> {
                        val b = jsonBody(r)
                        if (!b.has("on")) return Response.error(400, "חסר מצב")
                        rec.setCameras(b.optBoolean("on"))
                        core.activity.append("control", auth.source(r), detail = if (b.optBoolean("on")) "המצלמות הופעלו" else "המצלמות כובו")
                        Response.json(JSONObject().put("ok", true).put("cameras", rec.cameras).toString())
                    }
                    "/api/recorder/audio" -> { rec.setAudio(jsonBody(r).optBoolean("on")); Response.json("{\"ok\":true}") }
                    "/api/recorder/quality" -> {
                        val b = jsonBody(r)
                        rec.setQuality(
                            if (b.has("fps")) b.optInt("fps") else null,
                            if (b.has("mbps")) b.optInt("mbps") else null,
                            if (b.has("segment")) b.optInt("segment") else null,
                        )
                        Response.json("{\"ok\":true}")
                    }
                    "/api/recorder/storage" -> {
                        // POST {} reads; maxGb / keepDays change the limits.
                        val b = jsonBody(r)
                        if (b.has("maxGb") || b.has("keepDays") || b.has("protectSaved"))
                            rec.setRetention(
                                if (b.has("maxGb")) b.optInt("maxGb") else null,
                                if (b.has("keepDays")) b.optInt("keepDays") else null,
                                if (b.has("protectSaved")) b.optBoolean("protectSaved") else null,
                            )
                        Response.json((rec.storageInfo() ?: JSONObject()).toString())
                    }
                    // The camera page on the car's own screen; the phone has its own stream.
                    "/api/recorder/panel" -> {
                        if (auth.isRemote(r)) return Response.error(403, "רק במסך הרכב")
                        val b = jsonBody(r)
                        val view = if (!b.has("cam")) null else com.shomer.core.camera.PanelView.of(b.optString("cam"),
                            b.optDouble("x"), b.optDouble("y"), b.optDouble("w"), b.optDouble("h"), b.optBoolean("mirror"), b.optBoolean("flat"))
                        Response.json(JSONObject().put("frames", rec.panel(if (b.has("on")) b.optBoolean("on") else null, view)).toString())
                    }
                    "/api/recorder/reverse" -> { rec.setReverseView(jsonBody(r).optBoolean("on")); Response.json("{\"ok\":true}") }
                    "/api/recorder/window" -> {
                        val b = jsonBody(r)
                        fun num(k: String) = if (b.has(k)) b.optInt(k) else null
                        rec.setViewWindow(b.optString("size").ifEmpty { null }, b.optString("place").ifEmpty { null }, num("x"), num("y"))
                        if (b.optBoolean("try") && !rec.tryView()) return Response.error(409, "אפשר לנסות רק כשהרכב דולק ב־P והמצלמות של Shomer פועלות")
                        Response.json("{\"ok\":true}")
                    }
                    "/api/recorder/views" -> {
                        val b = jsonBody(r)
                        rec.setViews(
                            if (b.has("reverse")) b.optBoolean("reverse") else null,
                            b.optString("signal").takeIf { it.isNotEmpty() },
                            if (b.has("sensors")) b.optBoolean("sensors") else null,
                            if (b.has("guides")) b.optBoolean("guides") else null,
                        )
                        Response.json("{\"ok\":true}")
                    }
                    else -> Response.error(404, "לא נמצא")
                }
            }

            r.path == "/api/sessions" && r.method == "GET" -> {
                val cur = auth.sessions.current(r.cookie(Auth.COOKIE))
                val arr = JSONArray()
                for (s in auth.sessions.list()) {
                    arr.put(JSONObject().put("id", s.sid).put("label", s.label)
                        .put("created", s.created).put("lastSeen", s.lastSeen).put("expires", s.expires)
                        .put("remote", s.remote).put("current", s.sid == cur?.sid))
                }
                Response.json(JSONObject().put("devices", arr).toString())
            }

            r.path == "/api/sessions/revoke" && r.method == "POST" -> {
                val id = jsonBody(r).optString("id")
                if (id.isEmpty() || !auth.sessions.revoke(id)) Response.error(404, "המכשיר לא נמצא")
                else Response.json("{\"ok\":true}")
            }

            r.path == "/api/sessions/revoke-all" && r.method == "POST" -> {
                auth.sessions.revokeAll()
                Response.json("{\"ok\":true}")
            }

            r.path == "/api/bio" && r.method == "GET" -> {
                val https = BioGate.https(auth.isRemote(r), null)
                val hint = if (BioGate.lanExplains(bio.enabled, https))
                    "אישור ביומטרי דורש HTTPS. ברשת הביתית השליטה ממשיכה לעבוד בלי Face ID." else ""
                Response.json(bio.snapshotJson().dropLast(1) + ",\"https\":$https,\"lanHint\":${JSONObject.quote(hint)}}")
            }

            r.path == "/api/bio" && r.method == "POST" -> {
                val b = jsonBody(r)
                if (b.has("enabled")) bio.setEnabled(b.optBoolean("enabled"))
                if (b.optBoolean("clear")) bio.clear()
                Response.json(bio.snapshotJson().dropLast(1) + ",\"ok\":true}")
            }

            r.path == "/api/bio/register/options" && r.method == "POST" -> {
                val https = BioGate.https(auth.isRemote(r), null)
                if (!https) Response.error(400, "אישור ביומטרי דורש HTTPS. פתחו את הכתובת המרוחקת.")
                else Response.json(bio.registerOptionsJson(WebAuthn.rpIdOf(r.header("host")), WebAuthn.originOf(true, r.header("host"))))
            }

            r.path == "/api/bio/register" && r.method == "POST" -> {
                val https = BioGate.https(auth.isRemote(r), null)
                if (!https) Response.error(400, "אישור ביומטרי דורש HTTPS")
                else {
                    val b = jsonBody(r)
                    val ok = try {
                        bio.register(
                            WebAuthn.unb64url(b.optString("clientDataJSON")),
                            WebAuthn.unb64url(b.optString("attestationObject")),
                            WebAuthn.rpIdOf(r.header("host")),
                            WebAuthn.originOf(true, r.header("host")),
                            SessionStore.deviceLabel(r.header("user-agent")),
                        )
                    } catch (_: Exception) { false }
                    if (ok) Response.json("{\"ok\":true}") else Response.error(400, "הרישום הביומטרי נכשל")
                }
            }

            r.path == "/api/bio/assert/options" && r.method == "POST" -> {
                val https = BioGate.https(auth.isRemote(r), null)
                if (!https) Response.error(400, "אישור ביומטרי דורש HTTPS")
                else Response.json(bio.assertOptionsJson(WebAuthn.rpIdOf(r.header("host"))))
            }

            r.path == "/api/parked" && r.method == "GET" -> {
                val p = core.parked ?: return Response.error(409, "לא פעיל")
                Response.json(JSONObject().put("hold", p.conf.hold).put("holdState", p.lastHold).put("wifiKeepalive", p.conf.wifiKeepalive).put("cellKeepalive", p.conf.cellKeepalive)
                    .put("keepUsbPower", p.conf.keepUsbPower)
                    .put("wifi", p.lastWifi).put("cell", p.lastCell).put("probe", p.lastProbe).toString())
            }

            r.path == "/api/parked" && r.method == "POST" -> {
                val p = core.parked ?: return Response.error(409, "לא פעיל")
                val b = jsonBody(r)
                p.save(p.conf.copy(
                    wifiKeepalive = b.optBoolean("wifiKeepalive", p.conf.wifiKeepalive),
                    cellKeepalive = b.optBoolean("cellKeepalive", p.conf.cellKeepalive),
                    hold = b.optBoolean("hold", p.conf.hold),
                    keepUsbPower = b.optBoolean("keepUsbPower", p.conf.keepUsbPower),
                ))
                Response.json("{\"ok\":true}")
            }

            r.path == "/api/departure" && r.method in setOf("GET", "POST") -> {
                if (r.method == "POST") {
                    val at = jsonBody(r).optLong("at", -1L)
                    if (at != 0L && core.notifier?.ready != true)
                        return Response.error(409, "יש לחבר את טלגרם לפני הגדרת תזכורת")
                    if (!departure.replace(at)) return Response.error(400, "בחרו זמן תזכורת ביממה הקרובה")
                }
                Response.json(JSONObject().put("at", departure.due).put("ready", core.notifier?.ready == true).toString())
            }

            r.path == "/api/control" && r.method == "POST" -> {
                val b = jsonBody(r)
                val action = b.optString("action")
                val https = BioGate.https(auth.isRemote(r), null)
                if (BioGate.required(bio.enabled, https, action)) {
                    val a = b.optJSONObject("bio")
                    val ok = a != null && try {
                        bio.verify(
                            WebAuthn.unb64url(a.optString("clientDataJSON")),
                            WebAuthn.unb64url(a.optString("authenticatorData")),
                            WebAuthn.unb64url(a.optString("signature")),
                            a.optString("id"),
                            WebAuthn.rpIdOf(r.header("host")),
                            WebAuthn.originOf(true, r.header("host")),
                        )
                    } catch (_: Exception) { false }
                    if (!ok) return Response(401, "application/json; charset=utf-8",
                        "{\"need\":\"bio\",\"error\":\"צריך לאשר עם Face ID או טביעת אצבע\"}".toByteArray())
                }
                val src = auth.source(r)
                val res = core.controls.run(action, b.optInt("value"), inCar = !auth.isRemote(r))
                val ev = when (action) { "lock" -> "manual_lock"; "unlock" -> "manual_unlock"; else -> "control" }
                try { core.activity.append(ev, src, detail = res.message, ok = res.ok) } catch (_: Throwable) {}
                if (res.ok) Response.json(JSONObject().put("ok", true).put("message", res.message).toString())
                else Response.error(409, res.message)
            }

            r.path == "/api/parks" -> Response.json((core.trips?.parks() ?: JSONObject()).toString())

            r.path == "/api/trips" -> Response.json((core.trips?.history() ?: JSONObject()).toString())

            r.path == "/api/energy" && r.method == "POST" -> {
                val b = jsonBody(r)
                core.trips?.setConf(b.optDouble("battery_kwh").takeIf { !it.isNaN() }, b.optDouble("price_kwh").takeIf { !it.isNaN() })
                Response.json("{\"ok\":true}")
            }

            r.path == "/api/rules" && r.method == "GET" -> Response.json(JSONObject().put("rules", core.automations?.list() ?: JSONArray()).toString())

            r.path == "/api/rules" && r.method == "POST" -> {
                val a = core.automations ?: return Response.error(409, "מודול האוטומציות לא פעיל")
                val n = a.save(jsonBody(r).optJSONArray("rules") ?: JSONArray())
                Response.json(JSONObject().put("ok", true).put("count", n).toString())
            }

            r.path == "/api/logs" -> {
                val f = java.io.File(core.paths.logs, "core.log")
                val lines = try { f.readLines().takeLast(400) } catch (_: Throwable) { emptyList() }
                Response.json(JSONObject().put("lines", JSONArray(lines)).toString())
            }

            r.path == "/api/access" && r.method == "GET" -> {
                val a = core.access ?: return Response.error(409, "מודול הגישה לא פעיל")
                Response.json(a.snapshot().toString())
            }

            r.path == "/api/access/bluetooth" && r.method == "POST" -> {
                val a = core.access ?: return Response.error(409, "מודול הגישה לא פעיל")
                val ok = a.enableBluetooth()
                Response.json(a.snapshot().put("ok", ok).toString())
            }

            r.path == "/api/access/connect" && r.method == "POST" -> {
                val a = core.access ?: return Response.error(409, "מודול הגישה לא פעיל")
                val b = jsonBody(r)
                accessConnect(a, b.optString("address").ifBlank { b.optString("mac") })
            }

            r.path == "/api/access" && r.method == "POST" -> {
                val a = core.access ?: return Response.error(409, "מודול הגישה לא פעיל")
                val b = jsonBody(r)
                if (b.optString("action") == "connect" || b.has("connect")) {
                    val addr = b.optString("address").ifBlank { b.optString("mac") }.ifBlank { b.optString("connect") }
                    return accessConnect(a, addr)
                }
                if (b.optBoolean("enableBluetooth") || b.optBoolean("bluetooth")) a.enableBluetooth()
                var note: String? = null
                when (b.optString("calibrate")) {
                    "near", "away" -> {
                        val res = a.calibrate(b.optString("calibrate"), b.optString("address").ifBlank { null })
                        if (!res.ok) return Response.error(409, res.message)
                        note = res.message
                    }
                    else -> {}
                }
                if (b.optBoolean("safeZoneHere") && !a.setSafeZoneHere()) return Response.error(409, "אין מיקום ידוע של הרכב")
                val touch = b.has("autoLock") || b.has("autoUnlock") || b.has("near") || b.has("away") ||
                    b.has("keyLock") || b.has("keyUnlock") || b.has("safeZoneEnabled") ||
                    b.has("addPhone") || b.has("removePhone") || b.has("togglePhone") || b.has("savedPhones") ||
                    b.has("keepBluetoothParked") || b.has("approachMirrors") || b.has("leaveMirrors")
                var warn: String? = null
                if (touch) warn = a.apply(b)
                else if (!b.has("calibrate") && !b.optBoolean("safeZoneHere") &&
                    !b.optBoolean("enableBluetooth") && !b.optBoolean("bluetooth")) warn = a.apply(b)
                val snap = a.snapshot().put("ok", true)
                if (note != null) snap.put("message", note)
                if (warn != null) snap.put("thresholdWarning", warn).put("message", warn)
                Response.json(snap.toString())
            }

            r.path == "/api/activity" && r.method == "GET" -> {
                val filter = r.query["filter"] ?: "all"
                val arr = JSONArray()
                for (line in core.activity.lines()) {
                    val o = try { JSONObject(line) } catch (_: Throwable) { continue }
                    if (com.shomer.core.access.ActivityLog.matches(o.optString("event"), filter)) arr.put(o)
                }
                Response.json(JSONObject().put("entries", arr).put("rev", core.activity.rev).toString())
            }

            r.path == "/api/activity/clear" && r.method == "POST" -> {
                core.activity.clear()
                Response.json("{\"ok\":true}")
            }

            r.path == "/api/remote" && r.method == "GET" -> {
                val t = core.remote ?: return Response.error(409, "לא פעיל")
                Response.json(remoteSnapshot(core, t).toString())
            }

            // Authenticated owner may switch zrok/Cloudflare from the car, LAN, or the phone over the tunnel.
            r.path == "/api/remote" && r.method == "POST" -> {
                val t = core.remote ?: return Response.error(409, "לא פעיל")
                val b = jsonBody(r)
                if (b.optBoolean("enabled") && core.notifier?.ready != true) return Response.error(400, "קודם לחבר טלגרם: בלעדיו אין כניסה מרחוק")
                if (b.has("provider") && com.shomer.core.remote.RemoteConf.validProvider(b.optString("provider")) == null)
                    return Response.error(400, "ספק לא מוכר")
                if (b.has("cfMode") && com.shomer.core.remote.RemoteConf.validCfMode(b.optString("cfMode")) == null)
                    return Response.error(400, "מצב Cloudflare לא מוכר")
                val token = b.optString("token")
                if (token.isNotEmpty() && com.shomer.core.remote.RemoteConf.validZrokToken(token) == null)
                    return Response.error(400, "טוקן zrok לא תקין")
                val cfToken = b.optString("cfToken")
                if (cfToken.isNotEmpty() && com.shomer.core.remote.RemoteConf.validCfToken(cfToken) == null)
                    return Response.error(400, "טוקן Cloudflare לא תקין")
                t.set(
                    if (b.has("enabled")) b.optBoolean("enabled") else null,
                    token.ifEmpty { null },
                    b.optBoolean("clearToken"),
                    b.optString("provider").ifEmpty { null },
                    cfToken.ifEmpty { null },
                    if (b.has("cfUrl")) b.optString("cfUrl") else null,
                    b.optString("cfMode").ifEmpty { null },
                    b.optBoolean("clearCfToken"),
                    b.has("cfUrl") && b.optString("cfUrl").isBlank(),
                )
                Response.json(remoteSnapshot(core, t).put("ok", true).toString())
            }

            r.path == "/api/climate" -> Response.json(core.controls.climate().toString())

            r.path == "/api/sentry" && r.method == "POST" -> {
                val rec = core.recorder ?: return Response.error(409, "ההקלטה לא פעילה")
                val b = jsonBody(r)
                if (b.has("on")) rec.setSentry(b.optBoolean("on"))
                fun opt(k: String) = if (b.has(k)) b.optInt(k) else null
                rec.setSentrySettings(opt("minSoc"), opt("pre"), opt("post"))
                if (b.has("schedule")) rec.setSentrySchedule(b.optString("schedule"))
                Response.json("{\"ok\":true}")
            }

            r.path == "/api/snapshot" -> {
                val rec = core.recorder ?: return Response.error(409, "המצלמות לא פעילות")
                val latch = java.util.concurrent.CountDownLatch(1)
                var jpg: ByteArray? = null
                rec.snapshot { jpg = it; latch.countDown() }
                latch.await(6, java.util.concurrent.TimeUnit.SECONDS)
                val bytes = jpg ?: return Response.error(503, "המצלמות לא פעילות עכשיו")
                Response(200, "image/jpeg", bytes, mapOf("Cache-Control" to "no-store"))
            }

            r.path == "/api/library" -> {
                val lib = libraryOf(core) ?: return Response.error(409, "אין גישה להקלטות עכשיו")
                Response.json(lib.list().toString())
            }

            r.path == "/api/photos" -> {
                val lib = libraryOf(core) ?: return Response.error(409, "אין גישה להקלטות עכשיו")
                Response.json(JSONObject().put("photos", lib.photos()).toString())
            }

            r.path == "/api/photo" -> {
                val lib = libraryOf(core) ?: return Response.error(409, "אין גישה להקלטות עכשיו")
                val id = r.query["f"] ?: ""
                val f = lib.photo(id, r.query["s"]) ?: return Response.error(404, "לא נמצא")
                if (sdHeldWhileParked(core, f)) return Response.error(409, "כרטיס ה-SD לא זמין בחניה")
                Response(200, "image/jpeg", f.readBytes(), mapOf("Cache-Control" to "no-store"))
            }

            r.path == "/api/thumb" -> {
                val id = r.query["f"] ?: ""
                if (!Library.ID.matches(id)) return Response.error(404, "לא נמצא")
                val thumbs = Thumbs(java.io.File(core.paths.root, "thumbs"))
                val jpg = thumbs.cached(id) ?: run {
                    val f = libraryOf(core)?.file(id, storage = r.query["s"]) ?: return Response.error(404, "לא נמצא")
                    if (sdHeldWhileParked(core, f)) return Response.error(409, "כרטיס ה-SD לא זמין בחניה")
                    if (core.health.value.level == com.shomer.core.health.Level.CRITICAL) null else thumbs.make(id, f)
                } ?: return Response.error(503, "אין תמונה עכשיו")
                Response(200, "image/jpeg", jpg, mapOf("Cache-Control" to "private, max-age=604800"))
            }

            r.path == "/api/video" || r.path == "/api/videodata" -> {
                val lib = libraryOf(core) ?: return Response.error(409, "אין גישה להקלטות עכשיו")
                val id = r.query["f"] ?: ""
                val storage = r.query["s"]
                if (r.path == "/api/videodata") {
                    val f = lib.playable(id, ".jsonl", storage) ?: return Response.error(404, "אין נתונים")
                    if (sdHeldWhileParked(core, f)) return Response.error(409, "כרטיס ה-SD לא זמין בחניה")
                    return Response(200, "application/x-ndjson", f.readBytes().let { if (it.size > 2_000_000) it.copyOf(2_000_000) else it })
                }
                val f = lib.playable(id, storage = storage) ?: return Response.error(404, "לא נמצא")
                if (sdHeldWhileParked(core, f)) return Response.error(409, "כרטיס ה-SD לא זמין בחניה")
                Videos.response(f, id, r.header("range"), Videos.wantsDownload(r.query))
            }

            (r.path == "/api/library/keep" || r.path == "/api/library/delete") && r.method == "POST" -> {
                val lib = libraryOf(core) ?: return Response.error(409, "אין גישה להקלטות עכשיו")
                val body = jsonBody(r)
                val id = body.optString("f")
                val storage = body.optString("s").takeIf { it == "sd" || it == "internal" }
                val ok = if (r.path.endsWith("keep")) lib.keep(id, storage) else lib.delete(id, storage)
                if (ok && r.path.endsWith("keep")) core.recorder?.mirrorKept()
                if (ok) Response.json("{\"ok\":true}") else Response.error(400, "לא הצליח")
            }

            r.path == "/api/events" -> {
                val arr = JSONArray()
                core.recorder?.events(30)?.forEach { e ->
                    arr.put(JSONObject().put("name", e.name).put("t", e.t).put("cam", e.cam).put("storage", e.storage))
                }
                Response.json(JSONObject().put("events", arr).toString())
            }

            r.path == "/api/safe-reset" && r.method == "POST" -> {
                if (!auth.isAppCall(r)) Response.error(403, "יציאה ממצב בטוח רק מהמסך ברכב")
                else {
                    com.shomer.core.CrashJournal(core.paths.crashJournal).reset()
                    Response.json("{\"ok\":true}")
                }
            }

            r.path == "/api/telegram" && r.method == "POST" -> {
                val tg = core.telegram ?: return Response.error(409, "מודול הטלגרם לא פעיל")
                val b = jsonBody(r)
                if (b.optBoolean("unlink")) { tg.unlink(); return Response.json(tg.state.toString()) }
                val alertsOnly = b.has("notifyNotice") || b.has("notifyAlert") || b.has("notifyCritical") ||
                    b.has("preset") || b.has("alerts") || b.has("criticalDwellMs")
                if (alertsOnly && b.optString("token").isEmpty()) {
                    tg.setAlerts(b)
                    return Response.json(tg.state.toString())
                }
                val code = tg.setToken(b.optString("token")) ?: return Response.error(400, "הטוקן לא תקין או שאין חיבור לאינטרנט")
                if (alertsOnly) tg.setAlerts(b)
                Response.json(tg.state.put("code", code).toString())
            }

            r.path == "/api/telegram/test" && r.method == "POST" -> {
                val n = core.notifier ?: return Response.error(409, "טלגרם עוד לא מקושר")
                n.send("בדיקה מ-Shomer 👋")
                Response.json("{\"ok\":true}")
            }

            r.path == "/api/stop" && r.method == "POST" -> {
                core.paths.stopFlag.parentFile?.mkdirs()
                core.paths.stopFlag.writeText(System.currentTimeMillis().toString())
                later { core.shutdown("stopped from ${auth.source(r)}") }
                Response.json("{\"ok\":true}")
            }

            r.path == "/api/prepare-update" && r.method == "POST" && auth.isAppCall(r) -> {
                core.paths.updateFlag.writeText(System.currentTimeMillis().toString())
                later { core.shutdown("update") }
                Response.json("{\"ok\":true}")
            }

            else -> Response.error(404, "לא נמצא")
        }
    }

    private fun status(core: Core): JSONObject {
        val v = core.vehicle.value
        val h = core.health.value
        val modules = JSONArray()
        for ((mid, state, detail) in core.host.snapshot()) {
            modules.put(JSONObject().put("id", mid).put("state", state.name).put("detail", detail))
        }
        return JSONObject()
            .put("version", VERSION)
            .put("uptimeS", (System.currentTimeMillis() - core.startedAt) / 1000)
            .put("safeMode", core.safeMode)
            .put("activityRev", core.activity.rev)
            .put("lastDoor", core.activity.lastDoor?.let { try { JSONObject(it) } catch (_: Throwable) { null } })
            .put("vehicle", JSONObject().put("power", v.power.name).put("on", v.power.on)
                .put("gear", v.gear.label).put("speed", v.speedKmh))
            .put("health", JSONObject().put("level", h.level.name).put("systemCpu", h.systemCpu)
                .put("ownCpu", h.ownCpu).put("tempC", h.maxTempC).put("rssMb", h.ownRssMb))
            .put("modules", modules)
            .put("recorder", core.recorder?.let { JSONObject().put("cameras", it.cameras).put("audio", it.audioOn).put("reverseView", it.reverseViewOn)
                .put("signalView", it.views.second).put("sensorView", it.views.third).put("guides", it.guidesOn)
                .put("viewSize", it.viewWindow.size).put("viewPlace", it.viewWindow.place)
                .put("sentry", it.sentryOn).put("sentryState", it.sentryState)
                .put("sentryMinSoc", it.sentrySettings.first).put("sentryPre", it.sentrySettings.second).put("sentryPost", it.sentrySettings.third)
                .put("sentrySchedule", it.sentryScheduleText)
                .put("fps", it.quality.first).put("mbps", it.quality.second).put("segment", it.quality.third)
                .put("recording", it.recordingFile ?: JSONObject.NULL) })
            .put("telegram", core.telegram?.state)
            .put("ota", core.ota?.snapshot())
            .put("boot", core.boot.read().let { JSONObject().put("lateMin", it.lateMin).put("checkAutostart", it.confirmed != VERSION) })
            .put("location", core.location.value?.let { JSONObject().put("lat", it.lat).put("lon", it.lon).put("acc", it.accuracyM).put("at", it.at) })
            .put("car", core.stats.value.let { st -> JSONObject().put("soc", if (st.socPct.isNaN()) null else st.socPct)
                .put("evRange", st.evRangeKm).put("fuel", st.fuelPct).put("odo", if (st.odometerKm.isNaN()) null else st.odometerKm)
                .put("volt12", if (st.volt12.isNaN()) null else st.volt12).put("tyres", JSONArray(st.tyres))
                .put("charging", core.trips?.chargingNow == true) })
            .put("body", vehicle(core))
            .put("parked", core.parked?.let { JSONObject().put("hold", it.conf.hold).put("holdState", it.lastHold) })
            .put("vrAssistant", com.shomer.core.vehicle.BydVoiceAssistant.snapshot().json())
    }

    /** Streams a browser APK to disk, then verifies and installs. Never buffers the file in RAM. */
    private fun handleOtaUpload(parsed: Http.Parsed, inp: java.io.InputStream): Response {
        val core = core ?: return Response.error(503, "לא מוכן")
        val req = parsed.request()
        if (req.method != "GET" && req.path != "/api/login" && req.path != "/api/pin" && !auth.browserWrite(req))
            return Response.error(403, "בקשה לא תקינה")
        if (!auth.allowed(req)) return Response.error(401, "נדרשת התחברות")
        val ota = core.ota ?: return Response.error(409, "עדכון מרחוק לא פעיל")
        val len = parsed.contentLength.toLong()
        if (!com.shomer.core.ota.OtaUpload.sizeOk(len)) return Response.error(400, "גודל קובץ לא תקין")
        val dest = java.io.File(core.paths.updates, "upload.apk")
        return try {
            com.shomer.core.ota.OtaUpload.streamTo(inp, dest, len)
            val result = ota.installUploaded(dest, auth.source(req))
            if (result.optBoolean("ok")) Response.json(result.toString())
            else Response.json(result.toString(), status = 409)
        } catch (t: Throwable) {
            dest.delete()
            Response.error(400, t.message ?: "ההעלאה נכשלה")
        }
    }

    /** Live body + telemetry. Missing HAL answers stay omitted — never placeholder numbers. */
    private fun vehicle(core: Core): JSONObject {
        val v = core.vehicle.value
        val doors = (1..4).map { com.shomer.core.vehicle.CarHal.doorOpen(it) }
        val locked = com.shomer.core.vehicle.CarHal.driverDoor()?.let { it == 2 }
        return com.shomer.core.vehicle.VehicleSnapshot.json(
            v.power, v.gear, v.speedKmh, doors,
            com.shomer.core.vehicle.CarHal.trunkOpen(),
            locked, core.stats.value, core.trips?.chargingNow == true,
        )
    }

    private fun asset(core: Core, path: String): Response {
        val name = if (path == "/") "index.html" else path.removePrefix("/")
        if (!name.matches(Regex("(?:font/)?[a-z0-9_.-]+\\.(html|js|css|svg|json|png|webmanifest|ttf)"))) return Response.error(404, "לא נמצא")
        val bytes = try {
            ZipFile(core.apkPath).use { z ->
                val e = z.getEntry("assets/web/$name") ?: return Response.error(404, "לא נמצא")
                z.getInputStream(e).use { it.readBytes() }
            }
        } catch (t: Throwable) {
            return Response.error(500, "שגיאה בקריאת קובץ")
        }
        val type = when (name.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "js" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "ttf" -> "font/ttf"
            "webmanifest" -> "application/manifest+json"
            else -> "application/json; charset=utf-8"
        }
        return Response(200, type, bytes, mapOf("Cache-Control" to "no-cache"))
    }

    private fun jsonBody(r: Request) = try { JSONObject(r.bodyText) } catch (_: Exception) { JSONObject() }

    private fun accessConnect(a: com.shomer.core.access.AccessModule, address: String): Response {
        val res = a.connectPhone(address)
        val body = a.snapshot().put("ok", res.ok).put("message", res.message)
        if (!res.ok) body.put("error", res.message)
        return Response.json(body.toString(), if (res.ok) 200 else 409)
    }

    /** Public remote-access snapshot: provider and live state, never a token. */
    private fun remoteSnapshot(core: Core, t: com.shomer.core.remote.TunnelModule): JSONObject {
        val fallback = when (t.provider) {
            com.shomer.core.remote.RemoteConf.CLOUDFLARE ->
                if (t.cfMode == com.shomer.core.remote.RemoteConf.NAMED) t.cfUrl else null
            else -> t.name?.let { com.shomer.core.remote.ZrokUrl.fallback(it) }
        }
        return JSONObject().put("enabled", t.enabled).put("provider", t.provider)
            .put("hasToken", t.hasToken).put("hasCfToken", t.hasCfToken)
            .put("cfMode", t.cfMode).put("cfUrl", t.cfUrl ?: JSONObject.NULL)
            .put("state", t.state)
            .put("url", t.url ?: fallback).put("live", t.url != null)
            .put("telegram", core.notifier?.ready == true)
    }

    /** Internal parked files plus the card, so a clip waiting to migrate still appears. */
    private fun libraryOf(core: Core): Library? {
        val roots = core.recorder?.storageRoots?.takeIf { it.isNotEmpty() } ?: return null
        return Library(roots, core.recorder?.writing)
    }

    /** Video downloads hold a RandomAccessFile; never keep that FD on the SD card while parked. */
    private fun sdHeldWhileParked(core: Core, f: java.io.File): Boolean {
        val p = core.vehicle.value.power
        val parked = p == com.shomer.core.vehicle.Power.OFF || p == com.shomer.core.vehicle.Power.ACCESSORY
        return parked && com.shomer.core.camera.Storage.isExternalSd(f.path)
    }

    /** Runs after the response is sent. */
    private fun later(block: () -> Unit) {
        Thread({ Thread.sleep(300); block() }, "web-later").apply { isDaemon = true; start() }
    }

    companion object {
        /** Not 8080: OverDrive is built around that port and both apps run in the same car. */
        const val PORT = 8090
        const val TUNNEL_PORT = 8081
        const val VERSION = "0.42.0"
        /** Matches zrok/relay/cloudflared (`http://127.0.0.1:8081`). Not [java.net.InetAddress.getLoopbackAddress]. */
        val TUNNEL_LOOPBACK: java.net.InetAddress = java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private const val TAG = "Web"
    }
}
