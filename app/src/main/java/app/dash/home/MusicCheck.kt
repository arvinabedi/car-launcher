package app.dash.home

import android.app.ActivityManager
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.zip.ZipFile

/**
 * Songs sent as broadcasts. Some head-unit Bluetooth apps announce the song this way instead of through a media
 * session or a notification, each under its own name. Dash listens for the common names, and for the names it finds
 * in the Bluetooth app's own code (read once, then remembered until that app updates).
 */
object Casts {
    data class Song(val title: String, val artist: String, val playing: Boolean, val action: String)

    /**
     * Topway (TW) units, like the Allwinner T3 ones: their Bluetooth stack sends the phone's song under this name on
     * every song change, with no play state. The first answer after the phone connects can be empty. Found in
     * DriveDeck (github.com/unofficialmohit/drive-deck-car-launcher-app), which reads it on such a unit.
     */
    private const val TOPWAY = "com.android.getelementattrrsp"
    private const val SINK_PLAYING = "android.bluetooth.a2dp-sink.profile.action.PLAYING_STATE_CHANGED"
    private const val SINK_CONNECTION = "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED"
    private const val ACL_CONNECTED = "android.bluetooth.device.action.ACL_CONNECTED"
    private const val EXTRA_STATE = "android.bluetooth.profile.extra.STATE"

    /**
     * Topway's Bluetooth app answers the voice assistant's questions by broadcast, and sends the song only when asked:
     * GET_ID3_INFO is answered with SEND_ID3_INFO (musicTitle, musicArtist; "Not Provided" when the phone gives none),
     * GET_PAIR_INFO with SEND_PAIR_INFO (pairName, empty once the phone is gone). So Dash asks every few seconds while
     * it is in front. Read on a Topway TW11 by the Sandero launcher (github.com/TiTooom/Topway-TW11-1280-480) and
     * checked there in a car.
     */
    private const val ASK_SONG = "com.unisound.intent.action.GET_ID3_INFO"
    private const val SONG = "com.unisound.intent.action.SEND_ID3_INFO"
    private const val ASK_PHONE = "com.unisound.intent.action.GET_PAIR_INFO"
    private const val PHONE = "com.unisound.intent.action.SEND_PAIR_INFO"
    private const val ADAPTER_CONNECTION = "android.bluetooth.adapter.action.CONNECTION_STATE_CHANGED"
    private const val EXTRA_ADAPTER_STATE = "android.bluetooth.adapter.extra.CONNECTION_STATE"
    private const val ASK_MS = 3000L

    /** The song title Topway's Bluetooth app writes on the MCU channel for the unit's display (see Mcu). */
    const val MCU = "Topway's MCU channel"

    /** Signs of the phone seen on a Topway T3 (2026-12-09): its contacts sync on every connection. */
    private val PHONE_SIGNS = listOf(
        "com.unisound.intent.action.SYNC_CONTACTS",
        "com.aispeech.action.CONTACTS_SYNC_SUCCESS",
        "com.txznet.launcher.call.action.recv",
        "com.android.bt.connected",
    )
    private const val BT_GONE = "com.android.bt.disconnected"

    var song: Song? = null
        private set

    /** The last few broadcasts heard, newest first and one line per name, for the check screen. */
    val heard = ArrayDeque<String>()

    /** What reading the unit's own apps found: broadcast names, property names, content addresses, and what they use. */
    class Scan(
        val apps: List<String>, val names: List<String>, val props: List<String>, val uris: List<String>, val marks: List<String>,
        /** Per app, its names about music or Bluetooth: "package|name|name". */
        val byApp: List<String>,
        /**
         * Short lowercase names in the Bluetooth app's code with music or Bluetooth words, like "bluetooth.contact":
         * the values its voice-assistant messages carry (seen on the unit: com.txznet.launcher.call.action.recv with
         * action="bluetooth.contact"). Its TXZ music pair (btmusic.action.send/recv) may answer with the artist when
         * asked with the right one.
         */
        val words: List<String> = emptyList(),
    )

    /** Words that make a name worth showing: music, songs, Bluetooth. */
    val MUSICAL = Regex("music|song|title|id3|track|meta|artist|album|play|\\.bt|bt\\.|blue|a2dp|avrcp|getelement", RegexOption.IGNORE_CASE)

    var scan = Scan(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        private set
    var listening = 0
        private set

    private var started = false
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    /** ZLink's day and night messages from com.tw.service (OUT_DARK_START heard on the unit); the others are guesses. */
    private val ZLINK_LIGHTS = listOf(
        "com.zjinnova.zlink.action.OUT_DARK_START", "com.zjinnova.zlink.action.OUT_DARK_END",
        "com.zjinnova.zlink.action.OUT_DARK_STOP", "com.zjinnova.zlink.action.OUT_LIGHT_START",
    )

    private val KNOWN = PHONE_SIGNS + Calls.ACTIONS + ZLINK_LIGHTS + listOf(
        TOPWAY,
        SONG,
        PHONE,
        ADAPTER_CONNECTION,
        BT_GONE,
        SINK_PLAYING, // the phone's audio started or stopped (10 = playing, 11 = not)
        ACL_CONNECTED, // a Bluetooth device connected: for music when the car starts
        SINK_CONNECTION,
        "android.bluetooth.avrcp-controller.profile.action.TRACK_EVENT", // Android 6-7's own Bluetooth music
        "com.android.music.metachanged",
        "com.android.music.playstatechanged",
        "com.sec.android.app.music.metachanged",
        "com.htc.music.metachanged",
        "com.miui.player.metachanged",
        "com.andrew.apollo.metachanged",
        "com.sonyericsson.music.metachanged",
        "com.samsung.sec.android.MusicPlayer.metachanged",
        "fm.last.android.metachanged",
    )

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onCast(intent)
    }
    private val foundReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = onCast(intent)
    }

    fun start(ctx: Context) {
        if (started) return
        started = true
        appContext = ctx.applicationContext
        Mcu.start(ctx)
        val prefs = ctx.dashPrefs()
        // Titles aren't kept across a restart any more: a stale one ("Dad", 2026-12-09) came back with every start.
        prefs.edit().remove("tw_title").remove("tw_artist").apply()
        audioSeen = prefs.getBoolean("bt_audio_seen", false)
        register(ctx, receiver, KNOWN)
        worker.execute {
            val found = try { discover(ctx) } catch (e: Throwable) { null } ?: return@execute
            main.post {
                scan = found
                register(ctx, foundReceiver, found.names.filter { it !in KNOWN && it != ASK_SONG && it != ASK_PHONE })
                titleProps = found.props.filter { SONG_PROP.containsMatchIn(it) && !ARTIST_KEY.containsMatchIn(it) }
                artistProps = found.props.filter { ARTIST_KEY.containsMatchIn(it) }
                if (titleProps.isNotEmpty()) main.post(propWatch)
            }
        }
    }

    /** A broadcast or property from the unit's own apps, not a known player: it carries no play state of its own. */
    private fun vendor(action: String) = action == TOPWAY || action == SONG || action !in KNOWN

    // ---- Asking Topway's Bluetooth app for the song ----

    var asked = 0
        private set
    var answers = 0
        private set
    var lastAnswer = ""
        private set

    /** The phone's name, as the Bluetooth app gives it; null when it says none is connected or hasn't answered. */
    var phone: String? = null
        private set
    private var front = false
    private var rounds = 0
    private var emptyAnswers = 0

    /** Dash's home screen came to the front or left it: it asks for the song only while it shows. */
    fun setFront(on: Boolean) {
        front = on
        main.removeCallbacks(asker)
        if (on) main.post(asker)
    }

    private val asker = object : Runnable {
        override fun run() {
            if (!front || Mcu.ok) return // the MCU channel gives the song: nothing to ask
            ask(ASK_SONG)
            if (rounds++ % 5 == 0) ask(ASK_PHONE)
            main.postDelayed(this, ASK_MS)
        }
    }

    private fun ask(action: String) {
        val ctx = appContext ?: return
        try {
            ctx.sendBroadcast(Intent(action))
            if (action == ASK_SONG) asked++
        } catch (e: Exception) {
        }
    }

    private fun onPhone(name: String?) {
        val n = name?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", true) }
        if (n != null) {
            if (phone == null) AutoPlay.phoneHere("the Bluetooth app names $n")
            phone = n
        } else if (phone != null) {
            phone = null
            phoneGone()
        }
    }

    /** The phone went away: its song goes with it. */
    private fun phoneGone() {
        main.removeCallbacks(clearMcu)
        val s = song ?: return
        if (isBluetooth(s.action)) {
            song = null
            MediaHub.changed()
        }
    }

    /** A song from Topway's Bluetooth app, which takes its commands over the MCU channel. */
    fun isBluetooth(action: String) = action == MCU || action == TOPWAY || action == SONG

    private var mcuTitles = 0

    /**
     * A title the Bluetooth app wrote on the MCU channel. It writes one on each song change and "Not Provided" when the
     * phone gives none; that one clears the song after a moment, unless a real title follows. No artist comes this way.
     */
    fun onMcuTitle(title: String) {
        if (!usable(title)) {
            main.removeCallbacks(clearMcu)
            if (song?.action == MCU) main.postDelayed(clearMcu, 3000)
            return
        }
        main.removeCallbacks(clearMcu)
        if (mcuTitles++ == 0) AutoPlay.phoneHere("a song title on Topway's MCU channel")
        val s = song
        if (s != null && s.action == MCU && s.title == title) return
        song = Song(title, "", vendorPlaying(), MCU)
        saved = null
        watchAudio()
        MediaHub.changed()
    }

    private val clearMcu = Runnable {
        if (song?.action == MCU) {
            song = null
            MediaHub.changed()
        }
    }

    /** The Bluetooth app's answer. Two answers in a row with no song (6 s) clear it, so a single odd one doesn't blink. */
    private fun onSongAnswer(extras: Bundle?) {
        answers++
        val title = extras?.let { try { it.getString("musicTitle") } catch (e: Throwable) { null } }?.trim().orEmpty()
        val artist = extras?.let { try { it.getString("musicArtist") } catch (e: Throwable) { null } }?.trim().orEmpty()
        lastAnswer = "\"${title.take(40)}\" – ${artist.take(30)}"
        if (!usable(title)) {
            if (++emptyAnswers >= 2) phoneGone()
            return
        }
        emptyAnswers = 0
        val shownArtist = if (usable(artist)) artist else ""
        val s = song
        if (s != null && s.action == SONG && s.title == title && s.artist == shownArtist) return
        song = Song(title, shownArtist, vendorPlaying(), SONG)
        saved = null
        watchAudio()
        MediaHub.changed()
    }

    /**
     * Whether Android's audio shows the phone's music on this unit. On some units the Bluetooth chip's sound goes to the
     * speakers past Android, so nothing ever plays there; until it has once, a song showing counts as playing.
     */
    var audioSeen = false
        private set

    private fun vendorPlaying(): Boolean = musicActive() || !audioSeen

    // ---- Songs in system properties: some units' Bluetooth apps write the song there ----

    private val SONG_PROP = Regex("title|song|id3|track", RegexOption.IGNORE_CASE)
    private var titleProps = emptyList<String>()
    private var artistProps = emptyList<String>()

    private val propWatch = object : Runnable {
        override fun run() {
            val hit = titleProps.firstNotNullOfOrNull { key -> sysProp(key).trim().takeIf { usable(it) }?.let { key to it } }
            if (hit != null && hit.second != song?.title) {
                val artist = artistProps.firstNotNullOfOrNull { sysProp(it).trim().takeIf { a -> usable(a) } }.orEmpty()
                song = Song(hit.second, artist, musicActive(), "property ${hit.first}")
                MediaHub.changed()
                watchAudio()
            }
            main.postDelayed(this, 2000)
        }
    }

    fun sysProp(key: String): String = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, key) as? String ?: ""
    } catch (e: Throwable) {
        ""
    }

    private fun register(ctx: Context, r: BroadcastReceiver, actions: List<String>) {
        if (actions.isEmpty()) return
        val filter = IntentFilter().apply { actions.forEach { addAction(it) } }
        val sticky = try {
            if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(r, filter, Context.RECEIVER_EXPORTED) else ctx.registerReceiver(r, filter)
        } catch (e: Exception) {
            return
        }
        listening += actions.size
        sticky?.let { onCast(it) }
    }

    private fun onCast(intent: Intent) {
        val action = intent.action ?: return
        val extras: Bundle? = try {
            intent.extras?.also { it.size() } // unpacks now: a vendor's own classes in it would throw here
        } catch (e: Throwable) {
            null
        }
        heard.removeAll { it.startsWith("$action  ") } // a name sent every second keeps one line
        heard.addFirst("$action  ${describe(extras)}")
        while (heard.size > 10) heard.removeLast()
        if (Lights.fromZlink(action)) return
        if (Calls.onCast(action, extras)) return
        when (action) {
            SONG -> return onSongAnswer(extras)
            PHONE -> return onPhone(try { extras?.getString("pairName") } catch (e: Throwable) { null })
            BT_GONE -> {
                Calls.reset()
                return phoneGone()
            }
            in PHONE_SIGNS -> {
                if (action == "com.txznet.launcher.call.action.recv") Calls.onContacts(extras)
                return AutoPlay.phoneHere("the phone's contacts or calls ($action)")
            }
            ADAPTER_CONNECTION -> {
                when (intent.getIntExtra(EXTRA_ADAPTER_STATE, -1)) {
                    2 -> AutoPlay.phoneHere("Bluetooth connected")
                    0 -> phoneGone()
                }
                return
            }
        }
        when {
            action == TOPWAY -> AutoPlay.phoneHere("Topway's song broadcast")
            action == ACL_CONNECTED -> AutoPlay.phoneHere("Bluetooth connected")
            action == SINK_CONNECTION && intent.getIntExtra(EXTRA_STATE, -1) == 2 -> AutoPlay.phoneHere("Bluetooth audio connected")
        }
        if (action == ACL_CONNECTED || action == SINK_CONNECTION) return
        if (action == SINK_PLAYING) {
            val s = song ?: return
            val playing = intent.getIntExtra(EXTRA_STATE, -1) == 10
            if (playing != s.playing) {
                song = s.copy(playing = playing)
                MediaHub.changed()
            }
            return
        }
        // Names found in the unit's code are unknown: only a key that clearly means the song counts there, not "name".
        val next = songOf(action, extras, strict = action != TOPWAY && action !in KNOWN) ?: return
        if (vendor(action)) {
            if (next.title.isEmpty()) return // the phone's first, empty answer: keep what shows
            song = next.copy(playing = vendorPlaying())
            saved = null
            watchAudio()
        } else {
            song = if (next.title.isEmpty()) null else next
        }
        MediaHub.changed()
    }

    private var appContext: Context? = null

    /** The Bluetooth song cleared after a minute of silence: back once music plays (up to 10 minutes), unless a new one comes. */
    private var saved: Song? = null
    private var waited = 0
    private var silent = 0
    private var heardFor = 0
    private const val SILENCE_S = 60

    /** Topway sends no play state, so it is read from the audio actually playing, once a second while needed. */
    private val audioWatch = object : Runnable {
        override fun run() {
            val active = musicActive()
            val s = song
            if (active && s != null && vendor(s.action) && !audioSeen) {
                audioSeen = true
                appContext?.dashPrefs()?.edit()?.putBoolean("bt_audio_seen", true)?.apply()
            }
            val playing = if (s != null && vendor(s.action)) vendorPlaying() else active
            when {
                s != null && vendor(s.action) -> {
                    if (playing != s.playing) {
                        song = s.copy(playing = playing)
                        MediaHub.changed()
                    }
                    // A voice message names its sender and then stays as the phone's last title ("Dad", 2026-12-09):
                    // after a minute without sound the Bluetooth app's title goes, and comes back if the music does.
                    if (audioSeen && isBluetooth(s.action) && !active) {
                        if (++silent >= SILENCE_S) {
                            song = null
                            saved = s
                            waited = 0
                            heardFor = 0
                            silent = 0
                            MediaHub.changed()
                        }
                    } else {
                        silent = 0
                    }
                }
                // Music again: the last title returns after 3 s of sound, unless the Bluetooth app names a new one first.
                s == null && saved != null -> if (playing) {
                    if (++heardFor >= 3) {
                        song = saved
                        saved = null
                        MediaHub.changed()
                    }
                } else if (++waited > 600) {
                    saved = null // ten minutes without music: stop looking
                    return
                } else {
                    heardFor = 0
                }
                else -> return
            }
            main.postDelayed(this, 1000)
        }
    }

    private fun watchAudio() {
        main.removeCallbacks(audioWatch)
        main.postDelayed(audioWatch, 1000)
    }

    fun musicActive(): Boolean = try {
        (appContext?.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager)?.isMusicActive == true
    } catch (e: Exception) {
        false
    }

    private val TITLE_KEY = Regex("title|track|song|name|id3", RegexOption.IGNORE_CASE)
    private val STRICT_TITLE_KEY = Regex("title|track|song|id3", RegexOption.IGNORE_CASE)
    private val NOT_TITLE_KEY = Regex("artist|album|path|url|uri|pkg|package|device|addr|mac|class|action|state|status|time|duration|pos|id$|num|count|index|app", RegexOption.IGNORE_CASE)
    private val ARTIST_KEY = Regex("artist|singer|author|performer", RegexOption.IGNORE_CASE)
    private val PLAYING_KEY = Regex("play", RegexOption.IGNORE_CASE)

    /**
     * The song in a broadcast: a MediaMetadata in it, else text under a key like "title"/"track"/"song" and one like
     * "artist". An empty title means the song ended. Null when the broadcast says nothing about a song.
     */
    private fun songOf(action: String, extras: Bundle?, strict: Boolean = false): Song? {
        if (extras == null) return null
        val titleKey = if (strict) STRICT_TITLE_KEY else TITLE_KEY
        var title: String? = null
        var artist = ""
        var playing = true
        for (key in extras.keySet()) {
            @Suppress("DEPRECATION")
            val value = try { extras.get(key) } catch (e: Throwable) { null }
            when {
                value is MediaMetadata -> {
                    title = value.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
                    artist = value.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
                }
                value is Boolean && PLAYING_KEY.containsMatchIn(key) -> playing = value
                value is CharSequence -> {
                    val text = value.toString().trim()
                    when {
                        ARTIST_KEY.containsMatchIn(key) -> if (usable(text)) artist = text
                        titleKey.containsMatchIn(key) && !NOT_TITLE_KEY.containsMatchIn(key) && title.isNullOrEmpty() ->
                            title = if (usable(text)) text else ""
                    }
                }
            }
        }
        val t = title ?: return null
        return Song(t, artist, playing, action)
    }

    private fun usable(text: String): Boolean =
        text.isNotEmpty() && text.length <= 200 && !text.all { it.isDigit() } &&
            !text.equals("unknown", true) && !text.equals("<unknown>", true) && !text.equals("not provided", true) &&
            !text.equals("null", true) && !(text.startsWith("/") && '.' in text)

    private fun describe(extras: Bundle?): String {
        if (extras == null) return "(nothing in it)"
        val parts = extras.keySet().map { key ->
            @Suppress("DEPRECATION")
            val value = try { extras.get(key) } catch (e: Throwable) { "?" }
            val shown = when (value) {
                is CharSequence -> "\"" + value.toString().take(40) + "\""
                is MediaMetadata -> "song \"" + value.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().take(40) + "\""
                else -> value.toString().take(30)
            }
            "$key=$shown"
        }
        return parts.joinToString(", ").take(220)
    }

    // ---- Reading the unit's own apps: the Bluetooth app, the unit's home screen and the TW apps ----

    private val SHAPE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+){2,}$")
    private val PROP = Regex("^(sys|persist|rw)(\\.[a-zA-Z0-9_]+)+$")
    private val WORDS = Regex("music|id3|track|song|meta|title|artist|album|avrcp|a2dp|play|getelement|bt|blue", RegexOption.IGNORE_CASE)
    private val SKIP = listOf("android.", "java.", "javax.", "kotlin.", "kotlinx.", "androidx.", "com.google.", "dalvik.", "org.", "sun.", "libcore.", "okhttp3.", "retrofit2.")
    private val FILE_END = setOf("java", "kt", "xml", "png", "jpg", "so", "class", "dex", "json", "txt", "mp3", "html", "db")

    /** Signs of how an app talks to the rest of the unit. */
    private val MARKS = listOf(
        "tw/john/TWUtil" to "TWUtil", "tw/john/TWClient" to "TWClient", "getelementattr" to "getelementattr",
        "txznet" to "TXZ", "MessengerService" to "a messenger service", "gocsdk" to "gocsdk",
        "goc_serial" to "goc_serial", "zj_bt" to "zj_bt", "AppWidgetHost" to "hosts widgets",
        "unisound" to "Unisound", "aispeech" to "AISpeech",
        "com.tw.music" to "names com.tw.music", "com.tw.bt" to "names com.tw.bt", "com.tw.core" to "names com.tw.core",
    )
    private const val SCAN_VERSION = "5"
    private val SHORT = Regex("^[a-z][a-z0-9_]*(\\.[a-z0-9_]+){1,3}$")
    private val SHORT_WORDS = Regex("music|id3|song|title|artist|singer|album|play|track|bluetooth|contact|info|status|btm")

    private class Sink {
        val names = LinkedHashSet<String>()
        val props = LinkedHashSet<String>()
        val uris = LinkedHashSet<String>()
        val marks = LinkedHashSet<String>()
        val words = LinkedHashSet<String>()
    }

    private fun discover(ctx: Context): Scan {
        val pm = ctx.packageManager
        val bt = Apps.bluetoothPackage(ctx)
        val home = try {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0).map { it.activityInfo.packageName }
        } catch (e: Exception) {
            emptyList()
        }
        val core = listOf("com.tw.core", "com.tw.service", "com.tw.coreservice", "com.tw.music")
        @Suppress("DEPRECATION")
        val apps = pm.getInstalledApplications(0)
            .filter { it.packageName != ctx.packageName && it.packageName != "com.android.bluetooth" && it.packageName != "com.android.settings" }
            .mapNotNull { app ->
                val pkg = app.packageName
                val rank = when {
                    pkg == bt -> 0
                    pkg in home -> 1
                    Apps.looksBluetooth(pkg, MediaHub.appLabel(ctx, pkg)) -> 2
                    pkg in core -> 3
                    pkg.startsWith("com.tw.") -> 4
                    else -> return@mapNotNull null
                }
                rank to app
            }
            .sortedBy { it.first }
            .map { it.second }
            .take(10)
        val key = SCAN_VERSION + "|" + apps.joinToString("|") { app ->
            val updated = try { pm.getPackageInfo(app.packageName, 0).lastUpdateTime } catch (e: Exception) { 0L }
            "${app.packageName}@$updated"
        }
        val prefs = ctx.dashPrefs()
        fun saved(name: String) = prefs.getString(name, "").orEmpty().split('\n').filter { it.isNotEmpty() }
        if (prefs.getString("cast_scan", null) == key) {
            return Scan(apps.map { it.packageName }, saved("cast_actions"), saved("cast_props"), saved("cast_uris"), saved("cast_marks"), saved("cast_byapp"), saved("cast_words"))
        }
        val names = LinkedHashSet<String>()
        val props = LinkedHashSet<String>()
        val uris = LinkedHashSet<String>()
        val marks = ArrayList<String>()
        val byApp = ArrayList<String>()
        var words = emptyList<String>()
        for (app in apps) {
            val sink = Sink()
            scanApp(app, sink)
            if (app.packageName == bt) words = sink.words.take(60)
            names += sink.names
            props += sink.props
            uris += sink.uris
            if (sink.marks.isNotEmpty()) marks += "${app.packageName}: ${sink.marks.joinToString(", ")}"
            val mine = sink.names.filter { MUSICAL.containsMatchIn(it) }
            if (mine.isNotEmpty()) byApp += (listOf(app.packageName) + mine.take(28)).joinToString("|")
        }
        // Names about music or Bluetooth first, so the cap never drops them.
        val actions = names.sortedBy { if (WORDS.containsMatchIn(it)) 0 else 1 }.take(600)
        val found = Scan(apps.map { it.packageName }, actions, props.take(200), uris.take(40), marks, byApp, words)
        prefs.edit().putString("cast_scan", key)
            .putString("cast_actions", found.names.joinToString("\n"))
            .putString("cast_props", found.props.joinToString("\n"))
            .putString("cast_uris", found.uris.joinToString("\n"))
            .putString("cast_marks", found.marks.joinToString("\n"))
            .putString("cast_byapp", found.byApp.joinToString("\n"))
            .putString("cast_words", found.words.joinToString("\n"))
            .apply()
        return found
    }

    /** Reads the app's code (classes*.dex in its APK, else its compiled .vdex/.odex) for names. */
    private fun scanApp(app: ApplicationInfo, into: Sink) {
        val apk = File(app.sourceDir ?: return)
        var sawDex = false
        try {
            ZipFile(apk).use { zip ->
                for (entry in zip.entries()) {
                    if (!Regex("classes\\d*\\.dex").matches(entry.name)) continue
                    sawDex = true
                    zip.getInputStream(entry).use { scan(it, into) }
                }
            }
        } catch (e: Exception) {
            // unreadable APK: try the compiled code below
        }
        if (sawDex) return
        // Apps can't list system folders, so try the compiled code's usual paths by name.
        val base = apk.name.substringBeforeLast('.')
        for (isa in listOf("arm64", "arm", "x86_64", "x86")) for (ext in listOf("vdex", "odex")) {
            val f = File(apk.parentFile, "oat/$isa/$base.$ext")
            if (f.canRead() && f.length() < 80L * 1024 * 1024) try { f.inputStream().buffered().use { scan(it, into) } } catch (e: Exception) { }
        }
    }

    /** Pulls runs of name-like characters out of the bytes, as the `strings` tool would. */
    private fun scan(input: InputStream, into: Sink) {
        val buf = ByteArray(64 * 1024)
        val run = StringBuilder()
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            for (i in 0 until n) {
                val c = buf[i].toInt() and 0xFF
                val ok = c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code ||
                    c == '.'.code || c == '_'.code || c == '-'.code || c == '/'.code || c == ':'.code
                if (ok && run.length < 120) {
                    run.append(c.toChar())
                } else {
                    if (run.length >= 7) consider(run, into)
                    run.setLength(0)
                }
            }
        }
        if (run.length >= 7) consider(run, into)
    }

    private fun consider(run: StringBuilder, into: Sink) {
        var s = run.toString()
        // In a .dex, each string follows its length; when that length byte is itself a letter, drop it.
        if (s.length >= 2 && s[0].code == s.length - 1) s = s.substring(1)
        for ((needle, mark) in MARKS) if (needle in s) into.marks += mark
        if (s.startsWith("content://")) {
            if (s.length in 12..100) into.uris += s
            return
        }
        s = s.trim('-', '.', '_', '/', ':')
        if ('/' in s || ':' in s) return
        if (s.length in 6..50 && SHORT.matches(s) && SHORT_WORDS.containsMatchIn(s) && SKIP.none { s.startsWith(it) } &&
            s.substringAfterLast('.') !in FILE_END
        ) into.words += s
        if (s.length in 7..80 && PROP.matches(s)) {
            into.props += s
            return
        }
        if (s.length !in 10..100 || !SHAPE.matches(s)) return
        if (SKIP.any { s.startsWith(it) }) return
        val last = s.substringAfterLast('.')
        if (last.lowercase() in FILE_END) return
        if (last.first().isUpperCase() && last.any { it.isLowerCase() } && '_' !in last) return // a class name
        into.names += s
    }
}

/** The check screen's text: what Dash can see of the unit and of the song, to photograph and send. */
object MusicCheck {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun build(ctx: Context, screen: String, done: (String) -> Unit) {
        val live = liveLines(ctx)
        worker.execute {
            val rest = try { unitLines(ctx, screen) } catch (e: Throwable) { listOf("(the rest failed: ${e.javaClass.simpleName})") }
            main.post { done((live + "" + rest).joinToString("\n")) }
        }
    }

    private fun liveLines(ctx: Context): List<String> {
        val out = ArrayList<String>()
        val np = MediaHub.now
        out += "SONG NOW: " + (np?.let { "\"${it.title}\" – ${it.artist}   (from ${MediaHub.from})" } ?: "none")
        out += Mcu.lines()
        out += Lights.line()
        out += Calls.lines()
        out += "Cover lookup: ${ArtLookup.status}"
        out += "Music info access: " + when {
            MediaHub.access && MediaHub.listening -> "allowed, connected"
            MediaHub.access -> "allowed, not connected yet"
            else -> "NOT allowed" + if (Build.VERSION.SDK_INT >= 33) "  (switch grey? APP INFO → ⋮ → Allow restricted settings)" else ""
        }
        out += "Media sessions:"
        if (!MediaHub.access) {
            out += "   can't look without music info access"
        } else {
            val all = try {
                val m = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                m.getActiveSessions(android.content.ComponentName(ctx, MediaListener::class.java)).map { MediaHub.describe(it) }
            } catch (e: Exception) {
                MediaHub.sessionLines()
            }
            out += if (all.isEmpty()) listOf("   none") else all.map { "   $it" }
        }
        val browsers = Browsers.lines()
        out += "Media services of Bluetooth apps:" + if (browsers.isEmpty()) " none" else ""
        browsers.forEach { out += "   $it" }
        out += "Notifications showing:"
        val notes = MediaListener.instance?.showing()
        if (notes == null) {
            out += "   can't look without music info access"
        } else {
            val shown = notes.filter { it.packageName != ctx.packageName }.take(12)
            if (shown.isEmpty()) out += "   none"
            for (sbn in shown) {
                val e = sbn.notification?.extras
                val title = e?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty().take(50)
                val text = e?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString().orEmpty().take(50)
                val sub = e?.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString().orEmpty().take(30)
                val flags = (if (sbn.isOngoing) " ongoing" else "") + (sbn.notification?.category?.let { " $it" } ?: "")
                out += "   ${sbn.packageName}$flags: \"$title\" · \"$text\"" + if (sub.isNotEmpty()) " · \"$sub\"" else ""
            }
        }
        out += "Broadcasts heard (listening for ${Casts.listening}):" + if (Casts.heard.isEmpty()) " none yet" else ""
        Casts.heard.forEach { out += "   $it" }
        if (!Mcu.ok) {
            out += "Asked the Bluetooth app for the song: ${Casts.asked} times, ${Casts.answers} answers" +
                if (Casts.answers > 0) ", last ${Casts.lastAnswer}" else ""
            out += "Phone, as the Bluetooth app says: " + (Casts.phone ?: "none")
        }
        out += "Android audio playing now: " + (if (Casts.musicActive()) "yes" else "no") +
            ", ever with a Bluetooth song: " + if (Casts.audioSeen) "yes" else "not yet"
        out += AutoPlay.lines(ctx)
        return out
    }

    private fun unitLines(ctx: Context, screen: String): List<String> {
        val out = ArrayList<String>()
        val pm = ctx.packageManager
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        out += "Unit: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), board ${Build.BOARD}, ${Build.HARDWARE}"
        out += "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), screen $screen, RAM ${mem.totalMem / 1048576} MB" +
            if (am.isLowRamDevice) ", LOW-MEMORY BUILD" else ""
        val dash = try { pm.getPackageInfo(ctx.packageName, 0).versionName } catch (e: Exception) { "?" }
        out += "Dash $dash"
        out += Sky.status(System.currentTimeMillis(), Place.lat, Place.lon)
        out += Looks.line()
        val adb = try { Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1 } catch (e: Exception) { null }
        out += "ADB: " + when (adb) { true -> "on"; false -> "off"; null -> "?" } + ",  IP: " + addresses().ifEmpty { listOf("none") }.joinToString(", ")
        val props = getprop()
        props.filter { Regex("adb|usb\\.config", RegexOption.IGNORE_CASE).containsMatchIn(it) }.take(5).forEach { out += "   $it" }

        val bt = Apps.bluetoothPackage(ctx)
        out += "Bluetooth button opens: " + (bt?.let { "${MediaHub.appLabel(ctx, it)} ($it)" } ?: "nothing found")
        @Suppress("DEPRECATION")
        val apps = pm.getInstalledApplications(0)
        val btApps = apps.map { it.packageName to MediaHub.appLabel(ctx, it.packageName) }
            .filter { (pkg, label) -> pkg != ctx.packageName && Apps.looksBluetooth(pkg, label) }
        out += "Bluetooth-looking apps: " + if (btApps.isEmpty()) "none" else btApps.take(10).joinToString(", ") { (pkg, label) -> "$label ($pkg)" }
        val musicApps = apps.map { it.packageName to MediaHub.appLabel(ctx, it.packageName) }
            .filter { (pkg, label) -> Regex("music|media|audio|player|id3", RegexOption.IGNORE_CASE).containsMatchIn(pkg + " " + label) }
            .filter { (pkg, _) -> !pkg.startsWith("com.android.providers") }
        out += "Music-looking apps: " + if (musicApps.isEmpty()) "none" else musicApps.take(10).joinToString(", ") { (pkg, label) -> "$label ($pkg)" }
        val widgets = try {
            AppWidgetManager.getInstance(ctx).installedProviders
                .filter { w -> btApps.any { it.first == w.provider.packageName } || Regex("music|bt|bluetooth|media", RegexOption.IGNORE_CASE).containsMatchIn(w.provider.flattenToShortString()) }
                .map { it.provider.flattenToShortString() }
        } catch (e: Exception) {
            emptyList()
        }
        out += "Music widgets: " + if (widgets.isEmpty()) "none" else widgets.take(6).joinToString(", ")
        val home = try {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                .map { it.activityInfo.packageName }.filter { it != ctx.packageName && it != "com.android.settings" }
        } catch (e: Exception) {
            emptyList()
        }
        out += "Unit's own home screen: " + if (home.isEmpty()) "none found" else home.joinToString(", ") { "${MediaHub.appLabel(ctx, it)} ($it)" }

        // Reading their code: how the Bluetooth app might hand the song to the unit's own home screen.
        val scan = Casts.scan
        out += "Code read: " + if (scan.apps.isEmpty()) "not yet (open this screen again in a minute)" else scan.apps.joinToString(", ")
        scan.marks.forEach { out += "   uses: $it" }
        out += "Broadcast names in their code: ${scan.names.size}, Dash listens for all" + if (scan.byApp.isEmpty()) "" else "; about music or Bluetooth:"
        // The unit's own home screen shows the song, so its names come first.
        for (line in scan.byApp.sortedBy { if (it.substringBefore('|') in home) 0 else 1 }) {
            val parts = line.split('|')
            out += "   ${parts[0]}:"
            parts.drop(1).forEach { out += "      $it" }
        }
        if (scan.words.isNotEmpty()) {
            out += "Short names in the Bluetooth app's code (${scan.words.size}):"
            scan.words.chunked(4).forEach { out += "   " + it.joinToString(",  ") }
        }
        // What the home screen and the Bluetooth app say in their manifest they take in, of those names.
        for (pkg in (home + listOfNotNull(bt)).distinct()) {
            val takes = scan.names.filter { name ->
                try {
                    @Suppress("DEPRECATION")
                    pm.queryBroadcastReceivers(Intent(name).setPackage(pkg), 0).isNotEmpty()
                } catch (e: Exception) {
                    false
                }
            }
            out += "$pkg takes in: " + if (takes.isEmpty()) "none of them" else ""
            takes.take(14).forEach { out += "   $it" }
        }
        val values = props.mapNotNull { Regex("^\\[(.+?)\\]: \\[(.*)\\]$").find(it)?.destructured?.let { (k, v) -> k to v } }.toMap()
        val inCode = scan.props.map { it to values[it].orEmpty() }
        val set = inCode.filter { it.second.isNotEmpty() }
        out += "Properties in their code: ${inCode.size}, ${set.size} set" + if (set.isEmpty()) "" else ":"
        set.sortedBy { if (Regex("bt|music|song|title|id3|tw", RegexOption.IGNORE_CASE).containsMatchIn(it.first)) 0 else 1 }
            .take(24).forEach { (k, v) -> out += "   $k=${v.take(60)}" }
        val unset = inCode.filter { it.second.isEmpty() && Regex("bt|music|song|title|id3|artist|play", RegexOption.IGNORE_CASE).containsMatchIn(it.first) }
        if (unset.isNotEmpty()) out += "   not set now: " + unset.take(12).joinToString(", ") { it.first }
        out += "Content addresses in their code: " + if (scan.uris.isEmpty()) "none" else ""
        scan.uris.take(10).forEach { out += "   $it" }
        out += "Ports: " + ports()
        val btProps = props.filter { Regex("\\.bt\\.|bluetooth|goc|\\.zj\\.|\\.tw\\.|id3|a2dp|avrcp", RegexOption.IGNORE_CASE).containsMatchIn(it) }
            .filter { !Regex("boottime|init\\.svc\\.bluetooth", RegexOption.IGNORE_CASE).containsMatchIn(it) }
        out += "Unit properties (Bluetooth, TW): " + if (btProps.isEmpty()) "none" else ""
        btProps.take(16).forEach { out += "   $it" }

        // For Android Auto: an app made for the unit that links the phone, and whether its USB port can run one.
        val linkWords = Regex("link|carplay|autokit|easyconn|headunit|android ?auto|gearhead|mirror|projection", RegexOption.IGNORE_CASE)
        val linkApps = apps.map { it.packageName to MediaHub.appLabel(ctx, it.packageName) }
            .filter { (pkg, label) -> pkg != ctx.packageName && linkWords.containsMatchIn(pkg + " " + label) }
        out += "Phone-link apps: " + if (linkApps.isEmpty()) "none" else linkApps.take(10).joinToString(", ") { (pkg, label) -> "$label ($pkg)" }
        out += "USB: host " + (if (pm.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) "yes" else "no") +
            ", accessory " + (if (pm.hasSystemFeature(PackageManager.FEATURE_USB_ACCESSORY)) "yes" else "no")
        props.filter { Regex("\\.link\\]|carplay|zlink|androidauto", RegexOption.IGNORE_CASE).containsMatchIn(it) }.take(4).forEach { out += "   $it" }

        // For the slow maps: what starts with the unit and stays around, and how full the storage is.
        val data = StatFs(Environment.getDataDirectory().path)
        out += "Storage: %.1f GB free of %.1f GB".format(data.availableBytes / 1e9, data.totalBytes / 1e9)
        val boot = try {
            @Suppress("DEPRECATION")
            pm.queryBroadcastReceivers(Intent(Intent.ACTION_BOOT_COMPLETED), 0).map { it.activityInfo.packageName }.distinct()
                .filter { it != ctx.packageName && it != "android" }
        } catch (e: Exception) {
            emptyList()
        }
        out += "Start with the unit (${boot.size}):"
        boot.chunked(3).take(20).forEach { row -> out += "   " + row.joinToString(",  ") { "${MediaHub.appLabel(ctx, it) ?: "?"} ($it)" } }

        val words = Regex("title|artist|song|music|id3|track|album", RegexOption.IGNORE_CASE)
        val settings = settingsMatching(ctx, words)
        out += "Settings with music words: " + if (settings.isEmpty()) "none" else ""
        settings.take(10).forEach { out += "   $it" }
        val musicProps = props.filter { words.containsMatchIn(it) }
        out += "Properties with music words: " + if (musicProps.isEmpty()) "none" else ""
        musicProps.take(10).forEach { out += "   $it" }
        return out
    }

    private fun addresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { nic ->
            nic.inetAddresses.toList().filterIsInstance<Inet4Address>().map { "${it.hostAddress} (${nic.name})" }
        }
    } catch (e: Exception) {
        emptyList()
    }

    /** The unit's own ports in /dev (serial lines, the TW bus), with what Dash may do with them; plain ttyS ports left out. */
    private fun ports(): String = try {
        val list = File("/dev").listFiles()
            ?.filter { Regex("serial|^tw|bt|goc|zj|mcu|can", RegexOption.IGNORE_CASE).containsMatchIn(it.name) }
            ?.sortedBy { it.name }
            ?.take(16)
        when {
            list == null -> "can't list"
            list.isEmpty() -> "none"
            else -> list.joinToString(", ") { it.name + " " + (if (it.canRead()) "r" else "-") + (if (it.canWrite()) "w" else "-") }
        }
    } catch (e: Exception) {
        "can't list"
    }

    private fun getprop(): List<String> = try {
        val p = Runtime.getRuntime().exec("getprop")
        val lines = p.inputStream.bufferedReader().readLines()
        p.destroy()
        lines
    } catch (e: Exception) {
        emptyList()
    }

    private fun settingsMatching(ctx: Context, words: Regex): List<String> {
        val out = ArrayList<String>()
        for ((name, uri) in listOf("system" to Settings.System.CONTENT_URI, "global" to Settings.Global.CONTENT_URI)) {
            try {
                ctx.contentResolver.query(uri, arrayOf("name", "value"), null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val key = c.getString(0) ?: continue
                        val value = c.getString(1).orEmpty()
                        if (words.containsMatchIn(key)) out += "$name/$key=${value.take(60)}"
                    }
                }
            } catch (e: Exception) {
                out += "$name: can't read"
            }
        }
        return out
    }
}
