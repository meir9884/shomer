package com.shomer.core.parked

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkedWifiTest {
    @Test fun wifiOnSettingAloneIsNotEnough() {
        // Radio disabled even if someone left wifi_on=1.
        assertFalse(ParkedNet.wifiReallyUp(wifiState = 1, operstate = "up", ipv4 = true))
        assertFalse(ParkedNet.wifiReallyUp(wifiState = 0, operstate = "up", ipv4 = true))
    }

    @Test fun enabledRadioNeedsLiveInterfaceOrIpv4() {
        assertTrue(ParkedNet.wifiReallyUp(ParkedNet.WIFI_STATE_ENABLED, "up", ipv4 = false))
        assertTrue(ParkedNet.wifiReallyUp(ParkedNet.WIFI_STATE_ENABLING, "down", ipv4 = true))
        assertFalse(ParkedNet.wifiReallyUp(ParkedNet.WIFI_STATE_ENABLED, "down", ipv4 = false))
        assertFalse(ParkedNet.wifiReallyUp(ParkedNet.WIFI_STATE_ENABLED, "", ipv4 = false))
    }
}
