package com.tvspam.phone

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.tvspam.phone.PointerMap.Point
import kotlin.math.hypot

/**
 * Uses the phone as a laser pointer: moves a cursor on the TV to where the phone points.
 *
 *   Volume +          tap; keep it pressed and move to drag
 *   Volume -          Back; keep it pressed to re-center
 *
 * [PointerMap] does the geometry. The orientation comes from the "game rotation vector"
 * (gyroscope and gravity, no compass, which goes wild near speakers and metal). It has no
 * fixed heading, so it drifts slowly and starts anywhere: hence a re-centering at each start.
 *
 * Main thread only. [onChange] is called when [mode] or [message] change.
 */
class Pointer(context: Context, private val tv: TvClient, private val onChange: () -> Unit) : SensorEventListener {

    enum class Mode { OFF, CALIBRATE, CENTER, ON }

    var mode = Mode.OFF
        private set
    var message = "Point at the TV with the phone, like a remote control"
        private set

    /** Let the TV highlight the item under the cursor, as with a mouse. */
    var highlight = true

    private class Sample(val time: Long, val pose: FloatArray, var x: Double = 0.0, var y: Double = 0.0)

    private val sensors = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val samples = ArrayDeque<Sample>()   // the last half second
    private val smoothX = SmoothValue()
    private val smoothY = SmoothValue()

    private var map: PointerMap? = null
    private val poses = ArrayList<FloatArray>()   // calibration so far

    // press in progress: where it started, and how the cursor is shifted while dragging
    private var pressed: Point? = null
    private var pressedAt = 0L
    private var dragShift: Point? = null
    private var backHeld = false
    private val handler = Handler(Looper.getMainLooper())

    // the cursor hides when the phone lies still
    private var restX = 0.0
    private var restY = 0.0
    private var restSince = 0L
    private var hidden = true

    // --- controls ---

    fun start() {
        if (mode != Mode.OFF) return
        when {
            sensor == null -> return say("This phone has no gyroscope")
            !tv.canPoint -> return say("Connect to the TV first")
        }
        samples.clear()
        sensors.registerListener(this, sensor, SAMPLE_US)
        val m = map
        mode = Mode.CALIBRATE   // on from here
        if (m == null || m.isOverhead) calibrate() else askCenter()
    }

    fun stop(why: String = "Pointer is off") {
        if (mode == Mode.OFF) return
        sensors.unregisterListener(this)
        handler.removeCallbacks(holdBack)
        release()
        tv.hideTargets()
        tv.hideCursor()
        mode = Mode.OFF
        say(why)
    }

    fun calibrate() {
        if (mode == Mode.OFF) return
        release()
        poses.clear()
        tv.hideCursor()
        mode = Mode.CALIBRATE
        showStep()
    }

    fun askCenter() {
        if (mode == Mode.OFF || map == null) return
        release()
        tv.hideCursor()
        mode = Mode.CENTER
        val text = "Point the phone at the circle and press Volume +"
        tv.showTargets(0, listOf(POINTS.last()), text)
        say(text)
    }

    /** Volume buttons, while the pointer is on. */
    fun onKey(event: KeyEvent) {
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (down && event.repeatCount == 0) select() else if (!down) release()
            return
        }
        if (down && event.repeatCount == 0) {
            backHeld = false
            handler.postDelayed(holdBack, LONG_PRESS_MS)
        } else if (!down) {
            handler.removeCallbacks(holdBack)
            if (!backHeld) back()
        }
    }

    private val holdBack = Runnable {
        if (mode != Mode.ON) return@Runnable
        backHeld = true
        askCenter()
    }

    private fun select() {
        when (mode) {
            Mode.CALIBRATE -> takePoint()
            Mode.CENTER -> {
                map?.recenter(steadyPose() ?: return)
                begin()
            }
            Mode.ON -> {
                // Pressing the button shakes the phone, so use where it pointed just before.
                val at = samples.lastOrNull { it.time <= now() - PRESS_SHAKE_MS } ?: samples.lastOrNull() ?: return
                if (hidden) return wake()
                pressed = Point(at.x, at.y)
                pressedAt = now()
                tv.touchDown(at.x.toInt(), at.y.toInt())
                tv.moveCursor(at.x, at.y, highlight)
            }
            Mode.OFF -> {}
        }
    }

    private fun release() {
        val p = pressed ?: return
        val s = dragShift
        val last = samples.lastOrNull()
        val end = if (s != null && last != null) inside(last.x + s.x, last.y + s.y) else p
        tv.touchUp(end.x.toInt(), end.y.toInt())
        pressed = null
        dragShift = null
    }

    private fun back() {
        when (mode) {
            Mode.ON -> tv.pressKey(KeyEvent.KEYCODE_BACK)
            Mode.CENTER -> begin()   // keep it as it was
            Mode.CALIBRATE ->
                if (poses.isNotEmpty()) {
                    poses.removeAt(poses.size - 1)
                    showStep()
                } else if (map != null) {
                    begin()
                } else {
                    stop()
                }
            Mode.OFF -> {}
        }
    }

    // --- calibration ---

    private fun showStep(problem: String = "") {
        val what = if (poses.size < 4) "yellow circle" else "middle circle"
        tv.showTargets(poses.size, POINTS, "${problem}Point the phone at the $what and press Volume +")
        say("${problem}Calibration ${poses.size + 1}/${POINTS.size}: point at the $what on the TV and press Volume +. Volume \u2212 goes back.")
    }

    private fun takePoint() {
        poses.add(steadyPose() ?: return)
        if (poses.size < POINTS.size) return showStep()
        val m = PointerMap.calibrate(poses, POINTS)
        poses.clear()
        if (m == null) return showStep("That didn't fit together, try again. ")
        map = m
        begin()
    }

    /** The average pose over a moment just before now, i.e. before the button shook the phone. */
    private fun steadyPose(): FloatArray? {
        val t = now()
        val recent = samples.filter { it.time in t - 350..t - PRESS_SHAKE_MS }.ifEmpty { samples.takeLast(1) }
        if (recent.isEmpty()) return null
        return FloatArray(9) { i -> recent.map { it.pose[i] }.average().toFloat() }
    }

    private fun begin() {
        tv.hideTargets()
        smoothX.reset()
        smoothY.reset()
        mode = Mode.ON
        wake()
        say("Volume + taps, hold it to drag. Volume \u2212 is Back, hold it to re-center.")
    }

    // --- sensor ---

    override fun onSensorChanged(event: SensorEvent) {
        if (mode == Mode.OFF) return
        val pose = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(pose, event.values)
        val previous = samples.lastOrNull()
        val sample = Sample(now(), pose, previous?.x ?: 0.0, previous?.y ?: 0.0)
        samples.addLast(sample)
        while (samples.first().time < sample.time - 500) samples.removeFirst()
        if (mode != Mode.ON) return

        val raw = map?.locate(pose)
        if (raw != null) {
            val dt = if (previous == null) 1.0 else (sample.time - previous.time).coerceAtLeast(1) / 1000.0
            val p = inside(smoothX.next(raw.x, dt), smoothY.next(raw.y, dt))
            sample.x = p.x
            sample.y = p.y
        }   // else it points away from the TV: leave the cursor where it was
        move(sample)
    }

    private fun move(s: Sample) {
        val p = pressed
        if (p != null) {
            var shift = dragShift
            if (shift == null) {
                // Hold still at first, so a tap isn't taken for a tiny scroll.
                if (s.time - pressedAt < 150 || hypot(s.x - p.x, s.y - p.y) < DRAG_START) return
                shift = Point(p.x - s.x, p.y - s.y)
                dragShift = shift
            }
            val to = inside(s.x + shift.x, s.y + shift.y)
            tv.touchMove(to.x.toInt(), to.y.toInt())
            tv.moveCursor(to.x, to.y, highlight)
            wake()
            return
        }
        if (hypot(s.x - restX, s.y - restY) > REST_RADIUS) {
            restX = s.x
            restY = s.y
            wake()
        } else if (!hidden && s.time - restSince > HIDE_AFTER_MS) {
            hidden = true
            tv.hideCursor()
        }
        if (!hidden) tv.moveCursor(s.x, s.y, highlight)
    }

    private fun wake() {
        hidden = false
        restSince = now()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun inside(x: Double, y: Double) =
        Point(x.coerceIn(0.0, TvClient.SCREEN_W - 1.0), y.coerceIn(0.0, TvClient.SCREEN_H - 1.0))

    private fun now() = SystemClock.elapsedRealtime()

    private fun say(text: String) {
        message = text
        onChange()
    }

    private companion object {
        const val SAMPLE_US = 10_000
        const val PRESS_SHAKE_MS = 90L
        const val LONG_PRESS_MS = 600L
        const val DRAG_START = 45.0
        const val REST_RADIUS = 20.0
        const val HIDE_AFTER_MS = 5000L

        // A bit inside the picture, so the whole target is visible.
        val POINTS = listOf(Point(80.0, 80.0), Point(1200.0, 80.0), Point(1200.0, 640.0), Point(80.0, 640.0), Point(640.0, 360.0))
    }
}
