package com.tv.remote

import android.content.Context
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.graphics.SurfaceTexture
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import kotlin.math.hypot
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import dadb.AdbKeyPair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

class MainActivity : AppCompatActivity() {

    private val tv = TvClient()
    private val ui = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val keyPair: AdbKeyPair by lazy { adbKeys() }

    private lateinit var ipField: EditText
    private lateinit var portField: EditText
    private lateinit var codeField: EditText
    private lateinit var connectBtn: Button
    private lateinit var searchBtn: Button
    private var searchJob: Job? = null
    private lateinit var status: TextView
    private lateinit var secResult: TextView
    private lateinit var textField: EditText
    private val remoteButtons = mutableListOf<View>()
    private var pairedHost: String? = null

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

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tabBar)
            addView(content)
        }
        setContentView(root)
        loadCalibration()

        selectTab(0)
        setRemoteEnabled(false)
        doSearch(autoConnect = false)   // try to find the TV on launch
    }

    // --- tabs ---

    private fun addTab(tabBar: LinearLayout, content: LinearLayout, title: String, panel: View) {
        val index = tabButtons.size
        val btn = Button(this).apply {
            text = title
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
            setText("192.168.0.104")
            layoutParams = LinearLayout.LayoutParams(0, wrap, 3f)
        }
        portField = EditText(this).apply {
            hint = "Port"
            setText("5555")
            inputType = InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
        }
        connectBtn = Button(this).apply {
            text = "Connect"
            layoutParams = LinearLayout.LayoutParams(wrap, wrap)
            setOnClickListener { toggleConnection() }
        }
        col.addView(row(ipField, portField, connectBtn))

        codeField = EditText(this).apply {
            hint = "Pairing code shown on TV (if running)"
            inputType = InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(match, wrap)
        }
        col.addView(codeField)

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
        col.addView(row(vendorBtn("Power", IR_POWER), vendorBtn("Home", IR_HOME)))
        col.addView(row(vendorBtn("Vol \u2212", IR_VOL_DOWN), vendorBtn("Mute", IR_MUTE), vendorBtn("Vol +", IR_VOL_UP)))
        col.addView(centered(vendorBtn("\u25B2", IR_UP)))
        col.addView(row(vendorBtn("\u25C0", IR_LEFT), vendorBtn("OK", IR_OK), vendorBtn("\u25B6", IR_RIGHT)))
        col.addView(centered(vendorBtn("\u25BC", IR_DOWN)))
        col.addView(row(vendorBtn("\u2630 Menu", IR_MENU), vendorBtn("Source", IR_SOURCE), vendorBtn("\u21A9 Back", IR_BACK)))
        col.addView(row(vendorBtn("F +", IR_FOCUS_PLUS), vendorBtn("F \u2212", IR_FOCUS_MINUS)))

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
                vendorBtn("\u2190 Back", IR_BACK),
                vendorBtn("\u2302 Home", IR_HOME),
                vendorBtn("OK", IR_OK),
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
                textBtn("\u23CE") { sendVendor(IR_ENTER) },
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
            }
            MotionEvent.ACTION_UP -> {
                val (x1, y1) = toLogical(downU, downV)
                val (x2, y2) = toLogical(u, v)
                val movedPx = hypot((u - downU) * w, (v - downV) * h)
                ui.launch {
                    try {
                        if (movedPx < dp(10)) tv.run("input tap $x2 $y2")
                        else tv.run("input swipe $x1 $y1 $x2 $y2 150")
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
        (u * MIRROR_W).toInt().coerceIn(0, MIRROR_W - 1) to (v * MIRROR_H).toInt().coerceIn(0, MIRROR_H - 1)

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
        if (tv.isConnected) {
            stopMirror()
            ui.launch {
                val h = pairedHost
                tv.disconnect()
                if (h != null) PairClient.unpair(h)
                pairedHost = null
                onDisconnected("Disconnected")
            }
            return
        }
        ui.launch { connectTo(ipField.text.toString().trim()) }
    }

    private suspend fun connectTo(ip: String) {
        val p = port()
        val code = codeField.text.toString().trim()
        connectBtn.isEnabled = false
        try {
            // If the TV companion app is running, require its pairing code.
            if (PairClient.isAvailable(ip)) {
                if (code.isEmpty()) {
                    onDisconnected("Enter the pairing code shown on the TV")
                    return
                }
                status.text = "Pairing\u2026"
                if (!PairClient.pair(ip, code)) {
                    onDisconnected("Wrong pairing code")
                    return
                }
            }
            status.text = "Connecting to $ip:$p\u2026"
            tv.connect(ip, keyPair, p)
            pairedHost = ip
            status.text = "Connected to $ip:$p"
            connectBtn.text = "Disconnect"
            setRemoteEnabled(true)
            resetTextBuffer()
        } catch (e: Throwable) {
            onDisconnected("Connect failed: ${e.message}")
        } finally {
            connectBtn.isEnabled = true
        }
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

    private fun sendVendor(code: Int) {
        ui.launch {
            try {
                tv.vendorKey(code)
            } catch (e: Throwable) {
                onDisconnected("Send failed: ${e.message}")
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
            if (deletes > 0) tv.vendorKey(IR_DEL, deletes)
            if (inserts.isNotEmpty()) tv.typeText(inserts)
            sentText = current
        } catch (e: Throwable) {
            onDisconnected("Send failed: ${e.message}")
        }
    }

    private fun onEnter() {
        sendVendor(IR_ENTER)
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

    // --- adb keys ---

    private fun adbKeys(): AdbKeyPair {
        val priv = File(filesDir, "adbkey")
        val pub = File(filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) {
            AdbKeyPair.generate(priv, pub)
        }
        return AdbKeyPair.read(priv, pub)
    }

    // --- view helpers ---

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun vendorBtn(label: String, linuxCode: Int): Button {
        val b = Button(this).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener { sendVendor(linuxCode) }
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
        CoroutineScope(Dispatchers.IO).launch { tv.disconnect() }
    }

    companion object {
        // Every button is sent as a raw Linux input code via sendevent, not `input
        // keyevent` (which starts a JVM per press, ~1.5 s on this projector). These are
        // the standard Linux key codes the IR uinput device declares; F+/F-/Source were
        // captured from the physical remote.
        private const val IR_POWER = 116        // KEY_POWER (standard; rarely used)
        private const val IR_HOME = 3           // KEY_2 -> Home (vendor-remapped)
        private const val IR_VOL_DOWN = 114     // KEY_VOLUMEDOWN
        private const val IR_MUTE = 113         // KEY_MUTE
        private const val IR_VOL_UP = 115       // KEY_VOLUMEUP
        private const val IR_UP = 103           // KEY_UP
        private const val IR_DOWN = 108         // KEY_DOWN
        private const val IR_LEFT = 105         // KEY_LEFT
        private const val IR_RIGHT = 106        // KEY_RIGHT
        // Back/Menu/OK are vendor-remapped (captured from the physical remote).
        private const val IR_OK = 23            // KEY_I  -> OK/select
        private const val IR_MENU = 82          // KEY_KP0 -> Menu
        private const val IR_BACK = 4           // KEY_3  -> Back
        private const val IR_ENTER = 23         // use OK/select to submit text fields
        private const val IR_DEL = 14           // KEY_BACKSPACE
        private const val IR_FOCUS_PLUS = 134   // KEY_OPEN  -> focus +
        private const val IR_FOCUS_MINUS = 135  // KEY_PASTE -> focus -
        private const val IR_SOURCE = 178       // KEY_SCROLLDOWN -> source menu

        private const val MIRROR_W = 1280       // logical TV resolution for input tap/swipe
        private const val MIRROR_H = 720
        private const val CALIB_KEY = "screen_calib"
    }
}
