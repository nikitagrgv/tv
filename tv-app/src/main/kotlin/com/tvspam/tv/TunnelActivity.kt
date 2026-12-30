package com.tvspam.tv

import android.app.Activity

/**
 * Invisible: lets the phone switch the tunnel on over adb, whether or not this app is
 * running. An activity, because the firmware drops service starts from an app that isn't on
 * screen. Protected by the DUMP permission, which the adb shell has and normal apps don't.
 */
class TunnelActivity : Activity() {

    private var handled = false

    override fun onResume() {
        super.onResume()
        if (handled) return
        handled = true
        val token = intent.getStringExtra("token")
        if (token == null) {
            finish()
            return
        }
        val running = TunnelVpnService.instance
        if (running != null) {
            running.connect(token)
            finish()
        } else {
            startServiceInsistently(TunnelVpnService.intent(this, token)) { finish() }
        }
    }
}
