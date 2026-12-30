package com.tv.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Talks to the TV companion app's pairing server (see tv-app PairServer).
 * The phone must present the code shown on the TV before it starts using adb.
 */
object PairClient {

    const val PORT = 7900

    /** True if the TV accepted the code. */
    suspend fun pair(host: String, code: String, port: Int = PORT, timeoutMs: Int = 3000): Boolean =
        withContext(Dispatchers.IO) {
            Socket().use { s ->
                s.connect(InetSocketAddress(host, port), timeoutMs)
                s.soTimeout = timeoutMs
                PrintWriter(s.getOutputStream(), true).println("PAIR $code")
                BufferedReader(InputStreamReader(s.getInputStream())).readLine()?.trim() == "OK"
            }
        }

    /** Ask the TV to forget this phone. Best effort. */
    suspend fun unpair(host: String, port: Int = PORT, timeoutMs: Int = 2000) =
        withContext(Dispatchers.IO) {
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), timeoutMs)
                    s.soTimeout = timeoutMs
                    PrintWriter(s.getOutputStream(), true).println("UNPAIR")
                    BufferedReader(InputStreamReader(s.getInputStream())).readLine()
                }
            } catch (_: Throwable) {
            }
            Unit
        }

    /** Is a TV pairing server reachable at this host? */
    suspend fun isAvailable(host: String, port: Int = PORT, timeoutMs: Int = 800): Boolean =
        withContext(Dispatchers.IO) {
            try {
                Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs); true }
            } catch (_: Throwable) {
                false
            }
        }
}
