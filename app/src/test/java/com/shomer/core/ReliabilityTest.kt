package com.shomer.core

import com.shomer.app.BootActions
import com.shomer.core.remote.ZrokStaleShare
import com.shomer.core.vehicle.LocationIngest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReliabilityTest {
    @Test fun parsesZrokStaleShareIdFromLiveError() {
        val line = "[ERROR]: unable to run share (name 'shomerj288nhsc' in namespace 'public' is in use by share '9ef2jetqwcli'; run 'zrok2 delete share 9ef2jetqwcli' to release it)"
        assertEquals("9ef2jetqwcli", ZrokStaleShare.idFrom(line))
        assertNull(ZrokStaleShare.idFrom("share started"))
        assertNull(ZrokStaleShare.idFrom("in use by share ''"))
    }

    @Test fun staleShareDeletesAreRateLimited() {
        val lim = ZrokStaleShare.Limiter(max = 3, windowMs = 600_000)
        val t0 = 1_000_000L
        assertTrue(lim.allow(t0))
        assertTrue(lim.allow(t0 + 1))
        assertTrue(lim.allow(t0 + 2))
        assertFalse(lim.allow(t0 + 3))
        assertTrue(lim.allow(t0 + 600_001))
    }

    @Test fun bootAndWakeActionsStartTheCore() {
        assertTrue(BootActions.startsCore("android.intent.action.BOOT_COMPLETED"))
        assertTrue(BootActions.startsCore(BootActions.LOCKED_BOOT))
        assertTrue(BootActions.startsCore(BootActions.QUICKBOOT))
        assertTrue(BootActions.startsCore(BootActions.HTC_QUICKBOOT))
        assertTrue(BootActions.startsCore(BootActions.USER_PRESENT))
        assertTrue(BootActions.startsCore(BootActions.SCREEN_ON))
        assertTrue(BootActions.startsCore(BootActions.ACC_ON))
        assertTrue(BootActions.startsCore(BootActions.IGN_ON))
        assertTrue(BootActions.afterUpdate("android.intent.action.MY_PACKAGE_REPLACED"))
        assertFalse(BootActions.startsCore("android.intent.action.SCREEN_OFF"))
        assertFalse(BootActions.startsCore(null))
    }

    @Test fun appForwardedGpsFixIsAcceptedAndPersisted() {
        val now = 1_700_000_000_000L
        val fix = LocationIngest.parse(32.0853, 34.7818, 12, 4, now, now)
        assertNotNull(fix)
        assertEquals(32.0853, fix!!.lat, 0.0)
        assertEquals(4, fix.accuracyM)
        assertTrue(fix.fresh(now + 1_000))
        assertNull(LocationIngest.parse(0.0, 0.0, 0, 4, now, now))
        assertNull(LocationIngest.parse(120.0, 34.0, 0, 4, now, now))

        val dir = createTempDir()
        LocationIngest.persist(dir, fix)
        val restored = LocationIngest.restore(dir)
        assertEquals(fix.lat, restored!!.lat, 0.0)
        assertEquals(fix.lon, restored.lon, 0.0)
        assertEquals(fix.at, restored.at)
        dir.deleteRecursively()
    }

    @Test fun shellUidUsesComAndroidShellInsteadOfAndroidPackage() {
        assertEquals("com.android.shell", ShellPackage.opPackage(2000, "android"))
        assertEquals("com.android.shell", ShellPackage.opPackage(2000, null))
        assertEquals("com.shomer.app", ShellPackage.opPackage(10083, "com.shomer.app"))
    }
}
