package com.shomer.core.camera

/**
 * Size and place of the camera window on the car's screen (reverse, turn signal, parking sensors).
 * "full" lies exactly over BYD's own camera picture and does not move. The three small sizes sit in an upper
 * corner, or where the driver dragged them ("free"), so BYD's picture stays visible next to them.
 */
data class ViewWindow(val size: String = "full", val place: String = "right", val x: Int = 0, val y: Int = 0) {
    val small get() = size != "full"

    /** Width and height in pixels, in the camera's own 4:3. */
    fun box(fullW: Int, fullH: Int): Pair<Int, Int> = when (size) {
        "s" -> 400 to 300
        "m" -> 560 to 420
        "l" -> 760 to 570
        else -> fullW to fullH
    }

    /** The driver chose a size or a corner, or dragged the window (x and y together). Unknown values are ignored. */
    fun change(size: String?, place: String?, x: Int?, y: Int?): ViewWindow {
        var n = this
        if (size in SIZES) n = n.copy(size = size!!)
        if (place == "right" || place == "left") n = n.copy(place = place)
        if (x != null && y != null) n = n.copy(place = "free", x = x.coerceIn(0, 4000), y = y.coerceIn(0, 4000))
        return n
    }

    companion object {
        val SIZES = listOf("full", "l", "m", "s")
        val PLACES = listOf("right", "left", "free")
        /** Below the car's status bar. */
        const val TOP = 96
        const val SIDE = 16

        /** Upper left corner of a small window; always completely on a screen of [sw] x [sh]. */
        fun position(place: String, x: Int, y: Int, w: Int, h: Int, sw: Int, sh: Int): Pair<Int, Int> {
            val px = when (place) { "left" -> SIDE; "right" -> sw - w - SIDE; else -> x }
            val py = if (place == "free") y else TOP
            return px.coerceIn(0, maxOf(0, sw - w)) to py.coerceIn(0, maxOf(0, sh - h))
        }
    }
}
