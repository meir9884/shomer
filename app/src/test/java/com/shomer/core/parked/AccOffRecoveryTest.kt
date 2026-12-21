package com.shomer.core.parked

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccOffRecoveryTest {
    @Test fun fastWindowPollsEverySecondAndAHalfThenReturnsToTen() {
        assertEquals(1_500L, AccOffRecovery.sleepMs(parked = true, parkedElapsedMs = 0, drivingTickMs = 60_000))
        assertEquals(1_500L, AccOffRecovery.sleepMs(parked = true, parkedElapsedMs = 59_000, drivingTickMs = 60_000))
        assertEquals(10_000L, AccOffRecovery.sleepMs(parked = true, parkedElapsedMs = 60_000, drivingTickMs = 60_000))
        assertEquals(60_000L, AccOffRecovery.sleepMs(parked = false, parkedElapsedMs = 0, drivingTickMs = 60_000))
        assertTrue(AccOffRecovery.inFastWindow(0))
        assertTrue(AccOffRecovery.inFastWindow(59_999))
        assertFalse(AccOffRecovery.inFastWindow(60_000))
    }

    @Test fun keepAlivePokesStayOnTenSecondCadence() {
        assertTrue(AccOffRecovery.shouldFullKeepAlive(0, -1))
        assertFalse(AccOffRecovery.shouldFullKeepAlive(1_500, 0))
        assertFalse(AccOffRecovery.shouldFullKeepAlive(9_000, 0))
        assertTrue(AccOffRecovery.shouldFullKeepAlive(10_000, 0))
    }

    @Test fun wifiEnableOrReconnectAtAccOff() {
        assertEquals(
            AccOffRecovery.WifiAction.ENABLE,
            AccOffRecovery.wifiAction(true, radioEnabled = false, associated = false, hotspotOn = false, radiosOk = true),
        )
        assertEquals(
            AccOffRecovery.WifiAction.RECONNECT,
            AccOffRecovery.wifiAction(true, radioEnabled = true, associated = false, hotspotOn = false, radiosOk = true),
        )
        assertEquals(
            AccOffRecovery.WifiAction.NONE,
            AccOffRecovery.wifiAction(true, radioEnabled = true, associated = true, hotspotOn = false, radiosOk = true),
        )
        assertEquals(
            AccOffRecovery.WifiAction.NONE,
            AccOffRecovery.wifiAction(true, radioEnabled = false, associated = false, hotspotOn = true, radiosOk = true),
        )
    }

    @Test fun defaultRouteTransportAndDeadWifiFallback() {
        val table = """
            Iface	Destination	Gateway 	Flags	RefCnt	Use	Metric	Mask
            wlan0	00000000	0100A8C0	0003	0	0	0	00000000
            rmnet_data0	00000000	00000000	0001	0	0	0	00000000
        """.trimIndent()
        val both = AccOffRecovery.defaultIfaces(table)
        assertTrue(both.contains("wlan0"))
        assertEquals("wifi+cellular", AccOffRecovery.transport(both))
        assertEquals("cellular", AccOffRecovery.transport(setOf("rmnet_data0")))
        assertEquals("none", AccOffRecovery.transport(emptySet()))
        assertTrue(AccOffRecovery.shouldDropDeadWifi(associated = true, wifiDefaultRoute = true, dnsOk = false, cellRoute = true))
        assertFalse(AccOffRecovery.shouldDropDeadWifi(associated = true, wifiDefaultRoute = true, dnsOk = true, cellRoute = true))
        assertFalse(AccOffRecovery.shouldDropDeadWifi(associated = true, wifiDefaultRoute = true, dnsOk = false, cellRoute = false))
    }

    @Test fun diagLineNamesLockAndTransport() {
        val line = AccOffRecovery.diagLine(true, "cellular", wifiRadio = true, wifiAssociated = false, cellData = true, dnsOk = true)
        assertTrue(line.contains("wifiLock=held"))
        assertTrue(line.contains("transport=cellular"))
        assertTrue(line.contains("dns=ok"))
    }
}
