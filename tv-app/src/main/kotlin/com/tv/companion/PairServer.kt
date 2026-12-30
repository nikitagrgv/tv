package com.tv.companion

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.ServerSocket
import java.net.Socket

/**
 * Tiny line-based pairing server the phone talks to before it uses adb.
 *
 * Protocol (one request per connection, newline-terminated):
 *   PAIR <code>  -> "OK" and remembers the phone as paired, or "NO"
 *   UNPAIR       -> "OK" and forgets the paired phone
 *   STATUS       -> "PAIRED <ip>" or "IDLE"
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
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val writer = PrintWriter(socket.getOutputStream(), true)
                val line = reader.readLine()?.trim() ?: return
                val ip = socket.inetAddress?.hostAddress ?: "?"
                when {
                    line.startsWith("PAIR ") -> {
                        val code = line.removePrefix("PAIR ").trim()
                        if (code == expectedCode()) {
                            pairedIp = ip
                            badAttempts = 0
                            writer.println("OK")
                            withContext(Dispatchers.Main) { onPaired(ip) }
                        } else {
                            badAttempts++
                            writer.println("NO")
                            val n = badAttempts
                            withContext(Dispatchers.Main) { onBadAttempt(n) }
                        }
                    }
                    line == "UNPAIR" -> {
                        pairedIp = null
                        writer.println("OK")
                        withContext(Dispatchers.Main) { onUnpaired() }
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

    fun dropPairing() {
        pairedIp = null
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
    }
}
