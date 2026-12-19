package com.shomer.core.access

import com.shomer.core.access.KeyFob.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyFobTest {
    private fun frame(b7: Int) = byteArrayOf(0, 0, 1, 0x80.toByte(), 0, 0, 0, b7.toByte(), 0, 0, 0, 0, 0, 0)

    @Test fun decodesOnlyCan384() {
        assertEquals(4, KeyFob.mask(frame(0x04)))
        assertEquals(8, KeyFob.mask(frame(0x0b)))
        assertEquals(-2, KeyFob.mask(byteArrayOf(0, 0, 1, 0x81.toByte(), 0, 0, 0, 4, 0, 0, 0, 0, 0, 0)))
        assertEquals(-1, KeyFob.mask(byteArrayOf(0, 0, 1, 0x80.toByte(), 0, 0, 0)))
    }

    @Test fun leaveLocksComeBackUnlocks() {
        val k = KeyFob()
        assertEquals(Action.NONE, k.observe(0, 8, 1))          // first sight: never unlocks
        assertEquals(Action.LOCK, k.observe(1000, 4, 1))       // walked away, door open
        assertEquals(Action.UNLOCK, k.observe(60_000, 8, 2))   // back, door locked
    }

    @Test fun neverLocksALockedCarOrUnlocksAnOpenOne() {
        val k = KeyFob()
        k.observe(0, 8, 2)
        assertEquals(Action.NONE, k.observe(1000, 4, 2))
        assertEquals(Action.NONE, k.observe(60_000, 8, 1))
    }

    @Test fun keyStillBesideTheCarAfterOurLock() {
        val k = KeyFob()
        k.lockedByUs(0)
        assertEquals(Action.NONE, k.observe(5_000, 8, 2))
    }

    @Test fun ownerUnlockFrames() {
        fun can(b6: Int, b7: Int) = byteArrayOf(0, 0, 1, 0x80.toByte(), 0, 0, b6.toByte(), b7.toByte(), 0, 0, 0, 0, 0, 0)
        assertEquals(KeyFob.OwnerUnlock.KEY_BUTTON, KeyFob.ownerUnlock(can(0x01, 0x02)))
        assertEquals(KeyFob.OwnerUnlock.HANDLE, KeyFob.ownerUnlock(can(0x20, 0x02)))
        assertEquals(null, KeyFob.ownerUnlock(can(0x00, 0x08)))
        assertEquals(null, KeyFob.ownerUnlock(frame(0x04)))
    }
}
