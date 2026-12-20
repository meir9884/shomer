package com.shomer.core.web

import java.io.File
import java.util.UUID
import org.json.JSONObject

/** A single bounded staging slot. A browser can supply bytes, never an install command or a path. */
internal class UpdateInbox(private val dir: File) {
    private val part = File(dir, "incoming.part")
    private val ready = File(dir, "incoming.apk")
    private var id = ""
    private var total = 0L
    private var touched = 0L

    @Synchronized fun handle(r: Request, local: Boolean, parked: () -> Boolean): Response {
        fun error(msg: String) = Response.error(409, msg)
        fun ok() = Response.json("""{"ok":true}""")
        val now = System.currentTimeMillis()
        if (r.method == "GET" && local) {
            if (!parked()) return error("נדרש רכב דולק ועומד ב־P")
            if (r.path == "/api/update/check") return ok()
            if (r.path == "/api/update/file" && ready.length() in 1L..MAX &&
                now - ready.lastModified() in 0L..86400000L) {
                return Response(200, "application/octet-stream", byteArrayOf(),
                    mapOf("Cache-Control" to "no-store"), ready, 0, ready.length())
            }
            return error("אין עדכון זמין מהיממה האחרונה")
        }
        if (r.method != "POST") return Response.error(403, "גישה מוגבלת")
        if (r.path == "/api/update/begin") {
            val size = r.header("x-update-size")?.toLongOrNull() ?: 0
            if (size !in 1L..MAX) return error("גודל קובץ לא תקין")
            if (id.isNotEmpty() && now - touched in 0L..90000L) return error("העברה קודמת פעילה. נסו שוב בעוד דקה וחצי")
            if (!parked()) return error("נדרש רכב דולק ועומד ב־P")
            if (dir.usableSpace < size * 3 + 128L * 1024 * 1024) return error("אין מספיק שטח פנוי ברכב")
            part.outputStream().close()
            total = size
            touched = now
            id = UUID.randomUUID().toString()
            return Response.json(JSONObject().put("id", id).toString())
        }
        if (id.isEmpty() || r.header("x-update-id") != id || now - touched !in 0L..90000L)
            return error("ההעברה פגה")
        return when (r.path) {
            "/api/update/chunk" -> {
                val pos = part.length()
                if (r.header("x-update-offset")?.toLongOrNull() != pos || r.body.isEmpty() ||
                    pos + r.body.size > total || r.body.size > 262144) return error("מקטע לא תקין")
                part.appendBytes(r.body)
                touched = now
                ok()
            }
            "/api/update/finish" -> {
                if (part.length() != total || !parked() || !part.renameTo(ready))
                    return error("ההעברה לא הושלמה. בדקו שהרכב ב־P")
                id = ""
                ok()
            }
            "/api/update/cancel" -> { id = ""; part.delete(); ok() }
            else -> Response.error(404, "נתיב לא מוכר")
        }
    }

    companion object { const val MAX = 96L * 1024 * 1024 }
}
