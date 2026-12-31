package com.tvspam.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dadb.Dadb
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Gives the TV this phone's internet, including the phone's VPN if this app uses it.
 *
 * Tells the TV over adb to expect us, then connects to it and runs [SocksServer] (see tv-app
 * TunnelVpnService for the other half and the control link protocol). A foreground service,
 * so it keeps going with the screen off. Its notification shows the traffic.
 *
 * Runs in the ":bg" process: the UI follows it through [TunnelMonitor]. If the TV can't be
 * reached for [GIVE_UP_MS] it stops, so it doesn't drain the battery away from home.
 */
class TunnelService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private var server: SocksServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastDown = 0L
    private var lastUp = 0L
    private var state: String? = null
    private var watched = false   // by the UI

    private val watcher = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            watched = intent.getBooleanExtra("on", false)
            if (watched) TunnelMonitor.report(c, state, null)
        }
    }

    @Volatile
    private var control: Socket? = null   // the TV's control link, while it is connected

    @Volatile
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        TunnelMonitor.listen(this, TunnelMonitor.WATCH, watcher)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A null intent means Android restarted us after killing the process.
        if (intent?.action == ACTION_STOP) {
            stop(null)
            return START_NOT_STICKY
        }
        val prefs = prefs(this)
        intent?.getStringExtra("ip")?.let {
            watched = true   // started by the UI, which tells us when it goes away
            prefs.edit().putString("ip", it).putInt("port", intent.getIntExtra("port", 5555))
                .putBoolean("on", true).apply()
        }
        val ip = prefs.getString("ip", null)

        val channel = NotificationChannel(CHANNEL_ID, "TV internet through this phone", NotificationManager.IMPORTANCE_LOW)
        notifications().createNotificationChannel(channel)
        setState("Connecting to the TV\u2026")
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, notification(state!!), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: IllegalStateException) {
            // Restarted in the background without the battery exemption: leave it to the watchdog.
            Log.w(TAG, "not allowed to run now", e)
            stop(null, keepWanted = true)
            return START_NOT_STICKY
        }
        TunnelWatchdog.schedule(this)
        if (ip == null) stop(null) else if (server == null) start(ip, prefs.getInt("port", 5555))
        return START_STICKY
    }

    private fun start(ip: String, adbPort: Int) {
        val prefs = prefs(this)
        // Kept, so the TV can come back by itself if Android restarts this service.
        val token = prefs.getString("token", null) ?: newToken().also { prefs.edit().putString("token", it).apply() }
        val tv = InetSocketAddress(ip, PORT)
        val socks = SocksServer(tv, token)
        server = socks
        // Otherwise the movie stalls when the phone's screen goes off.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tvspam:tunnel").apply { acquire() }
        @Suppress("DEPRECATION")
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tvspam:tunnel").apply { acquire() }
        thread(name = "tunnel-control") { keepConnected(tv, adbPort, token, socks) }
        main.postDelayed(tick, TICK_MS)
    }

    private fun keepConnected(tv: InetSocketAddress, adbPort: Int, token: String, socks: SocksServer) {
        var asked = false   // whether the TV was told to expect us since the last success
        var lastUp = SystemClock.elapsedRealtime()
        var refusals = 0   // in a row
        while (!stopping) {
            try {
                Socket().use { s ->
                    s.connect(tv, 4000)
                    follow(s, token, socks) {
                        asked = false
                        refusals = 0
                        lastUp = SystemClock.elapsedRealtime()
                    }
                }
            } catch (e: TvRefused) {
                // Often temporary: the projector kills our app there when memory runs out, and
                // it may not come back at the first try.
                if (++refusals >= MAX_REFUSALS) {
                    main.post { stop("The TV can't use this phone: ${e.message}") }
                    return
                }
                Log.w(TAG, "the TV refused: ${e.message}")
                main.post { setState("The TV isn't ready (${e.message}), trying again\u2026") }
                asked = false
                Thread.sleep(2000)
            } catch (e: IOException) {
                Log.d(TAG, "control link: ${e.message}")
                // after asking it over adb, the TV should have been there
                if (asked) main.post { setState("The TV doesn't answer: ${e.message}") }
            }
            control = null
            if (stopping) return
            if (SystemClock.elapsedRealtime() - lastUp > GIVE_UP_MS) {
                main.post { stop("Stopped: the TV was out of reach for too long") }
                return
            }
            // First it may just be a hiccup. If the TV isn't waiting for us, ask it over adb.
            try {
                if (!asked) callTv(tv.hostString, adbPort, token)
                asked = !asked
            } catch (e: Exception) {
                Log.w(TAG, "calling the TV", e)
                main.post { setState("Can't reach the TV: ${e.message}") }
                Thread.sleep(3000)
            }
            Thread.sleep(1000)
        }
    }

    private fun callTv(ip: String, adbPort: Int, token: String) {
        Dadb.create(ip, adbPort, AdbKeys.load(this), 4000, 10_000).use { d ->
            // Only a clear answer counts: under load the command may also fail.
            if ("missing" in d.shell("pm list packages $TV_APP | grep -q $TV_APP || echo missing").output &&
                "package:android" in d.shell("pm list packages android").output
            ) {
                main.post { stop("Install tvspam on the TV first") }
                return
            }
            // The user asked for this on the phone, so skip Android's VPN question on the TV.
            d.shell("appops set $TV_APP ACTIVATE_VPN allow")
            d.shell("am start -n $TV_APP/.TunnelActivity --es token $token")
        }
    }

    /** Stay on the control link until it breaks (IOException) or either side says goodbye. */
    private fun follow(s: Socket, token: String, socks: SocksServer, onAlive: () -> Unit) {
        s.tcpNoDelay = true
        s.soTimeout = LINK_TIMEOUT_MS
        val reader = s.getInputStream().bufferedReader()
        fun send(line: String) = s.getOutputStream().write("$line\n".toByteArray())
        fun receive() = reader.readLine() ?: throw IOException("closed by the TV")
        send("TVSPAM $token CONTROL")
        if (receive() != "OK") throw IOException("refused by the TV")
        val answer = receive()
        if (answer != "UP") throw TvRefused(answer.removePrefix("ERR "))
        control = s
        socks.linkUp = true
        main.post { setState(null) }
        try {
            while (true) {
                socks.fill()
                send("PING")
                if (receive() == "BYE") {
                    main.post { stop("Switched off on the TV") }
                    return
                }
                onAlive()
                Thread.sleep(3000)
            }
        } finally {
            socks.linkUp = false
            main.post { if (control == null) setState("TV disconnected \u2014 reconnecting\u2026") }
        }
    }

    /** The TV answered, but couldn't start its side of the tunnel. */
    private class TvRefused(message: String) : IOException(message)

    // --- state and notification (main thread) ---

    private val tick = object : Runnable {
        override fun run() {
            if (stopping) return
            if (control != null) setState(null)
            main.postDelayed(this, TICK_MS)
        }
    }

    /** Show [text], or the live traffic if null. */
    private fun setState(text: String?) {
        if (stopping) return
        val new = text ?: traffic()
        if (new == state) return
        state = new
        notifications().notify(NOTIF_ID, notification(new))
        if (watched) TunnelMonitor.report(this, new, null)
    }

    private fun traffic(): String {
        val s = server ?: return ""
        val down = s.down.get()
        val up = s.up.get()
        val perSecond = (down - lastDown + up - lastUp) * 1000 / TICK_MS
        lastDown = down
        lastUp = up
        val via = if (usesVpn(this)) "via VPN" else "NO VPN"
        return "$via \u00B7 ${size(perSecond)}/s \u00B7 total ${size(down + up)}"
    }

    private fun size(bytes: Long) = Formatter.formatShortFileSize(this, bytes)

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TunnelService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TV uses this phone's internet")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "Stop", stop)
            .build()
    }

    private fun notifications() = getSystemService(NotificationManager::class.java)

    /** Stop. [why] is shown in the app. With [keepWanted] the watchdog will start it again. */
    private fun stop(why: String?, keepWanted: Boolean = false) {
        if (stopping) return
        stopping = true
        if (!keepWanted) {
            prefs(this).edit().putBoolean("on", false).apply()
            TunnelWatchdog.cancel(this)
        }
        val s = server
        val link = control
        server = null
        thread {
            try {
                link?.getOutputStream()?.write("BYE\n".toByteArray())
                Thread.sleep(200)
            } catch (_: Exception) {
            }
            s?.close()
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        state = null
        TunnelMonitor.report(this, null, why)
    }

    override fun onDestroy() {
        running = false
        stop(null, keepWanted = true)   // unless it was stopped on purpose before
        unregisterReceiver(watcher)
        main.removeCallbacks(tick)
        wakeLock?.release()
        wifiLock?.release()
        super.onDestroy()
    }

    companion object {
        /** Valid only in the ":bg" process. */
        var running = false
            private set

        /** Whether the user left the tunnel on. Only for the ":bg" process, prefs aren't shared. */
        fun isWanted(context: Context) = prefs(context).getBoolean("on", false)

        private fun prefs(context: Context) = context.getSharedPreferences("tunnel", MODE_PRIVATE)

        /** Start again with the last settings. */
        fun resume(context: Context) {
            context.startForegroundService(Intent(context, TunnelService::class.java))
        }

        fun start(context: Context, ip: String, adbPort: Int) {
            context.startForegroundService(
                Intent(context, TunnelService::class.java).putExtra("ip", ip).putExtra("port", adbPort)
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, TunnelService::class.java).setAction(ACTION_STOP))
        }

        /** Whether this app's own traffic goes through a VPN (false if the VPN skips this app). */
        fun usesVpn(context: Context): Boolean {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            return cm.getNetworkCapabilities(cm.activeNetwork)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }

        private const val TAG = "tvspam"
        private const val ACTION_STOP = "stop"
        private const val TV_APP = "com.tvspam.tv"
        private const val PORT = 7901
        private const val CHANNEL_ID = "tunnel"
        private const val NOTIF_ID = 1
        private const val TICK_MS = 2000L
        private const val LINK_TIMEOUT_MS = 10_000
        private const val MAX_REFUSALS = 6
        private const val GIVE_UP_MS = 10 * 60 * 1000L

        private fun newToken(): String =
            ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }
}
