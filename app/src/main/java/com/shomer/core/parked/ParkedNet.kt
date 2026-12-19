package com.shomer.core.parked

import com.shomer.core.camera.BatteryKeeper
import com.shomer.core.health.Level

/**
 * Parked radio keepalive decisions. Pure logic: no Android, no threads. The car always comes first.
 *
 * Wi-Fi: optional, skipped while the car's own hotspot / tethering is on (the phone may be on it).
 * Cellular: optional and off by default; never turns mobile data on from scratch.
 * Both skip when Health is strained/critical or the 12V / big battery is already in BatteryKeeper's stop zone.
 */
object ParkedNet {
    enum class Wifi { NONE, ENABLE }
    enum class Cell { NONE, RESTORE }

    fun radiosAllowed(health: Level, volt12: Double?, soc: Double?, minSoc: Int): Boolean {
        if (health == Level.CRITICAL || health == Level.STRAINED) return false
        if (volt12 != null && volt12 < BatteryKeeper.HARD_STOP) return false
        if (soc != null && minSoc > 0 && soc <= minSoc) return false
        return true
    }

    fun wifi(
        parked: Boolean, keepalive: Boolean, wifiUp: Boolean, hotspotOn: Boolean, radiosOk: Boolean,
    ): Wifi {
        if (!parked || !keepalive || !radiosOk) return Wifi.NONE
        if (hotspotOn) return Wifi.NONE
        if (wifiUp) return Wifi.NONE
        return Wifi.ENABLE
    }

    /**
     * [dataWanted] is true only when this parked stay already saw mobile data on.
     * A user who turned data off is left alone.
     */
    fun cell(
        parked: Boolean, keepalive: Boolean, dataWanted: Boolean, dataOn: Boolean, radiosOk: Boolean,
    ): Cell {
        if (!parked || !keepalive || !radiosOk) return Cell.NONE
        if (!dataWanted) return Cell.NONE
        if (dataOn) return Cell.NONE
        return Cell.RESTORE
    }
}
