package com.tvspam.tv

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Thin view over PairingState: shows the code / status and a Disconnect button.
 * The pairing server itself lives in the foreground service, so it keeps running
 * when this activity is backgrounded.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var codeView: TextView
    private lateinit var statusView: TextView
    private lateinit var disconnectBtn: Button
    private lateinit var tunnelView: TextView
    private lateinit var tunnelBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#101418"))
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }

        root.addView(TextView(this).apply {
            text = "${getString(R.string.app_name)} \u2014 pairing"
            setTextColor(Color.WHITE)
            textSize = 26f
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "Enter this code on your phone:"
            setTextColor(Color.parseColor("#AAB2BD"))
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, dp(8))
        })
        codeView = TextView(this).apply {
            setTextColor(Color.parseColor("#4FC3F7"))
            textSize = 64f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(codeView)

        root.addView(TextView(this).apply {
            text = "This TV: ${localIps()}  (pairing port ${PairingService.PORT})"
            setTextColor(Color.parseColor("#AAB2BD"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(24))
        })

        statusView = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
        }
        root.addView(statusView)

        disconnectBtn = Button(this).apply {
            text = "Disconnect phone"
            visibility = View.GONE
            setOnClickListener { PairingService.instance?.dropPairing() }
        }
        root.addView(disconnectBtn)

        tunnelView = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#81C784"))
            setPadding(0, dp(24), 0, 0)
        }
        root.addView(tunnelView)
        tunnelBtn = Button(this).apply {
            text = "Use the TV's own internet"
            setOnClickListener { TunnelVpnService.instance?.disconnect() }
        }
        root.addView(tunnelBtn)

        setContentView(root)

    }

    override fun onResume() {
        super.onResume()
        if (PairingService.instance == null) {
            startServiceInsistently(Intent(this, PairingService::class.java))
        }
    }

    override fun onStart() {
        super.onStart()
        TunnelState.listener = { render() }
        PairingState.listener = { render() }   // renders immediately and on each change
    }

    override fun onStop() {
        PairingState.listener = null
        TunnelState.listener = null
        super.onStop()
    }

    private fun render() {
        val s = PairingState
        codeView.text = s.spacedCode()
        statusView.text = s.message
        statusView.setTextColor(
            when {
                s.pairedIp != null -> Color.parseColor("#81C784")
                s.message.startsWith("Wrong") || s.message.startsWith("Too many") -> Color.parseColor("#E57373")
                else -> Color.parseColor("#FFD54F")
            }
        )
        disconnectBtn.visibility = if (s.pairedIp != null) View.VISIBLE else View.GONE
        tunnelView.text = TunnelState.message
        tunnelView.visibility = if (TunnelState.message != null) View.VISIBLE else View.GONE
        tunnelBtn.visibility = tunnelView.visibility
    }

    private fun localIps(): String {
        val ips = mutableListOf<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        addr.hostAddress?.let { ips.add(it) }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return if (ips.isEmpty()) "?" else ips.joinToString(", ")
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
