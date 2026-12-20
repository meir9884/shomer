package com.shomer.core.ota

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import com.shomer.core.Log
import com.shomer.core.vehicle.CarContext
import java.io.File
import java.security.MessageDigest

/** Reads package name, versionCode and signing-cert SHA-256 from the installed app and a candidate APK. */
internal object ApkInspect {
    data class Info(val packageName: String?, val versionCode: Int, val versionName: String, val certs: Set<String>)

    fun installed(): Info? = read { pm ->
        pm.getPackageInfo(OtaPolicy.PACKAGE, flags())
    }

    fun archive(apk: File): Info? = read { pm ->
        pm.getPackageArchiveInfo(apk.path, flags())
    }

    private fun flags() = PackageManager.GET_SIGNING_CERTIFICATES

    private fun read(block: (PackageManager) -> PackageInfo?): Info? {
        val ctx = CarContext.get() ?: CarContext.shell() ?: return null
        return try {
            val info = block(ctx.packageManager) ?: return null
            Info(info.packageName, info.longVersionCode.toInt(), info.versionName ?: "", certs(info))
        } catch (t: Throwable) {
            Log.w(TAG, "apk inspect failed: ${t.message}")
            null
        }
    }

    private fun certs(info: PackageInfo): Set<String> {
        val signers = info.signingInfo?.apkContentsSigners ?: return emptySet()
        return signers.map { sha256(it.toByteArray()) }.toSet()
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private const val TAG = "Ota"
}
