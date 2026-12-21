package com.shomer.core.ota

import org.json.JSONObject

/** Turns a GitHub latest-release payload, or a raw latest.json, into [OtaPolicy.Latest] plus a download URL. */
internal object OtaFeed {
    data class Resolved(val latest: OtaPolicy.Latest, val apkUrl: String)

    fun resolve(feedUrl: String, body: String, token: String, fetch: (String) -> String): Resolved {
        val trimmed = body.trim()
        OtaPolicy.parseLatest(trimmed)?.let { latest ->
            val apk = sibling(feedUrl, latest.assetName)
            return Resolved(latest, apk)
        }
        val rel = try { JSONObject(trimmed) } catch (_: Exception) {
            throw IllegalStateException("תשובת העדכון אינה תקינה")
        }
        val assets = rel.optJSONArray("assets") ?: throw IllegalStateException("אין קבצים בגרסה האחרונה")
        var jsonUrl = ""
        var apkUrl = ""
        var apkName = ""
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            val url = assetUrl(a, token, feedUrl)
            if (name == "latest.json") jsonUrl = url
            if (name.endsWith(".apk")) {
                apkUrl = url
                apkName = name
            }
        }
        if (jsonUrl.isEmpty()) throw IllegalStateException("חסר latest.json בגרסה")
        val latest = OtaPolicy.parseLatest(fetch(jsonUrl))
            ?: throw IllegalStateException("latest.json לא תקין")
        val chosen = findAsset(assets, latest.assetName, token, feedUrl) ?: apkUrl
        if (chosen.isEmpty()) throw IllegalStateException("חסר קובץ APK בגרסה")
        if (latest.assetName.isEmpty() && apkName.isNotEmpty()) {
            return Resolved(latest.copy(assetName = apkName), chosen)
        }
        return Resolved(latest, chosen)
    }

    private fun findAsset(assets: org.json.JSONArray, name: String, token: String, feedUrl: String): String? {
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name") == name) {
                return assetUrl(a, token, feedUrl).ifEmpty { null }
            }
        }
        return null
    }

    /**
     * Private GitHub assets must be fetched from the API `url` with Accept: octet-stream.
     * `browser_download_url` returns 404 even with a token.
     */
    internal fun assetUrl(asset: JSONObject, token: String, feedUrl: String): String {
        val api = asset.optString("url")
        val browser = asset.optString("browser_download_url")
        val preferApi = token.isNotEmpty() || feedUrl.contains("api.github.com")
        return if (preferApi) api else api.ifEmpty { browser }
    }

    private fun sibling(feedUrl: String, assetName: String): String {
        val base = feedUrl.substringBeforeLast('/')
        return "$base/$assetName"
    }
}
