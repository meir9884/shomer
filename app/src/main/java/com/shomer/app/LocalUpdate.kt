package com.shomer.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.view.View
import android.widget.Toast
import androidx.core.content.FileProvider
import com.shomer.core.ota.ApkInspect
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Only the foreground car screen can hand a checked, private file to Android's installer. */
internal class LocalUpdate(private val screen: Activity, private val control: CoreControl) {
    private val pm get() = screen.packageManager
    private fun active() = !screen.isDestroyed && !screen.isFinishing && screen.hasWindowFocus()
    private fun coreReady() = control.call("/api/update/check")?.optBoolean("ok") == true
    private fun message(s: String) = Toast.makeText(screen, s, Toast.LENGTH_LONG).show()

    fun check(button: View) {
        button.isEnabled = false
        message("בודק את העדכון")
        Thread({
            val result = runCatching { prepare() }
            screen.runOnUiThread {
                button.isEnabled = true
                if (!active()) return@runOnUiThread
                val item = result.getOrNull()
                if (item == null) {
                    message(result.exceptionOrNull()?.message ?: "בדיקת העדכון נכשלה")
                    return@runOnUiThread
                }
                AlertDialog.Builder(screen).setTitle("עדכון Shomer לגרסה " + item.second)
                    .setMessage("חתימת החבילה תואמת. ההקלטה עשויה להיפסק. אחרי ההתקנה בדקו שהמצלמות פועלות.")
                    .setNegativeButton("ביטול", null)
                    .setPositiveButton("המשך להתקנת Android") { _, _ -> launch(button, item.first) }
                    .show()
            }
        }, "check-update").start()
    }

    private fun prepare(): Pair<File, String> {
        check(coreReady()) { "נדרשת ליבה פעילה" }
        val token = checkNotNull(control.currentToken()) { "אין חיבור לליבה" }
        val c = URL("http://127.0.0.1:8090/api/update/file").openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = 2000
        c.readTimeout = 8000
        c.setRequestProperty("X-Shomer-Token", token)
        val file = File.createTempFile("check", ".apk", screen.cacheDir)
        try {
            check(c.responseCode == 200) { "אין קובץ עדכון זמין. העלו APK מהטלפון" }
            val size = c.contentLengthLong
            check(size in 1L..(96L * 1024 * 1024)) { "גודל לא תקין" }
            c.inputStream.use { src ->
                file.outputStream().use { out ->
                    val buf = ByteArray(65536)
                    var left = size
                    while (left > 0) {
                        val n = src.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                        check(n > 0) { "העברה חלקית" }
                        out.write(buf, 0, n)
                        left -= n
                    }
                }
            }
            // Android 10 collects certificates inside getPackageArchiveInfo only when GET_SIGNATURES
            // is set. archiveInfo passes that together with GET_SIGNING_CERTIFICATES, and signerChars
            // still reads the legacy signatures array when signingInfo is null.
            val flags = ApkInspect.flags()
            val current = pm.getPackageInfo(screen.packageName, flags)
            val next = checkNotNull(ApkInspect.archiveInfo(pm, file.path)) { "קובץ APK לא תקין" }
            check(UpdatePolicy.accepts(next.packageName, current.longVersionCode, next.longVersionCode,
                ApkInspect.signerChars(current), ApkInspect.signerChars(next))) {
                "נדרשת גרסה חדשה יותר של Shomer עם אותה חתימה"
            }
            val dir = File(screen.cacheDir, "verified").apply { mkdirs() }
            val target = File(dir, next.longVersionCode.toString() + ".apk")
            check(file.renameTo(target)) { "לא ניתן לשמור את העדכון" }
            return target to (next.versionName ?: next.longVersionCode.toString())
        } finally { c.disconnect(); file.delete() }
    }

    private fun launch(button: View, file: File) {
        button.isEnabled = false
        Thread({
            val ok = coreReady()
            screen.runOnUiThread {
                button.isEnabled = true
                if (!active()) return@runOnUiThread
                if (!ok) { message("ההתקנה נחסמה. הליבה לא זמינה"); return@runOnUiThread }
                try {
                    val uri = FileProvider.getUriForFile(screen, "com.shomer.app.updates", file)
                    screen.startActivity(Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (_: Exception) { message("מתקין Android אינו זמין. השתמשו בהתקנה מהמחשב") }
            }
        }, "confirm-update").start()
    }
}
