package com.tvspam.phone

import dadb.AdbKeyPair
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * Finds adb-reachable TVs on the local Wi-Fi so the user doesn't type an IP.
 * Scans the phone's own /24 for hosts with port 5555 open, then connects to each
 * to read a friendly model name.
 *
 * Note: works on a real phone sharing the TV's Wi-Fi. An emulator sits on its own
 * NAT subnet (10.0.2.x), so it won't see a TV on the host LAN this way.
 */
object Discovery {

    data class Device(val ip: String, val name: String)

    suspend fun find(keyPair: AdbKeyPair, port: Int = 5555): List<Device> = withContext(Dispatchers.IO) {
        val base = subnetBase() ?: return@withContext emptyList()

        val own = localIpv4s()
        val openIps = coroutineScope {
            (1..254).map { i ->
                async {
                    val ip = base + i
                    if (ip !in own && portOpen(ip, port, 300)) ip else null
                }
            }.awaitAll().filterNotNull()
        }

        openIps.map { ip ->
            val name = try {
                // bounded timeouts so a host that opens 5555 but never completes the
                // adb handshake can't hang discovery
                val d = Dadb.create(ip, port, keyPair, 2500, 2500)
                val model2 = d.shell("getprop ro.product.model2").output.trim()
                val model1 = d.shell("getprop ro.product.model").output.trim()
                d.close()
                listOf(model2, model1).firstOrNull { it.isNotEmpty() } ?: "adb device"
            } catch (e: Throwable) {
                "adb device"
            }
            Device(ip, name)
        }
    }

    private fun portOpen(ip: String, port: Int, timeoutMs: Int): Boolean = try {
        Socket().use {
            it.connect(InetSocketAddress(ip, port), timeoutMs)
            true
        }
    } catch (e: Throwable) {
        false
    }

    /** All of this device's own IPv4 addresses, so the scan won't list itself. */
    private fun localIpv4s(): Set<String> {
        val set = HashSet<String>()
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address) addr.hostAddress?.let { set.add(it) }
                }
            }
        } catch (_: Throwable) {
        }
        return set
    }

    /** First site-local IPv4 as a /24 base like "192.168.0." */
    private fun subnetBase(): String? {
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        return host.substringBeforeLast('.') + "."
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return null
    }
}
