package com.tvspam.tv

/** What TunnelVpnService is doing, for MainActivity. Main thread only. */
object TunnelState {

    /** Null while the TV uses its own internet. */
    var message: String? = null
        set(value) {
            field = value
            listener?.invoke()
        }

    var listener: (() -> Unit)? = null
}
