package com.tvspam.phone

import android.Manifest
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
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

    private val remote by lazy { RemotePanel(this, tv, ui, prefs()) { onLinkLost() } }

    private lateinit var tabBar: LinearLayout
    private val tabButtons = mutableListOf<Button>()
    private val tabViews = mutableListOf<View>()
    private var tab = TAB_CONNECTION

    private val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
    private val match = LinearLayout.LayoutParams.MATCH_PARENT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(match, 0, 1f)
        }

        addTab(tabBar, content, "Connection", connectionPanel())
        addTab(tabBar, content, "Remote", remote)
        addTab(tabBar, content, "Pointer", pointerPanel())

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tabBar)
            addView(content)
        }
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, ignoreBack)
        renderPointer()
        tv.onLost = { runOnUiThread { onLinkLost() } }

        selectTab(TAB_CONNECTION)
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
            isAllCaps = false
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
        tab = index
        if (index != TAB_POINTER) pointer.stop()
        tabViews.forEachIndexed { i, v -> v.visibility = if (i == index) View.VISIBLE else View.GONE }
        tabButtons.forEachIndexed { i, b ->
            b.setTypeface(null, if (i == index) Typeface.BOLD else Typeface.NORMAL)
            b.alpha = if (i == index) 1f else 0.6f
        }
        layOut()
    }

    /** Held sideways, the remote needs the whole screen: turn the phone back to change tabs. */
    private fun layOut() {
        val sideways = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        remote.setSideways(sideways)
        remote.screen.visible = tab == TAB_REMOTE && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        val whole = sideways && tab == TAB_REMOTE
        tabBar.visibility = if (whole) View.GONE else View.VISIBLE
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (whole) bars.hide(WindowInsetsCompat.Type.statusBars()) else bars.show(WindowInsetsCompat.Type.statusBars())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        layOut()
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

    // --- tab 3: pointer (tab 2 is RemotePanel) ---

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

    private fun plainBtn(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener { onClick() }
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
        layOut()
        if (target == null) return
        ui.launch {
            reconnectJob?.join()   // cancelled by onStop, may still be cleaning up
            if (!tv.isAlive()) onLinkLost()
        }
    }

    override fun onStop() {
        super.onStop()
        pointer.stop()
        remote.screen.visible = false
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

    private fun setRemoteEnabled(enabled: Boolean) {
        remote.setConnected(enabled)
        if (!enabled) pointer.stop("Not connected to the TV")
    }

    private fun row(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { v ->
            if (v.layoutParams == null) v.layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            addView(v)
        }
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
        remote.screen.stop()
        ui.cancel()
        CoroutineScope(Dispatchers.IO).launch { closeLinks() }
    }

    companion object {
        private const val TAB_CONNECTION = 0
        private const val TAB_REMOTE = 1
        private const val TAB_POINTER = 2

        private const val HIGHLIGHT_KEY = "pointer_highlight"
    }
}
