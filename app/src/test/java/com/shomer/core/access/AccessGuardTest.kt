package com.shomer.core.access

import com.shomer.core.vehicle.Gear
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AccessGuardTest {
    @Test fun actsOnlyWhenOffParkedAndStill() {
        assertTrue(AccessGuard.carReady(false, Gear.P, 0))
        assertFalse(AccessGuard.carReady(true, Gear.P, 0))
        assertFalse(AccessGuard.carReady(false, Gear.D, 0))
        assertFalse(AccessGuard.carReady(false, Gear.P, 3))
    }

    @Test fun openDoorOrTrunkBlocksLockUnknownDoesNot() {
        assertTrue(AccessGuard.openingBlocksLock(true, false))
        assertTrue(AccessGuard.openingBlocksLock(false, true))
        assertFalse(AccessGuard.openingBlocksLock(false, false))
        assertFalse(AccessGuard.openingBlocksLock(null, null))
    }

    @Test fun safeZoneBlocksUnlockInsideRadius() {
        // ~1 deg lat ≈ 111 km; 0.0005 deg ≈ 55 m
        assertTrue(AccessGuard.inSafeZone(true, 32.0, 34.0, 100, 32.0004, 34.0))
        assertFalse(AccessGuard.inSafeZone(true, 32.0, 34.0, 100, 32.01, 34.0))
        assertFalse(AccessGuard.inSafeZone(false, 32.0, 34.0, 100, 32.0, 34.0))
        assertFalse(AccessGuard.inSafeZone(true, 32.0, 34.0, 100, null, null))
    }

    @Test fun safeZoneAllowsLockConceptually() {
        // Guard only answers "inside?"; lock path does not consult it.
        assertTrue(AccessGuard.inSafeZone(true, 32.08, 34.78, 100, 32.08, 34.78))
        assertTrue(AccessGuard.carReady(false, Gear.P, 0))
        assertFalse(AccessGuard.openingBlocksLock(false, false))
    }

    @Test fun cooldownsAreSeparate() {
        val c = Cooldowns(30_000)
        c.mark(Cooldowns.Kind.PHONE_LOCK, 0)
        assertFalse(c.ready(Cooldowns.Kind.PHONE_LOCK, 10_000))
        assertTrue(c.ready(Cooldowns.Kind.PHONE_UNLOCK, 10_000))
        assertTrue(c.ready(Cooldowns.Kind.FOB_LOCK, 10_000))
        c.mark(Cooldowns.Kind.FOB_UNLOCK, 0)
        assertFalse(c.ready(Cooldowns.Kind.FOB_UNLOCK, 1_000))
        assertTrue(c.ready(Cooldowns.Kind.PHONE_LOCK, 30_000))
    }
}

class ActivityLogTest {
    @Test fun appendAndCapAtLimit() {
        val f = File.createTempFile("activity", ".jsonl")
        f.deleteOnExit()
        val log = ActivityLog(f, cap = 5)
        repeat(8) { i -> log.append(ActivityLog.Entry(i.toLong(), "approach", "phone", -10, "n$i", true)) }
        val lines = log.lines()
        assertEquals(5, lines.size)
        assertTrue(lines.first().contains("\"t\":3"))
        assertTrue(lines.last().contains("\"t\":7"))
        assertTrue(lines.last().contains("\"event\":\"approach\""))
        log.clear()
        assertEquals(0, log.lines().size)
    }

    @Test fun filterGroups() {
        assertTrue(ActivityLog.matches("auto_lock", "lock"))
        assertTrue(ActivityLog.matches("blocked_safe_zone", "lock"))
        assertTrue(ActivityLog.matches("approach", "near"))
        assertTrue(ActivityLog.matches("control", "control"))
        assertFalse(ActivityLog.matches("approach", "lock"))
        assertTrue(ActivityLog.matches("leave", "all"))
    }
}
