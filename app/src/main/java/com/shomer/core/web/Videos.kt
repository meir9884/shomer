package com.shomer.core.web

import java.io.File

/**
 * Serves a recording from the library. Playback uses Range (206, capped); a download or a
 * request without Range streams the whole file as 200 so the MP4 on disk is what the phone saves.
 */
object Videos {
    fun wantsDownload(query: Map<String, String>): Boolean =
        query["dl"] == "1" || query["download"] == "1"

    fun response(file: File, id: String, rangeHeader: String?, download: Boolean): Response {
        val size = file.length()
        val parsed = Ranges.forRequest(rangeHeader, size, download)
            ?: return Response(416, "text/plain", ByteArray(0), mapOf("Content-Range" to "bytes */$size"))
        val (off, len, partial) = parsed
        val h = mutableMapOf(
            "Accept-Ranges" to "bytes",
            "Cache-Control" to if (download) "private, no-store" else "private, max-age=3600",
        )
        if (partial) h["Content-Range"] = "bytes $off-${off + len - 1}/$size"
        if (download) h["Content-Disposition"] = "attachment; filename=\"${Library.downloadName(id)}\""
        return Response(if (partial) 206 else 200, "video/mp4", ByteArray(0), h, file, off, len)
    }
}
