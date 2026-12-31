package com.tvspam.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import hev.htproxy.TProxyService
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Sends the TV's internet traffic through the phone (and so through the phone's VPN).
 *
 * hev-socks5-tunnel turns the VPN interface's packets into SOCKS5 connections, which
 * [PhoneLinks] hands to the phone's SocksServer. Host names travel as names ("mapdns"), so
 * they are resolved on the phone. The local network stays direct, and so does this app.
 *
 * The phone makes all the connections, to [PORT] here: when a VPN captures all traffic of
 * the phone app, Android drops connections that come in from the Wi-Fi. Each one starts with
 * "TVSPAM <token> POOL" (see PhoneLinks) or "TVSPAM <token> CONTROL". The control link tells
 * each side whether the other is alive:
 *   TV: "OK", then "UP" or "ERR <why>" once the VPN is (not) up
 *   phone: "PING" every few seconds, TV: "PONG"
 *   either: "BYE" when its user switches the tunnel off
 * If the phone stays away for [GIVE_UP_MS], the TV goes back to its own internet.
 */
class TunnelVpnService : VpnService() {

    private val main = Handler(Looper.getMainLooper())
    private var run: Run? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val channel = NotificationChannel(CHANNEL_ID, "Internet through the phone", NotificationManager.IMPORTANCE_LOW)
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        startForeground(NOTIF_ID, notification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = intent?.getStringExtra("token")
        if (token != null) connect(token)
        else if (run == null) stopSelf()
        return START_NOT_STICKY
    }

    /** Wait for the phone that knows [token]. Main thread. Does nothing if already doing that. */
    fun connect(token: String) {
        val old = run
        if (old != null && old.token == token && old.isAlive) return
        old?.quit(tellPhone = false)
        run = Run(token, previous = old).also { it.start() }
    }

    /** The TV's user switches the tunnel off. */
    fun disconnect() {
        run?.quit(tellPhone = true)
    }

    /** The system took the VPN away, e.g. another VPN app was started. */
    override fun onRevoke() = disconnect()

    override fun onDestroy() {
        instance = null
        run?.quit(tellPhone = false)
        super.onDestroy()
    }

    /** One tunnel from waiting for the phone to teardown. */
    private inner class Run(val token: String, private val previous: Thread?) : Thread("tunnel") {

        @Volatile
        private var quit = false

        @Volatile
        private var control: Socket? = null
        private var links: PhoneLinks? = null
        private var vpn: ParcelFileDescriptor? = null

        override fun run() {
            previous?.join()   // one tunnel library and one listener per process
            var why = "Phone is out of reach"
            try {
                val l = PhoneLinks(PORT, token)
                links = l
                while (!quit) {
                    // A newer control link means the phone gave up on the old one.
                    val link = l.controls.poll(GIVE_UP_MS, TimeUnit.MILLISECONDS) ?: break
                    try {
                        link.use { follow(it) }
                    } catch (e: IOException) {
                        Log.w(TAG, "control link: ${e.message}")
                    }
                }
            } catch (e: Goodbye) {
                why = e.message!!
                Log.i(TAG, "tunnel ends: $why")
            } catch (_: InterruptedException) {
            } catch (e: Throwable) {
                Log.e(TAG, "tunnel failed", e)
                why = "Tunnel failed: ${e.message}"
            }
            val wasUp = vpn != null
            closeVpn()
            links?.close()
            main.post {
                if (this@TunnelVpnService.run !== this) return@post   // replaced by a newer one
                this@TunnelVpnService.run = null
                if (wasUp) toast("$why. The TV uses its own internet again.")
                TunnelState.message = null
                stopForeground(true)
                stopSelf()
            }
        }

        /** Stay on a control link. Throws IOException when it breaks. */
        private fun follow(s: Socket) {
            control = s
            s.soTimeout = LINK_TIMEOUT_MS
            val reader = s.getInputStream().bufferedReader()
            s.send("OK")
            links!!.dropIdle()
            try {
                if (vpn == null) openVpn()
            } catch (e: Throwable) {
                Log.e(TAG, "can't open the VPN", e)
                s.send("ERR ${e.message}")
                throw Goodbye(e.message ?: "Tunnel failed")
            }
            s.send("UP")
            while (true) {
                when (reader.readLine()) {
                    "PING" -> s.send("PONG")
                    "BYE" -> throw Goodbye("Switched off on the phone")
                    null -> throw IOException("closed by the phone")
                }
            }
        }

        private fun openVpn() {
            if (prepare(this@TunnelVpnService) != null) throw IOException("VPN permission is missing on the TV")
            val builder = Builder()
                .setSession(getString(R.string.app_name))
                .setMtu(MTU)
                .addAddress(TUN_IP, 32)
                .addDnsServer(TUN_DNS)
                .addDisallowedApplication(packageName)
                // adb: otherwise switching the VPN on cuts the phone's remote control and mirror
                .addDisallowedApplication("com.android.shell")
            for ((ip, prefix) in publicRoutes()) builder.addRoute(ip, prefix)
            builder.setMetered(false)
            val fd = builder.establish() ?: throw IOException("Android refused to create the VPN")
            vpn = fd

            val config = File(filesDir, "tunnel.yml")
            config.writeText(
                """
                tunnel:
                  mtu: $MTU
                  ipv4: $TUN_IP
                socks5:
                  address: 127.0.0.1
                  port: ${links!!.localPort}
                  username: 'tvspam'
                  password: '$token'
                  udp: 'tcp'
                  pipeline: true
                mapdns:
                  address: $TUN_DNS
                  port: 53
                  network: 100.64.0.0
                  netmask: 255.192.0.0
                  cache-size: 10000
                """.trimIndent()
            )
            if (!TProxyService.TProxyStartService(config.path, fd.fd)) throw IOException("Tunnel library did not start")
            main.post {
                TunnelState.message = "Internet goes through the phone"
                toast("The TV's internet now goes through your phone")
            }
        }

        private fun closeVpn() {
            val fd = vpn ?: return
            TProxyService.TProxyStopService()
            fd.close()
            vpn = null
        }

        fun quit(tellPhone: Boolean) {
            quit = true
            val s = control
            Thread {
                try {
                    if (tellPhone) s?.send("BYE")
                    s?.close()
                } catch (_: IOException) {
                }
                interrupt()   // if it is waiting for a phone
            }.start()
        }
    }

    private class Goodbye(message: String) : Exception(message)

    private fun Socket.send(line: String) = synchronized(this) {
        getOutputStream().write("$line\n".toByteArray())
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun notification(): Notification = NotificationCompat.Builder(this, CHANNEL_ID)
        .setContentTitle("${getString(R.string.app_name)}: internet through the phone")
        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
        .setOngoing(true)
        .build()

    companion object {
        /** The running service, if any (same process). */
        var instance: TunnelVpnService? = null
            private set

        fun intent(context: Context, token: String): Intent =
            Intent(context, TunnelVpnService::class.java).putExtra("token", token)

        private const val TAG = "tvspam"
        private const val CHANNEL_ID = "tunnel"
        private const val NOTIF_ID = 2
        private const val PORT = 7901
        private const val MTU = 8500
        private const val TUN_IP = "198.18.0.1"
        private const val TUN_DNS = "198.18.0.2"
        private const val LINK_TIMEOUT_MS = 10_000
        private const val GIVE_UP_MS = 25_000L

        /** Everything except local, loopback and multicast networks, as CIDR blocks. */
        private fun publicRoutes(): List<Pair<String, Int>> {
            val local = listOf(
                "10.0.0.0" to 8, "127.0.0.0" to 8, "169.254.0.0" to 16,
                "172.16.0.0" to 12, "192.168.0.0" to 16, "224.0.0.0" to 3,
            ).map { (ip, prefix) -> toLong(ip) to prefix }
            val out = ArrayList<Pair<String, Int>>()
            fun split(net: Long, prefix: Int) {
                if (local.any { (n, p) -> p <= prefix && net shr (32 - p) == n shr (32 - p) }) return
                if (local.none { (n, p) -> p > prefix && n shr (32 - prefix) == net shr (32 - prefix) }) {
                    out.add(toIp(net) to prefix)
                    return
                }
                split(net, prefix + 1)
                split(net or (1L shl (31 - prefix)), prefix + 1)
            }
            split(0, 0)
            return out
        }

        private fun toLong(ip: String) = ip.split(".").fold(0L) { acc, part -> acc * 256 + part.toLong() }
        private fun toIp(v: Long) = "${v shr 24 and 255}.${v shr 16 and 255}.${v shr 8 and 255}.${v and 255}"
    }
}
