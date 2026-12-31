package com.tvspam.phone

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Turns the phone's orientation into a position on the TV picture. Pure math, no Android.
 *
 * Seen from one spot, the direction a phone points in and the point it hits on a flat picture
 * are related by a projective transform: 8 unknowns, which four known points determine. That
 * covers any angle to the wall or ceiling and the projector's keystone. A fifth point tells
 * whether the calibration is any good, and which side of the phone the user points with.
 *
 * A pose is the 3x3 rotation matrix from the phone's axes to the world's (z is up), row by
 * row. Working with directions instead of yaw/pitch/roll means nothing special happens when
 * the phone points straight up.
 */
class PointerMap private constructor(private val side: Side, private val fit: Fit, private val center: Vec) {

    class Point(val x: Double, val y: Double)

    enum class Side(internal val axis: Vec) {
        TOP(Vec(0.0, 1.0, 0.0)),     // the top edge, like a remote control
        BACK(Vec(0.0, 0.0, -1.0));   // the camera side, like taking a photo

        internal fun direction(pose: FloatArray) = Vec(
            pose[0] * axis.x + pose[1] * axis.y + pose[2] * axis.z,
            pose[3] * axis.x + pose[4] * axis.y + pose[5] * axis.z,
            pose[6] * axis.x + pose[7] * axis.y + pose[8] * axis.z,
        ).unit()
    }

    private var correction: (Vec) -> Vec = { it }

    /**
     * Whether the picture is so far up (a ceiling) that [recenter] can't restore a lost
     * heading: turning around the vertical axis then turns the picture instead of moving it.
     */
    val isOverhead: Boolean get() = abs(center.z) > 0.85

    /** Where the phone points, possibly outside the picture. Null if it points away from it. */
    fun locate(pose: FloatArray): Point? = fit.locate(correction(side.direction(pose)))

    /** The phone points at the middle of the picture now: undo sensor drift and small moves. */
    fun recenter(pose: FloatArray) {
        val d = side.direction(pose)
        // Drift is a turn around the vertical axis, so undo that first, then the remainder.
        val turn = if (isOverhead) 0.0 else atan2(center.y, center.x) - atan2(d.y, d.x)
        val axis = d.turned(turn).cross(center)
        val angle = acos(d.turned(turn).dot(center).coerceIn(-1.0, 1.0))
        correction = { v ->
            if (axis.length() < 1e-9) v.turned(turn) else v.turned(turn).rotated(axis.unit(), angle)
        }
    }

    internal data class Vec(val x: Double, val y: Double, val z: Double) {
        fun dot(o: Vec) = x * o.x + y * o.y + z * o.z
        fun cross(o: Vec) = Vec(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
        operator fun plus(o: Vec) = Vec(x + o.x, y + o.y, z + o.z)
        operator fun times(k: Double) = Vec(x * k, y * k, z * k)
        fun length() = sqrt(dot(this))
        fun unit() = this * (1 / length())

        /** Around the vertical axis. */
        fun turned(a: Double) = Vec(x * cos(a) - y * sin(a), x * sin(a) + y * cos(a), z)
        fun rotated(axis: Vec, a: Double) =
            this * cos(a) + axis.cross(this) * sin(a) + axis * (axis.dot(this) * (1 - cos(a)))
    }

    /** The projective transform for one set of corner directions. */
    internal class Fit private constructor(
        private val middle: Vec, private val right: Vec, private val down: Vec, private val h: DoubleArray,
    ) {
        fun locate(d: Vec): Point? {
            val ahead = d.dot(middle)
            if (ahead < 0.1) return null
            val u = d.dot(right) / ahead
            val v = d.dot(down) / ahead
            val w = h[6] * u + h[7] * v + 1
            if (w < 0.05) return null
            return Point((h[0] * u + h[1] * v + h[2]) / w, (h[3] * u + h[4] * v + h[5]) / w)
        }

        /** The direction that [locate] maps to [p]. */
        fun direction(p: Point): Vec {
            val a = h[0] - p.x * h[6]; val b = h[1] - p.x * h[7]; val r = p.x - h[2]
            val c = h[3] - p.y * h[6]; val e = h[4] - p.y * h[7]; val s = p.y - h[5]
            val det = a * e - b * c
            return (middle + right * ((r * e - b * s) / det) + down * ((a * s - r * c) / det)).unit()
        }

        companion object {
            /** Null if the directions can't be four corners of a picture, in clockwise order. */
            fun of(corners: List<Vec>, points: List<Point>): Fit? {
                val sum = corners.reduce(Vec::plus)
                if (sum.length() < 1) return null
                val middle = sum.unit()
                // any two axes will do, as long as they keep "clockwise" clockwise
                val right = middle.cross(if (abs(middle.x) < 0.8) Vec(1.0, 0.0, 0.0) else Vec(0.0, 1.0, 0.0)).unit()
                val down = middle.cross(right)
                if (corners.any { it.dot(middle) < 0.2 }) return null
                val uv = corners.map { it.dot(right) / it.dot(middle) to it.dot(down) / it.dot(middle) }
                for (i in 0 until 4) {
                    val (a, b, c) = Triple(uv[i], uv[(i + 1) % 4], uv[(i + 2) % 4])
                    val abx = b.first - a.first; val aby = b.second - a.second
                    val bcx = c.first - b.first; val bcy = c.second - b.second
                    if (hypot(abx, aby) < MIN_SIDE) return null
                    if (abx * bcy - aby * bcx < 0.2 * hypot(abx, aby) * hypot(bcx, bcy)) return null
                }
                val rows = ArrayList<DoubleArray>()
                for (i in 0 until 4) {
                    val (u, v) = uv[i]
                    val (x, y) = points[i].x to points[i].y
                    rows.add(doubleArrayOf(u, v, 1.0, 0.0, 0.0, 0.0, -x * u, -x * v, x))
                    rows.add(doubleArrayOf(0.0, 0.0, 0.0, u, v, 1.0, -y * u, -y * v, y))
                }
                return solve(rows)?.let { Fit(middle, right, down, it) }
            }

            /** Gauss-Jordan elimination; each row ends with its right-hand side. */
            private fun solve(m: MutableList<DoubleArray>): DoubleArray? {
                val n = m.size
                for (i in 0 until n) {
                    val best = (i until n).maxByOrNull { abs(m[it][i]) }!!
                    if (abs(m[best][i]) < 1e-12) return null
                    m[i] = m[best].also { m[best] = m[i] }
                    for (r in 0 until n) if (r != i) {
                        val f = m[r][i] / m[i][i]
                        for (c in i..n) m[r][c] -= f * m[i][c]
                    }
                }
                return DoubleArray(n) { m[it][n] / m[it][it] }
            }
        }
    }

    companion object {
        private const val MIN_SIDE = 3 * PI / 180   // a picture is at least a few degrees wide
        private const val MAX_CENTER_ERROR = 0.12   // of the picture's width

        /**
         * [poses] were taken while pointing at [points]: the top left, top right, bottom right
         * and bottom left ones, then the middle. Null if they don't fit together.
         */
        fun calibrate(poses: List<FloatArray>, points: List<Point>): PointerMap? {
            var best: PointerMap? = null
            var bestError = MAX_CENTER_ERROR * (points[1].x - points[0].x)
            for (side in Side.values()) {
                val directions = poses.map { side.direction(it) }
                val fit = Fit.of(directions.take(4), points) ?: continue
                val hit = fit.locate(directions[4]) ?: continue
                val error = hypot(hit.x - points[4].x, hit.y - points[4].y)
                if (error < bestError) {
                    bestError = error
                    best = PointerMap(side, fit, fit.direction(points[4]))
                }
            }
            return best
        }
    }
}

/**
 * One Euro filter: smooths hand shake while the pointer is slow, follows closely when it is
 * fast. See https://gery.casiez.net/1euro/
 */
class SmoothValue(private val minCutoff: Double = 1.2, private val speedFactor: Double = 0.012) {
    private var value = Double.NaN
    private var speed = 0.0

    fun reset() {
        value = Double.NaN
    }

    fun next(raw: Double, dt: Double): Double {
        if (value.isNaN() || dt > 0.3) {
            speed = 0.0
            value = raw
            return raw
        }
        speed += alpha(1.0, dt) * ((raw - value) / dt - speed)
        value += alpha(minCutoff + speedFactor * abs(speed), dt) * (raw - value)
        return value
    }

    private fun alpha(cutoff: Double, dt: Double): Double {
        val t = 2 * PI * cutoff * dt
        return t / (t + 1)
    }
}
