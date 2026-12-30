package com.tvspam.tv

import android.app.Activity
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Start a foreground service on this firmware, then call [then]. Call it from onResume.
 *
 * The projector's firmware silently drops service starts (the call returns null) from a
 * process that isn't on screen yet, which includes an activity that is still opening in an
 * already running process. So retry until it is accepted.
 */
fun Activity.startServiceInsistently(intent: Intent, triesLeft: Int = 20, then: () -> Unit = {}) {
    if (startForegroundService(intent) != null) {
        then()
    } else if (triesLeft > 0 && !isDestroyed) {
        Handler(Looper.getMainLooper()).postDelayed(
            { startServiceInsistently(intent, triesLeft - 1, then) }, 150,
        )
    } else {
        Log.w("tvspam", "the system refused to start ${intent.component?.shortClassName}")
        then()
    }
}
