package com.shomer.core.ota

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.anyString
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * Android 10 fills archive certificates only when GET_SIGNATURES is requested, and often
 * leaves signingInfo null. These tests lock both the flags and the two ways a cert can arrive.
 */
@Suppress("DEPRECATION")
class ApkInspectTest {
    @get:Rule val dir = TemporaryFolder()

    @Test fun archiveQueryPassesBothSignatureFlags() {
        val pm = mock(PackageManager::class.java)
        val apk = dir.newFile("candidate.apk")
        var seenPath = ""
        var seenFlags = 0
        val returned = PackageInfo()
        doAnswer { inv ->
            seenPath = inv.getArgument(0)
            seenFlags = inv.getArgument(1)
            returned
        }.`when`(pm).getPackageArchiveInfo(anyString(), anyInt())

        assertSame(returned, ApkInspect.archiveInfo(pm, apk.path))
        assertEquals(apk.path, seenPath)
        val both = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        assertEquals(both, seenFlags)
        assertEquals(both, ApkInspect.flags())
        assertTrue(seenFlags and PackageManager.GET_SIGNING_CERTIFICATES != 0)
        assertTrue(seenFlags and PackageManager.GET_SIGNATURES != 0)
        // The values Android 10's PackageManager.java actually tests.
        assertEquals(0x40, PackageManager.GET_SIGNATURES)
        assertEquals(0x08000000, PackageManager.GET_SIGNING_CERTIFICATES)
    }

    @Test fun certsFromSigningInfoApkContentsSigners() {
        val raw = byteArrayOf(1, 2, 3)
        val current = sig(raw)
        val legacy = sig(byteArrayOf(9))
        assertEquals(setOf(ApkInspect.sha256(raw)), digests(arrayOf(current), null, false, arrayOf(legacy)))
        assertEquals(setOf(current.toCharsString()), chars(arrayOf(current), null, false, arrayOf(legacy)))

        val signing = mock(SigningInfo::class.java)
        `when`(signing.apkContentsSigners).thenReturn(arrayOf(current))
        `when`(signing.hasMultipleSigners()).thenReturn(false)
        val info = PackageInfo().apply {
            signingInfo = signing
            signatures = arrayOf(legacy)
        }
        assertEquals(setOf(ApkInspect.sha256(raw)), ApkInspect.certs(info))
        assertEquals(setOf(current.toCharsString()), ApkInspect.signerChars(info))
    }

    @Test fun certsFromLegacySignaturesWhenSigningInfoNull() {
        val raw = byteArrayOf(4, 5, 6)
        val legacy = sig(raw)
        assertEquals(setOf(ApkInspect.sha256(raw)), digests(null, null, false, arrayOf(legacy)))
        val info = PackageInfo().apply {
            signingInfo = null
            signatures = arrayOf(legacy)
            packageName = "com.shomer.app"
            versionName = "0.25.7"
        }
        assertEquals(setOf(ApkInspect.sha256(raw)), ApkInspect.certs(info))
        assertEquals(setOf(legacy.toCharsString()), ApkInspect.signerChars(info))
        assertEquals(setOf(ApkInspect.sha256(raw)), ApkInspect.from(info).certs)
        assertEquals("com.shomer.app", ApkInspect.from(info).packageName)
        assertEquals("0.25.7", ApkInspect.from(info).versionName)
    }

    @Test fun singleSignerHistoryUsedWhenApkContentsSignersEmpty() {
        val raw = byteArrayOf(7, 8)
        val history = sig(raw)
        val legacy = sig(byteArrayOf(1))
        val none = emptyArray<Signature>()
        assertEquals(
            setOf(ApkInspect.sha256(raw)),
            digests(none, arrayOf(history), hasMultipleSigners = false, arrayOf(legacy)),
        )
        // Multiple signers: history is not the current set, so the legacy signatures remain.
        assertEquals(
            setOf(ApkInspect.sha256(byteArrayOf(1))),
            digests(none, arrayOf(history), hasMultipleSigners = true, arrayOf(legacy)),
        )
        assertTrue(digests(null, null, false, null).isEmpty())
        assertTrue(digests(none, none, false, none).isEmpty())

        val signing = mock(SigningInfo::class.java)
        `when`(signing.apkContentsSigners).thenReturn(none)
        `when`(signing.hasMultipleSigners()).thenReturn(false)
        `when`(signing.signingCertificateHistory).thenReturn(arrayOf(history))
        val info = PackageInfo().apply {
            signingInfo = signing
            signatures = arrayOf(legacy)
        }
        assertEquals(setOf(ApkInspect.sha256(raw)), ApkInspect.certs(info))

        val multi = mock(SigningInfo::class.java)
        `when`(multi.apkContentsSigners).thenReturn(none)
        `when`(multi.hasMultipleSigners()).thenReturn(true)
        `when`(multi.signingCertificateHistory).thenReturn(arrayOf(history))
        val multiInfo = PackageInfo().apply {
            signingInfo = multi
            signatures = arrayOf(legacy)
        }
        assertEquals(setOf(ApkInspect.sha256(byteArrayOf(1))), ApkInspect.certs(multiInfo))
    }

    private fun digests(
        apkContentsSigners: Array<out Signature>?,
        signingCertificateHistory: Array<out Signature>?,
        hasMultipleSigners: Boolean,
        legacySignatures: Array<out Signature>?,
    ): Set<String> = ApkInspect.selectSigners(
        apkContentsSigners, signingCertificateHistory, hasMultipleSigners, legacySignatures,
    ).map { ApkInspect.sha256(it.toByteArray()) }.toSet()

    private fun chars(
        apkContentsSigners: Array<out Signature>?,
        signingCertificateHistory: Array<out Signature>?,
        hasMultipleSigners: Boolean,
        legacySignatures: Array<out Signature>?,
    ): Set<String> = ApkInspect.selectSigners(
        apkContentsSigners, signingCertificateHistory, hasMultipleSigners, legacySignatures,
    ).map { it.toCharsString() }.toSet()

    /** android.jar stubs drop the bytes; keep them on the override the production code calls. */
    private fun sig(raw: ByteArray): Signature = object : Signature(raw) {
        override fun toByteArray(): ByteArray = raw
        override fun toCharsString(): String = raw.joinToString("") { "%02x".format(it) }
    }
}
