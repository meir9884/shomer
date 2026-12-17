package com.shomer.core.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Reverse guide lines drawn the way BYD draws them, over our full rear picture.
 *
 * Geometry fitted on this car (tools/cal): the rear lens and camera pose against BYD's own view, then the
 * steering model against a recorded steering sweep of BYD's view (hundreds of frames, median error 1.6 cm
 * on the road). Style copied from BYD's screen: thin lines in its colours; on each side an outer line at the
 * car's width (red, then yellow, then green, with a small inward tick at each change) and a pair of yellow
 * wheel-track lines with a light yellow tint between them; a curved red line across behind the bumper.
 *
 * Paints into a 1280x960 transparent bitmap laid over the picture (already mirrored, like the picture).
 */
object GuidePainter {
    const val W = 1280
    const val H_PX = 960
    // Rear lens (Kannala–Brandt) and pose.
    private const val F = 350.6593; private const val CX = 636.3759; private const val CY = 497.4888
    private const val K1 = 1.900855; private const val K2 = -1.335138
    private const val H = 1.04189; private const val PITCH = 0.509797; private const val YAW = 0.0072705
    private const val ROLL = 0.0243297; private const val YLAT = -0.0033
    // Steering model: the car turns about a point on the line through the camera's foot (fitted).
    private const val RATIO = 18.3503; private const val OH = -0.04574; private const val WHEELBASE = 2.765
    // Lines (half-widths, m) and lengths along the path from the cross line (m).
    private const val OUTER = 0.975; private const val TRACK_A = 0.91; private const val TRACK_B = 0.75
    private const val RED_LEN = 0.66; private const val YELLOW_LEN = 1.60; private const val TOTAL = 2.85
    private const val TICK = 0.10

    private val RED = Color.rgb(212, 32, 33)
    private val YELLOW = Color.rgb(255, 248, 32)
    private val GREEN = Color.rgb(54, 221, 59)

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3.5f; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.BUTT
    }
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.argb(77, 255, 248, 32) }

    private val rot: Array<DoubleArray> = run {
        val b = arrayOf(doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(0.0, 0.0, -1.0), doubleArrayOf(1.0, 0.0, 0.0))
        mul(mul(mul(rx(PITCH), ry(YAW)), rz(ROLL)), b)
    }

    /** Clears [bmp] and paints the lines for a steering-wheel angle (degrees, as BYD reports it). */
    fun paint(bmp: Bitmap, steerDeg: Double) {
        bmp.eraseColor(Color.TRANSPARENT)
        val c = Canvas(bmp)
        for (side in doubleArrayOf(1.0, -1.0)) {
            val a = clip(path(side * TRACK_A, steerDeg))
            val b = clip(path(side * TRACK_B, steerDeg))
            // tint between the wheel-track pair
            val n = minOf(a.size, b.size)
            if (n > 1) {
                val p = Path(); var first = true
                for (i in 0 until n) first = addPoint(p, a[i], first)
                for (i in n - 1 downTo 0) first = addPoint(p, b[i], first)
                p.close(); c.drawPath(p, tint)
            }
            stroke(c, a, YELLOW); stroke(c, b, YELLOW)
            // outer line in distance bands, with inward ticks where the colour changes
            val o = clip(path(side * OUTER, steerDeg))
            val len = lengths(o)
            stroke(c, o.filterIndexed { i, _ -> len[i] <= RED_LEN }, RED)
            stroke(c, o.filterIndexed { i, _ -> len[i] in RED_LEN..YELLOW_LEN }, YELLOW)
            stroke(c, o.filterIndexed { i, _ -> len[i] >= YELLOW_LEN }, GREEN)
            tick(c, o, len, RED_LEN, side, RED)
            tick(c, o, len, YELLOW_LEN, side, YELLOW)
        }
        // curved red line across, behind the bumper
        stroke(c, (0..40).map { i -> val y = -OUTER + 2 * OUTER * i / 40.0; doubleArrayOf(cross(y), y) }, RED)
    }

    private fun cross(y: Double) = 1.05 + 0.2 * y * y

    /** Ground path (X back, Y left) of the point at lateral offset y while reversing with this steering. */
    private fun path(y: Double, steerDeg: Double): List<DoubleArray> {
        val n = 140; val total = abs(OH) + TOTAL + 1.6
        val d = Math.toRadians(steerDeg / RATIO)
        return if (abs(d) < 1e-5) (0 until n).map { i -> doubleArrayOf(total * i / (n - 1) - OH, y) }
        else {
            val r0 = WHEELBASE / tan(d)
            val r = abs(y - r0)
            val phi0 = atan2(y - r0, 0.0)
            val dir = -sign(y - r0)
            (0 until n).map { i ->
                val phi = phi0 + dir * (total * i / (n - 1)) / r
                doubleArrayOf(-OH + r * cos(phi), r0 + r * sin(phi))
            }
        }
    }

    /** From where the path crosses the red line, TOTAL metres along it. */
    private fun clip(p: List<DoubleArray>): List<DoubleArray> {
        val k = p.indexOfFirst { it[0] >= cross(it[1]) }
        if (k < 0) return emptyList()
        val out = ArrayList<DoubleArray>(); var acc = 0.0
        for (i in k until p.size) {
            if (i > k) acc += hypot(p[i][0] - p[i - 1][0], p[i][1] - p[i - 1][1])
            if (acc > TOTAL) break
            out += p[i]
        }
        return out
    }

    private fun lengths(p: List<DoubleArray>): DoubleArray {
        val l = DoubleArray(p.size)
        for (i in 1 until p.size) l[i] = l[i - 1] + hypot(p[i][0] - p[i - 1][0], p[i][1] - p[i - 1][1])
        return l
    }

    private fun tick(c: Canvas, p: List<DoubleArray>, len: DoubleArray, at: Double, side: Double, color: Int) {
        val i = len.indexOfFirst { it >= at }
        if (i < 1) return
        val tx = p[i][0] - p[i - 1][0]; val ty = p[i][1] - p[i - 1][1]; val tl = hypot(tx, ty)
        var nx = -ty / tl; var ny = tx / tl
        if (ny * side > 0) { nx = -nx; ny = -ny }   // point towards the car's middle
        stroke(c, listOf(p[i], doubleArrayOf(p[i][0] + nx * TICK, p[i][1] + ny * TICK)), color)
    }

    private fun stroke(c: Canvas, pts: List<DoubleArray>, color: Int) {
        if (pts.size < 2) return
        val p = Path(); var first = true
        for (g in pts) first = addPoint(p, g, first)
        line.color = color
        c.drawPath(p, line)
    }

    /** Adds a ground point to the path in picture pixels (mirrored, like the rear picture). */
    private fun addPoint(p: Path, g: DoubleArray, first: Boolean): Boolean {
        val px = project(g[0], g[1] + YLAT) ?: return first
        val x = (W - px[0]).toFloat(); val y = px[1].toFloat()
        if (first) p.moveTo(x, y) else p.lineTo(x, y)
        return false
    }

    private fun project(x: Double, y: Double): DoubleArray? {
        val gz = -H
        val cx = rot[0][0] * x + rot[0][1] * y + rot[0][2] * gz
        val cy = rot[1][0] * x + rot[1][1] * y + rot[1][2] * gz
        val cz = rot[2][0] * x + rot[2][1] * y + rot[2][2] * gz
        val norm = sqrt(cx * cx + cy * cy + cz * cz)
        val th = acos((cz / norm).coerceIn(-1.0, 1.0))
        if (th > 1.65) return null
        val phi = atan2(cy, cx)
        val rd = th * (1 + K1 * th * th + K2 * th * th * th * th)
        return doubleArrayOf(F * rd * cos(phi) + CX, F * rd * sin(phi) + CY)
    }

    private fun rx(a: Double) = arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, cos(a), -sin(a)), doubleArrayOf(0.0, sin(a), cos(a)))
    private fun ry(a: Double) = arrayOf(doubleArrayOf(cos(a), 0.0, sin(a)), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(-sin(a), 0.0, cos(a)))
    private fun rz(a: Double) = arrayOf(doubleArrayOf(cos(a), -sin(a), 0.0), doubleArrayOf(sin(a), cos(a), 0.0), doubleArrayOf(0.0, 0.0, 1.0))
    private fun mul(a: Array<DoubleArray>, b: Array<DoubleArray>) =
        Array(3) { i -> DoubleArray(3) { j -> a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j] } }
}
