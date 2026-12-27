package com.shomer.core.access

import com.shomer.core.vehicle.Gear
import com.shomer.core.vehicle.Power
import com.shomer.core.vehicle.TrunkSense
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AccessGuardTest {
    @Test fun actsOnlyWhenOffParkedAndStill() {
        assertTrue(AccessGuard.carReady(false, Gear.P, 0))
        assertFalse(AccessGuard.carReady(true, Gear.P, 0))
        assertFalse(AccessGuard.carReady(false, Gear.D, 0))
        assertFalse(AccessGuard.carReady(false, Gear.P, 3))
        assertFalse(AccessGuard.carReady(false, Gear.UNKNOWN, 0))
        assertTrue(AccessGuard.carReady(Power.OFF, Gear.P, 0))
        assertFalse(AccessGuard.carReady(Power.ACCESSORY, Gear.P, 0))
        assertFalse(AccessGuard.carReady(Power.ON, Gear.P, 0))
        assertFalse(AccessGuard.carReady(Power.UNKNOWN, Gear.P, 0))
    }

    @Test fun autoLockBlockedWhenInsideDoorOpenOrUnknown() {
        assertEquals("blocked_inside", AccessGuard.autoLockSkip(Power.ON, Gear.P, 0, false, false))
        assertEquals("blocked_inside", AccessGuard.autoLockSkip(Power.ACCESSORY, Gear.P, 0, false, false))
        assertEquals("blocked_inside", AccessGuard.autoLockSkip(Power.OFF, Gear.D, 0, false, false))
        assertEquals("blocked_door_open", AccessGuard.autoLockSkip(Power.OFF, Gear.P, 0, true, false))
        assertEquals("blocked_door_open", AccessGuard.autoLockSkip(Power.OFF, Gear.P, 0, false, true))
        assertEquals("blocked_door_unknown", AccessGuard.autoLockSkip(Power.OFF, Gear.P, 0, null, false))
        assertEquals("blocked_door_unknown", AccessGuard.autoLockSkip(Power.OFF, Gear.P, 0, false, null))
        assertNull(AccessGuard.autoLockSkip(Power.OFF, Gear.P, 0, false, false))
        assertEquals("הנהג ברכב או שהרכב פעיל", AccessGuard.autoLockSkipHe("blocked_inside"))
        assertEquals("מצב הדלתות לא ידוע", AccessGuard.autoLockSkipHe("blocked_door_unknown"))
    }

    @Test fun manualLockAlwaysAllowedEvenInside() {
        assertTrue(AccessGuard.manualLockAllowed())
        assertTrue(AccessGuard.driverInside(Power.ON, Gear.P, 0))
        assertTrue(AccessGuard.driverInside(Power.ACCESSORY, Gear.P, 0))
    }

    @Test fun openDoorOrTrunkBlocksLockUnknownIsSeparate() {
        assertTrue(AccessGuard.openingBlocksLock(true, false))
        assertTrue(AccessGuard.openingBlocksLock(false, true))
        assertFalse(AccessGuard.openingBlocksLock(false, false))
        assertFalse(AccessGuard.openingBlocksLock(null, null))
    }

    @Test fun savedTailgateHeightDoesNotMeanTrunkOpen() {
        // Real-car bug: getBackDoorOpenedHeight() returned 96 while the trunk was closed.
        assertEquals(false, TrunkSense.trunkOpen(luggageDoorState = 0, openingHeight = 96))
        assertEquals(false, TrunkSense.trunkOpen(luggageDoorState = TrunkSense.STATE_CLOSED, openingHeight = 96))
        assertEquals(true, TrunkSense.trunkOpen(luggageDoorState = TrunkSense.STATE_OPEN, openingHeight = 96))
        assertEquals(true, TrunkSense.trunkOpen(luggageDoorState = 1, openingHeight = 0))
        assertNull(TrunkSense.trunkOpen(luggageDoorState = null, openingHeight = 96))
        assertNull(TrunkSense.trunkOpen(luggageDoorState = 2, openingHeight = 96))
        assertNull(TrunkSense.fromLuggageDoorState(96))
        assertEquals(6, TrunkSense.DOOR_LUGGAGE)
    }

    @Test fun unknownTrunkStillBlocksAutoLockClosedTrunkDoesNot() {
        val heightLooksOpen = TrunkSense.trunkOpen(0, 96)
        assertEquals(false, heightLooksOpen)
        assertNull(AccessGuard.autoLockSkip(Power.OFF, Gear.P, 0, false, heightLooksOpen))
        assertEquals("blocked_door_open", AccessGuard.autoLockSkip(Power.OFF, Gear.P, 0, false, TrunkSense.trunkOpen(1, 96)))
        assertEquals("blocked_door_unknown", AccessGuard.autoLockSkip(Power.OFF, Gear.P, 0, false, TrunkSense.trunkOpen(null, 96)))
        assertEquals("blocked_door_unknown", AccessGuard.autoLockSkip(Power.OFF, Gear.P, 0, false, null))
    }

    @Test fun safeZoneBlocksUnlockInsideRadius() {
        assertTrue(AccessGuard.inSafeZone(true, 32.0, 34.0, 100, 32.0004, 34.0))
        assertFalse(AccessGuard.inSafeZone(true, 32.0, 34.0, 100, 32.01, 34.0))
        assertFalse(AccessGuard.inSafeZone(false, 32.0, 34.0, 100, 32.0, 34.0))
        assertFalse(AccessGuard.inSafeZone(true, 32.0, 34.0, 100, null, null))
    }

    @Test fun safeZoneAllowsLockConceptually() {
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
        assertTrue(ActivityLog.matches("blocked_inside", "lock"))
        assertTrue(ActivityLog.matches("blocked_door_unknown", "lock"))
        assertTrue(ActivityLog.matches("approach", "near"))
        assertTrue(ActivityLog.matches("control", "control"))
        assertFalse(ActivityLog.matches("approach", "lock"))
        assertTrue(ActivityLog.matches("leave", "all"))
    }

    @Test fun noWalkAwayLockUntilSomeoneGetsOut() {
        org.junit.Assert.assertFalse(AccessGuard.exitObserved(false))
        org.junit.Assert.assertTrue(AccessGuard.exitObserved(true))
        org.junit.Assert.assertEquals("עוד לא יצאת מהרכב (לא נפתחה דלת מאז הכיבוי)", AccessGuard.autoLockSkipHe("blocked_no_exit"))
    }

    @Test fun locksWithoutDepartureOnlyAfterExitAndWithAPhoneThatWasHere() {
        assertTrue(AccessGuard.lockWithoutDeparture(exitSeen = true, allAway = true, phoneSeen = true, alreadyLeft = false))
        assertFalse(AccessGuard.lockWithoutDeparture(exitSeen = false, allAway = true, phoneSeen = true, alreadyLeft = false))
        assertFalse(AccessGuard.lockWithoutDeparture(exitSeen = true, allAway = false, phoneSeen = true, alreadyLeft = false))
        assertFalse(AccessGuard.lockWithoutDeparture(exitSeen = true, allAway = true, phoneSeen = false, alreadyLeft = false))
        assertFalse(AccessGuard.lockWithoutDeparture(exitSeen = true, allAway = true, phoneSeen = true, alreadyLeft = true))
    }

    @Test fun lockingClearsOnlyTheUnlockCooldown() {
        val c = Cooldowns(30_000)
        c.mark(Cooldowns.Kind.PHONE_UNLOCK, 0); c.mark(Cooldowns.Kind.PHONE_LOCK, 10_000)
        assertFalse(c.ready(Cooldowns.Kind.PHONE_UNLOCK, 12_000))
        c.clear(Cooldowns.Kind.PHONE_UNLOCK)
        assertTrue(c.ready(Cooldowns.Kind.PHONE_UNLOCK, 12_000))
        assertFalse(c.ready(Cooldowns.Kind.PHONE_LOCK, 12_000))
        assertTrue(c.ready(Cooldowns.Kind.PHONE_LOCK, 40_000))
    }

    @Test fun everyActivityEntryChangesTheRevision() {
        val f = File.createTempFile("activity", ".jsonl")
        try {
            val log = ActivityLog(f)
            val a = log.rev
            log.append("auto_lock", "phone")
            val b = log.rev
            log.clear()
            assertTrue(b != a && log.rev != b)
        } finally { f.delete() }
    }

    @Test fun aCoreRestartedWhileParkedStillUnlocksOnReturn() {
        assertTrue(AccessGuard.resumeAway(true, Power.OFF, true, 2))
        assertFalse(AccessGuard.resumeAway(true, Power.OFF, true, 1)) // unlocked: maybe someone is inside
        assertFalse(AccessGuard.resumeAway(true, Power.OFF, true, null))
        assertFalse(AccessGuard.resumeAway(true, Power.OFF, false, 2)) // a phone is still here
        assertFalse(AccessGuard.resumeAway(true, Power.UNKNOWN, true, 2))
        assertFalse(AccessGuard.resumeAway(false, Power.OFF, true, 2))
    }

    /** 27.12 09:40 and 10:08: locked from the app, no door seen opening, and the car stayed shut on return. */
    @Test fun aCarLockedAfterSwitchOffOpensOnReturn() {
        assertTrue(AccessGuard.approachMayUnlock(left = false, lockedSinceOff = true, driverDoor = 2))
        assertTrue(AccessGuard.approachMayUnlock(left = true, lockedSinceOff = false, driverDoor = 1))
        assertFalse(AccessGuard.approachMayUnlock(left = false, lockedSinceOff = false, driverDoor = 2)) // locked since the drive
        assertFalse(AccessGuard.approachMayUnlock(left = false, lockedSinceOff = true, driverDoor = 1))
        assertTrue(AccessGuard.lockedSinceOff(seenUnlocked = true, driverDoor = 2))
        assertFalse(AccessGuard.lockedSinceOff(seenUnlocked = false, driverDoor = 2))
        assertFalse(AccessGuard.lockedSinceOff(seenUnlocked = true, driverDoor = null))
    }

    @Test fun lastDoorKeepsWhoDidItAcrossRestarts() {
        val f = File.createTempFile("activity", ".jsonl")
        try {
            val log = ActivityLog(f)
            log.append("manual_unlock", "telegram")
            log.append("auto_lock", "phone", ok = false)
            log.append("control", "dashboard")
            assertTrue(log.lastDoor!!.contains("\"source\":\"telegram\""))
            assertEquals(log.lastDoor, ActivityLog(f).lastDoor)
            log.clear()
            assertNull(log.lastDoor)
        } finally { f.delete() }
    }
}
