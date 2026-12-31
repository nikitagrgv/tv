package com.tvspam.phone

import android.util.Log
import dadb.AdbStream
import dadb.Dadb
import okio.Buffer
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Pushes the tv-agent helper to the TV and keeps it running for the whole connection, so
 * each key or touch costs a few ms instead of the ~1.5 s JVM start of the `input` command.
 * See tv-agent Main.java for the line protocol.
 *
 * It doubles as the liveness check: [onLost] fires once, on a background thread, when the
 * stream breaks or the TV stops answering pings. It does not fire after [close].
 *
 * The constructor blocks and throws if the helper can't start.
 */
class InputAgent(dadb: Dadb, jar: ByteArray, private val onLost: () -> Unit) : AutoCloseable {

    private val stream: AdbStream
    private val queue = LinkedBlockingQueue<String>()
    private val unanswered = AtomicInteger()
    private val ended = AtomicBoolean()

    init {
        dadb.push(Buffer().write(jar), REMOTE_PATH, "644".toInt(8), System.currentTimeMillis())
        stream = dadb.open("exec:CLASSPATH=$REMOTE_PATH app_process / com.tvspam.agent.Main 2>/dev/null")
        val first = stream.source.readUtf8Line()
        if (first != "ready") {
            stream.close()
            throw IOException("Input helper did not start: $first")
        }
        thread(isDaemon = true, name = "agent-write") { untilLost(::writeLoop) }
        thread(isDaemon = true, name = "agent-read") { untilLost(::readLoop) }
    }

    fun send(command: String) {
        queue.add(command)
    }

    /** Queue a ping; [isAnswering] turns false until the TV replies. */
    fun ping() {
        unanswered.incrementAndGet()
        send("p")
    }

    val isAnswering: Boolean get() = unanswered.get() == 0

    private fun writeLoop() {
        while (!ended.get()) {
            var command = queue.poll(PING_INTERVAL_S, TimeUnit.SECONDS)
            if (command == null) {
                if (unanswered.get() >= MAX_UNANSWERED) throw IOException("TV stopped responding")
                ping()
                continue
            }
            // If the network lags, skip ahead to the newest finger or cursor position.
            while (isMove(command!!) && queue.peek()?.startsWith(command.take(2)) == true) command = queue.take()
            stream.sink.writeUtf8(command + "\n").flush()
        }
    }

    private fun isMove(command: String) = command.startsWith("m ") || command.startsWith("c ")

    private fun readLoop() {
        while (!ended.get()) {
            val line = stream.source.readUtf8Line() ?: throw IOException("Input helper exited")
            if (line == "pong") unanswered.set(0) else Log.w("tvspam", "agent: $line")
        }
    }

    private fun untilLost(loop: () -> Unit) {
        try {
            loop()
        } catch (e: Throwable) {
            if (end()) {
                Log.w("tvspam", "agent lost", e)
                onLost()
            }
        }
    }

    /** True for the one caller that ended it. */
    private fun end(): Boolean {
        if (!ended.compareAndSet(false, true)) return false
        try {
            stream.close()
        } catch (_: Throwable) {
        }
        return true
    }

    override fun close() {
        end()
    }

    private companion object {
        const val REMOTE_PATH = "/data/local/tmp/tvspam-agent.jar"
        const val PING_INTERVAL_S = 3L
        const val MAX_UNANSWERED = 3
    }
}
