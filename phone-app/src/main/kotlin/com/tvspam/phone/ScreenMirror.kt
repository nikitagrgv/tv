package com.tvspam.phone

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import dadb.AdbStream
import java.io.InputStream

/**
 * Live screen mirror: streams the TV's screen as raw H.264 from `screenrecord` over an
 * adb exec stream, decodes it with MediaCodec, and renders onto a Surface.
 *
 * screenrecord caps at 180 s, so the stream is restarted in a loop. Runs on its own
 * thread; MediaCodec is driven synchronously.
 */
class ScreenMirror(
    private val tv: TvClient,
    private val surface: Surface,
    private val width: Int,
    private val height: Int,
    private val bitRate: Int,
    private val onStatus: (String) -> Unit,
) {
    @Volatile
    private var running = false
    private var thread: Thread? = null

    @Volatile
    private var currentStream: AdbStream? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread {
            while (running) {
                try {
                    runStream()
                } catch (e: Throwable) {
                    if (running) onStatus("Mirror error: ${e.message}")
                }
                if (running) try { Thread.sleep(400) } catch (_: InterruptedException) {}
            }
        }.apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try {
            currentStream?.close()   // unblock a thread stuck reading the H.264 stream
        } catch (_: Throwable) {
        }
        thread?.interrupt()
        thread = null
    }

    private fun runStream() {
        val stream = tv.openExecBlocking(
            "screenrecord --output-format=h264 --time-limit=180 --size=${width}x$height --bit-rate=$bitRate -"
        )
        currentStream = stream
        val input = stream.source.inputStream()
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            codec.configure(format, surface, null, 0)
            codec.start()
            onStatus("Mirroring")
            decodeLoop(codec, input)
        } finally {
            try { codec.stop() } catch (_: Throwable) {}
            try { codec.release() } catch (_: Throwable) {}
            try { stream.close() } catch (_: Throwable) {}
            currentStream = null
        }
    }

    private fun decodeLoop(codec: MediaCodec, input: InputStream) {
        val info = MediaCodec.BufferInfo()
        val chunk = ByteArray(1 shl 16)
        var pending = ByteArray(0)
        var pts = 0L

        while (running) {
            val n = input.read(chunk)
            if (n < 0) break
            pending += chunk.copyOf(n)

            val starts = startCodeIndices(pending)
            if (starts.size < 2) continue

            var consumedTo = 0
            for (k in 0 until starts.size - 1) {
                val nal = pending.copyOfRange(starts[k], starts[k + 1])
                feed(codec, nal, pts, info)
                pts += 33_333
                drain(codec, info)
                consumedTo = starts[k + 1]
            }
            pending = pending.copyOfRange(consumedTo, pending.size)
        }
    }

    /** Indices of every 4-byte Annex-B start code (00 00 00 01) in the buffer. */
    private fun startCodeIndices(b: ByteArray): List<Int> {
        val out = ArrayList<Int>()
        var i = 0
        while (i + 3 < b.size) {
            if (b[i] == 0.toByte() && b[i + 1] == 0.toByte() && b[i + 2] == 0.toByte() && b[i + 3] == 1.toByte()) {
                out.add(i)
                i += 4
            } else {
                i++
            }
        }
        return out
    }

    private fun feed(codec: MediaCodec, nal: ByteArray, pts: Long, info: MediaCodec.BufferInfo) {
        var idx = -1
        while (running) {
            idx = codec.dequeueInputBuffer(2000)
            if (idx >= 0) break
            drain(codec, info)   // keep output flowing so input buffers free up (avoids deadlock)
        }
        if (idx < 0) return
        val buffer = codec.getInputBuffer(idx) ?: return
        buffer.clear()
        buffer.put(nal)
        // SPS (7) / PPS (8) are codec config; the NAL header byte is just after the start code.
        val nalType = if (nal.size > 4) nal[4].toInt() and 0x1F else 0
        val flags = if (nalType == 7 || nalType == 8) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
        codec.queueInputBuffer(idx, 0, nal.size, pts, flags)
    }

    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val out = codec.dequeueOutputBuffer(info, 0)
            if (out >= 0) {
                codec.releaseOutputBuffer(out, true)   // render to the surface
            } else {
                break
            }
        }
    }
}
