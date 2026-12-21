package com.shomer.core.parked

/**
 * ACC-OFF radio recovery. BYD turns Wi-Fi off within a second of switch-off; waiting for the
 * 10 s keep-alive tick loses Telegram/zrok. For the first 60 s the parked thread checks radios
 * every 1.5 s. After that it returns to the existing 10 s tick. Keep-alive pokes stay on 10 s
 * so the car is not loaded harder.
 */
object AccOffRecovery {
    const val FAST_TICK_MS = 1_500L
    const val FAST_WINDOW_MS = 60_000L
    const val PARKED_TICK_MS = ParkHold.TICK_MS

    fun inFastWindow(parkedElapsedMs: Long): Boolean =
        parkedElapsedMs >= 0L && parkedElapsedMs < FAST_WINDOW_MS

    fun sleepMs(parked: Boolean, parkedElapsedMs: Long, drivingTickMs: Long): Long = when {
        !parked -> drivingTickMs
        inFastWindow(parkedElapsedMs) -> FAST_TICK_MS
        else -> PARKED_TICK_MS
    }

    /** Poke / MCU / ISP stay on the 10 s cadence even while radios are checked faster. */
    fun shouldFullKeepAlive(parkedElapsedMs: Long, lastFullElapsedMs: Long): Boolean {
        if (parkedElapsedMs <= 0L) return true
        if (lastFullElapsedMs < 0L) return true
        return parkedElapsedMs - lastFullElapsedMs >= PARKED_TICK_MS
    }

    enum class WifiAction { NONE, ENABLE, RECONNECT }

    /**
     * Radio off → enable. Radio on but STA not associated → reconnect.
     * Hotspot / keepalive-off / battery stop stay untouched.
     */
    fun wifiAction(
        keepalive: Boolean,
        radioEnabled: Boolean,
        associated: Boolean,
        hotspotOn: Boolean,
        radiosOk: Boolean,
    ): WifiAction {
        if (!keepalive || hotspotOn || !radiosOk) return WifiAction.NONE
        if (!radioEnabled) return WifiAction.ENABLE
        if (!associated) return WifiAction.RECONNECT
        return WifiAction.NONE
    }

    fun radioEnabled(wifiState: Int): Boolean =
        wifiState == ParkedNet.WIFI_STATE_ENABLED || wifiState == ParkedNet.WIFI_STATE_ENABLING

    /** Default-route interfaces from `/proc/net/route` (Destination 00000000). */
    fun defaultIfaces(routeTable: String): Set<String> {
        val out = linkedSetOf<String>()
        for (line in routeTable.lineSequence()) {
            val p = line.trim().split(Regex("\\s+"))
            if (p.size < 2) continue
            if (p[0].equals("Iface", ignoreCase = true)) continue
            if (p[1] == "00000000") out += p[0]
        }
        return out
    }

    fun isWifiIface(name: String): Boolean =
        name.startsWith("wlan") || name == "eth0"

    fun isCellIface(name: String): Boolean =
        name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("wwan") ||
            name.startsWith("radio") || name.startsWith("v4-rmnet")

    fun wifiHasDefaultRoute(ifaces: Set<String>): Boolean = ifaces.any { isWifiIface(it) }
    fun cellHasDefaultRoute(ifaces: Set<String>): Boolean = ifaces.any { isCellIface(it) }

    fun transport(ifaces: Set<String>): String {
        val wifi = wifiHasDefaultRoute(ifaces)
        val cell = cellHasDefaultRoute(ifaces)
        return when {
            wifi && cell -> "wifi+cellular"
            wifi -> "wifi"
            cell -> "cellular"
            ifaces.isEmpty() -> "none"
            else -> ifaces.sorted().joinToString(",")
        }
    }

    /**
     * Dead STA Wi-Fi must not stay the default network: Java DNS and zrok then fail even
     * though the car SIM is up. Drop the association (radio stays on) so cellular can take over.
     */
    fun shouldDropDeadWifi(
        associated: Boolean,
        wifiDefaultRoute: Boolean,
        dnsOk: Boolean,
        cellRoute: Boolean,
    ): Boolean = associated && wifiDefaultRoute && !dnsOk && cellRoute

    fun diagLine(
        wifiLockHeld: Boolean,
        transport: String,
        wifiRadio: Boolean,
        wifiAssociated: Boolean,
        cellData: Boolean,
        dnsOk: Boolean,
    ): String =
        "ACC-OFF diag: wifiLock=${if (wifiLockHeld) "held" else "not-held"} " +
            "transport=$transport wifiRadio=${if (wifiRadio) "on" else "off"} " +
            "wifiSta=${if (wifiAssociated) "up" else "down"} " +
            "cell=${if (cellData) "on" else "off"} dns=${if (dnsOk) "ok" else "fail"}"
}
