package com.tvspam.tv

import android.content.Context
import android.content.SharedPreferences

/**
 * Pairing state shared by PairingService (writes) and MainActivity (reads).
 *
 * The activity deliberately does not bind to the service for this: the projector's
 * firmware silently drops start/bind calls from an activity that is still opening in a
 * running process (see StartService.kt), so a reopened activity never got its binder and
 * showed no code. Both live in one process, so a plain object is enough.
 *
 * Main thread only, except [code], which the pairing server reads from IO threads.
 */
object PairingState {

    /** Kept across restarts, so a phone that was paired once can come back by itself. */
    @Volatile
    var code: String = ""
        private set
    private lateinit var prefs: SharedPreferences
    var pairedIp: String? = null
        private set
    var message: String = WAITING
        private set

    /** UI observer, invoked immediately when set and on each change. */
    var listener: (() -> Unit)? = null
        set(value) {
            field = value
            value?.invoke()
        }

    /** Must run before anything else here (see TvApplication). */
    fun init(context: Context) {
        prefs = context.getSharedPreferences("pairing", Context.MODE_PRIVATE)
        code = prefs.getString("code", null) ?: newCode()
    }

    private fun newCode(): String = genCode().also { prefs.edit().putString("code", it).apply() }

    fun paired(ip: String) {
        pairedIp = ip
        message = "Paired with $ip"
        listener?.invoke()
    }

    fun waiting() {
        pairedIp = null
        message = WAITING
        listener?.invoke()
    }

    fun wrongCode(attempt: Int) {
        message = "Wrong code (attempt $attempt)"
        listener?.invoke()
    }

    fun tooManyTries() {
        code = newCode()
        message = "Too many wrong tries \u2014 new code"
        listener?.invoke()
    }

    fun spacedCode(): String = "${code.substring(0, 3)} ${code.substring(3)}"

    private fun genCode(): String = String.format(java.util.Locale.ROOT, "%06d", (0..999999).random())

    private const val WAITING = "Waiting for a phone\u2026"
}
