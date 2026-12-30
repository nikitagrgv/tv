package com.tvspam.phone

import android.util.Log
import android.view.KeyEvent
import dadb.AdbKeyPair
import dadb.AdbStream
import dadb.Dadb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Thin wrapper around a dadb connection to the TV's adbd (Wi-Fi, port 5555).
 * All calls hop to Dispatchers.IO; the UI stays on the main thread.
 */
class TvClient(private val agentJar: () -> ByteArray) {

    @Volatile
    private var dadb: Dadb? = null

    /** Fast input path; null if the TV can't run it, then the slow `input` command is used. */
    @Volatile
    private var agent: InputAgent? = null

    /** Called on a background thread when an established connection breaks. */
    var onLost: () -> Unit = {}

    val isConnected: Boolean get() = dadb != null

    suspend fun connect(host: String, keyPair: AdbKeyPair, port: Int = 5555) = withContext(Dispatchers.IO) {
        disconnect()
        val d = Dadb.create(host, port, keyPair, CONNECT_TIMEOUT_MS)
        d.shell("true")                            // sanity check; throws if adbd is unreachable
        agent = try {
            InputAgent(d, agentJar()) { onLost() }
        } catch (e: Throwable) {
            Log.w("tvspam", "no fast input, using the input command", e)
            null
        }
        dadb = d
    }

    suspend fun disconnect() = withContext(Dispatchers.IO) {
        agent?.close()
        agent = null
        try {
            dadb?.close()
        } catch (_: Throwable) {
        }
        dadb = null
    }

    /** Run a shell command and return its stdout. Throws if not connected. */
    suspend fun run(command: String): String = withContext(Dispatchers.IO) {
        val d = dadb ?: throw IllegalStateException("Not connected")
        d.shell(command).output
    }

    /**
     * Open a raw exec stream (binary-safe, no PTY) for streaming commands such as
     * screenrecord. Blocking; call from a dedicated thread.
     */
    fun openExecBlocking(command: String): AdbStream {
        val d = dadb ?: throw IllegalStateException("Not connected")
        return d.open("exec:$command")
    }

    /** False if the TV doesn't answer promptly, e.g. after the phone slept. */
    suspend fun isAlive(): Boolean {
        if (dadb == null) return false
        val a = agent ?: return true
        a.ping()
        repeat(20) {
            if (a.isAnswering) return true
            delay(100)
        }
        return false
    }

    /** Press a key by Android keycode, [times] times. */
    suspend fun key(code: Int, times: Int = 1) {
        if (times <= 0) return
        val a = agent
        if (a != null) a.send("k $code $times")
        else run("input keyevent" + " $code".repeat(times))
    }

    /** Type a string into the TV's focused field. */
    suspend fun typeText(text: String) {
        text.split("\n").forEachIndexed { i, line ->
            if (i > 0) key(KeyEvent.KEYCODE_ENTER)
            if (line.isNotEmpty()) typeLine(line)
        }
    }

    /** Open a web link on the TV. YouTube videos open in the TV's YouTube app if it's there. */
    suspend fun openLink(url: String) {
        val view = "am start -a android.intent.action.VIEW -d "
        val video = YOUTUBE.find(url)?.groupValues?.get(1)
        if (video != null) {
            val out = run(view + "'https://www.youtube.com/watch?v=$video' -p com.google.android.youtube.tv 2>&1")
            if ("Error" !in out) return
        }
        val out = run(view + "'" + url.replace("'", "%27") + "' 2>&1")
        if ("Error" in out) throw IOException(out.lines().first { "Error" in it })
    }

    private suspend fun typeLine(line: String) {
        val a = agent
        if (a != null) {
            a.send("t $line")
            return
        }
        // `input text` uses %s for a space; single-quote the rest for the shell.
        run("input text '" + line.replace(" ", "%s").replace("'", "'\\''") + "'")
    }

    /**
     * Live touch, in logical TV pixels. Returns false if only [tap] and [swipe] are available.
     * The hover comes first because the projector's launcher otherwise spends the first
     * touch on focusing a tile and needs a second one to open it.
     */
    fun touchDown(x: Int, y: Int): Boolean {
        val a = agent ?: return false
        a.send("h $x $y")
        a.send("d $x $y")
        return true
    }

    fun touchMove(x: Int, y: Int) {
        agent?.send("m $x $y")
    }

    fun touchUp(x: Int, y: Int) {
        agent?.send("u $x $y")
    }

    suspend fun tap(x: Int, y: Int) {
        run("input tap $x $y")
    }

    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int) {
        run("input swipe $x1 $y1 $x2 $y2 150")
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 4000
        val YOUTUBE = Regex("""^https?://(?:(?:www|m|music)\.)?(?:youtube\.com/(?:watch\?(?:.*&)?v=|shorts/|live/)|youtu\.be/)([\w-]{11})""")
    }
}
