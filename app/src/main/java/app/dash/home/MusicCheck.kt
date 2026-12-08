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

    var song: Song? = null
        private set

    /** The last few broadcasts heard, newest first, for the check screen. */
    val heard = ArrayDeque<String>()
    var found: List<String> = emptyList()
        private set
    var listening = 0
        private set

    private var started = false
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private val KNOWN = listOf(
        TOPWAY,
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
        val prefs = ctx.dashPrefs()
        saved = prefs.getString("tw_title", null)?.let { Song(it, prefs.getString("tw_artist", "").orEmpty(), true, TOPWAY) }
        if (saved != null) watchAudio()
        register(ctx, receiver, KNOWN)
        worker.execute {
            val names = try { discover(ctx) } catch (e: Throwable) { emptyList() }
            main.post {
                found = names
                register(ctx, foundReceiver, names.filter { it !in KNOWN })
            }
        }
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
        heard.addFirst("$action  ${describe(extras)}")
        while (heard.size > 8) heard.removeLast()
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
        val next = songOf(action, extras) ?: return
        if (action == TOPWAY) {
            if (next.title.isEmpty()) return // the phone's first, empty answer: keep what shows
            song = next.copy(playing = musicActive())
            saved = null
            appContext?.dashPrefs()?.edit()?.putString("tw_title", next.title)?.putString("tw_artist", next.artist)?.apply()
            watchAudio()
        } else {
            song = if (next.title.isEmpty()) null else next
        }
        MediaHub.changed()
    }

    private var appContext: Context? = null

    /** The last Topway song, from before Dash restarted: shown once music plays, until the unit names a song. */
    private var saved: Song? = null
    private var waited = 0

    /** Topway sends no play state, so it is read from the audio actually playing, once a second while needed. */
    private val audioWatch = object : Runnable {
        override fun run() {
            val playing = musicActive()
            val s = song
            when {
                s != null && s.action == TOPWAY -> if (playing != s.playing) {
                    song = s.copy(playing = playing)
                    MediaHub.changed()
                }
                s == null && saved != null -> if (playing) {
                    song = saved
                    saved = null
                    MediaHub.changed()
                } else if (++waited > 600) {
                    saved = null // ten minutes without music: stop looking
                    return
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
    private val NOT_TITLE_KEY = Regex("artist|album|path|url|uri|pkg|package|device|addr|mac|class|action|state|status|time|duration|pos|id$|num|count|index|app", RegexOption.IGNORE_CASE)
    private val ARTIST_KEY = Regex("artist|singer|author|performer", RegexOption.IGNORE_CASE)
    private val PLAYING_KEY = Regex("play", RegexOption.IGNORE_CASE)

    /**
     * The song in a broadcast: a MediaMetadata in it, else text under a key like "title"/"track"/"song" and one like
     * "artist". An empty title means the song ended. Null when the broadcast says nothing about a song.
     */
    private fun songOf(action: String, extras: Bundle?): Song? {
        if (extras == null) return null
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
                        TITLE_KEY.containsMatchIn(key) && !NOT_TITLE_KEY.containsMatchIn(key) && title.isNullOrEmpty() ->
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
            !text.equals("unknown", true) && !text.equals("<unknown>", true) && !(text.startsWith("/") && '.' in text)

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

    // ---- Finding the Bluetooth app's broadcast names in its code ----

    private val SHAPE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+){2,}$")
    private val WORDS = Regex("music|id3|track|song|meta|title|artist|avrcp|playstate|play_state|playinfo|playstatus", RegexOption.IGNORE_CASE)
    private val SKIP = listOf("android.", "java.", "javax.", "kotlin.", "kotlinx.", "androidx.", "com.google.", "dalvik.", "org.", "sun.", "libcore.", "okhttp3.", "retrofit2.")
    private val FILE_END = setOf("java", "kt", "xml", "png", "jpg", "so", "class", "dex", "json", "txt", "mp3", "html", "db")

    private fun discover(ctx: Context): List<String> {
        val pm = ctx.packageManager
        val bt = Apps.bluetoothPackage(ctx)
        @Suppress("DEPRECATION")
        val apps = pm.getInstalledApplications(0)
            .filter { it.packageName != ctx.packageName && it.packageName != "com.android.bluetooth" }
            .filter { it.packageName == bt || Apps.looksBluetooth(it.packageName, MediaHub.appLabel(ctx, it.packageName)) }
            .sortedBy { if (it.packageName == bt) 0 else 1 }
            .take(4)
        val key = apps.joinToString("|") { app ->
            val updated = try { pm.getPackageInfo(app.packageName, 0).lastUpdateTime } catch (e: Exception) { 0L }
            "${app.packageName}@$updated"
        }
        val prefs = ctx.dashPrefs()
        if (prefs.getString("cast_scan", null) == key) {
            return prefs.getString("cast_actions", "").orEmpty().split('\n').filter { it.isNotEmpty() }
        }
        val names = LinkedHashSet<String>()
        for (app in apps) scanApp(app, names)
        val list = names.take(100)
        prefs.edit().putString("cast_scan", key).putString("cast_actions", list.joinToString("\n")).apply()
        return list
    }

    /** Reads the app's code (classes*.dex in its APK, else its compiled .vdex/.odex) for broadcast-like names. */
    private fun scanApp(app: ApplicationInfo, into: MutableSet<String>) {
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
    private fun scan(input: InputStream, into: MutableSet<String>) {
        val buf = ByteArray(64 * 1024)
        val run = StringBuilder()
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            for (i in 0 until n) {
                val c = buf[i].toInt() and 0xFF
                val ok = c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code || c == '.'.code || c == '_'.code || c == '-'.code
                if (ok && run.length < 120) {
                    run.append(c.toChar())
                } else {
                    if (run.length >= 10) consider(run, into)
                    run.setLength(0)
                }
            }
        }
        if (run.length >= 10) consider(run, into)
    }

    private fun consider(run: StringBuilder, into: MutableSet<String>) {
        var s = run.toString()
        // In a .dex, each string follows its length; when that length byte is itself a letter, drop it.
        if (s.length >= 2 && s[0].code == s.length - 1) s = s.substring(1)
        s = s.trim('-', '.', '_')
        if (s.length !in 10..100 || !SHAPE.matches(s) || !WORDS.containsMatchIn(s)) return
        if (SKIP.any { s.startsWith(it) }) return
        val last = s.substringAfterLast('.')
        if (last.lowercase() in FILE_END) return
        if (last.first().isUpperCase() && last.any { it.isLowerCase() } && '_' !in last) return // a class name
        if (s.split('.').any { it.isEmpty() }) return
        into.add(s)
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
        val found = Casts.found
        out += "Broadcast names found in their code: ${found.size}" + if (found.isEmpty()) "" else ":"
        found.take(24).forEach { out += "   $it" }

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
