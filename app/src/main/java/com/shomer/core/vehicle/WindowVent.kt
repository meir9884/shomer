package com.shomer.core.vehicle

/**
 * Side-window vent: close the loop at 15% using live percentages.
 * Facts from OverDrive's DiLink 3.0 bodywork path: `setAllWindowState` 1=open,
 * 2=close, 3=stop; value 5 is sunroof breath only and must never be sent to
 * the four side windows. `getWindowOpenPercent` areas 1–4 are LF/RF/LR/RR.
 */
internal object WindowVent {
    const val TARGET = 15
    const val TOLERANCE = 2
    const val POLL_MS = 75L
    const val TIMEOUT_MS = 8_000L
    const val OPEN = 1
    const val CLOSE = 2
    const val STOP = 3
    /** Sunroof-only breath. Never a side-window command. */
    const val SUNROOF_BREATH = 5

    const val OPENED = "החלונות נפתחים לאוורור"
    const val ALREADY = "החלונות כבר באוורור"
    const val DID_NOT_MOVE_OFF = "הפקודה נשלחה אבל החלונות לא זזו כשהרכב כבוי"
    const val DID_NOT_MOVE = "הפקודה נשלחה אבל החלונות לא זזו"
    const val NO_ANSWER = "הרכב לא ענה"

    fun atTarget(percent: Int) = kotlin.math.abs(percent - TARGET) <= TOLERANCE

    /** 1 open, 2 close, 3 already at 15% ± 2%. Never 5. */
    fun commandToward(percent: Int): Int = when {
        percent !in 0..100 -> STOP
        atTarget(percent) -> STOP
        percent < TARGET -> OPEN
        else -> CLOSE
    }

    fun plan(positions: IntArray): IntArray = IntArray(4) { commandToward(positions[it]) }

    fun run(
        read: (area: Int) -> Int?,
        write: (Int, Int, Int, Int) -> Int,
        sleep: (Long) -> Unit,
        now: () -> Long,
        carOff: Boolean,
        mapWrite: (Int, String) -> Controls.Result,
    ): Controls.Result {
        val start = readAll(read) ?: return Controls.Result(false, if (carOff) DID_NOT_MOVE_OFF else NO_ANSWER)
        if (start.all { atTarget(it) }) return Controls.Result(true, ALREADY)

        val planned = plan(start)
        check(planned.none { it == SUNROOF_BREATH })
        val started = mapWrite(write(planned[0], planned[1], planned[2], planned[3]), OPENED)
        if (!started.ok) return started

        val moving = BooleanArray(4) { planned[it] == OPEN || planned[it] == CLOSE }
        val deadline = now() + TIMEOUT_MS
        try {
            while (moving.any { it } && now() < deadline) {
                sleep(POLL_MS)
                val stop = IntArray(4) { STOP }
                var anyStop = false
                for (i in 0..3) {
                    if (!moving[i]) continue
                    val nowPct = read(i + 1) ?: continue
                    if (atTarget(nowPct) || crossed(nowPct, planned[i])) {
                        moving[i] = false
                        anyStop = true
                    } else {
                        stop[i] = planned[i]
                    }
                }
                if (anyStop) {
                    check(stop.none { it == SUNROOF_BREATH })
                    write(stop[0], stop[1], stop[2], stop[3])
                }
            }
        } finally {
            write(STOP, STOP, STOP, STOP)
        }

        val end = readAll(read) ?: start
        val needed = (0..3).filter { planned[it] == OPEN || planned[it] == CLOSE }
        val moved = needed.any { end[it] != start[it] }
        if (!moved) return Controls.Result(false, if (carOff) DID_NOT_MOVE_OFF else DID_NOT_MOVE)
        return Controls.Result(true, OPENED)
    }

    private fun crossed(now: Int, command: Int): Boolean = when (command) {
        OPEN -> now >= TARGET - TOLERANCE
        CLOSE -> now <= TARGET + TOLERANCE
        else -> atTarget(now)
    }

    private fun readAll(read: (Int) -> Int?): IntArray? {
        val out = IntArray(4)
        for (area in 1..4) {
            val p = read(area) ?: return null
            if (p !in 0..100) return null
            out[area - 1] = p
        }
        return out
    }
}
