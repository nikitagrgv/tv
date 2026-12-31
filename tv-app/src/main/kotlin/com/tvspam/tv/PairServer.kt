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
 * Lets the TV know which phone is connected. The phone itself works over adb.
 *
 * It sends "PAIR" (answered "OK") and counts as connected while the connection stays open: it
 * must send PING (answered "PONG") at least every [SESSION_TIMEOUT_MS], and sends UNPAIR to
 * leave. The TV sends "BYE" before dropping a phone on purpose.
 *
 * There is no code to enter: the projector's adb lets in everyone on the network without
 * asking (ro.adb.secure=0), so a code here would protect nothing.
 *
 * Callbacks fire on the main thread.
 */
class PairServer(
    private val scope: CoroutineScope,
    private val port: Int,
    private val onPaired: (String) -> Unit,
    private val onUnpaired: () -> Unit,
) {
    @Volatile
    private var serverSocket: ServerSocket? = null

    /** Connection of the paired phone. */
    @Volatile
    private var session: Socket? = null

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
                if (reader.readLine()?.startsWith("PAIR") != true) return
                runSession(socket, reader, writer, socket.inetAddress?.hostAddress ?: "?")
            } catch (_: Throwable) {
            }
        }
    }

    /** Stay with a paired phone until it leaves, goes silent, or is replaced or dropped. */
    private suspend fun runSession(socket: Socket, reader: BufferedReader, writer: PrintWriter, ip: String) {
        val previous = session
        session = socket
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
            withContext(Dispatchers.Main) { onUnpaired() }
        }
    }

    fun dropPairing() {
        val s = session
        session = null
        scope.launch(Dispatchers.IO) {
            try {
                s?.getOutputStream()?.write("BYE\n".toByteArray())
                s?.close()
            } catch (_: IOException) {
            }
        }
        scope.launch(Dispatchers.Main) { onUnpaired() }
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
