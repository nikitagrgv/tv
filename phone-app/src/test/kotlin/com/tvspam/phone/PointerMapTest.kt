package com.tvspam.phone

import com.tvspam.phone.PointerMap.Point
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** Builds poses of a phone aimed at a picture in a room (metres: x right, y forward, z up). */
class PointerMapTest {

    private val points = listOf(Point(80.0, 80.0), Point(1200.0, 80.0), Point(1200.0, 640.0), Point(80.0, 640.0), Point(640.0, 360.0))

    private class Room(val origin: DoubleArray, val right: DoubleArray, val down: DoubleArray, var eye: DoubleArray)

    private fun wall() = Room(d(-1.0, 3.0, 1.9), d(2.0, 0.0, 0.0), d(0.0, 0.0, -1.125), d(0.6, 0.0, 1.0))
    // lying on the back, looking up: the picture's bottom is towards +y, or it would be mirrored
    private fun ceiling() = Room(d(-1.0, -0.56, 2.5), d(2.0, 0.0, 0.0), d(0.0, 1.125, 0.0), d(0.0, 0.0, 0.5))

    private fun d(vararg v: Double) = v
    private fun cross(a: DoubleArray, b: DoubleArray) =
        d(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])
    private fun unit(a: DoubleArray) = sqrt(a.sumOf { it * it }).let { n -> DoubleArray(3) { a[it] / n } }

    /** Aim [side] at a picture position, with the phone twisted by [roll] and the heading off by [yaw]. */
    private fun Room.pose(p: Point, side: PointerMap.Side, roll: Double = 0.0, yaw: Double = 0.0): FloatArray {
        val target = DoubleArray(3) { origin[it] + right[it] * p.x / 1280 + down[it] * p.y / 720 }
        var f = unit(DoubleArray(3) { target[it] - eye[it] })
        f = d(f[0] * cos(yaw) - f[1] * sin(yaw), f[0] * sin(yaw) + f[1] * cos(yaw), f[2])
        val a = unit(cross(f, if (kotlin.math.abs(f[2]) < 0.9) d(0.0, 0.0, 1.0) else d(0.0, 1.0, 0.0)))
        val b = cross(f, a)
        val x = DoubleArray(3) { a[it] * cos(roll) + b[it] * sin(roll) }   // across the phone
        // columns: where the phone's x, y and z axes point
        val y = if (side == PointerMap.Side.TOP) f else cross(DoubleArray(3) { -f[it] }, x)
        val z = cross(x, y)
        return FloatArray(9) { listOf(x, y, z)[it % 3][it / 3].toFloat() }
    }

    private fun error(map: PointerMap, room: Room, side: PointerMap.Side, roll: () -> Double, yaw: Double = 0.0): Double {
        var worst = 0.0
        for (i in 0..8) for (j in 0..8) {
            val p = Point(i * 160.0, j * 90.0)
            val hit = map.locate(room.pose(p, side, roll(), yaw))!!
            worst = maxOf(worst, hypot(hit.x - p.x, hit.y - p.y))
        }
        return worst
    }

    @Test
    fun `exact on wall and ceiling, however the phone is twisted`() {
        val random = Random(1)
        for (room in listOf(wall(), ceiling())) for (side in PointerMap.Side.values()) {
            val roll = { random.nextDouble(-0.6, 0.6) }
            val map = PointerMap.calibrate(points.map { room.pose(it, side, roll()) }, points)
            assertNotNull("$side", map)
            assertTrue("$side", error(map!!, room, side, roll) < 0.5)
        }
    }

    @Test
    fun `recenter restores a lost heading on a wall`() {
        val room = wall()
        val map = PointerMap.calibrate(points.map { room.pose(it, PointerMap.Side.TOP) }, points)!!
        assertFalse(map.isOverhead)
        map.recenter(room.pose(points[4], PointerMap.Side.TOP, yaw = 2.0))
        assertTrue(error(map, room, PointerMap.Side.TOP, { 0.0 }, yaw = 2.0) < 0.5)
    }

    @Test
    fun `recenter makes up for a small move`() {
        val room = wall()
        val map = PointerMap.calibrate(points.map { room.pose(it, PointerMap.Side.TOP) }, points)!!
        room.eye = d(0.9, 0.0, 1.0)
        assertTrue(error(map, room, PointerMap.Side.TOP, { 0.0 }) > 150)
        map.recenter(room.pose(points[4], PointerMap.Side.TOP))
        val left = error(map, room, PointerMap.Side.TOP, { 0.0 })
        assertTrue("$left", left < 60)   // the angle to the wall changed too
    }

    @Test
    fun `knows a ceiling, where recentering is not enough`() {
        val room = ceiling()
        assertTrue(PointerMap.calibrate(points.map { room.pose(it, PointerMap.Side.TOP) }, points)!!.isOverhead)
    }

    @Test
    fun `rejects nonsense`() {
        val room = wall()
        val good = points.map { room.pose(it, PointerMap.Side.TOP) }
        assertNull("never moved", PointerMap.calibrate(List(5) { good[0] }, points))
        assertNull("wrong order", PointerMap.calibrate(listOf(good[1], good[0], good[3], good[2], good[4]), points))
        assertNull("bad middle", PointerMap.calibrate(good.take(4) + listOf(good[0]), points))
    }

    @Test
    fun `pointing away gives nothing`() {
        val room = wall()
        val map = PointerMap.calibrate(points.map { room.pose(it, PointerMap.Side.TOP) }, points)!!
        assertNull(map.locate(room.pose(points[4], PointerMap.Side.TOP, yaw = Math.PI)))
    }

    @Test
    fun `smoothing calms shaking and keeps up with moves`() {
        val random = Random(3)
        val shaking = SmoothValue()
        val out = List(300) { shaking.next(500 + random.nextDouble(-8.0, 8.0), 0.01) }.drop(100)
        assertTrue("${out.max() - out.min()}", out.max() - out.min() < 6)
        val moving = SmoothValue()
        var last = 0.0
        for (i in 0..100) last = moving.next(i * 10.0, 0.01)   // 1000 px/s
        assertEquals(1000.0, last, 25.0)
    }
}
