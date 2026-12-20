package app.dash.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.dash.home.auto.Aoa
import app.dash.home.auto.AutoActivity
import app.dash.home.auto.AutoService

/**
 * Dash's side of Android Auto. The session itself runs in its own process (AutoService and AutoActivity,
 * ":auto"), so a crash there never takes the home screen down. This side starts it with the phone's address,
 * starts it again by itself when the car joins a hotspot that worked before, retries a few times when a running
 * session drops, and brings Dash back with a line saying what happened.
 */
object AutoLink {
    const val ACTION_STATE = "app.dash.home.AUTO_STATE"
    const val EXTRA_STATE = "state"   // connecting, on, ended
    const val EXTRA_REASON = "reason" // when ended: refused, lost, failed, user

    private enum class State { IDLE, CONNECTING, ON }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private var state = State.IDLE
    private var wasOn = false      // this session reached the picture
    private var dropRetries = 0    // reconnects after a running session dropped
    private var waitUntil = 0L     // keep knocking for a server that is not started yet, until then

    /** Shows a short line on the home screen; set by the home screen while it exists. */
    var onNotice: ((String) -> Unit)? = null
    /** 0 off, 1 connecting, 2 on: the dot on the Android Auto button. */
    var onState: ((Int) -> Unit)? = null
    /** The song changed. */
    var onSong: (() -> Unit)? = null

    val stateNumber get() = state.ordinal
    /** A session is up: Android Auto is then the one music path (title, buttons), not the Bluetooth link. */
    val isOn get() = state == State.ON

    // ---- The cable ----

    private const val ACTION_USB_PERMISSION = "app.dash.home.USB_PERMISSION"
    private var usbMode = false
    private var lastUsb = ""
    private var lastUsbAt = 0L
    private var askedUsb: android.hardware.usb.UsbDevice? = null

    private val usbGiveUp = Runnable {
        if (state == State.CONNECTING && usbMode) {
            usbMode = false
            setState(State.IDLE)
            notice("PHONE DID NOT SWITCH · UNLOCK IT AND PLUG IT IN AGAIN")
        }
    }

    /** A USB device was plugged in (or found at a tap). Phones are switched to Android Auto; the rest is left alone. */
    fun usbAttached(device: android.hardware.usb.UsbDevice) {
        val accessory = Aoa.isAccessory(device)
        AutoLog.line("dash: usb ${Aoa.name(device)}" + if (accessory) " (Android Auto mode)" else "")
        if (!accessory && !Aoa.isPhone(device)) return
        if (state == State.ON) return
        val now = android.os.SystemClock.elapsedRealtime()
        val key = device.deviceName + accessory
        if (key == lastUsb && now - lastUsbAt < 3000) return // told twice: by Android and by our own listener
        lastUsb = key
        lastUsbAt = now
        val um = app.getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
        if (!um.hasPermission(device)) {
            askedUsb = device
            val flags = if (Build.VERSION.SDK_INT >= 31) android.app.PendingIntent.FLAG_MUTABLE else 0
            um.requestPermission(device, android.app.PendingIntent.getBroadcast(app, 0, Intent(ACTION_USB_PERMISSION).setPackage(app.packageName), flags))
            return
        }
        startUsb(device)
    }

    private fun startUsb(device: android.hardware.usb.UsbDevice) {
        handler.removeCallbacks(retry)
        handler.removeCallbacks(usbGiveUp)
        waitUntil = 0L
        usbMode = true
        wasOn = false
        setState(State.CONNECTING)
        if (Aoa.isAccessory(device)) {
            notice("CONNECTING TO ANDROID AUTO")
            sentNight = isNight()
            AutoService.startUsb(app, device, night = sentNight == true)
            handler.removeCallbacks(nightTick)
            handler.postDelayed(nightTick, 30_000L)
        } else {
            notice("SWITCHING THE PHONE TO ANDROID AUTO")
            handler.postDelayed(usbGiveUp, 12_000L)
            Thread({
                val problem = try { Aoa.switch(app, device) } catch (e: Exception) { e.toString() }
                AutoLog.line("dash: usb switch " + (problem ?: "accepted, waiting for the phone to come back"))
            }, "dash-usb").start()
        }
    }

    /** Looks for a phone already on the cable. True when one was found and is being connected. */
    private fun scanUsb(): Boolean {
        val um = app.getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager ?: return false
        val list = try { um.deviceList.values.toList() } catch (e: Exception) { emptyList() }
        val d = list.firstOrNull { Aoa.isAccessory(it) } ?: list.firstOrNull { Aoa.isPhone(it) } ?: return false
        lastUsb = ""
        usbAttached(d)
        return true
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<android.hardware.usb.UsbDevice>(android.hardware.usb.UsbManager.EXTRA_DEVICE)
            when (intent.action) {
                android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (device != null) usbAttached(device)
                ACTION_USB_PERMISSION -> {
                    val d = device ?: askedUsb ?: return
                    askedUsb = null
                    val um = app.getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
                    if (um.hasPermission(d)) startUsb(d) else AutoLog.line("dash: usb permission not given")
                }
            }
        }
    }

    /** What Android Auto is playing, with the artist and cover the Bluetooth link never gives; null with no session. */
    var song: NowPlaying? = null
        private set
    private var cover: android.graphics.Bitmap? = null
    private var sentNight: Boolean? = null

    /** Play/pause, next and previous for the phone's player, sent as Android Auto keys. */
    fun key(code: Int) {
        if (state == State.ON) AutoService.key(app, code)
    }

    private fun isNight(): Boolean = when (Looks.mode) {
        Looks.Mode.DAY -> false
        Looks.Mode.NIGHT -> true
        Looks.Mode.AUTO -> {
            val c = java.util.Calendar.getInstance()
            Lights.on == true || Sky.dayness(c.timeInMillis, Place.lat, Place.lon, c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)) < 0.5f
        }
    }

    /** Headlights or the colour choice changed, or half a minute passed: tell a running session if day became night. */
    fun checkNight() {
        if (!::app.isInitialized || state == State.IDLE) return
        val n = isNight()
        if (n != sentNight) {
            sentNight = n
            AutoService.night(app, n)
        }
    }

    private val nightTick = object : Runnable {
        override fun run() {
            if (state == State.IDLE) return
            checkNight()
            handler.postDelayed(this, 30_000L)
        }
    }

    private fun setState(s: State) {
        if (s == state) return
        state = s
        onState?.invoke(s.ordinal)
    }

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        AutoLog.init(app)
        val filter = IntentFilter(ACTION_STATE)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
        val usbFilter = IntentFilter(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED).apply { addAction(ACTION_USB_PERMISSION) }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(usbReceiver, usbFilter, Context.RECEIVER_EXPORTED)
        else app.registerReceiver(usbReceiver, usbFilter)
        // A phone that was plugged in before Dash started.
        handler.postDelayed({ if (state == State.IDLE) scanUsb() }, 5000L)
        PhoneWifi.watch(app) {
            handler.post {
                AutoLog.line("dash: joined wi-fi ${PhoneWifi.ssid(app) ?: "(name hidden)"}")
                handler.removeCallbacks(autoJoin)
                handler.postDelayed(autoJoin, JOIN_DELAY_MS)
            }
        }
    }

    /** The Android Auto button: to the picture when a session runs, else connect to the phone. */
    fun open(ctx: Context) {
        when (state) {
            State.ON -> AutoActivity.show(ctx)
            State.CONNECTING -> notice("CONNECTING TO ANDROID AUTO")
            State.IDLE -> {
                dropRetries = 0
                // The cable first; else the phone's hotspot.
                if (scanUsb()) return
                startWaiting()
                if (!connect()) notice("PLUG THE PHONE IN OR JOIN ITS HOTSPOT")
            }
        }
    }

    private var waitFrom = 0L
    private var toldWaiting = false

    /** From now, keep knocking until the phone's server answers: starting it is then the only step. */
    private fun startWaiting() {
        waitFrom = System.currentTimeMillis()
        waitUntil = waitFrom + WAIT_FOR_SERVER_MS
        toldWaiting = false
    }

    private fun knockDelay() = if (System.currentTimeMillis() - waitFrom < QUICK_KNOCKS_MS) KNOCK_MS else SLOW_KNOCK_MS

    /** Dash came to the front. If the picture was covered by something the driver did not start, go back to it. */
    fun dashResumed(ctx: Context) {
        if (!::app.isInitialized) return
        val flag = java.io.File(app.filesDir, AutoActivity.RETURN_FLAG)
        if (!flag.exists()) return
        flag.delete()
        if (state != State.ON) return
        AutoLog.line("dash: back to Android Auto after the interruption")
        AutoActivity.show(ctx)
    }

    private fun connect(quiet: Boolean = false): Boolean {
        val ip = PhoneWifi.phoneIp(app)
        if (ip == null) {
            AutoLog.line("dash: no wi-fi, nothing to connect to")
            return false
        }
        AutoLog.line("dash: connect to $ip:5277")
        setState(State.CONNECTING)
        wasOn = false
        usbMode = false
        if (!quiet) notice("CONNECTING TO ANDROID AUTO")
        sentNight = isNight()
        AutoService.start(app, ip, night = sentNight == true)
        handler.removeCallbacks(nightTick)
        handler.postDelayed(nightTick, 30_000L)
        return true
    }

    // Joined a Wi-Fi network: connect when it is a hotspot that carried Android Auto before (or its name is hidden).
    private val autoJoin = Runnable {
        if (state != State.IDLE) return@Runnable
        val known = prefs().getStringSet(KEY_NETWORKS, emptySet()) ?: emptySet()
        if (known.isEmpty()) return@Runnable
        val ssid = PhoneWifi.ssid(app)
        if (ssid != null && ssid !in known) return@Runnable
        AutoLog.line("dash: known hotspot, connecting by itself")
        dropRetries = 0
        startWaiting()
        connect()
    }

    private val retry = Runnable { if (state == State.IDLE) connect(quiet = toldWaiting) }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getStringExtra(EXTRA_STATE)) {
                "connecting" -> setState(State.CONNECTING)
                "song" -> {
                    if (intent.getBooleanExtra("cover", false)) {
                        cover = try { android.graphics.BitmapFactory.decodeFile(java.io.File(app.filesDir, AutoService.COVER_FILE).path) } catch (e: Exception) { null }
                    }
                    val title = intent.getStringExtra("title").orEmpty()
                    song = if (title.isEmpty()) null else NowPlaying(title, intent.getStringExtra("artist").orEmpty(), cover, intent.getBooleanExtra("playing", false), 0L, 0L, 0L, 1f)
                    onSong?.invoke()
                }
                "on" -> {
                    setState(State.ON)
                    wasOn = true
                    dropRetries = 0
                    waitUntil = 0L
                    PhoneWifi.ssid(app)?.let { remember(it) }
                }
                "ended" -> ended(intent.getStringExtra(EXTRA_REASON) ?: "failed")
            }
        }
    }

    private fun ended(reason: String) {
        val had = wasOn
        AutoLog.line("dash: session ended ($reason)" + if (had) " after the picture was up" else "")
        setState(State.IDLE)
        handler.removeCallbacks(nightTick)
        if (song != null) {
            song = null
            cover = null
            onSong?.invoke()
        }
        wasOn = false
        java.io.File(app.filesDir, AutoActivity.RETURN_FLAG).delete()
        handler.removeCallbacks(retry)
        if (had) bringDashBack()
        handler.removeCallbacks(usbGiveUp)
        if (usbMode) {
            // The cable: nothing to knock on. Plugging in again starts it again.
            usbMode = false
            if (reason != "user") notice(if (had) "ANDROID AUTO ENDED" else "ANDROID AUTO COULDN'T START · UNLOCK THE PHONE AND PLUG IT IN AGAIN")
            return
        }
        when {
            reason == "user" -> waitUntil = 0L
            had && reason == "lost" && dropRetries < DROP_DELAYS.size -> {
                notice("ANDROID AUTO DROPPED · RECONNECTING")
                // If the phone's server went down with it, keep knocking until it is started again.
                startWaiting()
                handler.postDelayed(retry, DROP_DELAYS[dropRetries++])
            }
            reason == "silent" || reason == "refused" -> {
                // Say it once, then keep knocking quietly until the server answers.
                if (!toldWaiting) notice(if (reason == "silent") "PHONE NOT ANSWERING · TURN ITS HEAD UNIT SERVER OFF AND ON" else "START THE HEAD UNIT SERVER ON YOUR PHONE")
                toldWaiting = true
                if (System.currentTimeMillis() < waitUntil) handler.postDelayed(retry, knockDelay())
            }
            had -> notice("ANDROID AUTO ENDED")
            else -> notice("ANDROID AUTO COULDN'T START")
        }
    }

    private fun bringDashBack() {
        Apps.start(app, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT).putExtra(MainActivity.EXTRA_QUIET, true))
    }

    private fun notice(text: String) = onNotice?.invoke(text)

    private fun prefs() = app.getSharedPreferences("dash", Context.MODE_PRIVATE)

    private fun remember(ssid: String) {
        val known = prefs().getStringSet(KEY_NETWORKS, emptySet()) ?: emptySet()
        if (ssid !in known) prefs().edit().putStringSet(KEY_NETWORKS, known + ssid).apply()
    }

    private const val KEY_NETWORKS = "auto_networks"
    private const val JOIN_DELAY_MS = 4000L
    private const val KNOCK_MS = 8_000L
    private const val SLOW_KNOCK_MS = 20_000L
    private const val QUICK_KNOCKS_MS = 3 * 60_000L
    private const val WAIT_FOR_SERVER_MS = 45 * 60_000L
    private val DROP_DELAYS = longArrayOf(2000L, 6000L, 15_000L)
}
