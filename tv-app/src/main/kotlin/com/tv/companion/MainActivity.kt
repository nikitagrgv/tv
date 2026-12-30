package com.tv.companion

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var server: PairServer? = null
    private var code = genCode()

    private lateinit var codeView: TextView
    private lateinit var statusView: TextView
    private lateinit var disconnectBtn: Button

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
            text = spaced(code)
            setTextColor(Color.parseColor("#4FC3F7"))
            textSize = 64f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(codeView)

        root.addView(TextView(this).apply {
            text = "This TV: ${localIps()}  (pairing port $PORT)"
            setTextColor(Color.parseColor("#AAB2BD"))
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(24))
        })

        statusView = TextView(this).apply {
            text = "Waiting for a phone\u2026"
            setTextColor(Color.parseColor("#FFD54F"))
            textSize = 18f
            gravity = Gravity.CENTER
        }
        root.addView(statusView)

        disconnectBtn = Button(this).apply {
            text = "Disconnect phone"
            visibility = View.GONE
            setOnClickListener { server?.dropPairing() }
        }
        root.addView(disconnectBtn)

        setContentView(root)
        startServer()
    }

    private fun startServer() {
        server = PairServer(
            scope = scope,
            port = PORT,
            expectedCode = { code },
            onPaired = { ip ->
                statusView.setTextColor(Color.parseColor("#81C784"))
                statusView.text = "Paired with $ip"
                disconnectBtn.visibility = View.VISIBLE
            },
            onUnpaired = {
                statusView.setTextColor(Color.parseColor("#FFD54F"))
                statusView.text = "Waiting for a phone\u2026"
                disconnectBtn.visibility = View.GONE
            },
            onBadAttempt = { n ->
                statusView.setTextColor(Color.parseColor("#E57373"))
                if (n >= 5) {
                    code = genCode()
                    codeView.text = spaced(code)
                    server?.resetBadAttempts()
                    statusView.text = "Too many wrong tries \u2014 new code"
                } else {
                    statusView.text = "Wrong code (attempt $n)"
                }
            },
        )
        server?.start()
    }

    private fun genCode(): String = String.format("%06d", (0..999999).random())

    private fun spaced(c: String): String = if (c.length == 6) "${c.substring(0, 3)} ${c.substring(3)}" else c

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
        server?.stop()
        scope.cancel()
    }

    companion object {
        private const val PORT = 7900
    }
}
