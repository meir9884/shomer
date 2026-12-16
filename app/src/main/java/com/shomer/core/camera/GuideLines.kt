package com.shomer.core.camera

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
 * Reverse guide lines that follow the steering wheel, drawn on the full (uncropped) rear picture.
 *
 * Calibrated on this car (2026-12-16, tools/cal): the rear lens model and the camera's pose were fitted
 * to BYD's own reverse view, the same second, in three steering positions. With these numbers our lines
 * land where BYD draws its own (median ~4 px on the 1280x960 image). Lines are on the road plane:
 * - outer pair: the car's width (1.89 m); inner pair: BYD's inner lines (≈ wheel tracks);
 * - red near the car, yellow further, green far; a red cross line where BYD draws its own.
 *
 * Output: vertices in the overlay's normalized device coordinates, already mirrored like the picture.
 */
object GuideLines {
    // Rear camera, Kannala–Brandt fisheye: f, cx, cy, k1, k2 (pixels of the 1280x960 tile).
    private const val F = 350.6593; private const val CX = 636.3759; private const val CY = 497.4888
    private const val K1 = 1.900855; private const val K2 = -1.335138
    private const val TILE_W = 1280.0; private const val TILE_H = 960.0
    // Camera pose above the road and the steering model.
    private const val H = 1.04189; private const val PITCH = 0.509797; private const val YAW = 0.0072705
    private const val ROLL = 0.0243297; private const val YLAT = -0.0033
    private const val W_OUT = 1.89; private const val W_IN = 1.51169
    private const val D0 = 1.06713; private const val D3 = 3.90739
    private const val RATIO = 20.4573; private const val WHEELBASE = 2.765; private const val OVERHANG = 0.18974
    /** Distance bands from the cross line: red for the first 0.5 m, yellow to 1.6 m, then green. */
    private const val RED_TO = D0 + 0.5; private const val YELLOW_TO = D0 + 1.6

    const val RED = 0; const val YELLOW = 1; const val GREEN = 2

    /** One polyline in one colour: x,y pairs in normalized device coordinates. */
    class Strip(val color: Int, val xy: FloatArray)

    private val rot: Array<DoubleArray> = run {
        // ground (X back, Y left, Z up) → camera; same composition as the calibration (Rx·Ry·Rz·B).
        val b = arrayOf(doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(0.0, 0.0, -1.0), doubleArrayOf(1.0, 0.0, 0.0))
        mul(mul(mul(rx(PITCH), ry(YAW)), rz(ROLL)), b)
    }

    /** All strips for a steering-wheel angle (degrees, as BYD reports it). */
    fun build(steerDeg: Double): List<Strip> {
        val out = ArrayList<Strip>()
        val starts = ArrayList<DoubleArray>()
        for (y in doubleArrayOf(W_OUT / 2, -W_OUT / 2, W_IN / 2, -W_IN / 2)) {
            val path = path(y + YLAT, steerDeg)
            if (path.isEmpty()) continue
            if (abs(y) == W_OUT / 2) starts += path.first()
            // Split by distance band, sharing the boundary point so the line is continuous.
            var cur = ArrayList<DoubleArray>(); var band = band(path.first()[0])
            for (p in path) {
                val b = band(p[0])
                if (b != band) { cur += p; emit(out, band, cur); cur = arrayListOf(p); band = b } else cur += p
            }
            emit(out, band, cur)
        }
        if (starts.size == 2) {
            val a = starts[0]; val b = starts[1]
            emit(out, RED, (0..24).map { i -> val t = i / 24.0; doubleArrayOf(a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t) })
        }
        return out
    }

    private fun band(x: Double) = when { x < RED_TO -> RED; x < YELLOW_TO -> YELLOW; else -> GREEN }

    private fun emit(out: MutableList<Strip>, color: Int, pts: List<DoubleArray>) {
        if (pts.size < 2) return
        val xy = FloatArray(pts.size * 2)
        var n = 0
        for (g in pts) {
            val px = project(g[0], g[1]) ?: continue
            // Mirrored like the picture (rear view), then to normalized device coordinates (top = +1).
            xy[n++] = (((1.0 - px[0] / TILE_W) * 2.0) - 1.0).toFloat()
            xy[n++] = (1.0 - (px[1] / TILE_H) * 2.0).toFloat()
        }
        if (n >= 4) out += Strip(color, xy.copyOf(n))
    }

    /** The path of the rear-axle point at lateral offset y while reversing, where it is D0..D3 behind. */
    private fun path(y: Double, steerDeg: Double): List<DoubleArray> {
        val n = 90
        val total = OVERHANG + D3
        val delta = Math.toRadians(steerDeg / RATIO)
        val pts = ArrayList<DoubleArray>(n)
        if (abs(delta) < 1e-4) {
            for (i in 0 until n) { val s = total * i / (n - 1); pts += doubleArrayOf(s - OVERHANG, y) }
        } else {
            val r0 = WHEELBASE / tan(delta)
            val r = abs(y - r0)
            val phi0 = atan2(y - r0, 0.0)
            for (i in 0 until n) {
                val s = total * i / (n - 1)
                val phi = phi0 - sign(y - r0) * s / r
                pts += doubleArrayOf(-OVERHANG + r * cos(phi), r0 + r * sin(phi))
            }
        }
        return pts.filter { it[0] >= D0 }
    }

    /** Ground point (X back, Y left) → pixel in the raw rear tile, or null if behind the lens. */
    private fun project(x: Double, y: Double): DoubleArray? {
        val gx = x; val gy = y; val gz = -H
        val cx = rot[0][0] * gx + rot[0][1] * gy + rot[0][2] * gz
        val cy = rot[1][0] * gx + rot[1][1] * gy + rot[1][2] * gz
        val cz = rot[2][0] * gx + rot[2][1] * gy + rot[2][2] * gz
        val norm = sqrt(cx * cx + cy * cy + cz * cz)
        val th = acos((cz / norm).coerceIn(-1.0, 1.0))
        if (th > 1.65) return null
        val phi = atan2(cy, cx)
        val rd = th * (1 + K1 * th * th + K2 * th * th * th * th)
        val u = F * rd * cos(phi) + CX; val v = F * rd * sin(phi) + CY
        if (hypot(u - CX, v - CY) > 700) return null
        return doubleArrayOf(u, v)
    }

    private fun rx(a: Double) = arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, cos(a), -sin(a)), doubleArrayOf(0.0, sin(a), cos(a)))
    private fun ry(a: Double) = arrayOf(doubleArrayOf(cos(a), 0.0, sin(a)), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(-sin(a), 0.0, cos(a)))
    private fun rz(a: Double) = arrayOf(doubleArrayOf(cos(a), -sin(a), 0.0), doubleArrayOf(sin(a), cos(a), 0.0), doubleArrayOf(0.0, 0.0, 1.0))
    private fun mul(a: Array<DoubleArray>, b: Array<DoubleArray>) =
        Array(3) { i -> DoubleArray(3) { j -> a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j] } }
}
