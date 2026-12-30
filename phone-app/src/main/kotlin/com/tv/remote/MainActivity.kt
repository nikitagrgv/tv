package com.tv.remote

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import dadb.AdbKeyPair
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private val tv = TvClient()
    private val ui = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val keyPair: AdbKeyPair by lazy { adbKeys() }

    private lateinit var ipField: EditText
    private lateinit var portField: EditText
    private lateinit var codeField: EditText
    private lateinit var connectBtn: Button
    private lateinit var status: TextView
    private lateinit var secResult: TextView
    private lateinit var textField: EditText
    private val remoteButtons = mutableListOf<View>()
    private var pairedHost: String? = null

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

        col.addView(Button(this).apply {
            text = "Search LAN"
            layoutParams = LinearLayout.LayoutParams(match, wrap)
            setOnClickListener { doSearch(autoConnect = true) }
        })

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
        col.addView(row(remoteBtn("Power", KEY_POWER), remoteBtn("Home", KEY_HOME)))
        col.addView(row(remoteBtn("Vol \u2212", KEY_VOL_DOWN), remoteBtn("Mute", KEY_MUTE), remoteBtn("Vol +", KEY_VOL_UP)))
        col.addView(centered(remoteBtn("\u25B2", KEY_UP)))
        col.addView(row(remoteBtn("\u25C0", KEY_LEFT), remoteBtn("OK", KEY_OK), remoteBtn("\u25B6", KEY_RIGHT)))
        col.addView(centered(remoteBtn("\u25BC", KEY_DOWN)))
        col.addView(row(remoteBtn("\u2630 Menu", KEY_MENU), vendorBtn("Source", IR_SOURCE), remoteBtn("\u21A9 Back", KEY_BACK)))
        col.addView(row(vendorBtn("F +", IR_FOCUS_PLUS), vendorBtn("F \u2212", IR_FOCUS_MINUS)))

        col.addView(sectionLabel("Text input"))
        textField = EditText(this).apply {
            hint = "Type text to send to the TV"
            layoutParams = LinearLayout.LayoutParams(match, wrap)
        }
        col.addView(textField)
        col.addView(
            row(
                textBtn("Send") { sendText() },
                textBtn("\u23CE Enter") { sendKey(KEY_ENTER) },
                textBtn("\u232B Back\u2423") { sendKey(KEY_DEL) },
            )
        )
        return ScrollView(this).apply { addView(col) }
    }

    // --- tab 3: screen (placeholder) ---

    private fun screenPanel(): View {
        val col = column()
        col.addView(TextView(this).apply {
            text = "Screen mirroring \u2014 coming in Phase 3.\n\n" +
                "This tab will show the TV screen live and let you tap and type directly on it."
            setPadding(0, dp(24), 0, 0)
        })
        return ScrollView(this).apply { addView(col) }
    }

    // --- connection ---

    private fun toggleConnection() {
        if (tv.isConnected) {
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

    private fun doSearch(autoConnect: Boolean) {
        // Non-blocking: leave Connect usable so a manual IP always works during a search.
        status.text = "Searching Wi-Fi\u2026"
        ui.launch {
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
            } catch (e: Throwable) {
                status.text = "Search error: ${e.message}"
            }
        }
    }

    private fun pickDevice(devices: List<Discovery.Device>, autoConnect: Boolean) {
        val labels = devices.map { "${it.name}  (${it.ip})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select TV")
            .setItems(labels) { _, which ->
                val d = devices[which]
                ipField.setText(d.ip)
                status.text = "Selected ${d.name}"
                if (autoConnect) ui.launch { connectTo(d.ip) }
            }
            .show()
    }

    // --- remote ---

    private fun sendKey(code: Int) {
        ui.launch {
            try {
                tv.key(code)
            } catch (e: Throwable) {
                onDisconnected("Send failed: ${e.message}")
            }
        }
    }

    private fun sendVendor(code: Int) {
        ui.launch {
            try {
                tv.vendorKey(code)
            } catch (e: Throwable) {
                onDisconnected("Send failed: ${e.message}")
            }
        }
    }

    private fun sendText() {
        val t = textField.text.toString()
        if (t.isEmpty()) return
        ui.launch {
            try {
                tv.typeText(t)
                textField.setText("")
            } catch (e: Throwable) {
                onDisconnected("Send failed: ${e.message}")
            }
        }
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

    private fun remoteBtn(label: String, code: Int): Button {
        val b = Button(this).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener { sendKey(code) }
        }
        remoteButtons.add(b)
        return b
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
        ui.cancel()
        CoroutineScope(Dispatchers.IO).launch { tv.disconnect() }
    }

    companion object {
        private const val KEY_POWER = 26
        private const val KEY_HOME = 3
        private const val KEY_VOL_DOWN = 25
        private const val KEY_MUTE = 164
        private const val KEY_VOL_UP = 24
        private const val KEY_UP = 19
        private const val KEY_DOWN = 20
        private const val KEY_LEFT = 21
        private const val KEY_RIGHT = 22
        private const val KEY_OK = 23
        private const val KEY_MENU = 82
        private const val KEY_BACK = 4
        private const val KEY_ENTER = 66
        private const val KEY_DEL = 67   // backspace

        // Vendor IR keys with no Android keycode: raw Linux input codes replayed via
        // sendevent (captured from the physical remote on the H713 projector).
        private const val IR_FOCUS_PLUS = 134   // KEY_OPEN
        private const val IR_FOCUS_MINUS = 135  // KEY_PASTE
        private const val IR_SOURCE = 178       // KEY_SCROLLDOWN -> opens Source menu
    }
}
