package com.tvspam.phone

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.hypot

/**
 * The TV's screen, live and touchable. Always 16:9, as large as fits.
 *
 * The stream runs only while it is [wanted] by the user, [visible] and [connected].
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class ScreenView(
    context: Context,
    private val tv: TvClient,
    private val scope: CoroutineScope,
    private val prefs: SharedPreferences,
    private val onChange: () -> Unit,
) : FrameLayout(context) {

    enum class Quality(val label: String, val w: Int, val h: Int, val bitRate: Int) {
        LOW("Low", 640, 360, 1_500_000),
        MED("Medium", 960, 540, 4_000_000),
        HIGH("High", 1280, 720, 8_000_000),
    }

    /** The user's on/off switch, remembered. */
    var wanted = prefs.getBoolean(WANTED_KEY, true)
        set(value) {
            field = value
            prefs.edit().putBoolean(WANTED_KEY, value).apply()
            sync()
            onChange()
        }

    var visible = false
        set(value) {
            field = value
            sync()
        }

    var connected = false
        set(value) {
            field = value
            sync()
        }

    var quality = Quality.values().firstOrNull { it.name == prefs.getString(QUALITY_KEY, null) } ?: Quality.MED
        set(value) {
            field = value
            prefs.edit().putString(QUALITY_KEY, value.name).apply()
            stop()
            sync()
        }

    /** What to do or what went wrong, "" if nothing. */
    var hint = ""
        private set(value) {
            field = value
            onChange()
        }

    private val texture = TextureView(context)
    private val cover = TextView(context)
    private var surface: Surface? = null
    private var mirror: ScreenMirror? = null

    // Keystone: the stream shows the picture as the projector warps it. Once the user has
    // tapped its corners (normalized, in this view) it is stretched back to fill the view.
    private var corners: FloatArray? = loadCorners()
    private var tapped: ArrayList<Float>? = null   // while calibrating

    private var downU = 0f
    private var downV = 0f
    private var dragging = false
    private var liveTouch = false

    init {
        texture.setOnTouchListener { _, e -> onTouch(e); true }
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                surface = Surface(st)
                straighten()
                sync()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = straighten()

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                stop()
                surface?.release()
                surface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        cover.apply {
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setTextColor(Color.parseColor("#9AA4AF"))
            textSize = 15f
            setOnClickListener { if (connected && !wanted) wanted = true }
        }
        addView(texture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(cover, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        sync()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        var w = MeasureSpec.getSize(widthSpec)
        var h = w * 9 / 16
        if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED && h > MeasureSpec.getSize(heightSpec)) {
            h = MeasureSpec.getSize(heightSpec)
            w = h * 16 / 9
        }
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
    }

    // --- stream ---

    private fun sync() {
        val s = surface
        if (wanted && visible && connected && s != null && s.isValid) {
            if (mirror == null) start(s)
            return
        }
        stop()
        showCover(
            when {
                !connected -> "Not connected to the TV"
                !wanted -> "Screen is off \u2014 tap to turn on"
                else -> ""
            }
        )
    }

    private fun start(s: Surface) {
        showCover("Loading the picture\u2026")
        lateinit var m: ScreenMirror
        m = ScreenMirror(tv, s, quality.w, quality.h, quality.bitRate) { state ->
            post {
                if (mirror !== m) return@post   // an old one
                if (state == "Mirroring") cover.visibility = View.GONE else showCover(state)
            }
        }
        mirror = m
        m.start()
    }

    fun stop() {
        mirror?.stop()
        mirror = null
    }

    private fun showCover(text: String) {
        cover.text = text
        cover.visibility = View.VISIBLE
    }

    // --- touch ---

    private fun onTouch(e: MotionEvent) {
        if (width == 0 || height == 0) return
        val u = (e.x / width).coerceIn(0f, 1f)
        val v = (e.y / height).coerceIn(0f, 1f)
        if (tapped != null) {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) takeCorner(u, v)
            return
        }
        if (!connected) return
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downU = u
                downV = v
                dragging = false
                liveTouch = tv.touchDown(tvX(u), tvY(v))
            }
            MotionEvent.ACTION_MOVE -> {
                // Ignore finger jitter, or the TV would see a tiny scroll instead of a tap.
                val moved = hypot((u - downU) * width, (v - downV) * height)
                if (!dragging && moved < 10 * resources.displayMetrics.density) return
                dragging = true
                if (liveTouch) tv.touchMove(tvX(u), tvY(v))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val (x1, y1) = tvX(downU) to tvY(downV)
                val (x2, y2) = if (dragging) tvX(u) to tvY(v) else x1 to y1
                if (liveTouch) {
                    tv.touchUp(x2, y2)
                    return
                }
                scope.launch {
                    try {
                        if (dragging) tv.swipe(x1, y1, x2, y2) else tv.tap(x1, y1)
                    } catch (ex: Throwable) {
                        hint = "Tap failed: ${ex.message}"
                    }
                }
            }
        }
    }

    private fun tvX(u: Float) = (u * TvClient.SCREEN_W).toInt().coerceIn(0, TvClient.SCREEN_W - 1)
    private fun tvY(v: Float) = (v * TvClient.SCREEN_H).toInt().coerceIn(0, TvClient.SCREEN_H - 1)

    // --- straightening ---

    val isStraightened: Boolean get() = corners != null

    fun startCalibration() {
        if (mirror == null) {
            hint = "Turn the screen on first"
            return
        }
        tapped = ArrayList()
        straighten()   // show it as it comes, so the corners can be tapped
        hint = "Tap the ${CORNER_NAMES[0]} corner of the TV picture"
    }

    private fun takeCorner(u: Float, v: Float) {
        val points = tapped ?: return
        points.add(u)
        points.add(v)
        if (points.size < 8) {
            hint = "Tap the ${CORNER_NAMES[points.size / 2]} corner"
            return
        }
        tapped = null
        corners = points.toFloatArray()
        prefs.edit().putString(CORNERS_KEY, points.joinToString(",")).apply()
        straighten()
        hint = ""
    }

    fun resetCalibration() {
        tapped = null
        corners = null
        prefs.edit().remove(CORNERS_KEY).apply()
        straighten()
        hint = ""
    }

    private fun loadCorners(): FloatArray? =
        prefs.getString(CORNERS_KEY, null)?.split(",")?.mapNotNull { it.toFloatOrNull() }
            ?.takeIf { it.size == 8 }?.toFloatArray()

    private fun straighten() {
        val w = texture.width.toFloat()
        val h = texture.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val m = Matrix()
        val c = corners
        if (c != null && tapped == null) {
            val from = FloatArray(8) { c[it] * if (it % 2 == 0) w else h }
            m.setPolyToPoly(from, 0, floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h), 0, 4)
        }
        texture.setTransform(m)
        texture.invalidate()
    }

    private companion object {
        const val WANTED_KEY = "screen_on"
        const val QUALITY_KEY = "screen_quality"
        const val CORNERS_KEY = "screen_calib"
        val CORNER_NAMES = arrayOf("top-left", "top-right", "bottom-right", "bottom-left")
    }
}
