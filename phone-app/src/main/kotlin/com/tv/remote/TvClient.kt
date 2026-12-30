package com.tv.remote

import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Thin wrapper around a dadb connection to the TV's adbd (Wi-Fi, port 5555).
 * All calls hop to Dispatchers.IO; the UI stays on the main thread.
 */
class TvClient {

    @Volatile
    private var dadb: Dadb? = null

    @Volatile
    var host: String? = null
        private set

    val isConnected: Boolean get() = dadb != null

    suspend fun connect(host: String, keyPair: AdbKeyPair, port: Int = 5555) = withContext(Dispatchers.IO) {
        disconnect()
        val d = Dadb.create(host, port, keyPair)   // throws if adbd is unreachable
        d.shell("true")                            // sanity check the transport
        dadb = d
        this@TvClient.host = host
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        try {
            dadb?.close()
        } catch (_: Throwable) {
        }
        dadb = null
        host = null
    }

    /** Run a shell command and return its stdout. Throws if not connected. */
    suspend fun run(command: String): String = withContext(Dispatchers.IO) {
        val d = dadb ?: throw IllegalStateException("Not connected")
        d.shell(command).output
    }

    /** Inject a key event by Android keycode. */
    suspend fun key(code: Int) {
        run("input keyevent $code")
    }
}
