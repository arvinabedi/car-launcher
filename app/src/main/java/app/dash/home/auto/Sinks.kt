package app.dash.home.auto

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import app.dash.home.AutoLog
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * H.264 from the phone into the unit's own hardware decoder, drawn straight onto the picture's surface.
 * Without a surface (Dash in front) frames are dropped; the decoder starts again on the next config + key frame.
 */
class VideoSink(private val width: Int, private val height: Int) {
    private val lock = Object()
    private var surface: Surface? = null
    @Volatile private var codec: MediaCodec? = null
    private var drainer: Thread? = null
    private var config: ByteArray? = null

    @Volatile var framesIn = 0L; private set
    @Volatile var framesShown = 0L; private set
    @Volatile var framesDropped = 0L; private set

    fun setSurface(s: Surface?) = synchronized(lock) {
        release()
        surface = s
        if (s != null) open()
    }

    /** SPS and PPS: (re)start the decoder with them. */
    fun configure(data: ByteArray) = synchronized(lock) {
        config = data
        release()
        open()
    }

    /** Called when a frame had to be thrown away: the picture is broken until the phone sends a key frame. */
    @Volatile var onBroken: (() -> Unit)? = null

    fun frame(data: ByteArray, offset: Int, length: Int, ptsUs: Long) = synchronized(lock) {
        framesIn++
        val c = codec
        if (c == null) {
            framesDropped++
            return@synchronized
        }
        try {
            // Wait for room instead of throwing the frame away: every later frame builds on this one.
            var index = -1
            var waited = 0
            while (index < 0 && waited < 50) {
                index = c.dequeueInputBuffer(10_000)
                waited++
            }
            if (index < 0) {
                framesDropped++
                onBroken?.invoke()
            } else {
                val buf = c.getInputBuffer(index)!!
                buf.clear()
                if (length > buf.capacity()) {
                    // Larger than the decoder takes: give the buffer back empty and drop the frame.
                    c.queueInputBuffer(index, 0, 0, ptsUs, 0)
                    framesDropped++
                    onBroken?.invoke()
                } else {
                    buf.put(data, offset, length)
                    c.queueInputBuffer(index, 0, length, ptsUs, 0)
                }
            }
        } catch (e: Exception) {
            AutoLog.error("video decoder", e)
            release()
            onBroken?.invoke()
        }
    }

    /** Shows each picture the moment the decoder has it, on its own thread, so nothing waits for the next frame. */
    private fun drainLoop(c: MediaCodec) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
        val info = MediaCodec.BufferInfo()
        while (codec === c) {
            try {
                val out = c.dequeueOutputBuffer(info, 20_000)
                if (out >= 0) {
                    c.releaseOutputBuffer(out, true)
                    framesShown++
                }
            } catch (e: Exception) {
                return
            }
        }
    }

    private fun open() {
        val s = surface ?: return
        val csd = config ?: return
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            if (Build.VERSION.SDK_INT >= 30) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024)
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(format, s, null, 0)
            c.start()
            val index = c.dequeueInputBuffer(200_000)
            if (index >= 0) {
                c.getInputBuffer(index)!!.apply { clear(); put(csd) }
                c.queueInputBuffer(index, 0, csd.size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            }
            codec = c
            drainer = Thread({ drainLoop(c) }, "auto-video-out").apply { start() }
            AutoLog.line("video: decoder ${c.name} started ${width}x$height")
        } catch (e: Exception) {
            AutoLog.error("video: decoder start", e)
            release()
        }
    }

    private fun release() {
        val c = codec ?: return
        codec = null
        try { drainer?.join(300) } catch (e: Exception) { }
        drainer = null
        try { c.stop() } catch (e: Exception) { }
        try { c.release() } catch (e: Exception) { }
    }

    fun close() = synchronized(lock) {
        release()
        surface = null
    }
}

/**
 * One audio stream (music, directions or system sounds) into its own AudioTrack, written on its own thread.
 * Sound starts only once a little is buffered, so a late packet does not crackle, and what waits is kept short:
 * when the phone runs ahead the oldest sound is skipped, so it never plays seconds behind the picture.
 */
class AudioSink(val name: String, private val rate: Int, private val channels: Int, private val usage: Int) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val waiting = java.util.concurrent.atomic.AtomicInteger(0) // bytes in the queue
    private val bytesPerMs = rate * channels * 2 / 1000
    @Volatile private var running = true
    private var track: AudioTrack? = null
    private var playing = false
    private var buffered = 0
    @Volatile var packets = 0L; private set
    @Volatile var dropped = 0L; private set
    @Volatile var starts = 0L; private set

    private val writer = Thread({
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        var idle = 0
        while (running) {
            val pcm = try { queue.poll(60, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { null }
            try {
                if (pcm == null) {
                    idle++
                    val t = track ?: continue
                    if (!playing && buffered > 0) {
                        // A short sound that never filled the start buffer: play it now.
                        t.play(); playing = true; starts++
                    } else if (playing && idle >= 8) {
                        // Ran dry for half a second: buffer a little again before the next sound.
                        t.pause(); playing = false; buffered = 0
                    }
                    continue
                }
                idle = 0
                waiting.addAndGet(-pcm.size)
                val t = track ?: open().also { track = it }
                t.write(pcm, 0, pcm.size)
                if (!playing) {
                    buffered += pcm.size
                    if (buffered >= START_MS * bytesPerMs) { t.play(); playing = true; starts++ }
                }
            } catch (e: Exception) {
                AutoLog.error("audio $name", e)
                track?.release()
                track = null
                playing = false
                buffered = 0
            }
        }
        track?.let { try { it.stop() } catch (e: Exception) { }; it.release() }
        track = null
    }, "auto-audio-$name")

    init { writer.start() }

    private fun open(): AudioTrack {
        val mask = if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack(
            AudioAttributes.Builder().setUsage(usage).setContentType(
                if (usage == AudioAttributes.USAGE_MEDIA) AudioAttributes.CONTENT_TYPE_MUSIC else AudioAttributes.CONTENT_TYPE_SPEECH
            ).build(),
            AudioFormat.Builder().setSampleRate(rate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
            maxOf(min * 2, BUFFER_MS * bytesPerMs),
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        playing = false
        buffered = 0
        AutoLog.line("audio: $name track ${rate}Hz ${channels}ch")
        return t
    }

    fun write(data: ByteArray, offset: Int, length: Int) {
        packets++
        queue.offer(data.copyOfRange(offset, offset + length))
        if (waiting.addAndGet(length) > BEHIND_MS * bytesPerMs) {
            // The phone ran ahead of the speaker: skip the oldest sound down to a short wait.
            while (waiting.get() > CATCH_UP_MS * bytesPerMs) {
                val old = queue.poll() ?: break
                waiting.addAndGet(-old.size)
                dropped++
            }
        }
    }

    /** The phone stopped this stream: what is queued still plays out. */
    fun flush() {}

    fun close() {
        running = false
        writer.interrupt()
    }

    private companion object {
        const val BUFFER_MS = 300   // the track's own buffer
        const val START_MS = 100    // buffered before sound starts
        const val BEHIND_MS = 400   // more than this waiting means the sound is late
        const val CATCH_UP_MS = 120 // what is kept after skipping
    }
}
