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

    /**
     * Replay a vendor IR key (focus +/-, source) that Android has no keycode for, by
     * writing the raw Linux key to the IR uinput device via sendevent. The device node
     * (event8 today) is discovered by name so it survives re-enumeration across reboots.
     */
    /** Type a string into the TV's focused field via `input text`. */
    suspend fun typeText(text: String) {
        if (text.isEmpty()) return
        // `input text` uses %s for a space; single-quote the rest for the shell.
        val forInput = text.replace(" ", "%s")
        val shellArg = "'" + forInput.replace("'", "'\\''") + "'"
        run("input text $shellArg")
    }

    suspend fun vendorKey(linuxCode: Int) {
        run(
            "d=\$(grep -A5 sunxi-ir-uinput /proc/bus/input/devices | grep -o 'event[0-9]*' | head -1); " +
                "[ -n \"\$d\" ] && { " +
                "sendevent /dev/input/\$d 1 $linuxCode 1; sendevent /dev/input/\$d 0 0 0; " +
                "sendevent /dev/input/\$d 1 $linuxCode 0; sendevent /dev/input/\$d 0 0 0; }"
        )
    }
}
