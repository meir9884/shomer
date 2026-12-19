package com.shomer.core.access

/**
 * The car's own key-fob reports (CAN frame 384, channel 0), as events: the car says "the key left" (mask 4)
 * or "the key is here" (mask 8). Silence proves nothing. Pure logic, tested.
 *
 * - Lock on "left" only if the key was last seen near and the driver's door reads unlocked.
 * - Unlock on "here" only after a "left" (armed), with the door locked, and not within [QUIET_MS] after
 *   our own lock (the key is still beside the car then: that is not an arrival).
 */
class KeyFob {
    enum class Action { NONE, LOCK, UNLOCK }
    enum class OwnerUnlock { KEY_BUTTON, HANDLE }

    var lastNear = false
        private set
    var armed = false
        private set
    private var quietUntil = -1L
    var lastMask = -1
        private set

    /** One CAN 384 mask at time [t] (ms). [door]: 1 unlocked, 2 locked, null unknown. */
    fun observe(t: Long, mask: Int, door: Int?): Action {
        lastMask = mask
        return when (mask) {
            4 -> {
                val act = if (lastNear && door == 1) Action.LOCK else Action.NONE
                armed = true; lastNear = false; quietUntil = -1
                act
            }
            8 -> {
                val quiet = quietUntil >= 0 && t < quietUntil
                val act = if (!quiet && armed && !lastNear && door == 2) Action.UNLOCK else Action.NONE
                armed = false; lastNear = true; quietUntil = -1
                act
            }
            else -> Action.NONE
        }
    }

    /** We just locked the car ourselves (e.g. from the phone): a detection soon after is the key still here. */
    fun lockedByUs(t: Long) { armed = true; lastNear = false; quietUntil = t + QUIET_MS }

    fun reset() { lastNear = false; armed = false; quietUntil = -1; lastMask = -1 }

    companion object {
        const val QUIET_MS = 15_000L

        /** -2 unrelated frame, -1 malformed, else the 0x0c bits of byte 7 (DiLink 3/4 14-byte layout). */
        fun mask(frame: ByteArray?): Int {
            if (frame == null || frame.size < 6) return -1
            val id = ((frame[0].toInt() and 255) shl 24) or ((frame[1].toInt() and 255) shl 16) or
                ((frame[2].toInt() and 255) shl 8) or (frame[3].toInt() and 255)
            if (id != 384 || frame[4].toInt() != 0 || frame[5].toInt() != 0) return -2
            if (frame.size < 14) return -1
            return frame[7].toInt() and 0x0c
        }

        /**
         * Owner unlock on CAN 384 (DiLink 3/4 14-byte layout): bytes 6–7 `01 02` = key button,
         * `20 02` = door handle. Other `xx 02` frames are ignored.
         */
        fun ownerUnlock(frame: ByteArray?): OwnerUnlock? {
            if (mask(frame) < 0 || frame == null || frame.size < 8) return null
            val b6 = frame[6].toInt() and 255
            val b7 = frame[7].toInt() and 255
            return when {
                b6 == 0x01 && b7 == 0x02 -> OwnerUnlock.KEY_BUTTON
                b6 == 0x20 && b7 == 0x02 -> OwnerUnlock.HANDLE
                else -> null
            }
        }
    }
}
