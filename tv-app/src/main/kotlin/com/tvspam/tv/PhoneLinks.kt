package com.tvspam.tv

import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Accepts the phone's connections and gives one to each local SOCKS5 client.
 *
 * The phone keeps a few idle "POOL" connections open. A client that connects to [localPort]
 * takes one over; from then on bytes are only copied between the two, and the phone opens a
 * new spare one. Control links are left to the caller in [controls].
 */
class PhoneLinks(port: Int, private val token: String) : AutoCloseable {

    val controls = LinkedBlockingQueue<Socket>()

    private val idle = LinkedBlockingDeque<Socket>()
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = Executors.newCachedThreadPool { Thread(it, "links").apply { isDaemon = true } }
    private val phones = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(port), 128)
    }
    private val clients = ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))

    val localPort: Int get() = clients.localPort

    init {
        accept(phones, ::greet)
        accept(clients, ::serve)
    }

    private fun accept(server: ServerSocket, handle: (Socket) -> Unit) = pool.execute {
        try {
            while (true) {
                val s = server.accept()
                open.add(s)
                pool.execute {
                    try {
                        s.tcpNoDelay = true
                        handle(s)
                    } catch (_: IOException) {
                        drop(s)
                    }
                }
            }
        } catch (_: IOException) {
            // closed
        }
    }

    private fun greet(s: Socket) {
        s.soTimeout = 5000
        when (readLine(s.getInputStream())) {
            "TVSPAM $token CONTROL" -> controls.add(s)
            "TVSPAM $token POOL" -> idle.addFirst(s)   // the newest one is the surest to be alive
            else -> {
                s.getOutputStream().write("NO\n".toByteArray())
                drop(s)
            }
        }
    }

    private fun serve(client: Socket) {
        val phone = takeIdle()
        if (phone == null) {
            Log.w("tvspam", "no spare connection from the phone")
            drop(client)
            return
        }
        phone.soTimeout = 0
        pool.execute { copy(phone, client) }
        copy(client, phone)
    }

    /** Forget the spare connections: after a break they may be dead without us knowing. */
    fun dropIdle() {
        while (true) drop(idle.poll() ?: return)
    }

    private fun takeIdle(): Socket? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val s = idle.pollFirst(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return null
            if (isAlive(s)) return s
            drop(s)
        }
    }

    /** The phone never sends first, so anything but silence means the connection is gone. */
    private fun isAlive(s: Socket): Boolean = try {
        s.soTimeout = 1
        s.getInputStream().read()
        false
    } catch (_: SocketTimeoutException) {
        true
    } catch (_: IOException) {
        false
    }

    /** Copy until the end, then half-close [to]. The second direction to finish closes both. */
    private fun copy(from: Socket, to: Socket) {
        val buffer = ByteArray(32 * 1024)
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
            }
            to.shutdownOutput()
            if (!from.isOutputShutdown) return
        } catch (_: IOException) {
        }
        drop(from)
        drop(to)
    }

    private fun drop(s: Socket) {
        open.remove(s)
        try {
            s.close()
        } catch (_: IOException) {
        }
    }

    override fun close() {
        phones.close()
        clients.close()
        open.forEach { drop(it) }
        pool.shutdown()
    }

    /** Byte by byte: whatever follows the line belongs to someone else. */
    private fun readLine(input: InputStream): String {
        val line = StringBuilder()
        while (line.length < 200) {
            val c = input.read()
            if (c < 0) throw IOException("closed")
            if (c == '\n'.code) return line.toString()
            line.append(c.toChar())
        }
        throw IOException("line too long")
    }
}
