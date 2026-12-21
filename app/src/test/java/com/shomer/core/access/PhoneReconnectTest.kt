package com.shomer.core.access

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneReconnectTest {
    private val mac = "AA:BB:CC:DD:EE:01"
    private val other = "BB:BB:CC:DD:EE:02"

    @Test fun backoffStartsAtThreeSecondsAndCapsAtTwoMinutes() {
        val r = PhoneReconnect()
        var now = 0L
        val waits = ArrayList<Long>()
        repeat(8) {
            val d = r.decide(now, listOf(mac), emptySet(), parkedOrOff = true, explicit = null)
            assertEquals(PhoneReconnect.Action.ATTEMPT, d.action)
            assertEquals(mac, d.address)
            val wait = r.noteAttempt(now)
            waits += wait
            assertEquals(PhoneReconnect.Action.WAIT, r.decide(now + 1, listOf(mac), emptySet(), true, null).action)
            now += wait
        }
        assertEquals(listOf(3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 96_000L, 120_000L, 120_000L), waits)
    }

    @Test fun explicitConnectSkipsWaitAndGearButNotAnotherPhone() {
        val r = PhoneReconnect()
        r.noteAttempt(0)
        val now = r.decide(1, emptyList(), emptySet(), parkedOrOff = false, explicit = mac)
        assertEquals(PhoneReconnect.Action.ATTEMPT, now.action)
        val stolen = r.decide(1, listOf(mac), setOf(other), parkedOrOff = true, explicit = mac)
        assertEquals(PhoneReconnect.Action.OTHER_PHONE, stolen.action)
        assertEquals(mac, stolen.address)
    }

    @Test fun alreadyConnectedPhoneIsNotDialedAgain() {
        val r = PhoneReconnect()
        val auto = r.decide(0, listOf(mac, other), setOf(mac.lowercase()), true, null)
        assertEquals(PhoneReconnect.Action.ALREADY, auto.action)
        val tap = r.decide(0, emptyList(), setOf(mac), false, explicit = mac.lowercase())
        assertEquals(PhoneReconnect.Action.ALREADY, tap.action)
        r.noteAttempt(0)
        r.noteAttempt(3_000)
        r.noteConnected()
        assertEquals(PhoneReconnect.BASE_MS, r.delayMs)
        assertEquals(PhoneReconnect.Action.ATTEMPT, r.decide(0, listOf(mac), emptySet(), true, null).action)
    }

    @Test fun autoReconnectOnlyWhileParkedOrOff() {
        assertTrue(PhoneReconnect.autoAllowed(powerOn = false, gearPark = false, speedKmh = 40))
        assertTrue(PhoneReconnect.autoAllowed(powerOn = true, gearPark = true, speedKmh = 0))
        assertFalse(PhoneReconnect.autoAllowed(powerOn = true, gearPark = false, speedKmh = 0))
        assertFalse(PhoneReconnect.autoAllowed(powerOn = true, gearPark = true, speedKmh = 8))
        val r = PhoneReconnect()
        assertEquals(PhoneReconnect.Action.NOT_NOW, r.decide(0, listOf(mac), emptySet(), false, null).action)
        assertEquals(PhoneReconnect.Action.NO_TARGET, r.decide(0, emptyList(), emptySet(), true, null).action)
        assertEquals(PhoneReconnect.Action.BAD_ADDRESS, r.decide(0, emptyList(), emptySet(), true, "not-a-mac").action)
        assertEquals(PhoneReconnect.Action.OTHER_PHONE, r.decide(0, listOf(mac), setOf(other), true, null).action)
    }

    @Test fun hfpClientProfileIs16AndConnectIsSafeWithoutARadio() {
        assertEquals(16, HfpHeadset.HEADSET_CLIENT)
        val link = HfpHeadset { null }
        assertFalse(link.connect("not-a-mac"))
        assertFalse(link.connect(mac))
        assertTrue(link.connectedAddresses().isEmpty())
        link.close()
    }
}
