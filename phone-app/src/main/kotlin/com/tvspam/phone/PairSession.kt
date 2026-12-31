package com.tvspam.phone

import android.system.ErrnoException
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Tells the TV app that this phone is connected (see tv-app PairServer). The socket stays open for as long as
 * the phone is connected, so each side notices when the other one disappears.
 *
 * [onEnd] fires once, on a background thread, with true if the TV dropped us on purpose
 * ("Disconnect phone") or false if the link broke. It does not fire after [close].
 */
class PairSession private constructor(
    private val socket: Socket,
    private val reader: BufferedReader,
    private val onEnd: (droppedByTv: Boolean) -> Unit,
) {
    private val ended = AtomicBoolean()

    init {
        thread(isDaemon = true, name = "pair-read") {
            var bye = false
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line == "BYE") { bye = true; break }
                }
            } catch (_: Throwable) {
            }
            if (end()) onEnd(bye)
        }
        thread(isDaemon = true, name = "pair-ping") {
            try {
                while (!ended.get()) {
                    send("PING")
                    Thread.sleep(PING_INTERVAL_MS)
                }
            } catch (_: Throwable) {
                // closing the socket wakes the reader, which reports the end
                try { socket.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun send(line: String) = synchronized(socket) {
        socket.getOutputStream().write("$line\n".toByteArray())
    }

    private fun end(): Boolean {
        if (!ended.compareAndSet(false, true)) return false
        try { socket.close() } catch (_: Throwable) {}
        return true
    }

    /** Tell the TV we are leaving, then close. */
    suspend fun close() = withContext(Dispatchers.IO) {
        try { send("UNPAIR") } catch (_: Throwable) {}
        end()
        Unit
    }

    companion object {
        private const val PORT = 7900
        private const val PING_INTERVAL_MS = 4000L
        private const val READ_TIMEOUT_MS = 12_000   // the TV answers every ping

        /** Returns null if the TV app isn't running; throws if the TV can't be reached. */
        suspend fun open(host: String, onEnd: (Boolean) -> Unit): PairSession? = withContext(Dispatchers.IO) {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(host, PORT), 3000)
                s.soTimeout = 3000
                s.getOutputStream().write("PAIR\n".toByteArray())
                val reader = s.getInputStream().bufferedReader()
                if (reader.readLine() != "OK") throw IOException("the TV app didn't answer")
                s.soTimeout = READ_TIMEOUT_MS
                PairSession(s, reader, onEnd)
            } catch (e: Throwable) {
                s.close()
                val refused = ((e as? ConnectException)?.cause as? ErrnoException)?.errno == OsConstants.ECONNREFUSED
                if (refused) null else throw e
            }
        }
    }
}
