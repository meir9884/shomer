package com.shomer.core.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowVentTest {
    @Test fun planOpensClosedWindowsAndNeverUsesSunroofBreath() {
        val planned = WindowVent.plan(intArrayOf(0, 0, 0, 0))
        assertEquals(listOf(1, 1, 1, 1), planned.toList())
        assertTrue(planned.none { it == WindowVent.SUNROOF_BREATH })
        assertEquals(WindowVent.STOP, WindowVent.commandToward(15))
        assertEquals(WindowVent.STOP, WindowVent.commandToward(13))
        assertEquals(WindowVent.STOP, WindowVent.commandToward(17))
        assertEquals(WindowVent.OPEN, WindowVent.commandToward(12))
        assertEquals(WindowVent.CLOSE, WindowVent.commandToward(18))
        assertEquals(15, WindowVent.TARGET)
        assertEquals(2, WindowVent.TOLERANCE)
        assertEquals(75L, WindowVent.POLL_MS)
    }

    @Test fun ventsToFifteenPercentThenStopsEachWindow() {
        val hal = FakeWindows(intArrayOf(0, 4, 8, 2), step = 4)
        var t = 0L
        val result = WindowVent.run(
            read = { area -> hal.percent(area) },
            write = { lf, rf, lr, rr -> hal.command(lf, rf, lr, rr) },
            sleep = { ms -> t += ms; hal.advance() },
            now = { t },
            carOff = false,
            mapWrite = { c, what -> if (c == 0) Controls.Result(true, what) else Controls.Result(false, "fail $c") },
        )
        assertTrue(result.ok)
        assertEquals(WindowVent.OPENED, result.message)
        assertTrue(hal.commands.none { cmd -> cmd.any { it == 5 } })
        assertTrue(hal.commands.any { cmd -> cmd.any { it == WindowVent.OPEN } })
        assertTrue(hal.commands.any { cmd -> cmd.any { it == WindowVent.STOP } })
        assertEquals(listOf(3, 3, 3, 3), hal.commands.last().toList())
        for (p in hal.positions) {
            assertTrue("stopped outside 15±2 at $p", p in 13..17)
        }
    }

    @Test fun honestErrorWhenOffCarWindowsDoNotMove() {
        val hal = FakeWindows(intArrayOf(0, 0, 0, 0), step = 0)
        var t = 0L
        val result = WindowVent.run(
            read = { area -> hal.percent(area) },
            write = { lf, rf, lr, rr -> hal.command(lf, rf, lr, rr) },
            sleep = { ms -> t += ms },
            now = { t },
            carOff = true,
            mapWrite = { c, what -> if (c == 0) Controls.Result(true, what) else Controls.Result(false, "fail $c") },
        )
        assertFalse(result.ok)
        assertEquals(WindowVent.DID_NOT_MOVE_OFF, result.message)
        assertEquals("הפקודה נשלחה אבל החלונות לא זזו כשהרכב כבוי", result.message)
        assertTrue(hal.commands.none { cmd -> cmd.any { it == 5 } })
        assertTrue(hal.commands.first().all { it == WindowVent.OPEN })
        assertEquals(listOf(3, 3, 3, 3), hal.commands.last().toList())
    }

    @Test fun alreadyAtVentDoesNotSendMotionOrBreath() {
        val hal = FakeWindows(intArrayOf(15, 14, 16, 15), step = 0)
        val result = WindowVent.run(
            read = { area -> hal.percent(area) },
            write = { lf, rf, lr, rr -> hal.command(lf, rf, lr, rr) },
            sleep = {},
            now = { 0L },
            carOff = false,
            mapWrite = { c, what -> Controls.Result(c == 0, what) },
        )
        assertTrue(result.ok)
        assertEquals(WindowVent.ALREADY, result.message)
        assertTrue(hal.commands.isEmpty())
    }

    private class FakeWindows(start: IntArray, private val step: Int) {
        val positions = start.clone()
        val commands = mutableListOf<IntArray>()
        private val dir = IntArray(4)

        fun percent(area: Int) = positions[area - 1]

        fun command(lf: Int, rf: Int, lr: Int, rr: Int): Int {
            val cmd = intArrayOf(lf, rf, lr, rr)
            commands += cmd
            for (i in 0..3) {
                dir[i] = when (cmd[i]) {
                    WindowVent.OPEN -> 1
                    WindowVent.CLOSE -> -1
                    else -> 0
                }
            }
            return 0
        }

        fun advance() {
            for (i in 0..3) {
                positions[i] = (positions[i] + dir[i] * step).coerceIn(0, 100)
            }
        }
    }
}
