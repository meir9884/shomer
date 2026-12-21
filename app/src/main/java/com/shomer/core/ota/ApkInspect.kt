package com.shomer.core.ota

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import com.shomer.core.Log
import com.shomer.core.vehicle.CarContext
import java.io.File
import java.security.MessageDigest

/**
 * Reads package name, versionCode and signing-cert SHA-256 from the installed app and a candidate APK.
 *
 * Android 10 (API 29, the DiLink 3.0 head unit) only calls `PackageParser.collectCertificates`
 * from `getPackageArchiveInfo` when [PackageManager.GET_SIGNATURES] is set. `GET_SIGNING_CERTIFICATES`
 * alone leaves `signingInfo` null, so every update looks unsigned. Android 11 accepts either flag.
 * Pass both, then prefer `SigningInfo` and fall back to the legacy `signatures` array.
 */
@Suppress("DEPRECATION")
internal object ApkInspect {
    data class Info(val packageName: String?, val versionCode: Int, val versionName: String, val certs: Set<String>)

    fun flags(): Int = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES

    fun installed(): Info? = read { pm ->
        pm.getPackageInfo(OtaPolicy.PACKAGE, flags())
    }

    fun archive(apk: File): Info? = read { pm ->
        archiveInfo(pm, apk.path)
    }

    /** The only `getPackageArchiveInfo` call. OTA and the car-screen updater both come through here. */
    fun archiveInfo(pm: PackageManager, path: String): PackageInfo? =
        pm.getPackageArchiveInfo(path, flags())

    fun from(info: PackageInfo): Info =
        Info(info.packageName, info.longVersionCode.toInt(), info.versionName ?: "", certs(info))

    private fun read(block: (PackageManager) -> PackageInfo?): Info? {
        val ctx = CarContext.get() ?: CarContext.shell() ?: return null
        return try {
            val info = block(ctx.packageManager) ?: return null
            from(info)
        } catch (t: Throwable) {
            Log.w(TAG, "apk inspect failed: ${t.message}")
            null
        }
    }

    fun certs(info: PackageInfo): Set<String> =
        signers(info).map { sha256(it.toByteArray()) }.toSet()

    /** Same signer selection as [certs], encoded the way the car-screen updater compares them. */
    fun signerChars(info: PackageInfo): Set<String> =
        signers(info).map { it.toCharsString() }.toSet()

    private fun signers(info: PackageInfo): Array<out Signature> {
        val signing = info.signingInfo
        return selectSigners(
            signing?.apkContentsSigners,
            signing?.signingCertificateHistory,
            signing?.hasMultipleSigners() == true,
            info.signatures,
        )
    }

    /**
     * Current signers. `apkContentsSigners` is the certificate that signed this APK.
     * A single-signer rotation history is used only when that array is empty (some builds
     * expose the certs there instead). Android 10 archive reads often leave `signingInfo`
     * null and fill only the legacy `signatures` array.
     */
    fun selectSigners(
        apkContentsSigners: Array<out Signature>?,
        signingCertificateHistory: Array<out Signature>?,
        hasMultipleSigners: Boolean,
        legacySignatures: Array<out Signature>?,
    ): Array<out Signature> {
        apkContentsSigners?.takeIf { it.isNotEmpty() }?.let { return it }
        if (!hasMultipleSigners) {
            signingCertificateHistory?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return legacySignatures?.takeIf { it.isNotEmpty() } ?: emptyArray()
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private const val TAG = "Ota"
}
