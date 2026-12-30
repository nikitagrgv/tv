package com.tvspam.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

/**
 * The UI's view of TunnelService, which runs in another process. They talk with broadcasts
 * inside this app: the UI says when it is watching, the service reports only then.
 */
class TunnelMonitor(private val context: Context, private val onChange: () -> Unit) {

    /** What the tunnel is doing, or null when it's off. */
    var state: String? = null
        private set

    /** Why it stopped by itself, if it did. */
    var lastMessage: String? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            state = intent.getStringExtra("state")
            if (state != null) lastMessage = null else intent.getStringExtra("why")?.let { lastMessage = it }
            onChange()
        }
    }

    fun start() {
        state = null   // stays so if the service isn't there to answer
        listen(context, STATE, receiver)
        watch(true)
        onChange()
    }

    fun stop() {
        watch(false)
        context.unregisterReceiver(receiver)
    }

    private fun watch(on: Boolean) =
        context.sendBroadcast(Intent(WATCH).setPackage(context.packageName).putExtra("on", on))

    companion object {
        const val WATCH = "com.tvspam.phone.TUNNEL_WATCH"
        private const val STATE = "com.tvspam.phone.TUNNEL_STATE"

        fun listen(context: Context, action: String, receiver: BroadcastReceiver) {
            ContextCompat.registerReceiver(
                context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }

        fun report(context: Context, state: String?, why: String?) = context.sendBroadcast(
            Intent(STATE).setPackage(context.packageName).putExtra("state", state).putExtra("why", why)
        )
    }
}
