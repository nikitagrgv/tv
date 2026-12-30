package com.tv.companion

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Thin view over PairingService: shows the code / status and a Disconnect button.
 * The pairing server itself lives in the foreground service, so it keeps running
 * when this activity is backgrounded.
 */
class MainActivity : AppCompatActivity() {

    private var service: PairingService? = null

    private lateinit var codeView: TextView
    private lateinit var statusView: TextView
    private lateinit var disconnectBtn: Button

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as PairingService.LocalBinder).service
            service?.listener = { render() }   // renders immediately and on each change
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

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
            text = "TV Remote \u2014 Pairing"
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
            setOnClickListener { service?.dropPairing() }
        }
        root.addView(disconnectBtn)

        setContentView(root)

        val intent = Intent(this, PairingService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun render() {
        val s = service ?: return
        codeView.text = spaced(s.code)
        statusView.text = s.message
        statusView.setTextColor(
            when {
                s.pairedIp != null -> Color.parseColor("#81C784")
                s.message.startsWith("Wrong") || s.message.startsWith("Too many") -> Color.parseColor("#E57373")
                else -> Color.parseColor("#FFD54F")
            }
        )
        disconnectBtn.visibility = if (s.pairedIp != null) View.VISIBLE else View.GONE
    }

    private fun spaced(c: String): String =
        if (c.length == 6) "${c.substring(0, 3)} ${c.substring(3)}" else c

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

    override fun onDestroy() {
        super.onDestroy()
        service?.listener = null
        try {
            unbindService(connection)   // leave the service running
        } catch (_: Throwable) {
        }
    }
}
