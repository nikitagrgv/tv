package com.tv.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Hosts the pairing server as a foreground service so pairing stays alive while the
 * activity is backgrounded. The activity binds only to display state and disconnect.
 */
class PairingService : Service() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var server: PairServer? = null

    var code: String = genCode()
        private set
    var pairedIp: String? = null
        private set
    var message: String = "Waiting for a phone\u2026"
        private set

    /** UI observer, invoked on the main thread (and immediately when set). */
    var listener: (() -> Unit)? = null
        set(value) {
            field = value
            value?.invoke()
        }

    inner class LocalBinder : Binder() {
        val service: PairingService get() = this@PairingService
    }

    private val binder = LocalBinder()
    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification())
        startServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun startServer() {
        if (server != null) return
        server = PairServer(
            scope = scope,
            port = PORT,
            expectedCode = { code },
            onPaired = { ip -> pairedIp = ip; message = "Paired with $ip"; update() },
            onUnpaired = { pairedIp = null; message = "Waiting for a phone\u2026"; update() },
            onBadAttempt = { n ->
                if (n >= 5) {
                    code = genCode()
                    server?.resetBadAttempts()
                    message = "Too many wrong tries \u2014 new code"
                } else {
                    message = "Wrong code (attempt $n)"
                }
                update()
            },
        )
        server?.start()
    }

    fun dropPairing() {
        server?.dropPairing()
    }

    private fun update() {
        listener?.invoke()
        notificationManager().notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, PairingService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TV Remote pairing")
            .setContentText("Code ${spaced(code)} \u00B7 ${if (pairedIp != null) "paired" else "waiting"}")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "Pairing", NotificationManager.IMPORTANCE_LOW)
        notificationManager().createNotificationChannel(channel)
    }

    private fun notificationManager() =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun genCode(): String = String.format("%06d", (0..999999).random())

    private fun spaced(c: String): String =
        if (c.length == 6) "${c.substring(0, 3)} ${c.substring(3)}" else c

    override fun onDestroy() {
        server?.stop()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val PORT = 7900
        const val ACTION_STOP = "com.tv.companion.STOP"
        private const val CHANNEL_ID = "pairing"
        private const val NOTIF_ID = 1
    }
}
