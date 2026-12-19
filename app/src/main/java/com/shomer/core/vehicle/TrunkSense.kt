package com.shomer.core.vehicle

/**
 * Live trunk open/closed from BYD bodywork, not from the tailgate settings.
 *
 * [getBackDoorOpenedHeight] is the saved electric-tailgate opening height (15–100, e.g. 96).
 * BYD logs it as "The height when back door opened is 96" even while the trunk is shut.
 * Treating that value as "open" made walk-away lock refuse forever.
 *
 * Real signal: `BYDAutoBodyworkDevice.getDoorState(BODYWORK_CMD_DOOR_LUGGAGE_DOOR)` with
 * area 6. Same encoding as the four cabin doors: 0 closed, 1 open. Anything else is unknown.
 */
object TrunkSense {
    const val DOOR_LUGGAGE = 6
    const val STATE_CLOSED = 0
    const val STATE_OPEN = 1

    /** Maps a luggage-door [getDoorState] reading. Null / other values stay unknown. */
    fun fromLuggageDoorState(state: Int?): Boolean? = when (state) {
        STATE_CLOSED -> false
        STATE_OPEN -> true
        else -> null
    }

    /**
     * Combines the live luggage-door reading with the unused opening-height setting.
     * [openingHeight] is accepted only so tests can prove a saved 96 never means "open".
     */
    fun trunkOpen(luggageDoorState: Int?, openingHeight: Int? = null): Boolean? {
        // Height is a preference, not a sensor. Ignore it even when it looks like a percent.
        if (openingHeight != null && luggageDoorState == null) return null
        return fromLuggageDoorState(luggageDoorState)
    }
}
