package com.tvspam.phone

import android.Manifest
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.graphics.SurfaceTexture
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import kotlin.math.hypot
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import dadb.AdbKeyPair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private val tv = TvClient { assets.open("tv-agent.jar").use { it.readBytes() } }
    private val ui = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val keyPair: AdbKeyPair by lazy { AdbKeys.load(this) }

    private lateinit var ipField: EditText
    private lateinit var portField: EditText
    private lateinit var connectBtn: Button
    private lateinit var searchBtn: Button
    private var searchJob: Job? = null
    private lateinit var status: TextView
    private lateinit var secResult: TextView
    private lateinit var tunnelBtn: Button
    private lateinit var tunnelStatus: TextView
    private lateinit var textField: EditText
    private val remoteButtons = mutableListOf<View>()

    // what we're connected to (kept while reconnecting), and the pairing link to the TV app
    private class Target(val ip: String, val port: Int)
    private var target: Target? = null
    private var pairSession: PairSession? = null
    private var reconnectJob: Job? = null
    private lateinit var pointerBtn: Button
    private lateinit var centerBtn: Button
    private lateinit var calibrateBtn: Button
    private lateinit var pointerStatus: TextView
    private var pointerWasOn = false
    private val pointer: Pointer by lazy { Pointer(this, tv) { renderPointer() } }
    private val ignoreBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {}   // only the Stop button ends the pointer
    }

    private val tunnel = TunnelMonitor(this) { renderTunnel() }
    private var pendingLink: String? = null   // shared to us, opens on the TV once connected
    private val linkMutex = Mutex()   // opening and closing links never overlap

    // live text mirror state
    @Volatile
    private var suppressWatcher = false
    private var sentText = ""
    private val textMutex = Mutex()

    // screen mirror state
    private var mirror: ScreenMirror? = null
    private lateinit var textureView: TextureView
    private var mirrorSurface: Surface? = null
    private lateinit var mirrorStatus: TextView
    private lateinit var screenTextField: EditText
    private lateinit var mirrorToggleBtn: Button
    private lateinit var mirrorOverlay: TextView
    @Volatile
    private var wantMirror = false
    private var quality = Quality.MED
    private val qualityButtons = mutableListOf<Button>()

    // keystone de-warp: 4 normalized corners of the TV picture within the mirror view.
    // When calibrated, the picture is transformed to fill the view (so taps are linear);
    // during calibration the raw (warped) picture is shown so the corners can be tapped.
    private var calibrated = false
    private val calibCorners = FloatArray(8)
    private var calibrating = false
    private var calibIndex = 0
    private val cornerNames = arrayOf("top-left", "top-right", "bottom-right", "bottom-left")
    private var downU = 0f
    private var downV = 0f
    private var dragging = false
    private var liveTouch = false

    private enum class Quality(val label: String, val w: Int, val h: Int, val bitRate: Int) {
        LOW("Low", 640, 360, 1_500_000),
        MED("Medium", 960, 540, 4_000_000),
        HIGH("High", 1280, 720, 8_000_000),
    }

    private val tabButtons = mutableListOf<Button>()
    private val tabViews = mutableListOf<View>()

    private val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
    private val match = LinearLayout.LayoutParams.MATCH_PARENT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(match, 0, 1f)
        }

        addTab(tabBar, content, "Connection", connectionPanel())
        addTab(tabBar, content, "Remote", remotePanel())
        addTab(tabBar, content, "Screen", screenPanel())
        addTab(tabBar, content, "Pointer", pointerPanel())

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tabBar)
            addView(content)
        }
        setContentView(root)
        loadCalibration()
        onBackPressedDispatcher.addCallback(this, ignoreBack)
        renderPointer()
        tv.onLost = { runOnUiThread { onLinkLost() } }

        selectTab(0)
        setRemoteEnabled(false)
        if (savedInstanceState != null || !handleShare(intent)) {
            doSearch(autoConnect = false)   // try to find the TV on launch
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    // --- share a link to the TV ---

    private fun handleShare(intent: Intent): Boolean {
        if (intent.action != Intent.ACTION_SEND) return false
        val url = Regex("""https?://\S+""").find(intent.getStringExtra(Intent.EXTRA_TEXT) ?: "")?.value
        if (url == null) {
            toast("There is no link in what you shared")
            return false
        }
        pendingLink = url
        if (target != null) {
            openPendingLink()   // while reconnecting it stays pending
        } else {
            searchJob?.cancel()
            ui.launch { connectTo(ipField.text.toString().trim()) }
        }
        return true
    }

    private fun openPendingLink() {
        val url = pendingLink ?: return
        if (!tv.isConnected) return
        pendingLink = null
        ui.launch {
            try {
                tv.openLink(url)
                toast("Opened on the TV")
            } catch (e: Throwable) {
                toast("Couldn't open it on the TV: ${e.message}")
            }
        }
    }

    // --- TV internet through this phone ---

    private fun toggleTunnel() {
        if (tunnel.state != null) {
            TunnelService.stop(this)
            return
        }
        tunnel.lastMessage = null
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        TunnelService.start(this, ipField.text.toString().trim(), port())
        // Without this, Android may cut the network or kill the tunnel once the screen is off.
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            } catch (e: ActivityNotFoundException) {
                toast("Turn off battery optimization for tvspam in the phone's settings")
            }
        }
    }

    private fun renderTunnel() {
        val state = tunnel.state
        tunnelBtn.text = if (state != null) "Stop" else "Share this phone's internet with the TV"
        val restricted = getSystemService(ActivityManager::class.java).isBackgroundRestricted
        tunnelStatus.text = state ?: tunnel.lastMessage
            ?: if (restricted) "The phone restricts tvspam in the background: allow it in the app's battery settings"
            else if (TunnelService.usesVpn(this)) "The TV will use this phone's VPN"
            else "No VPN for tvspam right now: turn it on, and allow tvspam in the VPN app"
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    // --- tabs ---

    private fun addTab(tabBar: LinearLayout, content: LinearLayout, title: String, panel: View) {
        val index = tabButtons.size
        val btn = Button(this).apply {
            text = title
            isAllCaps = false   // so four of them fit
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener { selectTab(index) }
        }
        tabButtons.add(btn)
        tabBar.addView(btn)

        panel.visibility = View.GONE
        panel.layoutParams = LinearLayout.LayoutParams(match, match)
        tabViews.add(panel)
        content.addView(panel)
    }

    private fun selectTab(index: Int) {
        // close the keyboard, it would squash the mirror
        currentFocus?.let {
            it.clearFocus()
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0)
        }
        if (index != tabViews.lastIndex) pointer.stop()
        tabViews.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
        tabButtons.forEachIndexed { i, b ->
            b.setTypeface(null, if (i == index) Typeface.BOLD else Typeface.NORMAL)
            b.alpha = if (i == index) 1f else 0.6f
        }
    }

    // --- tab 1: connection + badbox ---

    private fun connectionPanel(): View {
        val col = column()

        ipField = EditText(this).apply {
            hint = "TV IP"
            setText(prefs().getString("ip", "192.168.0.104"))
            layoutParams = LinearLayout.LayoutParams(0, wrap, 3f)
        }
        portField = EditText(this).apply {
            hint = "Port"
            setText(prefs().getInt("port", 5555).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
        }
        connectBtn = Button(this).apply {
            text = "Connect"
            layoutParams = LinearLayout.LayoutParams(wrap, wrap)
            setOnClickListener { toggleConnection() }
        }
        col.addView(row(ipField, portField, connectBtn))

        searchBtn = Button(this).apply {
            text = "Search LAN"
            layoutParams = LinearLayout.LayoutParams(match, wrap)
            setOnClickListener { onSearchClicked() }
        }
        col.addView(searchBtn)

        status = TextView(this).apply {
            text = "Disconnected"
            setPadding(0, dp(8), 0, dp(8))
        }
        col.addView(status)

        col.addView(sectionLabel("TV internet through this phone"))
        tunnelBtn = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(match, wrap)
            setOnClickListener { toggleTunnel() }
        }
        col.addView(tunnelBtn)
        tunnelStatus = TextView(this).apply { setPadding(0, dp(4), 0, dp(8)) }
        col.addView(tunnelStatus)

        col.addView(sectionLabel("Security \u2014 BadBox"))
        col.addView(
            row(
                Button(this).apply { text = "Scan"; setOnClickListener { doScan() } },
                Button(this).apply { text = "Clean"; setOnClickListener { doClean() } },
            )
        )
        secResult = TextView(this).apply {
            setPadding(0, dp(8), 0, 0)
            typeface = Typeface.MONOSPACE
            textSize = 12f
        }
        col.addView(secResult)

        return ScrollView(this).apply { addView(col) }
    }

    // --- tab 2: remote ---

    private fun remotePanel(): View {
        val col = column()
        col.addView(row(keyBtn("Power", KeyEvent.KEYCODE_POWER), keyBtn("Home", KeyEvent.KEYCODE_HOME)))
        col.addView(row(keyBtn("Vol \u2212", KeyEvent.KEYCODE_VOLUME_DOWN), keyBtn("Mute", KeyEvent.KEYCODE_VOLUME_MUTE), keyBtn("Vol +", KeyEvent.KEYCODE_VOLUME_UP)))
        col.addView(centered(keyBtn("\u25B2", KeyEvent.KEYCODE_DPAD_UP)))
        col.addView(row(keyBtn("\u25C0", KeyEvent.KEYCODE_DPAD_LEFT), keyBtn("OK", KeyEvent.KEYCODE_DPAD_CENTER), keyBtn("\u25B6", KeyEvent.KEYCODE_DPAD_RIGHT)))
        col.addView(centered(keyBtn("\u25BC", KeyEvent.KEYCODE_DPAD_DOWN)))
        col.addView(row(keyBtn("\u2630 Menu", KeyEvent.KEYCODE_MENU), keyBtn("Source", KeyEvent.KEYCODE_TV_INPUT), keyBtn("\u21A9 Back", KeyEvent.KEYCODE_BACK)))
        col.addView(row(keyBtn("F +", KEY_FOCUS_PLUS), keyBtn("F \u2212", KEY_FOCUS_MINUS)))

        col.addView(sectionLabel("Text input (live \u2014 mirrors as you type)"))
        textField = EditText(this).apply {
            hint = "Type here; it goes to the TV as you type"
            layoutParams = LinearLayout.LayoutParams(match, wrap)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = onTextTyped(s?.toString() ?: "")
            })
        }
        col.addView(textField)
        col.addView(
            row(
                textBtn("\u23CE Enter") { onEnter() },
                textBtn("Clear") { textField.setText("") },
            )
        )
        return ScrollView(this).apply { addView(col) }
    }

    // --- tab 3: screen (placeholder) ---

    private fun screenPanel(): View {
        val col = column()
        // mirror on/off toggle (kept on the tab for quick switching) + settings
        mirrorToggleBtn = Button(this).apply {
            text = "Start mirror"
            layoutParams = LinearLayout.LayoutParams(0, wrap, 2f)
            setOnClickListener { toggleMirror() }
        }
        col.addView(row(mirrorToggleBtn, plainBtn("\u2699 Settings") { showMirrorSettings() }))
        // quick controls you need while watching the mirror
        col.addView(
            row(
                keyBtn("\u2190 Back", KeyEvent.KEYCODE_BACK),
                keyBtn("\u2302 Home", KeyEvent.KEYCODE_HOME),
                keyBtn("OK", KeyEvent.KEYCODE_DPAD_CENTER),
            )
        )
        screenTextField = EditText(this).apply {
            hint = "Type to the TV"
            layoutParams = LinearLayout.LayoutParams(0, wrap, 2f)
        }
        col.addView(
            row(
                screenTextField,
                plainBtn("Send") { screenSend() },
                textBtn("\u23CE") { sendKey(KeyEvent.KEYCODE_ENTER) },
            )
        )
        mirrorStatus = TextView(this).apply {
            text = "Screen mirror idle"
            setPadding(0, dp(4), 0, dp(4))
        }
        col.addView(mirrorStatus)
        textureView = TextureView(this).apply {
            setOnTouchListener { _, e -> handleTouch(e); true }
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    mirrorSurface = Surface(st)
                    applyDisplayTransform()
                    if (wantMirror) mirrorSurface?.let { actuallyStartMirror(it) }
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    applyDisplayTransform()
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    mirror?.stop()
                    mirror = null
                    mirrorSurface?.release()
                    mirrorSurface = null
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        mirrorOverlay = TextView(this).apply {
            text = "Mirror off"
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setTextColor(Color.parseColor("#777777"))
            textSize = 16f
        }
        val fill = FrameLayout.LayoutParams.MATCH_PARENT
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(match, 0, 1f)
            addView(textureView, FrameLayout.LayoutParams(fill, fill))
            addView(mirrorOverlay, FrameLayout.LayoutParams(fill, fill))
        }
        col.addView(frame)
        return col
    }

    // --- tab 4: pointer ---

    /** Controls only at the top: the hand that holds the phone touches the lower part. */
    private fun pointerPanel(): View {
        val col = column()
        pointerBtn = plainBtn("Start") { if (pointer.mode == Pointer.Mode.OFF) pointer.start() else pointer.stop() }
        centerBtn = plainBtn("Re-center") { pointer.askCenter() }
        calibrateBtn = plainBtn("Calibrate") { pointer.calibrate() }
        col.addView(row(pointerBtn, centerBtn, calibrateBtn))
        pointerStatus = TextView(this).apply {
            textSize = 16f
            setPadding(0, dp(8), 0, dp(8))
        }
        col.addView(CheckBox(this).apply {
            text = "Highlight items under the cursor"
            isChecked = prefs().getBoolean(HIGHLIGHT_KEY, true)
            pointer.highlight = isChecked
            setOnCheckedChangeListener { _, on ->
                pointer.highlight = on
                prefs().edit().putBoolean(HIGHLIGHT_KEY, on).apply()
            }
        })
        col.addView(pointerStatus)
        // Swallows touches, and keeps the "back" swipe from the edge from working there.
        val deadZone = View(this).apply {
            isClickable = true
            isSoundEffectsEnabled = false
            if (Build.VERSION.SDK_INT >= 29) addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                v.systemGestureExclusionRects = listOf(Rect(-dp(16), 0, v.width + dp(16), v.height))
            }
        }
        col.addView(deadZone, LinearLayout.LayoutParams(match, 0, 1f))
        return col
    }

    private fun renderPointer() {
        val on = pointer.mode != Pointer.Mode.OFF
        pointerBtn.text = if (on) "Stop" else "Start"
        centerBtn.isEnabled = pointer.mode == Pointer.Mode.ON
        calibrateBtn.isEnabled = on
        pointerStatus.text = pointer.message
        if (on == pointerWasOn) return
        pointerWasOn = on
        ignoreBack.isEnabled = on
        // Turning the phone must not turn the screen, and it has to stay on for the buttons.
        requestedOrientation =
            if (on) ActivityInfo.SCREEN_ORIENTATION_LOCKED else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.navigationBars())
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            bars.show(WindowInsetsCompat.Type.navigationBars())
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val volume = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        if (!volume || pointer.mode == Pointer.Mode.OFF) return super.dispatchKeyEvent(event)
        pointer.onKey(event)
        return true
    }

    private fun toggleMirror() {
        if (wantMirror) stopMirror() else startMirror()
    }

    private fun updateMirrorToggle() {
        if (::mirrorToggleBtn.isInitialized) {
            mirrorToggleBtn.text = if (wantMirror) "Stop mirror" else "Start mirror"
        }
    }

    private fun startMirror() {
        if (!tv.isConnected) {
            mirrorStatus.text = "Connect first."
            return
        }
        wantMirror = true
        updateMirrorToggle()
        val surface = mirrorSurface
        if (surface != null && surface.isValid) actuallyStartMirror(surface)
        else mirrorStatus.text = "Preparing\u2026"
    }

    private fun actuallyStartMirror(surface: Surface) {
        mirror?.stop()
        mirror = ScreenMirror(tv, surface, quality.w, quality.h, quality.bitRate) { s ->
            runOnUiThread {
                mirrorStatus.text = s
                if (s == "Mirroring") mirrorOverlay.visibility = View.GONE
            }
        }
        mirror?.start()
    }

    private fun stopMirror() {
        wantMirror = false
        updateMirrorToggle()
        mirror?.stop()
        mirror = null
        mirrorOverlay.text = "Mirror off"
        mirrorOverlay.visibility = View.VISIBLE
        mirrorStatus.text = "Screen mirror stopped"
    }

    private fun screenSend() {
        if (!tv.isConnected) {
            mirrorStatus.text = "Connect first."
            return
        }
        val t = screenTextField.text.toString()
        if (t.isEmpty()) return
        ui.launch {
            try {
                tv.typeText(t)
                screenTextField.setText("")
            } catch (e: Throwable) {
                mirrorStatus.text = "Send failed: ${e.message}"
            }
        }
    }

    private fun plainBtn(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener { onClick() }
        }

    /** Mirror controls moved off the main Screen tab into a dialog. */
    private fun showMirrorSettings() {
        val v = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Screen settings")
            .setView(v)
            .setPositiveButton("Done", null)
            .create()

        v.addView(sectionLabel("Quality"))
        qualityButtons.clear()
        v.addView(row(qualityBtn(Quality.LOW), qualityBtn(Quality.MED), qualityBtn(Quality.HIGH)))
        updateQualityButtons()
        v.addView(sectionLabel("Tap calibration \u2014 tap the 4 picture corners"))
        v.addView(
            row(
                plainBtn("Calibrate") { dialog.dismiss(); startCalibration() },
                plainBtn("Reset") { resetCalibration() },
            )
        )
        dialog.show()
    }

    private fun qualityBtn(q: Quality): Button {
        val b = Button(this).apply {
            text = q.label
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener { setQuality(q) }
        }
        qualityButtons.add(b)
        return b
    }

    private fun setQuality(q: Quality) {
        quality = q
        updateQualityButtons()
        if (mirror != null) {                       // restart with new quality
            val surface = mirrorSurface
            if (surface != null && surface.isValid) actuallyStartMirror(surface)
        }
    }

    private fun updateQualityButtons() {
        val selected = Quality.values().indexOf(quality)
        qualityButtons.forEachIndexed { i, b ->
            b.alpha = if (i == selected) 1f else 0.6f
            b.setTypeface(null, if (i == selected) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    // --- screen taps (with keystone de-warp) ---

    private fun handleTouch(e: MotionEvent) {
        val w = textureView.width.toFloat()
        val h = textureView.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val u = (e.x / w).coerceIn(0f, 1f)
        val v = (e.y / h).coerceIn(0f, 1f)

        if (calibrating) {
            if (e.action == MotionEvent.ACTION_DOWN) recordCalibCorner(u, v)
            return
        }
        if (!tv.isConnected) return
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                downU = u; downV = v
                dragging = false
                val (x, y) = toLogical(u, v)
                liveTouch = tv.touchDown(x, y)
            }
            MotionEvent.ACTION_MOVE -> {
                // Ignore finger jitter, or the TV would see a tiny scroll instead of a tap.
                if (!dragging && hypot((u - downU) * w, (v - downV) * h) < dp(10)) return
                dragging = true
                val (x, y) = toLogical(u, v)
                if (liveTouch) tv.touchMove(x, y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val (x1, y1) = toLogical(downU, downV)
                val (x2, y2) = if (dragging) toLogical(u, v) else x1 to y1
                if (liveTouch) {
                    tv.touchUp(x2, y2)
                    return
                }
                ui.launch {
                    try {
                        if (dragging) tv.swipe(x1, y1, x2, y2) else tv.tap(x1, y1)
                    } catch (ex: Throwable) {
                        mirrorStatus.text = "Tap failed: ${ex.message}"
                    }
                }
            }
        }
    }

    /** Taps are linear: when calibrated, the picture is de-warped to fill the view, so
     *  the view already matches the logical TV screen; uncalibrated it's close near center. */
    private fun toLogical(u: Float, v: Float): Pair<Int, Int> =
        (u * TvClient.SCREEN_W).toInt().coerceIn(0, TvClient.SCREEN_W - 1) to (v * TvClient.SCREEN_H).toInt().coerceIn(0, TvClient.SCREEN_H - 1)

    private fun startCalibration() {
        if (!wantMirror) {
            mirrorStatus.text = "Start the mirror first, then Calibrate."
            return
        }
        calibrating = true
        calibIndex = 0
        applyDisplayTransform()   // show the raw (warped) picture so corners can be tapped
        mirrorStatus.text = "Calibrate: tap the ${cornerNames[0]} corner of the TV picture"
    }

    private fun recordCalibCorner(u: Float, v: Float) {
        calibCorners[calibIndex * 2] = u
        calibCorners[calibIndex * 2 + 1] = v
        calibIndex++
        if (calibIndex >= 4) {
            calibrating = false
            calibrated = true
            saveCalibration()
            applyDisplayTransform()   // de-warp: the picture now fills the view
            mirrorStatus.text = "Calibrated \u2014 picture straightened"
        } else {
            mirrorStatus.text = "Calibrate: tap the ${cornerNames[calibIndex]} corner"
        }
    }

    private fun resetCalibration() {
        calibrated = false
        calibrating = false
        prefs().edit().remove(CALIB_KEY).apply()
        applyDisplayTransform()   // back to the raw picture
        mirrorStatus.text = "Calibration reset (raw picture)"
    }

    /** De-warp the TextureView by mapping the calibrated picture corners to the full view. */
    private fun applyDisplayTransform() {
        if (!::textureView.isInitialized) return
        val w = textureView.width.toFloat()
        val h = textureView.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val m = Matrix()
        if (calibrated && !calibrating) {
            val src = FloatArray(8)
            for (i in 0 until 4) {
                src[i * 2] = calibCorners[i * 2] * w
                src[i * 2 + 1] = calibCorners[i * 2 + 1] * h
            }
            val dst = floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h)
            m.setPolyToPoly(src, 0, dst, 0, 4)
        }
        textureView.setTransform(m)
    }

    private fun saveCalibration() {
        prefs().edit().putString(CALIB_KEY, calibCorners.joinToString(",")).apply()
    }

    private fun loadCalibration() {
        val parts = prefs().getString(CALIB_KEY, null)?.split(",")?.mapNotNull { it.toFloatOrNull() } ?: return
        if (parts.size == 8) {
            for (i in 0 until 8) calibCorners[i] = parts[i]
            calibrated = true
        }
    }

    private fun prefs() = getSharedPreferences("tvremote", Context.MODE_PRIVATE)

    // --- connection ---

    private fun toggleConnection() {
        if (target != null) {
            leave("Disconnected")
            return
        }
        ui.launch { connectTo(ipField.text.toString().trim()) }
    }

    /** Disconnect for good (no reconnecting). */
    private fun leave(message: String) {
        target = null
        reconnectJob?.cancel()
        stopMirror()
        ui.launch {
            closeLinks()
            onDisconnected(message)
        }
    }

    // Both run to the end even if the caller is cancelled, so no half-open link is left
    // behind (the TV would keep showing us as paired).
    private suspend fun closeLinks() = withContext(NonCancellable) { linkMutex.withLock { dropLinks() } }

    private suspend fun openLinks(t: Target) =
        withContext(NonCancellable) { linkMutex.withLock { dropLinks(); makeLinks(t) } }

    private suspend fun dropLinks() {
        val s = pairSession
        pairSession = null
        s?.close()
        tv.disconnect()
    }

    private suspend fun connectTo(ip: String) {
        val t = Target(ip, port())
        connectBtn.isEnabled = false
        try {
            status.text = "Connecting to $ip:${t.port}\u2026"
            openLinks(t)
            onConnected(t)
        } catch (e: Throwable) {
            closeLinks()
            onDisconnected("Connect failed: ${e.message}")
        } finally {
            connectBtn.isEnabled = true
        }
    }

    /** Throws if the TV can't be reached. */
    private suspend fun makeLinks(t: Target) {
        pairSession = PairSession.open(t.ip) { droppedByTv ->
            runOnUiThread { if (droppedByTv) leave("Disconnected by the TV") else onLinkLost() }
        }
        tv.connect(t.ip, keyPair, t.port)
    }

    private fun onConnected(t: Target) {
        target = t
        prefs().edit().putString("ip", t.ip).putInt("port", t.port).apply()
        status.text = "Connected to ${t.ip}:${t.port}"
        connectBtn.text = "Disconnect"
        setRemoteEnabled(true)
        resetTextBuffer()
        openPendingLink()
    }

    /** The link broke without anyone asking for it: restore it, or wait for [onStart]. */
    private fun onLinkLost() {
        val t = target ?: return
        if (reconnectJob?.isActive == true) return
        setRemoteEnabled(false)
        status.text = "Connection lost \u2014 reconnecting\u2026"
        connectBtn.text = "Cancel"
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            ui.launch { closeLinks() }
            return
        }
        reconnectJob = ui.launch {
            while (true) {
                try {
                    openLinks(t)
                    ensureActive()
                    onConnected(t)
                    return@launch
                } catch (e: CancellationException) {
                    closeLinks()   // we may have been cancelled just after it connected
                    throw e
                } catch (_: Throwable) {
                    delay(2000)
                }
            }
        }
    }

    /** Back from the background: the sockets may have died while the phone slept. */
    override fun onStart() {
        super.onStart()
        tunnel.start()
        if (target == null) return
        ui.launch {
            reconnectJob?.join()   // cancelled by onStop, may still be cleaning up
            if (!tv.isAlive()) onLinkLost()
        }
    }

    override fun onStop() {
        super.onStop()
        pointer.stop()
        tunnel.stop()
        reconnectJob?.cancel()   // don't retry in the background
    }

    private fun onDisconnected(message: String) {
        status.text = message
        connectBtn.text = "Connect"
        setRemoteEnabled(false)
    }

    // --- discovery ---

    private fun onSearchClicked() {
        if (searchJob?.isActive == true) searchJob?.cancel() else doSearch(autoConnect = true)
    }

    private fun doSearch(autoConnect: Boolean) {
        // Non-blocking: leave Connect usable so a manual IP always works during a search.
        status.text = "Searching Wi-Fi\u2026"
        searchBtn.text = "Stop search"
        searchJob = ui.launch {
            try {
                val devices = Discovery.find(keyPair, port())
                when {
                    devices.isEmpty() -> status.text = "No adb device found on your Wi-Fi"
                    devices.size == 1 -> {
                        val d = devices[0]
                        ipField.setText(d.ip)
                        status.text = "Found ${d.name} at ${d.ip}"
                        if (autoConnect) connectTo(d.ip)
                    }
                    else -> pickDevice(devices, autoConnect)
                }
            } catch (e: CancellationException) {
                status.text = "Search stopped"
            } catch (e: Throwable) {
                status.text = "Search error: ${e.message}"
            } finally {
                searchBtn.text = "Search LAN"
            }
        }
    }

    private fun pickDevice(devices: List<Discovery.Device>, autoConnect: Boolean) {
        val labels = devices.map { "${it.name}  (${it.ip})" }.toTypedArray()
        status.text = "Found ${devices.size} devices"
        AlertDialog.Builder(this)
            .setTitle("Select TV")
            .setItems(labels) { _, which ->
                val d = devices[which]
                ipField.setText(d.ip)
                status.text = "Selected ${d.name}"
                if (autoConnect) ui.launch { connectTo(d.ip) }
            }
            .setOnCancelListener {
                status.text = "Found ${devices.size} devices \u2014 pick one or enter the IP"
            }
            .show()
    }

    // --- remote ---

    private fun sendKey(code: Int) {
        ui.launch {
            try {
                tv.key(code)
            } catch (e: Throwable) {
                onLinkLost()
            }
        }
    }

    /** Each keystroke: small coalesce window, then mirror the latest text diff. */
    private fun onTextTyped(current: String) {
        if (suppressWatcher) return
        ui.launch {
            delay(90)
            // Serialize sends; always diff against the current field text so bursts coalesce.
            textMutex.withLock { syncText(textField.text.toString()) }
        }
    }

    /** Send only what changed since the last sync: backspaces then new chars. */
    private suspend fun syncText(current: String) {
        if (!tv.isConnected) return
        val prefix = current.commonPrefixWith(sentText).length
        val deletes = sentText.length - prefix
        val inserts = current.substring(prefix)
        try {
            if (deletes > 0) tv.key(KeyEvent.KEYCODE_DEL, deletes)
            if (inserts.isNotEmpty()) tv.typeText(inserts)
            sentText = current
        } catch (e: Throwable) {
            onLinkLost()
        }
    }

    private fun onEnter() {
        sendKey(KeyEvent.KEYCODE_ENTER)
        resetTextBuffer()   // the TV field usually changes after Enter
    }

    private fun resetTextBuffer() {
        suppressWatcher = true
        textField.setText("")
        suppressWatcher = false
        sentText = ""
    }

    // --- security ---

    private fun doScan() {
        if (!tv.isConnected) {
            secResult.text = "Connect first."
            return
        }
        secResult.text = "Scanning\u2026"
        ui.launch {
            try {
                secResult.text = formatReport(BadBox.scan(tv))
            } catch (e: Throwable) {
                secResult.text = "Scan error: ${e.message}"
            }
        }
    }

    private fun doClean() {
        if (!tv.isConnected) {
            secResult.text = "Connect first."
            return
        }
        secResult.text = "Cleaning\u2026"
        ui.launch {
            try {
                val log = BadBox.clean(tv)
                val after = BadBox.scan(tv)
                secResult.text = log + "\n" + formatReport(after)
            } catch (e: Throwable) {
                secResult.text = "Clean error: ${e.message}"
            }
        }
    }

    private fun formatReport(r: BadBox.Report): String {
        val sb = StringBuilder()
        for ((pkg, st) in r.items) {
            val mark = when (st) {
                BadBox.Status.ACTIVE -> "[!]"
                BadBox.Status.DISABLED -> "[x]"
                BadBox.Status.ABSENT -> "[ ]"
            }
            sb.append("$mark $pkg  ${st.name.lowercase()}\n")
        }
        sb.append("${if (r.spoof) "[!]" else "[ ]"} model = ${r.model}\n")
        sb.append("\nVERDICT: ${r.verdict}")
        return sb.toString()
    }

    // --- view helpers ---

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun keyBtn(label: String, keyCode: Int): Button {
        val b = Button(this).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener { sendKey(keyCode) }
        }
        remoteButtons.add(b)
        return b
    }

    private fun textBtn(label: String, onClick: () -> Unit): Button {
        val b = Button(this).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener { onClick() }
        }
        remoteButtons.add(b)
        return b
    }

    private fun setRemoteEnabled(enabled: Boolean) {
        remoteButtons.forEach { it.isEnabled = enabled }
        if (!enabled) pointer.stop("Not connected to the TV")
    }

    private fun row(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { v ->
            if (v.layoutParams == null) v.layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            addView(v)
        }
    }

    private fun centered(view: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        view.layoutParams = LinearLayout.LayoutParams(dp(110), wrap)
        addView(view)
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setPadding(0, dp(16), 0, dp(4))
        textSize = 16f
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun port(): Int = portField.text.toString().trim().toIntOrNull() ?: 5555

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        mirror?.stop()
        mirrorSurface?.release()
        ui.cancel()
        CoroutineScope(Dispatchers.IO).launch { closeLinks() }
    }

    companion object {
        // Focus +/- on the projector's own remote are these keys.
        private const val KEY_FOCUS_PLUS = KeyEvent.KEYCODE_F4
        private const val KEY_FOCUS_MINUS = KeyEvent.KEYCODE_F5

        private const val CALIB_KEY = "screen_calib"
        private const val HIGHLIGHT_KEY = "pointer_highlight"
    }
}
