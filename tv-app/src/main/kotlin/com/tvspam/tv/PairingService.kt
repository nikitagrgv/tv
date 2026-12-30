package com.tvspam.tv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Hosts the pairing server as a foreground service so pairing stays alive while the
 * activity is backgrounded. State for the UI goes through [PairingState].
 */
class PairingService : Service() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var server: PairServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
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
            expectedCode = { PairingState.code },
            onPaired = { ip -> PairingState.paired(ip); updateNotification() },
            onUnpaired = { PairingState.waiting(); updateNotification() },
            onBadAttempt = { n ->
                if (n >= 5) {
                    server?.resetBadAttempts()
                    PairingState.tooManyTries()
                } else {
                    PairingState.wrongCode(n)
                }
                updateNotification()
            },
        )
        server?.start()
    }

    fun dropPairing() {
        server?.dropPairing()
    }

    private fun updateNotification() {
        notificationManager().notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, PairingService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("${getString(R.string.app_name)} pairing")
            .setContentText("Code ${PairingState.spacedCode()} \u00B7 ${if (PairingState.pairedIp != null) "paired" else "waiting"}")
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

    override fun onDestroy() {
        instance = null
        server?.stop()
        scope.cancel()
        PairingState.waiting()
        super.onDestroy()
    }

    companion object {
        /** The running service, if any (same process as the activity). */
        var instance: PairingService? = null
            private set

        const val PORT = 7900
        const val ACTION_STOP = "com.tvspam.tv.STOP"
        private const val CHANNEL_ID = "pairing"
        private const val NOTIF_ID = 1
    }
}
