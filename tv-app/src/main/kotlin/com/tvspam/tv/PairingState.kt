package com.tvspam.tv

/**
 * Pairing state shared by PairingService (writes) and MainActivity (reads).
 *
 * The activity deliberately does not bind to the service for this: the projector's
 * firmware silently drops start/bind calls to a service that is already running, so a
 * reopened activity never got its binder and showed no code. Both live in one process,
 * so a plain object is enough.
 *
 * Main thread only, except [code], which the pairing server reads from IO threads.
 */
object PairingState {

    @Volatile
    var code: String = genCode()
        private set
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
        code = genCode()
        message = "Too many wrong tries \u2014 new code"
        listener?.invoke()
    }

    /** The service is gone: forget the phone and retire the code. */
    fun reset() {
        code = genCode()
        waiting()
    }

    fun spacedCode(): String = "${code.substring(0, 3)} ${code.substring(3)}"

    private fun genCode(): String = String.format(java.util.Locale.ROOT, "%06d", (0..999999).random())

    private const val WAITING = "Waiting for a phone\u2026"
}
