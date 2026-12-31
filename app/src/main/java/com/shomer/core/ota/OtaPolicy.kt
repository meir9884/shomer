package com.shomer.core.ota

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Pure OTA rules: feed parsing, hashes, and signing.
 * Android and the network stay outside so unit tests can drive every branch.
 */
object OtaPolicy {
    const val PINNED_CERT = "6881749991e9974681a4b415ab4fdbf18f0553ee0a98afd544845c87b3937c8a"
    const val PACKAGE = "com.shomer.app"
    const val MAX_APK = 96L * 1024 * 1024

    val STATES = setOf(
        "idle", "checking", "downloading", "verifying",
        "installing", "failed", "up_to_date",
    )

    data class Latest(
        val versionName: String,
        val versionCode: Int,
        val sha256: String,
        val assetName: String,
        val publishedAt: String,
        val notes: String,
    )

    fun parseLatest(text: String): Latest? {
        val o = try { JSONObject(text) } catch (_: Exception) { return null }
        val name = o.optString("versionName").trim()
        val code = o.optInt("versionCode", -1)
        val sha = o.optString("sha256").trim().lowercase()
        val asset = o.optString("assetName").trim()
        if (name.isEmpty() || code < 1) return null
        if (!sha.matches(Regex("[0-9a-f]{64}"))) return null
        if (asset.isEmpty() || asset.contains('/') || asset.contains('\\')) return null
        return Latest(name, code, sha, asset, o.optString("publishedAt"), o.optString("notes"))
    }

    /** Hourly; ten minutes after a failed look. [lastMs] 0 = never looked in this run. */
    fun lookDue(nowMs: Long, lastMs: Long, failed: Boolean) =
        lastMs == 0L || nowMs - lastMs >= if (failed) 10 * 60_000L else 60 * 60_000L

    fun newer(currentCode: Int, latestCode: Int) = latestCode > currentCode

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256Matches(file: File, expected: String) =
        expected.matches(Regex("[0-9a-fA-F]{64}")) &&
            sha256File(file).equals(expected, ignoreCase = true)

    /**
     * Candidate must be signed. It must match the installed Shomer certs when those are known,
     * and/or the pinned official cert. Empty candidate = unsigned = reject.
     */
    fun certsOk(installed: Set<String>, candidate: Set<String>, pinned: String = PINNED_CERT): Boolean {
        if (candidate.isEmpty()) return false
        val cand = candidate.map { it.lowercase() }.toSet()
        val inst = installed.map { it.lowercase() }.filter { it.isNotEmpty() }.toSet()
        val pin = pinned.lowercase()
        val matchesInstalled = inst.isNotEmpty() && cand == inst
        val matchesPinned = pin.isNotEmpty() && pin in cand
        return matchesInstalled || matchesPinned
    }

    fun versionOk(packageName: String?, currentCode: Int, nextCode: Int, force: Boolean): Boolean {
        if (packageName != PACKAGE) return false
        if (nextCode <= 0) return false
        return if (force) nextCode >= currentCode else nextCode > currentCode
    }

    /**
     * Install is allowed in any gear, at any speed, and whether the car is on or off.
     * Signature, hash, and version checks stay in [certsOk], [sha256Matches], and [versionOk].
     */
    fun canInstall(
        @Suppress("UNUSED_PARAMETER") power: String? = null,
        @Suppress("UNUSED_PARAMETER") gear: String? = null,
        @Suppress("UNUSED_PARAMETER") speed: Double? = null,
        @Suppress("UNUSED_PARAMETER") fresh: Boolean = true,
    ): Boolean = true

    fun statusMessage(state: String, latestName: String = ""): String = when (state) {
        "checking" -> "בודק אם יש גרסה חדשה"
        "downloading" -> "מוריד את העדכון"
        "verifying" -> "בודק חתימה ושלמות"
        "installing" -> "מתקין את העדכון"
        "failed" -> "העדכון נכשל"
        "up_to_date" -> "זו הגרסה העדכנית"
        else -> if (latestName.isNotEmpty()) "גרסה $latestName זמינה" else "מוכן לבדיקה"
    }
}
