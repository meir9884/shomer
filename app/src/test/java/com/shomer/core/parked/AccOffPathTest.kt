package com.shomer.core.parked

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AccOffPathTest {
    @Test fun radioRestoreDoesNotWaitForWhitelist() {
        val order = mutableListOf<String>()
        val holdWhitelist = CountDownLatch(1)
        val whitelistDone = AtomicBoolean(false)
        AccOffPath.enter(
            startWhitelistAsync = {
                Thread({
                    holdWhitelist.await(2, TimeUnit.SECONDS)
                    whitelistDone.set(true)
                    synchronized(order) { order += "whitelist" }
                }, "wl").start()
                synchronized(order) { order += "whitelist-async" }
            },
            restoreRadios = { synchronized(order) { order += "radios" } },
        )
        assertEquals(listOf("whitelist-async", "radios"), order.toList())
        assertFalse(whitelistDone.get())
        holdWhitelist.countDown()
        val deadline = System.currentTimeMillis() + 2_000
        while (!whitelistDone.get() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(whitelistDone.get())
    }

    @Test fun radioKeepaliveBurstsAtAccOffThenTwoAndSixSeconds() {
        assertEquals(listOf(0L), AccOffPath.dueBursts(0, emptySet()))
        assertEquals(listOf(2_000L), AccOffPath.dueBursts(2_000, setOf(0L)))
        assertEquals(listOf(6_000L), AccOffPath.dueBursts(6_000, setOf(0L, 2_000L)))
        assertTrue(AccOffPath.dueBursts(6_000, setOf(0L, 2_000L, 6_000L)).isEmpty())
        assertEquals(listOf(0L, 2_000L, 6_000L), AccOffPath.RADIO_AT_MS.toList())
    }
}
