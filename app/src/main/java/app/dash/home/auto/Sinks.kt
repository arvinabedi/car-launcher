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
    private var codec: MediaCodec? = null
    private var config: ByteArray? = null
    private val info = MediaCodec.BufferInfo()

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

    fun frame(data: ByteArray, offset: Int, length: Int, ptsUs: Long) = synchronized(lock) {
        framesIn++
        val c = codec
        if (c == null) {
            framesDropped++
            return@synchronized
        }
        try {
            val index = c.dequeueInputBuffer(20_000)
            if (index < 0) {
                framesDropped++
            } else {
                val buf = c.getInputBuffer(index)!!
                buf.clear()
                if (length > buf.capacity()) {
                    // Larger than the decoder takes: give the buffer back empty and drop the frame.
                    c.queueInputBuffer(index, 0, 0, ptsUs, 0)
                    framesDropped++
                } else {
                    buf.put(data, offset, length)
                    c.queueInputBuffer(index, 0, length, ptsUs, 0)
                }
            }
            drain(c)
        } catch (e: Exception) {
            AutoLog.error("video decoder", e)
            release()
        }
    }

    private fun drain(c: MediaCodec) {
        while (true) {
            val out = c.dequeueOutputBuffer(info, 0)
            if (out >= 0) {
                c.releaseOutputBuffer(out, true)
                framesShown++
            } else if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return
            }
            // Format or buffer changes: keep draining.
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
            AutoLog.line("video: decoder ${c.name} started ${width}x$height")
        } catch (e: Exception) {
            AutoLog.error("video: decoder start", e)
            release()
        }
    }

    private fun release() {
        val c = codec ?: return
        codec = null
        try { c.stop() } catch (e: Exception) { }
        try { c.release() } catch (e: Exception) { }
    }

    fun close() = synchronized(lock) {
        release()
        surface = null
    }
}

/** One audio stream (music, directions or system sounds) into its own AudioTrack, written on its own thread. */
class AudioSink(val name: String, private val rate: Int, private val channels: Int, private val usage: Int) {
    private val queue = LinkedBlockingQueue<ByteArray>(64)
    @Volatile private var running = true
    private var track: AudioTrack? = null
    @Volatile var packets = 0L; private set
    @Volatile var dropped = 0L; private set

    private val writer = Thread({
        while (running) {
            val pcm = try { queue.poll(500, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { null } ?: continue
            try {
                val t = track ?: open().also { track = it }
                t.write(pcm, 0, pcm.size)
            } catch (e: Exception) {
                AutoLog.error("audio $name", e)
                track?.release()
                track = null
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
            maxOf(min * 2, rate * channels * 2 / 5), // at least 200 ms
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE
        )
        t.play()
        AutoLog.line("audio: $name track ${rate}Hz ${channels}ch")
        return t
    }

    fun write(data: ByteArray, offset: Int, length: Int) {
        packets++
        if (!queue.offer(data.copyOfRange(offset, offset + length))) dropped++
    }

    /** The phone stopped this stream: play out what is queued, then go quiet. */
    fun flush() {
        queue.clear()
    }

    fun close() {
        running = false
        writer.interrupt()
    }
}
