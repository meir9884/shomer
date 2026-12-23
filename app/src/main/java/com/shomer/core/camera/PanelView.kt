package com.shomer.core.camera

/**
 * What the live panel on the car's own screen shows: one camera (or all four when [cam] is null) and the
 * part of its picture ([x], [y], [w], [h], as fractions, y down). [mirror] and [flat] apply to one camera only.
 */
data class PanelView(
    val cam: Cam? = null, val x: Float = 0f, val y: Float = 0f, val w: Float = 1f, val h: Float = 1f,
    val mirror: Boolean = false, val flat: Boolean = false,
) {
    companion object {
        /** Whatever the page sends becomes a rectangle inside the picture, never smaller than 1/8 of it. */
        fun of(cam: String, x: Double, y: Double, w: Double, h: Double, mirror: Boolean, flat: Boolean): PanelView {
            fun size(v: Double) = if (v.isNaN()) 1f else v.toFloat().coerceIn(0.125f, 1f)
            fun start(v: Double, size: Float) = if (v.isNaN()) 0f else v.toFloat().coerceIn(0f, 1f - size)
            val c = Cam.values().firstOrNull { it.name.equals(cam, true) }
            val sw = size(w); val sh = size(h)
            return PanelView(c, start(x, sw), start(y, sh), sw, sh, mirror && c != null, flat && c != null)
        }
    }
}
