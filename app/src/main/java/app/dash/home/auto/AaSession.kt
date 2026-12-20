package app.dash.home.auto

import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.net.wifi.WifiManager
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import app.dash.home.AutoLog
import app.dash.home.R
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

/**
 * One Android Auto session with the head unit server that Android Auto runs on the phone (TCP port 5277),
 * written for Dash after Open Headunit 4.2.2 (AGPL-3.0, github.com/andreknieriem/open-headunit), whose code is
 * the reference for every message here. Wi-Fi only: video 1280x720 into the hardware decoder, three PCM audio
 * streams, touch, driving status and night. No microphone (each request is declined), no Bluetooth service.
 *
 * Threads: the link thread connects, shakes hands and then reads; a sender thread encrypts and writes, so acks
 * and pings never wait for a slow frame; a video thread feeds the decoder, so a slow decoder never stops audio,
 * pings or acks from being read and answered.
 */
class AaSession(
    private val ctx: Context,
    private val ip: String,
    nightAtStart: Boolean,
    private val listener: Listener,
) {
    interface Listener {
        /** The phone is setting up the picture: show the activity. */
        fun onReady()
        /** refused (no server), silent (server not answering), lost, failed, user, bye. */
        fun onEnded(reason: String)
        /** What the phone is playing; [art] is null when the cover did not change, empty when there is none. */
        fun onSong(title: String, artist: String, playing: Boolean, art: ByteArray?)
    }

    /** The video stream and the part of it the phone draws on (this screen's shape); the rest is margin. */
    class Video(val width: Int, val height: Int, val uiWidth: Int, val uiHeight: Int)

    // 720p by default; the lighter 800x480 when the log screen's switch is set (for a weak unit or weak Wi-Fi).
    private val small = File(ctx.filesDir, VIDEO_SWITCH).exists()
    val video = if (small) Video(800, 480, 800, 468) else Video(1280, 720, 1024, 600)
    @Volatile private var night = nightAtStart
    private val marginLeft = (video.width - video.uiWidth) / 2
    private val marginTop = (video.height - video.uiHeight) / 2

    @Volatile private var ended = false
    private var socket: Socket? = null
    /** Set before [start] for a phone on the cable (already in accessory mode); null means Wi-Fi. */
    var usb: android.hardware.usb.UsbDevice? = null
    private var pipe: UsbPipe? = null
    @Volatile private var quietMs = 10_000
    private fun setQuiet(ms: Int) {
        quietMs = ms
        try { socket?.soTimeout = ms } catch (e: Exception) { }
        pipe?.quietMs = ms
    }
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream
    private lateinit var engine: SSLEngine
    private val sslLock = Object()
    private val outbox = LinkedBlockingQueue<Outgoing>()
    private var wifiLock: WifiManager.WifiLock? = null

    private class Outgoing(val channel: Int, val type: Int, val payload: ByteArray)

    // Media state.
    private val videoSink = VideoSink(video.width, video.height)
    private val videoLane = LinkedBlockingQueue<VideoItem>(VIDEO_BACKLOG)
    private class VideoItem(val config: Boolean, val data: ByteArray, val offset: Int)
    @Volatile private var videoSession = 0
    @Volatile private var surfaceOn = false
    @Volatile private var readyTold = false
    private val sessions = IntArray(16)          // media session id per channel, from Start
    private val audio = arrayOfNulls<AudioSink>(16)

    // Numbers for the log screen.
    private val startedAt = SystemClock.elapsedRealtime()
    @Volatile private var phase = "connecting"
    @Volatile private var version = "?"
    @Volatile private var phoneName = "?"
    @Volatile private var pingsIn = 0
    @Volatile private var pingsOut = 0
    @Volatile private var lastFromPhone = 0L
    @Volatile private var bytesIn = 0L
    @Volatile private var micPackets = 0L
    @Volatile private var micSkipped = 0L
    @Volatile private var micState = "off"
    @Volatile private var gpsFixes = 0L
    @Volatile private var gpsState = "not asked"
    @Volatile private var endNote = ""
    /** The phone answered and the session ran: its end is a real drop, not a knock that got no answer. */
    @Volatile var ran = false
        private set
    private var micSeq = 0
    @Volatile private var mic: Mic? = null
    private var gps: LocationListener? = null
    private var song = ""
    private var artist = ""
    private var songPlaying = false
    @Volatile private var touches = 0
    @Volatile private var lastTouch = ""

    val framesShown get() = videoSink.framesShown

    fun start() {
        Thread({ link() }, "auto-link").start()
    }

    fun stop(reason: String) {
        if (ended) return
        AutoLog.line("auto: closing ($reason)")
        // Tell the phone, then close shortly after; the read loop ends with the socket.
        send(CH_CONTROL, MSG_BYEBYE_REQUEST, proto { int(1, 1) }) // USER_SELECTION
        Thread({
            Thread.sleep(500)
            finish(reason)
        }, "auto-close").start()
    }

    // ---- The link: connect, version, TLS, then read until the end ----

    private fun link() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
        try {
            val device = usb
            if (device != null) {
                val p = Aoa.open(ctx, device)
                if (p == null) {
                    AutoLog.line("auto: could not open the phone over USB")
                    return finish("failed")
                }
                pipe = p
                input = DataInputStream(p.input)
                output = p.output
                AutoLog.line("auto: connected over USB ${Aoa.name(device)}")
            } else {
            val s = Socket()
            socket = s
            s.tcpNoDelay = true
            s.keepAlive = true
            try { s.trafficClass = 0x10 } catch (e: Exception) { }
            s.sendBufferSize = 256 * 1024
            s.receiveBufferSize = 256 * 1024
            try {
                s.connect(InetSocketAddress(ip, PORT), 5000)
            } catch (e: ConnectException) {
                AutoLog.line("auto: $ip:$PORT refused: the head unit server is not running")
                return finish("refused")
            } catch (e: SocketTimeoutException) {
                AutoLog.line("auto: $ip:$PORT did not answer in 5 s")
                return finish("silent")
            }
            s.soTimeout = 10_000
            input = DataInputStream(s.getInputStream())
            output = s.getOutputStream()
            AutoLog.line("auto: connected to $ip:$PORT")
            holdWifi()
            }

            phase = "version"
            versionExchange()
            phase = "tls"
            handshake()
            phase = "running"
            ran = true
            setQuiet(15_000)
            Thread({ sender() }, "auto-send").start()
            Thread({ videoLoop() }, "auto-video").start()
            Thread({ pinger() }, "auto-ping").start()
            readLoop()
        } catch (e: SocketTimeoutException) {
            endNote = "we heard nothing from the phone for ${quietMs / 1000} s"
            AutoLog.line("auto: nothing from the phone for $quietMs ms in $phase")
            finish(if (phase == "running") "lost" else "silent")
        } catch (e: EOFException) {
            endNote = "the phone closed the connection"
            AutoLog.line("auto: the phone closed the connection ($phase)")
            finish(if (phase == "running") "lost" else "failed")
        } catch (e: Exception) {
            if (!ended) {
                endNote = "${e.javaClass.simpleName}: ${e.message}"
                AutoLog.error("auto: $phase", e)
            }
            finish(if (phase == "running") "lost" else "failed")
        }
    }

    private fun versionExchange() {
        // Asked once only: a second request makes the server stop answering. 1.7 is what every Android Auto
        // answers to a request of 1.7 or lower.
        writePlain(CH_CONTROL, MSG_VERSION_REQUEST, byteArrayOf(0, 1, 0, 7))
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val f = readFrame()
            if (f.type == 0xFFFF || f.type == MSG_BYEBYE_REQUEST) throw IllegalStateException("phone refused before the version (type ${f.type})")
            if (f.type != MSG_VERSION_RESPONSE) continue
            val b = f.body
            val major = u16(b, 2)
            val minor = u16(b, 4)
            val status = (u16(b, 6)).toShort().toInt()
            version = "$major.$minor"
            AutoLog.line("auto: phone speaks $major.$minor (status $status)")
            if (b.size > 8) logPingConfig(ProtoFields(b, 8))
            if (status == -1) throw IllegalStateException("phone has no compatible version")
            return
        }
        throw SocketTimeoutException("no version answer")
    }

    private fun logPingConfig(options: ProtoFields) {
        val ping = options.message(1)?.message(1) ?: return
        AutoLog.line("auto: phone ping config timeout=${ping.long(1)} interval=${ping.long(2)} highLatency=${ping.long(3)} tracked=${ping.long(4)}")
    }

    private fun handshake() {
        engine = sslContext().createSSLEngine("android-auto", PORT).apply { useClientMode = true }
        engine.beginHandshake()
        val session = engine.session
        var netIn = ByteBuffer.allocate(session.packetBufferSize * 2)
        netIn.flip()
        val appIn = ByteBuffer.allocate(session.applicationBufferSize * 2)
        val netOut = ByteBuffer.allocate(session.packetBufferSize * 2)
        val empty = ByteBuffer.allocate(0)
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (true) {
            if (SystemClock.elapsedRealtime() > deadline) throw SocketTimeoutException("TLS took over 15 s")
            when (engine.handshakeStatus) {
                SSLEngineResult.HandshakeStatus.NEED_WRAP -> {
                    netOut.clear()
                    engine.wrap(empty, netOut)
                    netOut.flip()
                    if (netOut.hasRemaining()) {
                        val bytes = ByteArray(netOut.remaining()).also { netOut.get(it) }
                        writePlain(CH_CONTROL, MSG_SSL, bytes)
                    }
                }
                SSLEngineResult.HandshakeStatus.NEED_UNWRAP -> {
                    appIn.clear()
                    val r = if (netIn.hasRemaining()) engine.unwrap(netIn, appIn) else null
                    if (r == null || r.status == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                        // Need more of the phone's TLS: append the next handshake frame.
                        var f = readFrame()
                        while (f.channel != CH_CONTROL || f.type != MSG_SSL) {
                            AutoLog.line("auto: skipped type ${f.type} during TLS")
                            f = readFrame()
                        }
                        val more = f.body.copyOfRange(2, f.body.size)
                        val joined = ByteBuffer.allocate(netIn.remaining() + more.size)
                        joined.put(netIn).put(more).flip()
                        netIn = joined
                    }
                }
                SSLEngineResult.HandshakeStatus.NEED_TASK -> {
                    while (true) { val t = engine.delegatedTask ?: break; t.run() }
                }
                else -> break // FINISHED or NOT_HANDSHAKING
            }
        }
        if (netIn.hasRemaining()) AutoLog.line("auto: ${netIn.remaining()} TLS bytes left after the handshake")
        AutoLog.line("auto: TLS ${engine.session.protocol} ${engine.session.cipherSuite}")
        // AuthComplete in plain text; only then encrypted traffic.
        writePlain(CH_CONTROL, MSG_AUTH_COMPLETE, byteArrayOf(0x08, 0x00))
    }

    /** The head unit's certificate and key; the phone accepts head units that present them. */
    private fun sslContext(): SSLContext {
        val cert = ctx.resources.openRawResource(R.raw.aa_cert).use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
        val pem = ctx.resources.openRawResource(R.raw.aa_key).use { it.readBytes().toString(Charsets.US_ASCII) }
        val der = android.util.Base64.decode(
            pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "").replace(Regex("\\s"), ""),
            android.util.Base64.DEFAULT
        )
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
        val keyManager = object : X509ExtendedKeyManager() {
            private val alias = "hu"
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(alias)
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = alias
            override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            override fun getCertificateChain(alias: String?) = arrayOf(cert)
            override fun getPrivateKey(alias: String?): PrivateKey = key
        }
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLS").apply { init(arrayOf(keyManager), arrayOf(trustAll), null) }
    }

    // ---- Frames ----

    private class Frame(val channel: Int, val flags: Int, val total: Int, val body: ByteArray) {
        val type get() = if (body.size >= 2) ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF) else -1
    }

    private fun readFrame(): Frame {
        val head = ByteArray(4)
        input.readFully(head)
        val channel = head[0].toInt() and 0xFF
        val flags = head[1].toInt() and 0xFF
        val len = u16(head, 2)
        if (flags > 0x0F) throw IllegalStateException("out of step: flags $flags")
        var total = 0
        if (flags and FLAG_FIRST != 0 && flags and FLAG_LAST == 0) total = input.readInt()
        val body = ByteArray(len)
        input.readFully(body)
        bytesIn += 4 + len
        lastFromPhone = SystemClock.elapsedRealtime()
        return Frame(channel, flags, total, body)
    }

    /** Before encryption: [ch][flags 3][len][type][payload]. */
    private fun writePlain(channel: Int, type: Int, payload: ByteArray) {
        val out = ByteArray(6 + payload.size)
        out[0] = channel.toByte(); out[1] = 0x03
        out[2] = ((2 + payload.size) shr 8).toByte(); out[3] = (2 + payload.size).toByte()
        out[4] = (type shr 8).toByte(); out[5] = type.toByte()
        System.arraycopy(payload, 0, out, 6, payload.size)
        synchronized(output) { output.write(out); output.flush() }
    }

    fun send(channel: Int, type: Int, payload: ProtoWriter) = send(channel, type, payload.toByteArray())

    fun send(channel: Int, type: Int, payload: ByteArray) {
        if (!ended) outbox.offer(Outgoing(channel, type, payload))
    }

    private fun sender() {
        try {
            val netOut = ByteBuffer.allocate(engine.session.packetBufferSize * 6)
            while (!ended) {
                val m = outbox.poll(500, TimeUnit.MILLISECONDS) ?: continue
                val plain = ByteBuffer.allocate(2 + m.payload.size)
                plain.put((m.type shr 8).toByte()).put(m.type.toByte()).put(m.payload).flip()
                netOut.clear()
                synchronized(sslLock) {
                    while (plain.hasRemaining()) {
                        val r = engine.wrap(plain, netOut)
                        if (r.status != SSLEngineResult.Status.OK) throw IllegalStateException("encrypt: ${r.status}")
                    }
                }
                netOut.flip()
                val n = netOut.remaining()
                val control = m.channel != 0 && m.type in 1..26
                val frame = ByteArray(4 + n)
                frame[0] = m.channel.toByte()
                frame[1] = (if (control) 0x0f else 0x0b).toByte()
                frame[2] = (n shr 8).toByte(); frame[3] = n.toByte()
                netOut.get(frame, 4, n)
                synchronized(output) { output.write(frame); output.flush() }
            }
        } catch (e: Exception) {
            if (!ended) {
                AutoLog.error("auto: write failed", e)
                finish("lost")
            }
        }
    }

    private fun pinger() {
        var tick = 0
        while (!ended) {
            Thread.sleep(1000)
            send(CH_CONTROL, MSG_PING_REQUEST, proto { int(1, SystemClock.elapsedRealtime() * 1_000_000) })
            pingsOut++
            // Until the first picture shows, ask for it again every other second, as Open Headunit does.
            if (++tick % 2 == 0 && readyTold && surfaceOn && videoSink.framesShown == 0L) {
                send(CH_VIDEO, MEDIA_VIDEO_FOCUS, proto { int(1, 1); bool(2, true) })
            }
        }
    }

    // ---- Reading: decrypt every frame in order, put fragments together, hand out messages ----

    private fun readLoop() {
        val runs = arrayOfNulls<ByteArrayOutputStream>(256)
        val totals = IntArray(256)
        var netIn = ByteBuffer.allocate(engine.session.packetBufferSize * 2)
        val appIn = ByteBuffer.allocate(256 * 1024)
        while (!ended) {
            val f = readFrame()
            if (f.flags and FLAG_ENCRYPTED == 0) {
                AutoLog.line("auto: dropped a plain frame ch${f.channel} type ${f.type}")
                continue
            }
            // Decrypt the whole body (whole TLS records), always, even when the message is not wanted.
            if (netIn.capacity() < f.body.size) netIn = ByteBuffer.allocate(f.body.size * 2)
            netIn.clear(); netIn.put(f.body); netIn.flip()
            appIn.clear()
            synchronized(sslLock) {
                while (netIn.hasRemaining()) {
                    val r = engine.unwrap(netIn, appIn)
                    when (r.status) {
                        SSLEngineResult.Status.OK -> {}
                        SSLEngineResult.Status.CLOSED -> throw EOFException("TLS closed")
                        else -> throw IllegalStateException("decrypt: ${r.status}")
                    }
                    if (r.handshakeStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                        while (true) { val t = engine.delegatedTask ?: break; t.run() }
                    }
                }
            }
            appIn.flip()
            val plain = ByteArray(appIn.remaining()).also { appIn.get(it) }
            val ch = f.channel
            val first = f.flags and FLAG_FIRST != 0
            val last = f.flags and FLAG_LAST != 0
            when {
                first && last -> if (plain.size >= 2) dispatch(ch, f.flags, plain)
                first -> {
                    runs[ch] = ByteArrayOutputStream(maxOf(f.total, plain.size)).apply { write(plain) }
                    totals[ch] = f.total
                }
                else -> {
                    val run = runs[ch] ?: continue // a middle or last with no first: lost, skip
                    run.write(plain)
                    if (last) {
                        runs[ch] = null
                        val whole = run.toByteArray()
                        if (whole.size != totals[ch]) AutoLog.line("auto: ch$ch message was ${whole.size} bytes, said ${totals[ch]}")
                        if (whole.size >= 2) dispatch(ch, f.flags, whole)
                    }
                }
            }
        }
    }

    private fun dispatch(ch: Int, flags: Int, m: ByteArray) {
        val type = u16(m, 0)
        if (type == MSG_CHANNEL_OPEN_REQUEST) {
            val req = ProtoFields(m, 2)
            AutoLog.line("auto: phone opens ch$ch (service ${req.int(2)})")
            send(ch, MSG_CHANNEL_OPEN_RESPONSE, OK)
            return
        }
        if (ch == CH_CONTROL || flags and FLAG_CONTROL != 0) return control(ch, type, m)
        when (ch) {
            CH_VIDEO -> videoMessage(type, m)
            CH_MEDIA, CH_SPEECH, CH_SYSTEM -> audioMessage(ch, type, m)
            CH_SENSOR -> sensorMessage(type, m)
            CH_INPUT -> if (type == 0x8002) send(CH_INPUT, 0x8003, OK) // key bindings: fine
            CH_MIC -> micMessage(type, m)
            CH_PLAYBACK -> playbackMessage(type, m)
            else -> {} // navigation status: not shown
        }
    }

    private fun control(ch: Int, type: Int, m: ByteArray) {
        when (type) {
            MSG_SERVICE_DISCOVERY_REQUEST -> {
                val req = ProtoFields(m, 2)
                phoneName = "${req.string(5) ?: ""} ${req.string(4) ?: ""}".trim()
                AutoLog.line("auto: phone is $phoneName, sending our services")
                send(CH_CONTROL, MSG_SERVICE_DISCOVERY_RESPONSE, services())
            }
            MSG_PING_REQUEST -> {
                pingsIn++
                send(ch, MSG_PING_RESPONSE, proto { int(1, ProtoFields(m, 2).long(1)) })
            }
            MSG_PING_RESPONSE -> {}
            MSG_NAV_FOCUS_REQUEST -> send(CH_CONTROL, MSG_NAV_FOCUS_NOTIFICATION, proto { int(1, 2) })
            MSG_AUDIO_FOCUS_REQUEST -> {
                val req = ProtoFields(m, 2).int(1)
                val state = when (req) { 1 -> 1; 2 -> 2; 3 -> 7; 4 -> 3; else -> 1 }
                AutoLog.line("auto: audio focus $req -> $state")
                send(CH_CONTROL, MSG_AUDIO_FOCUS_NOTIFICATION, proto { int(1, state); bool(2, false) })
            }
            MSG_BYEBYE_REQUEST -> {
                val reason = ProtoFields(m, 2).int(1)
                endNote = "the phone said goodbye (reason $reason)"
                AutoLog.line("auto: phone says goodbye (reason $reason)")
                send(CH_CONTROL, MSG_BYEBYE_RESPONSE, ByteArray(0))
                Thread({ Thread.sleep(500); finish(if (reason == 1) "user" else "bye") }, "auto-bye").start()
            }
            MSG_BYEBYE_RESPONSE -> finish("user")
            MSG_CHANNEL_CLOSE -> AutoLog.line("auto: phone closed ch$ch")
            MSG_VOICE_SESSION -> {}
            else -> if (type !in setOf(23, 24, 26)) AutoLog.line("auto: control type $type on ch$ch")
        }
    }

    // ---- What this head unit offers ----

    private fun services(): ByteArray {
        val pcm = 1
        fun audioConfig(rate: Int, ch: Int) = proto { int(1, rate); int(2, 16); int(3, ch) }
        val list = ArrayList<ProtoWriter>()
        list += proto { // sensors: driving status and night
            int(1, CH_SENSOR)
            message(2, proto {
                message(1, proto { int(1, SENSOR_DRIVING_STATUS) })
                message(1, proto { int(1, SENSOR_NIGHT) })
                message(1, proto { int(1, SENSOR_LOCATION) })
            })
        }
        list += proto { // video
            int(1, CH_VIDEO)
            message(3, proto {
                int(1, 3) // H.264 baseline
                int(2, 0)
                message(4, proto {
                    int(1, if (small) 1 else 2) // 800x480 or 1280x720
                    int(2, 2) // 30 fps
                    int(3, video.width - video.uiWidth)
                    int(4, video.height - video.uiHeight)
                    int(5, if (small) 150 else DENSITY)
                    int(8, 10000)
                    int(10, 3)
                })
                bool(5, true)
            })
        }
        list += proto { // touch, in the video's pixels
            int(1, CH_INPUT)
            message(4, proto {
                for (k in KEYCODES) int(1, k)
                message(2, proto { int(1, video.width); int(2, video.height) })
            })
        }
        list += proto { // directions
            int(1, CH_SPEECH)
            message(3, proto { int(1, pcm); int(2, 1); message(3, audioConfig(48000, 1)); message(3, audioConfig(16000, 1)); bool(5, true) })
        }
        list += proto { // system sounds: must be exactly 16 kHz mono
            int(1, CH_SYSTEM)
            message(3, proto { int(1, pcm); int(2, 2); message(3, audioConfig(16000, 1)); bool(5, true) })
        }
        list += proto { // music
            int(1, CH_MEDIA)
            message(3, proto { int(1, pcm); int(2, 3); message(3, audioConfig(48000, 2)); bool(5, true) })
        }
        list += proto { // microphone: announced, every request declined
            int(1, CH_MIC)
            message(5, proto { int(1, pcm); message(2, audioConfig(16000, 1)) })
        }
        list += proto { int(1, CH_PLAYBACK); message(9, proto { }) }
        list += proto { int(1, CH_NAV); message(8, proto { int(1, 1000); int(2, 2) }) }

        return proto {
            for (s in list) message(1, s)
            string(2, "Dash")
            string(3, "Dash")
            string(4, "2026")
            string(5, "dash-car-1")
            int(6, 0) // driver on the left
            string(7, "Dash")
            string(8, "Dash")
            string(9, "1")
            string(10, "0.1.0")
            bool(11, false)
            message(17, proto {
                string(1, "Dash"); string(2, "Dash"); string(3, "2026"); string(4, "dash-car-1")
                string(5, "Dash"); string(6, "Dash"); string(7, "1"); string(8, "0.1.0")
            })
        }.toByteArray()
    }

    // ---- Video ----

    private fun videoMessage(type: Int, m: ByteArray) {
        when (type) {
            MEDIA_SETUP -> {
                AutoLog.line("auto: video setup (codec ${ProtoFields(m, 2).int(1)})")
                send(CH_VIDEO, MEDIA_CONFIG, proto { int(1, 2); int(2, VIDEO_MAX_UNACKED); int(3, 0) })
                // Focus right after the config, or no video comes.
                send(CH_VIDEO, MEDIA_VIDEO_FOCUS, proto { int(1, 1); bool(2, true) })
                if (!readyTold) {
                    readyTold = true
                    listener.onReady()
                }
            }
            MEDIA_START -> {
                val f = ProtoFields(m, 2)
                videoSession = f.int(1)
                AutoLog.line("auto: video start, session ${f.int(1)}, config ${f.int(2)}")
            }
            MEDIA_STOP -> AutoLog.line("auto: video stop")
            MEDIA_VIDEO_FOCUS_REQUEST -> {
                val mode = ProtoFields(m, 2).int(2)
                AutoLog.line("auto: phone asks video focus mode $mode")
                if (mode == 2) {
                    // The exit icon in Android Auto: back to Dash, the session stays.
                    send(CH_VIDEO, MEDIA_VIDEO_FOCUS, proto { int(1, 2); bool(2, false) })
                    AutoActivity.toDash()
                } else {
                    send(CH_VIDEO, MEDIA_VIDEO_FOCUS, proto { int(1, 1); bool(2, false) })
                }
            }
            MEDIA_CODEC_CONFIG -> {
                AutoLog.line("auto: video config ${m.size - 2} bytes")
                lane(VideoItem(true, m, 2))
            }
            MEDIA_DATA -> lane(VideoItem(false, m, 10))
            else -> {}
        }
    }

    private fun lane(item: VideoItem) {
        if (!videoLane.offer(item)) {
            // Backlog full: shed, but still ack, or the phone stops sending for good.
            if (!item.config) { ack(CH_VIDEO, videoSession); askKeyFrame() }
        }
    }

    private fun videoLoop() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
        val start = SystemClock.elapsedRealtimeNanos()
        while (!ended) {
            val item = videoLane.poll(500, TimeUnit.MILLISECONDS) ?: continue
            try {
                if (item.config) {
                    videoSink.configure(item.data.copyOfRange(item.offset, item.data.size))
                } else {
                    val pts = (SystemClock.elapsedRealtimeNanos() - start) / 1000
                    val length = item.data.size - item.offset
                    if (length > 0) videoSink.frame(item.data, item.offset, length, pts)
                }
            } catch (e: Exception) {
                AutoLog.error("auto: video", e)
            } finally {
                if (!item.config) ack(CH_VIDEO, videoSession)
            }
        }
        videoSink.close()
    }

    @Volatile private var lastKeyAsk = 0L
    @Volatile private var keyAsks = 0

    /** A frame was lost, so the picture is broken: a focus cycle makes the phone send a key frame. At most every 3 s. */
    private fun askKeyFrame() {
        val now = SystemClock.elapsedRealtime()
        if (!surfaceOn || now - lastKeyAsk < 3000) return
        lastKeyAsk = now
        keyAsks++
        AutoLog.line("auto: frame lost, asking for a fresh key frame")
        send(CH_VIDEO, MEDIA_VIDEO_FOCUS, proto { int(1, 2); bool(2, false) })
        Thread({
            Thread.sleep(400)
            if (surfaceOn) send(CH_VIDEO, MEDIA_VIDEO_FOCUS, proto { int(1, 1); bool(2, true) })
        }, "auto-focus").start()
    }

    fun attachSurface(s: Surface) {
        videoSink.onBroken = { askKeyFrame() }
        surfaceOn = true
        val missed = videoSink.framesIn > 0
        videoSink.setSurface(s)
        AutoLog.line("auto: picture on screen" + if (missed) ", asking for a fresh key frame" else "")
        if (missed) {
            // A focus cycle makes the phone start the stream again with a key frame.
            send(CH_VIDEO, MEDIA_VIDEO_FOCUS, proto { int(1, 2); bool(2, false) })
            Thread({
                Thread.sleep(400)
                if (surfaceOn) send(CH_VIDEO, MEDIA_VIDEO_FOCUS, proto { int(1, 1); bool(2, true) })
            }, "auto-focus").start()
        } else {
            send(CH_VIDEO, MEDIA_VIDEO_FOCUS, proto { int(1, 1); bool(2, true) })
        }
    }

    fun detachSurface() {
        surfaceOn = false
        videoSink.setSurface(null)
        send(CH_VIDEO, MEDIA_VIDEO_FOCUS, proto { int(1, 2); bool(2, false) })
        AutoLog.line("auto: picture hidden (Dash in front)")
    }

    // ---- Audio ----

    private fun audioMessage(ch: Int, type: Int, m: ByteArray) {
        when (type) {
            MEDIA_SETUP -> {
                val indices = if (ch == CH_SPEECH) intArrayOf(0, 1) else intArrayOf(0)
                send(ch, MEDIA_CONFIG, proto { int(1, 2); int(2, AUDIO_MAX_UNACKED); for (i in indices) int(3, i) })
                send(CH_CONTROL, MSG_AUDIO_FOCUS_NOTIFICATION, proto { int(1, 1); bool(2, true) })
            }
            MEDIA_START -> {
                val f = ProtoFields(m, 2)
                sessions[ch] = f.int(1)
                val index = f.int(2)
                if (audio[ch] == null) {
                    audio[ch] = when (ch) {
                        CH_MEDIA -> AudioSink("music", 48000, 2, AudioAttributes.USAGE_MEDIA)
                        CH_SPEECH -> AudioSink("directions", if (index == 0) 48000 else 16000, 1, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        else -> AudioSink("system", 16000, 1, AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    }
                }
                AutoLog.line("auto: ${audio[ch]?.name} start, config $index")
            }
            MEDIA_STOP -> audio[ch]?.flush()
            MEDIA_DATA -> try {
                if (m.size > 10) audio[ch]?.write(m, 10, m.size - 10)
            } finally {
                ack(ch, sessions[ch])
            }
            else -> {}
        }
    }

    private fun ack(ch: Int, session: Int) = send(ch, MEDIA_ACK, proto { int(1, session); int(2, 1) })

    // ---- Sensors ----

    private fun sensorMessage(type: Int, m: ByteArray) {
        if (type != 0x8001) return
        val sensor = ProtoFields(m, 2).int(1)
        val known = sensor == SENSOR_DRIVING_STATUS || sensor == SENSOR_NIGHT || sensor == SENSOR_LOCATION
        send(CH_SENSOR, 0x8002, proto { int(1, if (known) 0 else -9) })
        when (sensor) {
            SENSOR_DRIVING_STATUS -> send(CH_SENSOR, 0x8003, proto { message(13, proto { int(1, 0) }) })
            SENSOR_NIGHT -> { nightAsked = true; sendNight() }
            SENSOR_LOCATION -> startGps()
        }
    }

    @Volatile private var nightAsked = false
    private fun sendNight() = send(CH_SENSOR, 0x8003, proto { message(10, proto { bool(1, night) }) })

    /** Dash's colours went to night or day (headlights, sunset): Android Auto follows. */
    fun setNight(value: Boolean) {
        if (value == night) return
        night = value
        AutoLog.line("auto: " + if (value) "night" else "day")
        if (nightAsked) sendNight()
    }

    // ---- GPS: the car's own fix to the phone, better than a phone in a pocket ----

    private fun startGps() {
        if (gps != null) return
        if (ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            gpsState = "no permission"
            return
        }
        val l = object : LocationListener {
            override fun onLocationChanged(loc: Location) = sendLocation(loc)
            @Deprecated("Deprecated in Java") override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        gps = l
        Handler(Looper.getMainLooper()).post {
            try {
                (ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager).requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, l)
                gpsState = "on"
                AutoLog.line("auto: sending the car's GPS to the phone")
            } catch (e: Exception) {
                gpsState = "failed"
                AutoLog.error("auto: gps", e)
            }
        }
    }

    private fun sendLocation(loc: Location) {
        gpsFixes++
        send(CH_SENSOR, 0x8003, proto {
            message(1, proto {
                int(1, loc.time)
                int(2, (loc.latitude * 1E7).toInt())
                int(3, (loc.longitude * 1E7).toInt())
                int(4, if (loc.hasAccuracy()) (loc.accuracy * 1E3).toInt() else 100_000)
                if (loc.hasAltitude()) int(5, (loc.altitude * 1E2).toInt())
                if (loc.hasSpeed()) int(6, (loc.speed * 1E3).toInt())
                if (loc.hasBearing()) int(7, (loc.bearing * 1E6).toInt())
            })
        })
    }

    // ---- Microphone: the unit's mic to the phone while the phone asks for it (voice search, replies) ----

    private inner class Mic(val id: Int, val window: Int) {
        @Volatile var open = true
        val unacked = AtomicInteger(0)

        fun run() {
            var rec: AudioRecord? = null
            var answered = false
            try {
                if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    throw IllegalStateException("Dash has no microphone permission")
                }
                val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, MIC_CHUNK * 4))
                if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("the unit gave no microphone")
                rec.startRecording()
                send(CH_MIC, MEDIA_MIC_RESPONSE, proto { int(1, 0); int(2, id) })
                answered = true
                micState = "on"
                AutoLog.line("auto: microphone open (session $id, window $window)")
                val buf = ByteArray(MIC_CHUNK)
                while (open && !ended) {
                    var n = 0
                    while (n < MIC_CHUNK && open) {
                        val r = rec.read(buf, n, MIC_CHUNK - n)
                        if (r <= 0) throw IllegalStateException("microphone read $r")
                        n += r
                    }
                    if (!open) break
                    if (unacked.get() >= window) { micSkipped++; continue }
                    val msg = ByteArray(8 + MIC_CHUNK)
                    val ts = SystemClock.elapsedRealtimeNanos() / 1000
                    for (i in 0 until 8) msg[i] = (ts ushr (8 * (7 - i))).toByte()
                    System.arraycopy(buf, 0, msg, 8, MIC_CHUNK)
                    unacked.incrementAndGet()
                    micPackets++
                    send(CH_MIC, MEDIA_DATA, msg)
                }
            } catch (e: Exception) {
                AutoLog.error("auto: microphone", e)
                micState = "failed: ${e.message}"
                if (!answered || open) send(CH_MIC, MEDIA_MIC_RESPONSE, proto { int(1, -7); int(2, id) })
                if (mic === this) mic = null
            } finally {
                try { rec?.release() } catch (e: Exception) { }
            }
        }
    }

    private fun micMessage(type: Int, m: ByteArray) {
        when (type) {
            MEDIA_MIC_REQUEST -> {
                val f = ProtoFields(m, 2)
                val current = mic
                if (f.bool(1)) {
                    if (current != null) {
                        send(CH_MIC, MEDIA_MIC_RESPONSE, proto { int(1, 0); int(2, current.id) })
                    } else {
                        val window = f.int(4).takeIf { it in 1..4096 } ?: 8
                        val next = Mic(++micSeq, window)
                        mic = next
                        Thread({ next.run() }, "auto-mic").start()
                    }
                } else {
                    current?.open = false
                    mic = null
                    micState = "off"
                    send(CH_MIC, MEDIA_MIC_RESPONSE, proto { int(1, 0); int(2, current?.id ?: micSeq) })
                    AutoLog.line("auto: microphone closed")
                }
            }
            MEDIA_ACK -> {
                val f = ProtoFields(m, 2)
                mic?.let { if (it.id == f.int(1)) it.unacked.updateAndGet { n -> maxOf(0, n - maxOf(1, f.int(2))) } }
            }
            else -> {}
        }
    }

    // ---- What the phone is playing, for Dash's home screen ----

    private fun playbackMessage(type: Int, m: ByteArray) {
        val f = ProtoFields(m, 2)
        when (type) {
            PLAYBACK_METADATA -> {
                song = f.string(1).orEmpty()
                artist = f.string(2).orEmpty()
                listener.onSong(song, artist, songPlaying, f.bytes(4) ?: ByteArray(0))
            }
            PLAYBACK_STATUS -> if (f.has(1)) {
                val now = f.int(1) == 2
                if (now != songPlaying) {
                    songPlaying = now
                    listener.onSong(song, artist, songPlaying, null)
                }
            }
        }
    }

    // ---- Keys: the unit's back button, and Dash's play and skip buttons ----

    fun key(code: Int) {
        for (down in booleanArrayOf(true, false)) {
            send(CH_INPUT, 0x8001, proto {
                int(1, SystemClock.elapsedRealtime() * 1_000_000)
                message(4, proto { message(1, proto { int(1, code); bool(2, down); int(3, 0); bool(4, false) }) })
            })
        }
    }

    // ---- Touch ----

    /**
     * A touch on the picture's view, whose top-left is the video's top-left at [scale]. Sent in the drawn area's
     * own pixels, as Open Headunit does; a file switch (set from the log screen) sends whole-video pixels instead.
     */
    fun touch(e: MotionEvent, scale: Float) {
        val action = when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> 0
            MotionEvent.ACTION_UP -> 1
            MotionEvent.ACTION_MOVE -> 2
            MotionEvent.ACTION_POINTER_DOWN -> 5
            MotionEvent.ACTION_POINTER_UP -> 6
            else -> return // cancel and outside are refused by the phone
        }
        val whole = touchInVideoPixels()
        val dx = if (whole) 0 else marginLeft
        val dy = if (whole) 0 else marginTop
        val touch = proto {
            for (i in 0 until e.pointerCount) {
                val x = (e.getX(i) / scale).toInt() - dx
                val y = (e.getY(i) / scale).toInt() - dy
                message(1, proto { int(1, x.coerceAtLeast(0)); int(2, y.coerceAtLeast(0)); int(3, e.getPointerId(i)) })
            }
            int(2, e.actionIndex)
            int(3, action)
        }
        if (action == 0) {
            touches++
            lastTouch = "${(e.x / scale).toInt() - dx},${(e.y / scale).toInt() - dy}" + if (whole) " (video px)" else ""
            AutoLog.line("auto: touch at $lastTouch")
        }
        send(CH_INPUT, 0x8001, proto { int(1, SystemClock.elapsedRealtime() * 1_000_000); message(3, touch) })
    }

    private fun touchInVideoPixels(): Boolean = File(ctx.filesDir, TOUCH_SWITCH).exists()

    // ---- The end ----

    private fun finish(reason: String) {
        synchronized(this) {
            if (ended) return
            ended = true
        }
        phase = "ended"
        try { socket?.close() } catch (e: Exception) { }
        pipe?.close()
        for (a in audio) a?.close()
        videoLane.clear()
        videoSink.close()
        try { wifiLock?.release() } catch (e: Exception) { }
        mic?.open = false
        gps?.let { l -> try { (ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(l) } catch (e: Exception) { } }
        listener.onEnded(reason)
    }

    @Suppress("DEPRECATION")
    private fun holdWifi() {
        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "dash-auto").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) {
            AutoLog.error("auto: wifi lock", e)
        }
    }

    /** One line about how a running session ended, kept on the log screen until the next one. */
    fun dropLine(reason: String, at: String): String {
        val up = (SystemClock.elapsedRealtime() - startedAt) / 1000
        val quiet = if (lastFromPhone > 0) (SystemClock.elapsedRealtime() - lastFromPhone) else -1
        var signal = "?"
        try {
            @Suppress("DEPRECATION")
            val info = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo
            signal = if (info == null || info.networkId == -1) "off the hotspot" else "${info.rssi} dBm"
        } catch (e: Exception) { }
        return "LAST DROP $at ($reason) after ${up / 60}m ${up % 60}s: ${endNote.ifEmpty { "no note" }}, last heard $quiet ms before, " +
            "wifi $signal, pings $pingsIn/$pingsOut, video ${videoSink.framesIn}, ${if (usb != null) "usb" else "wifi"}"
    }

    fun stats(): List<String> {
        val up = (SystemClock.elapsedRealtime() - startedAt) / 1000
        val quiet = if (lastFromPhone > 0) (SystemClock.elapsedRealtime() - lastFromPhone) else -1
        val a = audio.filterNotNull().joinToString("  ") { "${it.name} ${it.packets}" + (if (it.dropped > 0) " (-${it.dropped})" else "") + (if (it.starts > 1) " x${it.starts}" else "") }
        return listOf(
            "state: $phase   up ${up / 60}m ${up % 60}s   phone: $phoneName   version $version",
            "video: in ${videoSink.framesIn}  shown ${videoSink.framesShown}  dropped ${videoSink.framesDropped}  refresh $keyAsks  queue ${videoLane.size}  focus ${if (surfaceOn) "on" else "off"}",
            "audio: ${a.ifEmpty { "none yet" }}",
            "pings: from phone $pingsIn, to phone $pingsOut   last heard ${quiet} ms ago   in ${bytesIn / 1024} KB",
            "mic: $micState, sent $micPackets" + (if (micSkipped > 0) " (held back $micSkipped)" else "") + "   gps: $gpsState, $gpsFixes fixes   " + if (night) "night" else "day",
            "touch: $touches taps, last $lastTouch" + (if (touchInVideoPixels()) "   [video px]" else "") + "   video ${video.width}x${video.height}",
        ) + if (endNote.isEmpty()) emptyList() else listOf("why it ended: $endNote, after ${up / 60}m ${up % 60}s, last heard $quiet ms before")
    }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    companion object {
        const val PORT = 5277
        const val TOUCH_SWITCH = "auto-touch-video-px"
        const val VIDEO_SWITCH = "auto-video-480"
        private const val MIC_CHUNK = 4096 // 2048 samples, what Android Auto expects per message
        private const val PLAYBACK_STATUS = 0x8001
        private const val PLAYBACK_METADATA = 0x8003
        private const val SENSOR_LOCATION = 1

        private const val FLAG_FIRST = 0x01
        private const val FLAG_LAST = 0x02
        private const val FLAG_CONTROL = 0x04
        private const val FLAG_ENCRYPTED = 0x08

        private const val CH_CONTROL = 0
        private const val CH_SENSOR = 1
        private const val CH_VIDEO = 2
        private const val CH_INPUT = 3
        private const val CH_SPEECH = 4
        private const val CH_SYSTEM = 5
        private const val CH_MEDIA = 6
        private const val CH_MIC = 7
        private const val CH_PLAYBACK = 9
        private const val CH_NAV = 10

        private const val MSG_VERSION_REQUEST = 1
        private const val MSG_VERSION_RESPONSE = 2
        private const val MSG_SSL = 3
        private const val MSG_AUTH_COMPLETE = 4
        private const val MSG_SERVICE_DISCOVERY_REQUEST = 5
        private const val MSG_SERVICE_DISCOVERY_RESPONSE = 6
        private const val MSG_CHANNEL_OPEN_REQUEST = 7
        private const val MSG_CHANNEL_OPEN_RESPONSE = 8
        private const val MSG_CHANNEL_CLOSE = 9
        private const val MSG_PING_REQUEST = 11
        private const val MSG_PING_RESPONSE = 12
        private const val MSG_NAV_FOCUS_REQUEST = 13
        private const val MSG_NAV_FOCUS_NOTIFICATION = 14
        private const val MSG_BYEBYE_REQUEST = 15
        private const val MSG_BYEBYE_RESPONSE = 16
        private const val MSG_VOICE_SESSION = 17
        private const val MSG_AUDIO_FOCUS_REQUEST = 18
        private const val MSG_AUDIO_FOCUS_NOTIFICATION = 19

        private const val MEDIA_DATA = 0
        private const val MEDIA_CODEC_CONFIG = 1
        private const val MEDIA_SETUP = 0x8000
        private const val MEDIA_START = 0x8001
        private const val MEDIA_STOP = 0x8002
        private const val MEDIA_CONFIG = 0x8003
        private const val MEDIA_ACK = 0x8004
        private const val MEDIA_MIC_REQUEST = 0x8005
        private const val MEDIA_MIC_RESPONSE = 0x8006
        private const val MEDIA_VIDEO_FOCUS_REQUEST = 0x8007
        private const val MEDIA_VIDEO_FOCUS = 0x8008

        private const val SENSOR_NIGHT = 10
        private const val SENSOR_DRIVING_STATUS = 13

        private const val DENSITY = 192
        private const val VIDEO_MAX_UNACKED = 12
        private const val AUDIO_MAX_UNACKED = 30
        private const val VIDEO_BACKLOG = 256
        private val OK = byteArrayOf(0x08, 0x00)

        // Home, back, the arrows and centre, search, call keys and the media keys.
        private val KEYCODES = intArrayOf(3, 4, 5, 6, 19, 20, 21, 22, 23, 84, 85, 87, 88, 126, 127)
    }
}
