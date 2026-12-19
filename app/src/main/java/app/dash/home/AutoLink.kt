package app.dash.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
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
                waitUntil = 0L
                if (!connect()) notice("JOIN YOUR PHONE'S HOTSPOT FIRST")
            }
        }
    }

    private fun connect(): Boolean {
        val ip = PhoneWifi.phoneIp(app)
        if (ip == null) {
            AutoLog.line("dash: no wi-fi, nothing to connect to")
            return false
        }
        AutoLog.line("dash: connect to $ip:5277")
        setState(State.CONNECTING)
        wasOn = false
        notice("CONNECTING TO ANDROID AUTO")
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
        waitUntil = System.currentTimeMillis() + WAIT_FOR_SERVER_MS
        connect()
    }

    private val retry = Runnable { if (state == State.IDLE) connect() }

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
        if (had) bringDashBack()
        when {
            reason == "user" -> Unit
            had && reason == "lost" && dropRetries < DROP_DELAYS.size -> {
                notice("ANDROID AUTO DROPPED · RECONNECTING")
                // If the phone's server went down with it, keep knocking until it is started again.
                waitUntil = System.currentTimeMillis() + WAIT_FOR_SERVER_MS
                handler.postDelayed(retry, DROP_DELAYS[dropRetries++])
            }
            reason == "silent" -> notice("PHONE NOT ANSWERING · TURN ITS HEAD UNIT SERVER OFF AND ON")
            reason == "refused" -> {
                notice("START THE HEAD UNIT SERVER ON YOUR PHONE")
                // Started from the car joining the hotspot: keep knocking until the server is started, for a while.
                if (System.currentTimeMillis() < waitUntil) handler.postDelayed(retry, KNOCK_MS)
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
    private const val KNOCK_MS = 15_000L
    private const val WAIT_FOR_SERVER_MS = 3 * 60_000L
    private val DROP_DELAYS = longArrayOf(2000L, 6000L, 15_000L)
}
