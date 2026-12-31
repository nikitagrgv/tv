package com.tvspam.tv

/**
 * Connection state shared by PairingService (writes) and MainActivity (reads).
 *
 * The activity deliberately does not bind to the service for this: the projector's
 * firmware silently drops start/bind calls from an activity that is still opening in a
 * running process (see StartService.kt). Both live in one process, so a plain object is
 * enough. Main thread only.
 */
object PairingState {

    var pairedIp: String? = null
        private set

    /** UI observer, invoked immediately when set and on each change. */
    var listener: (() -> Unit)? = null
        set(value) {
            field = value
            value?.invoke()
        }

    fun paired(ip: String) {
        pairedIp = ip
        listener?.invoke()
    }

    fun waiting() {
        pairedIp = null
        listener?.invoke()
    }
}
