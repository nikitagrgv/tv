package com.tvspam.phone

import android.util.Log
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * SOCKS5 server for the TV's tunnel (see tv-app TunnelVpnService and PhoneLinks). Outgoing
 * connections are ordinary sockets of this app, so they use the phone's VPN whenever this
 * app does.
 *
 * It doesn't listen: it keeps [SPARE] idle connections open *to* the TV, and the TV starts
 * talking SOCKS5 on one when it needs it. When a VPN captures all traffic of this app,
 * Android drops connections that come in from the Wi-Fi.
 *
 * Supports CONNECT and hev-socks5-tunnel's own "UDP in TCP" command.
 */
class SocksServer(
    private val tv: InetSocketAddress,
    private val token: String,
) : AutoCloseable {

    /** Bytes from and to the internet since the start. */
    val down = AtomicLong()
    val up = AtomicLong()

    private val spare = AtomicInteger()
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = Executors.newCachedThreadPool { Thread(it, "socks").apply { isDaemon = true } }

    @Volatile
    private var closed = false

    /** Whether the TV is there, so spare connections that it closed are worth replacing. */
    @Volatile
    var linkUp = false

    /** Open spare connections up to [SPARE]. Call it now and then: failed ones aren't retried. */
    fun fill() {
        while (!closed) {
            if (spare.incrementAndGet() > SPARE) {
                spare.decrementAndGet()
                return
            }
            try {
                pool.execute(::serve)
            } catch (_: RejectedExecutionException) {
                return   // closed meanwhile
            }
        }
    }

    override fun close() {
        closed = true
        clients.forEach { closeQuietly(it) }
        pool.shutdown()
    }

    /** One connection to the TV, from spare to used up. */
    private fun serve() {
        val s = Socket()
        clients.add(s)
        var isSpare = true
        try {
            s.use {
                if (closed) return
                s.tcpNoDelay = true
                s.connect(tv, CONNECT_TIMEOUT_MS)
                s.getOutputStream().write("TVSPAM $token POOL\n".toByteArray())
                val input = DataInputStream(BufferedInputStream(s.getInputStream(), BUFFER))
                val first = input.read()   // until the TV needs it
                isSpare = false
                spare.decrementAndGet()
                if (first != 5) {
                    Thread.sleep(300)   // the TV starts afresh, or doesn't want us
                    if (linkUp) fill()
                    return
                }
                fill()
                s.soTimeout = HANDSHAKE_TIMEOUT_MS
                socks(s, input)
            }
        } catch (_: IOException) {
            // either side hung up: normal for a proxy
        } catch (e: Exception) {
            Log.w(TAG, "socks client", e)
        } finally {
            if (isSpare) spare.decrementAndGet()
            clients.remove(s)
        }
    }

    private fun socks(s: Socket, input: DataInputStream) {
        val out = s.getOutputStream()
        input.readFully(ByteArray(input.readUnsignedByte()))   // offered auth methods
        out.write(byteArrayOf(5, 2))                           // user/password
        input.readUnsignedByte()
        input.readFully(ByteArray(input.readUnsignedByte()))
        val password = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
        val ok = String(password) == token
        out.write(byteArrayOf(1, if (ok) 0 else 1))
        if (!ok) return

        input.readUnsignedByte()
        val command = input.readUnsignedByte()
        input.readUnsignedByte()
        val address = Address.read(input)
        when (command) {
            1 -> connect(s, input, address)
            5 -> udp(s, input)
            else -> reply(s, 7)
        }
    }

    private fun reply(s: Socket, code: Int) =
        s.getOutputStream().write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))

    // --- TCP ---

    private fun connect(s: Socket, input: InputStream, address: Address) {
        val remote = try {
            dial(address)
        } catch (e: IOException) {
            Log.d(TAG, "connect failed: ${e.message}")
            reply(s, 4)
            return
        }
        remote.use {
            clients.add(remote)   // so close() reaches it
            try {
                reply(s, 0)
                s.soTimeout = 0
                val download = pool.submit { pump(remote.getInputStream(), s, down, onError = remote) }
                pump(input, remote, up, onError = s)
                download.get()   // may still be running after the TV finished sending
            } finally {
                clients.remove(remote)
            }
        }
    }

    private fun dial(address: Address): Socket {
        // DNS over TLS probes to the TV's virtual DNS. A name may well resolve to this address
        // here: VPN apps (minn) use the same range for virtual addresses.
        if (address.ip?.hostAddress == TV_DNS) throw IOException("no DNS over TLS")
        // IPv4 first: mobile VPNs often have no IPv6
        val ips = address.resolve().sortedBy { it !is Inet4Address }
        var error: IOException? = null
        for (ip in ips.take(4)) {
            val r = Socket()
            try {
                r.tcpNoDelay = true
                r.keepAlive = true
                r.connect(InetSocketAddress(ip, address.port), CONNECT_TIMEOUT_MS)
                return r
            } catch (e: IOException) {
                closeQuietly(r)
                error = e
            }
        }
        throw error ?: IOException("no address")
    }

    /** Copy until the end, then half-close [to]. On an error close both sides. */
    private fun pump(from: InputStream, to: Socket, counter: AtomicLong, onError: Socket) {
        val buffer = ByteArray(BUFFER)
        try {
            val out = to.getOutputStream()
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                counter.addAndGet(n.toLong())
            }
            to.shutdownOutput()
        } catch (_: IOException) {
            closeQuietly(to)
            closeQuietly(onError)
        }
    }

    // --- UDP in TCP: each datagram is [data length: 2][header length: 1][address][data] ---

    private fun udp(s: Socket, input: DataInputStream) = DatagramSocket().use { socket ->
        val names = ConcurrentHashMap<InetSocketAddress, ByteArray>()   // answers go back under the asked address
        reply(s, 0)
        s.soTimeout = 0
        pool.execute { udpReplies(socket, s, names) }
        val data = ByteArray(65536)
        while (true) {
            val length = try {
                input.readUnsignedShort()
            } catch (_: EOFException) {
                return@use
            }
            input.readUnsignedByte()
            val address = Address.read(input)
            input.readFully(data, 0, length)
            try {
                val ip = address.resolve().let { all -> all.firstOrNull { it is Inet4Address } ?: all.first() }
                val target = InetSocketAddress(ip, address.port)
                names[target] = address.raw
                socket.send(DatagramPacket(data, length, target))
                up.addAndGet(length.toLong())
            } catch (e: IOException) {
                Log.d(TAG, "udp send: ${e.message}")   // datagrams may get lost
            }
        }
    }

    private fun udpReplies(socket: DatagramSocket, s: Socket, names: Map<InetSocketAddress, ByteArray>) {
        val packet = DatagramPacket(ByteArray(65536), 65536)
        try {
            val out = s.getOutputStream()
            while (true) {
                packet.length = 65536
                socket.receive(packet)
                val n = packet.length
                val from = packet.socketAddress as InetSocketAddress
                val address = names[from] ?: continue
                if (n > MAX_DATAGRAM) continue
                val frame = ByteArray(3 + address.size + n)
                frame[0] = (n shr 8).toByte()
                frame[1] = n.toByte()
                frame[2] = (3 + address.size).toByte()
                address.copyInto(frame, 3)
                packet.data.copyInto(frame, 3 + address.size, 0, n)
                out.write(frame)
                down.addAndGet(n.toLong())
            }
        } catch (_: IOException) {
            closeQuietly(s)
        }
    }

    /** A SOCKS5 address: kept as received ([raw]), resolved only when needed. */
    private class Address(val raw: ByteArray, private val name: String?, val ip: InetAddress?, val port: Int) {

        fun resolve(): List<InetAddress> =
            if (ip != null) listOf(ip) else InetAddress.getAllByName(name).toList()

        companion object {
            fun read(input: DataInputStream): Address {
                val type = input.readByte()
                val length = when (type.toInt()) {
                    1 -> 4
                    4 -> 16
                    3 -> input.readUnsignedByte()
                    else -> throw IOException("bad address type $type")
                }
                val host = ByteArray(length).also { input.readFully(it) }
                val port = ByteArray(2).also { input.readFully(it) }
                val prefix = if (type.toInt() == 3) byteArrayOf(type, length.toByte()) else byteArrayOf(type)
                return Address(
                    raw = prefix + host + port,
                    name = if (type.toInt() == 3) String(host) else null,
                    ip = if (type.toInt() == 3) null else InetAddress.getByAddress(host),
                    port = (port[0].toInt() and 255 shl 8) or (port[1].toInt() and 255),
                )
            }
        }
    }

    companion object {
        private const val TAG = "tvspam"
        private const val BUFFER = 32 * 1024
        private const val SPARE = 8
        private const val HANDSHAKE_TIMEOUT_MS = 15_000
        private const val CONNECT_TIMEOUT_MS = 8000
        private const val MAX_DATAGRAM = 1500   // the tunnel's buffer size
        private const val TV_DNS = "198.18.0.2"

        private fun closeQuietly(s: Socket) {
            try {
                s.close()
            } catch (_: IOException) {
            }
        }
    }
}
