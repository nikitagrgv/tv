package com.tvspam.tv

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.ServerSocket
import java.net.Socket

/**
 * Tiny line-based pairing server the phone talks to before it uses adb.
 *
 * Protocol (newline-terminated):
 *   PAIR <code>  -> "OK", or "NO" and the connection closes
 *   STATUS       -> "PAIRED <ip>" or "IDLE", and the connection closes
 *
 * After "OK" the connection stays open and the phone counts as paired only while it does:
 * it must send PING (answered "PONG") at least every [SESSION_TIMEOUT_MS], and sends UNPAIR
 * to leave. The TV sends "BYE" before dropping a phone on purpose.
 *
 * Callbacks fire on the main thread.
 */
class PairServer(
    private val scope: CoroutineScope,
    private val port: Int,
    private val expectedCode: () -> String,
    private val onPaired: (String) -> Unit,
    private val onUnpaired: () -> Unit,
    private val onBadAttempt: (Int) -> Unit,
) {
    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    var pairedIp: String? = null
        private set

    /** Connection of the paired phone. */
    @Volatile
    private var session: Socket? = null

    private var badAttempts = 0

    fun start() {
        scope.launch(Dispatchers.IO) {
            try {
                val ss = ServerSocket(port)
                serverSocket = ss
                while (!ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (e: Throwable) {
                        break
                    }
                    scope.launch(Dispatchers.IO) { handle(client) }
                }
            } catch (_: Throwable) {
            }
        }
    }

    private suspend fun handle(socket: Socket) {
        socket.use {
            try {
                socket.soTimeout = SESSION_TIMEOUT_MS
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val writer = PrintWriter(socket.getOutputStream(), true)
                val line = reader.readLine()?.trim() ?: return
                val ip = socket.inetAddress?.hostAddress ?: "?"
                when {
                    line.startsWith("PAIR ") -> {
                        val code = line.removePrefix("PAIR ").trim()
                        if (code == expectedCode()) {
                            badAttempts = 0
                            runSession(socket, reader, writer, ip)
                        } else {
                            badAttempts++
                            writer.println("NO")
                            val n = badAttempts
                            withContext(Dispatchers.Main) { onBadAttempt(n) }
                        }
                    }
                    line == "STATUS" -> {
                        writer.println(pairedIp?.let { "PAIRED $it" } ?: "IDLE")
                    }
                    else -> writer.println("ERR")
                }
            } catch (_: Throwable) {
            }
        }
    }

    /** Stay with a paired phone until it leaves, goes silent, or is replaced or dropped. */
    private suspend fun runSession(socket: Socket, reader: BufferedReader, writer: PrintWriter, ip: String) {
        val previous = session
        session = socket
        pairedIp = ip
        previous?.close()
        writer.println("OK")
        withContext(Dispatchers.Main) { onPaired(ip) }
        try {
            while (reader.readLine()?.trim() == "PING") writer.println("PONG")
        } catch (_: IOException) {
            // timed out or broken: the phone is gone
        }
        if (session === socket) {
            session = null
            pairedIp = null
            withContext(Dispatchers.Main) { onUnpaired() }
        }
    }

    fun dropPairing() {
        val s = session
        session = null
        pairedIp = null
        scope.launch(Dispatchers.IO) {
            try {
                s?.getOutputStream()?.write("BYE\n".toByteArray())
                s?.close()
            } catch (_: IOException) {
            }
        }
        scope.launch(Dispatchers.Main) { onUnpaired() }
    }

    fun resetBadAttempts() {
        badAttempts = 0
    }

    fun stop() {
        try {
            serverSocket?.close()
        } catch (_: Throwable) {
        }
        serverSocket = null
        try {
            session?.close()
        } catch (_: Throwable) {
        }
    }

    private companion object {
        const val SESSION_TIMEOUT_MS = 12_000   // the phone pings every 4 s
    }
}
