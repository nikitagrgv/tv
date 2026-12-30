package com.tv.remote

import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val tv = TvClient()
    private val ui = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private lateinit var ipField: EditText
    private lateinit var connectBtn: Button
    private lateinit var status: TextView
    private lateinit var secResult: TextView
    private val remoteButtons = mutableListOf<View>()

    private val wrap = LinearLayout.LayoutParams.WRAP_CONTENT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        // --- connection ---
        ipField = EditText(this).apply {
            hint = "TV IP"
            setText("192.168.0.104")
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
        }
        connectBtn = Button(this).apply {
            text = "Connect"
            layoutParams = LinearLayout.LayoutParams(wrap, wrap)
            setOnClickListener { toggleConnection() }
        }
        root.addView(row(ipField, connectBtn))

        status = TextView(this).apply {
            text = "Disconnected"
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(status)

        // --- remote ---
        root.addView(sectionLabel("Remote"))
        root.addView(row(remoteBtn("\u23FB Power", KEY_POWER), remoteBtn("Home", KEY_HOME)))
        root.addView(row(remoteBtn("Vol \u2212", KEY_VOL_DOWN), remoteBtn("Mute", KEY_MUTE), remoteBtn("Vol +", KEY_VOL_UP)))
        root.addView(centered(remoteBtn("\u25B2", KEY_UP)))
        root.addView(row(remoteBtn("\u25C0", KEY_LEFT), remoteBtn("OK", KEY_OK), remoteBtn("\u25B6", KEY_RIGHT)))
        root.addView(centered(remoteBtn("\u25BC", KEY_DOWN)))
        root.addView(row(remoteBtn("\u2630 Menu", KEY_MENU), remoteBtn("Source", KEY_SOURCE), remoteBtn("\u21A9 Back", KEY_BACK)))
        root.addView(row(remoteBtn("F +", KEY_F_PLUS), remoteBtn("F \u2212", KEY_F_MINUS)))

        // --- security ---
        root.addView(sectionLabel("Security \u2014 BadBox"))
        root.addView(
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
        root.addView(secResult)

        setContentView(ScrollView(this).apply { addView(root) })
        setRemoteEnabled(false)
    }

    // --- connection ---

    private fun toggleConnection() {
        if (tv.isConnected) {
            ui.launch {
                tv.disconnect()
                onDisconnected("Disconnected")
            }
            return
        }
        val ip = ipField.text.toString().trim()
        status.text = "Connecting to $ip\u2026"
        connectBtn.isEnabled = false
        ui.launch {
            try {
                tv.connect(ip)
                status.text = "Connected to $ip"
                connectBtn.text = "Disconnect"
                setRemoteEnabled(true)
            } catch (e: Throwable) {
                onDisconnected("Connect failed: ${e.message}")
            } finally {
                connectBtn.isEnabled = true
            }
        }
    }

    private fun onDisconnected(message: String) {
        status.text = message
        connectBtn.text = "Connect"
        setRemoteEnabled(false)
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

    private fun remoteBtn(label: String, code: Int): Button {
        val b = Button(this).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener { sendKey(code) }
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

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        ui.cancel()
        // best-effort close on a throwaway scope
        CoroutineScope(Dispatchers.IO).launch { tv.disconnect() }
    }

    companion object {
        // Android keycodes for the physical remote's buttons.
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
        private const val KEY_SOURCE = 178   // KEYCODE_TV_INPUT (to verify on device)
        private const val KEY_F_PLUS = 168   // KEYCODE_ZOOM_IN  (focus +, to verify)
        private const val KEY_F_MINUS = 169  // KEYCODE_ZOOM_OUT (focus -, to verify)
    }
}
