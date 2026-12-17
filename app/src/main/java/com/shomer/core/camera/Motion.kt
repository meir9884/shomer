package com.shomer.core.camera

import kotlin.math.abs

/**
 * Cheap motion detection for parked Sentry, on a tiny picture: the 2x2 camera grid scaled to
 * [W]x[H] (each camera 80x60), 3 times a second. Pure Kotlin, no GPU waits, ~20k pixels per look.
 *
 * Per pixel it keeps a slowly updated background; a pixel "moved" when it differs by more than
 * [DIFF] grey levels. A camera reports motion when the moved share stays between [MIN_SHARE] and
 * [MAX_SHARE] on [CONFIRM] looks in a row:
 * - below MIN_SHARE: noise, rain drops, a leaf;
 * - above MAX_SHARE: the light changed (headlights, a cloud, street lamps) — the background is
 *   re-learnt at once instead of raising an alarm;
 * - the bottom [BODY_ROWS] of each camera see the car's own body and are ignored.
 */
class Motion {
    private val bg = FloatArray(W * H)
    private var primed = false
    private val streak = IntArray(4)

    /** Result of one look: the camera with the most motion (or -1) and its moved share per camera. */
    data class Look(val cam: Int, val share: FloatArray)

    /**
     * [luma] holds W*H grey values (0..255), row 0 at the top. Grid layout as the recorder draws it:
     * top-left front, top-right rear, bottom-left left, bottom-right right.
     */
    fun look(luma: IntArray): Look {
        val share = FloatArray(4)
        if (!primed) {
            for (i in bg.indices) bg[i] = luma[i].toFloat()
            primed = true
            return Look(-1, share)
        }
        val tw = W / 2; val th = H / 2
        val counted = tw * (th - BODY_ROWS)
        for (t in 0 until 4) {
            val x0 = (t % 2) * tw; val y0 = (t / 2) * th
            var moved = 0
            for (y in y0 until y0 + th - BODY_ROWS) {
                var i = y * W + x0
                for (x in 0 until tw) {
                    if (abs(luma[i] - bg[i]) > DIFF) moved++
                    i++
                }
            }
            share[t] = moved.toFloat() / counted
        }
        var best = -1
        for (t in 0 until 4) {
            val s = share[t]
            when {
                s > MAX_SHARE -> { relearn(t, luma); streak[t] = 0 }
                s >= MIN_SHARE -> streak[t]++
                else -> streak[t] = 0
            }
            if (streak[t] >= CONFIRM && (best < 0 || share[t] > share[best])) best = t
        }
        // Slowly follow the scene (also where things moved, so a parked newcomer fades in after ~10 s).
        for (i in bg.indices) bg[i] += (luma[i] - bg[i]) * LEARN
        return Look(best, share)
    }

    private fun relearn(t: Int, luma: IntArray) {
        val tw = W / 2; val th = H / 2
        val x0 = (t % 2) * tw; val y0 = (t / 2) * th
        for (y in y0 until y0 + th) for (x in x0 until x0 + tw) bg[y * W + x] = luma[y * W + x].toFloat()
    }

    companion object {
        const val W = 160
        const val H = 120
        const val DIFF = 28
        const val MIN_SHARE = 0.008f
        const val MAX_SHARE = 0.40f
        const val CONFIRM = 2
        const val BODY_ROWS = 14
        const val LEARN = 0.04f

        /** Grid tile (as [look] numbers them) → the camera's Hebrew name. */
        val TILE_NAMES = arrayOf("קדמית", "אחורית", "שמאל", "ימין")
    }
}
