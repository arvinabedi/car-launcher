package app.dash.home

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.media.MediaBrowserService
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.KeyEvent
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

class NowPlaying(
    val title: String,
    val artist: String,
    val art: Bitmap?,
    val playing: Boolean,
    private val durationMs: Long,
    private val positionMs: Long,
    private val updatedAt: Long,
    private val speed: Float,
) {
    fun progress(): Float {
        if (durationMs <= 0) return 0f
        val position = if (playing && updatedAt > 0) {
            positionMs + ((SystemClock.elapsedRealtime() - updatedAt) * speed).toLong()
        } else {
            positionMs
        }
        return (position.toFloat() / durationMs).coerceIn(0f, 1f)
    }
}

/**
 * Android needs this service to exist (and be allowed under Notification access) before an app may read what's playing.
 * It also passes on notifications, for Bluetooth apps that show the song only there.
 */
class MediaListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        MediaHub.listening = true
        MediaHub.refresh(this)
        MediaHub.songSourceChanged()
        MediaHub.onNotifications(this, showing())
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance === this) instance = null
        MediaHub.listening = false
        MediaHub.onNotifications(this, null)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = MediaHub.onNotificationPosted(this, sbn)

    override fun onNotificationRemoved(sbn: StatusBarNotification) = MediaHub.onNotificationRemoved(sbn)

    fun showing(): Array<StatusBarNotification>? = try { activeNotifications } catch (e: Exception) { null }

    companion object {
        /** The connected listener, so the check screen can list the notifications showing. */
        var instance: MediaListener? = null
            private set
    }
}

/**
 * Follows whatever is playing: every app's media session (the Bluetooth app, a player, the radio), the Bluetooth
 * app's own media service (readable without any permission), a song shown in a notification, and broadcasts
 * ([Casts]). The first of those with a song wins, a playing one before a paused one.
 */
object MediaHub {
    var access = false
        private set
    var listening = false
    var now: NowPlaying? = null
        private set
    var onChange: (() -> Unit)? = null

    /** Where the song shown came from, in words, for the check screen. */
    var from = "nothing"
        private set

    private enum class Via { SESSION, NOTE, CAST }
    private var via: Via? = null

    private var appContext: Context? = null
    private var manager: MediaSessionManager? = null
    private var sessions: List<MediaController> = emptyList()
    private var active: MediaController? = null // the session whose song shows, else one to send play/pause to
    private var watching = false
    private val main = Handler(Looper.getMainLooper())

    /** A song read from a notification: shown only while no media session has one. */
    private class NoteSong(val key: String, val pkg: String, val title: String, val artist: String, val open: PendingIntent?, val posted: Long)
    private var note: NoteSong? = null
    private var sourceKnown = false
    private var sourcePkg: String? = null
    private val labels = HashMap<String, String?>()

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish()
        override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
        override fun onSessionDestroyed() = rescan()
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        setSessions(list ?: emptyList())
    }

    fun refresh(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        Browsers.start(ctx)
        Casts.start(ctx)
        val enabled = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
        access = enabled?.contains(ctx.packageName) == true
        if (access) rescan() else drop()
    }

    private fun rescan() {
        val ctx = appContext ?: return
        val m = manager ?: (ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager).also { manager = it }
        val component = ComponentName(ctx, MediaListener::class.java)
        try {
            if (!watching) {
                m.addOnActiveSessionsChangedListener(sessionsListener, component, main)
                watching = true
            }
            setSessions(m.getActiveSessions(component))
        } catch (e: SecurityException) {
            access = false
            drop()
        }
    }

    /** Every active session, each watched, so a song in any of them shows (not only in the first one). */
    private fun setSessions(list: List<MediaController>) {
        val old = sessions
        for (o in old) if (list.none { it.sessionToken == o.sessionToken }) o.unregisterCallback(callback)
        sessions = list.map { n ->
            old.firstOrNull { it.sessionToken == n.sessionToken } ?: n.also { it.registerCallback(callback, main) }
        }
        publish()
    }

    /** The sessions Dash can see now, as lines for the check screen. */
    fun sessionLines(): List<String> = sessions.map { describe(it) }

    internal fun describe(c: MediaController): String {
        val md = c.metadata
        val title = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)
        val state = when (c.playbackState?.state) {
            PlaybackState.STATE_PLAYING -> "playing"
            PlaybackState.STATE_PAUSED -> "paused"
            PlaybackState.STATE_STOPPED -> "stopped"
            PlaybackState.STATE_BUFFERING -> "buffering"
            PlaybackState.STATE_NONE, null -> "no state"
            else -> "state ${c.playbackState?.state}"
        }
        val song = if (title.isNullOrBlank()) "no song" else "\"$title\"" + (artist?.let { " – $it" } ?: "")
        return "${c.packageName}: $state, $song"
    }

    private fun drop() {
        for (c in sessions) c.unregisterCallback(callback)
        sessions = emptyList()
        note = null
        publish()
    }

    /** Called when a media service or a broadcast has news. */
    fun changed() {
        main.post { publish() }
    }

    private fun publish() {
        val found = ArrayList<Triple<MediaController, String, NowPlaying>>()
        for (c in sessions) songOf(c)?.let { found.add(Triple(c, "the media session of ${c.packageName}", it)) }
        for (c in Browsers.controllers()) songOf(c)?.let { found.add(Triple(c, "the media service of ${c.packageName}", it)) }
        val best = found.firstOrNull { it.third.playing } ?: found.firstOrNull()
        val n = note
        val cast = Casts.song
        val np: NowPlaying?
        when {
            best != null -> {
                via = Via.SESSION
                active = best.first
                from = best.second
                np = best.third
            }
            n != null -> {
                via = Via.NOTE
                active = null
                from = "a notification from ${n.pkg}"
                np = NowPlaying(n.title, n.artist, null, true, 0L, 0L, 0L, 1f)
            }
            cast != null -> {
                via = Via.CAST
                active = null
                from = if (cast.action == Casts.MCU) Casts.MCU else "the broadcast ${cast.action}"
                np = NowPlaying(cast.title, cast.artist, null, cast.playing, 0L, 0L, 0L, 1f)
            }
            else -> {
                via = null
                // No song anywhere, but play/pause can still reach a session (the radio, say).
                active = sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: sessions.firstOrNull()
                from = "nothing"
                np = null
            }
        }
        now = np
        if (np != null && np.art == null) ArtLookup.request(np.artist, np.title) else ArtLookup.clear()
        onChange?.invoke()
    }

    private fun songOf(c: MediaController): NowPlaying? {
        val md = try { c.metadata } catch (e: Exception) { null } ?: return null
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: ""
        if (title.isBlank()) return null
        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: ""
        val art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val state = c.playbackState
        return NowPlaying(
            title = title,
            artist = artist,
            art = art,
            playing = state?.state == PlaybackState.STATE_PLAYING,
            durationMs = md.getLong(MediaMetadata.METADATA_KEY_DURATION),
            positionMs = state?.position ?: 0L,
            updatedAt = state?.lastPositionUpdateTime ?: 0L,
            speed = state?.playbackSpeed ?: 1f,
        )
    }

    /** Every notification showing now, when the listener connects; null when it disconnects. */
    fun onNotifications(context: Context, list: Array<StatusBarNotification>?) {
        if (appContext == null) appContext = context.applicationContext
        note = list?.mapNotNull { songFrom(it) }?.maxByOrNull { it.posted }
        publish()
    }

    fun onNotificationPosted(context: Context, sbn: StatusBarNotification) {
        if (appContext == null) appContext = context.applicationContext
        val song = songFrom(sbn)
        if (song == null && note?.key != sbn.key) return
        note = song
        publish()
    }

    fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (note?.key != sbn.key) return
        note = null
        publish()
    }

    /** The Bluetooth button's app changed: look it up again on the next notification. */
    fun songSourceChanged() {
        sourceKnown = false
    }

    /**
     * A song in a notification: from the Bluetooth button's app, from any app that looks like a Bluetooth app (while
     * the notification stays up), or from any app that marks it as playback. Its title is the song and its text the
     * artist; when the title is just the app's name, the text is the song. Status lines ("Connected to …") are skipped.
     */
    private fun songFrom(sbn: StatusBarNotification): NoteSong? {
        val ctx = appContext ?: return null
        val n = sbn.notification ?: return null
        val extras = n.extras ?: return null
        val pkg = sbn.packageName
        if (pkg == ctx.packageName || n.category == Notification.CATEGORY_CALL) return null
        if (!sourceKnown) {
            sourceKnown = true
            sourcePkg = Apps.bluetoothPackage(ctx)
        }
        val label = labels.getOrPut(pkg) { appLabel(ctx, pkg) }
        val media = extras.containsKey(Notification.EXTRA_MEDIA_SESSION) ||
            extras.getString(Notification.EXTRA_TEMPLATE)?.contains("MediaStyle") == true
        val accepted = pkg == sourcePkg || n.category == Notification.CATEGORY_TRANSPORT || media ||
            (sbn.isOngoing && Apps.looksBluetooth(pkg, label))
        if (!accepted) return null
        var title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val sub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        var artist = text.ifEmpty { sub }
        if (title.isEmpty() || title.equals(label, ignoreCase = true) || APP_NAME.matches(title)) {
            title = text
            artist = sub
        }
        if (title.isEmpty() || title.equals(label, ignoreCase = true)) return null
        if (CONNECTION.containsMatchIn(title) || CONNECTION.containsMatchIn(artist)) return null
        return NoteSong(sbn.key, pkg, title, artist, n.contentIntent, sbn.postTime)
    }

    private val CONNECTION = Regex("\\b(dis)?connect(ed|ing)?\\b|\\bpaired\\b", RegexOption.IGNORE_CASE)
    private val APP_NAME = Regex("(bt|bluetooth)( ?(music|audio|player))?", RegexOption.IGNORE_CASE)

    internal fun appLabel(ctx: Context, pkg: String): String? = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        null
    }

    /** Where the song shown comes from, in a word for the home screen: "Bluetooth", or the playing app's name. */
    fun sourceName(context: Context): String = when (via) {
        Via.CAST -> "Bluetooth"
        Via.NOTE -> note?.pkg?.let { appLabel(context, it) } ?: "Phone"
        Via.SESSION -> active?.packageName?.let { appLabel(context, it) } ?: "Music"
        null -> ""
    }

    /** Opens the app behind what's playing (the Bluetooth app, the radio, a player). False when nothing is playing. */
    fun openPlayingApp(context: Context): Boolean {
        val n = note
        if (via == Via.NOTE && n != null) {
            if (n.open != null && send(context, n.open)) return true
            return launchPackage(context, n.pkg)
        }
        if (via == Via.CAST) return Apps.open(context, Slot.BLUETOOTH)
        val c = active ?: return false
        c.sessionActivity?.let { if (send(context, it)) return true }
        return launchPackage(context, c.packageName)
    }

    private fun send(context: Context, intent: PendingIntent): Boolean = try {
        if (Build.VERSION.SDK_INT >= 34) {
            // Android 14+ only lets the player's screen open if we say so; we're in front, so we may.
            val options = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                .toBundle()
            intent.send(context, 0, null, null, null, null, options)
        } else {
            intent.send()
        }
        true
    } catch (e: Exception) {
        false
    }

    private fun launchPackage(context: Context, pkg: String): Boolean {
        val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return Apps.start(context, launch)
    }

    /** With a media session, ask it; without one, send the media keys a steering wheel would, which the playing app may take. */
    private fun sessionControls(): MediaController.TransportControls? =
        if (via == Via.NOTE || via == Via.CAST) null else active?.transportControls

    /**
     * Whether the buttons go to Topway's Bluetooth app over the MCU channel: its song shows, or no song shows and no
     * player has a session. Media keys never reach that app (seen on a Topway TW11 and on this unit, 2026-12-09).
     */
    private fun viaMcu(): Boolean = Mcu.ok && when (via) {
        Via.CAST -> Casts.song?.let { Casts.isBluetooth(it.action) } == true
        null -> active == null
        else -> false
    }

    fun playPause() {
        if (viaMcu()) {
            Mcu.control(Mcu.PLAY_PAUSE)
            return
        }
        val controls = sessionControls()
        when {
            // A broadcast song's state can be stale; the audio coming out is not. Toggling blind would send "play" to
            // a playing phone, and two quick ones skip a song.
            // Where Android never hears the phone's music, there is nothing to read: toggle.
            controls == null && via == Via.CAST && Casts.audioSeen ->
                mediaKey(if (Casts.musicActive()) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY)
            controls == null -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            active?.playbackState?.state == PlaybackState.STATE_PLAYING -> controls.pause()
            else -> controls.play()
        }
    }

    /** Play, never pause: the session whose song shows, else the play key (a session without a song may be the radio). */
    fun play() {
        val controls = if (via == Via.SESSION) active?.transportControls else null
        if (controls != null) controls.play() else mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
    }

    fun next() {
        if (viaMcu()) Mcu.control(Mcu.NEXT) else sessionControls()?.skipToNext() ?: mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
    }

    fun previous() {
        if (viaMcu()) Mcu.control(Mcu.PREVIOUS) else sessionControls()?.skipToPrevious() ?: mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
    }

    private fun mediaKey(code: Int) {
        val audio = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
}

/**
 * A Bluetooth app's media service: Android's own Bluetooth music (AVRCP) and some head-unit apps offer one, and any
 * app may connect to it and read the song, with no notification access. Dash connects to those of Bluetooth-looking
 * apps once and stays connected.
 */
object Browsers {
    private val browsers = LinkedHashMap<ComponentName, MediaBrowser>()
    private val connected = LinkedHashMap<ComponentName, MediaController>()
    private val status = LinkedHashMap<ComponentName, String>()
    private var started = false

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            MediaHub.changed()
        }
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            MediaHub.changed()
        }
    }

    fun controllers(): Collection<MediaController> = connected.values

    fun start(ctx: Context) {
        if (started) return
        started = true
        val pm = ctx.packageManager
        val bt = Apps.bluetoothPackage(ctx)
        val found = try {
            @Suppress("DEPRECATION")
            pm.queryIntentServices(Intent(MediaBrowserService.SERVICE_INTERFACE), 0)
        } catch (e: Exception) {
            emptyList()
        }
        for (info in found) {
            val s = info.serviceInfo ?: continue
            if (s.packageName == ctx.packageName) continue
            if (s.packageName != bt && !Apps.looksBluetooth(s.packageName, MediaHub.appLabel(ctx, s.packageName))) continue
            if (browsers.size >= 4) break
            val component = ComponentName(s.packageName, s.name)
            status[component] = "connecting"
            var browser: MediaBrowser? = null
            browser = MediaBrowser(ctx, component, object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() {
                    try {
                        val c = MediaController(ctx, browser!!.sessionToken)
                        c.registerCallback(callback, Handler(Looper.getMainLooper()))
                        connected[component] = c
                        status[component] = "connected"
                    } catch (e: Exception) {
                        status[component] = "connected, no session"
                    }
                    MediaHub.changed()
                }

                override fun onConnectionSuspended() {
                    connected.remove(component)?.unregisterCallback(callback)
                    status[component] = "dropped"
                    MediaHub.changed()
                }

                override fun onConnectionFailed() {
                    status[component] = "refused"
                }
            }, null)
            browsers[component] = browser
            try {
                browser.connect()
            } catch (e: Exception) {
                status[component] = "failed"
            }
        }
    }

    /** Each media service tried, as lines for the check screen. */
    fun lines(): List<String> = status.map { (component, state) ->
        val c = connected[component]
        "${component.flattenToShortString()}: $state" + (c?.let { ", " + MediaHub.describe(it).substringAfter(": ") } ?: "")
    }
}

/**
 * Most head-unit Bluetooth chips pass on only the song and artist, never the cover; Topway's MCU channel gives only
 * the title. This finds the cover online (Deezer first, then Apple) and remembers recent ones. With a title alone,
 * many songs share it ("Delam Tange" has at least five), so a cover and an artist are taken only when the services
 * point to one artist: both put the same artist first, or the one that answers knows that title by a single artist.
 */
object ArtLookup {
    var art: Bitmap? = null
        private set

    /** The artist found online for a song that came without one; null when unsure. */
    var artist: String? = null
        private set
    var onChange: (() -> Unit)? = null

    /** For the check screen: what the last lookup got from each service. */
    var status = "none yet"
        private set

    private class Found(val art: Bitmap?, val artist: String?)
    private class Hit(val title: String, val artist: String, val cover: String)
    private class Answer(val hits: List<Hit>?, val note: String)

    private var key: String? = null
    private val cache = object : LinkedHashMap<String, Found>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Found>?): Boolean = size > 24
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun clear() {
        key = null
        art = null
        artist = null
    }

    fun request(artist: String, title: String) {
        val k = "$artist|$title".lowercase()
        if (k == key) return
        key = k
        val cached = cache[k]
        if (cached != null) {
            art = cached.art
            this.artist = cached.artist
            return
        }
        art = null
        this.artist = null
        worker.execute {
            val notes = ArrayList<String>()
            val result = try {
                find(artist, title, notes)
            } catch (e: Exception) {
                notes += "failed: ${e.javaClass.simpleName}"
                null
            }
            main.post {
                status = "\"${title.take(40)}\"" + (if (artist.isBlank()) " (no artist)" else "") + ": " + notes.joinToString(" · ")
                if (result != null) cache[k] = result // nothing answered: try again on the next song change
                if (key == k) {
                    if (result == null) key = null
                    art = result?.art
                    this.artist = result?.artist
                    onChange?.invoke()
                }
            }
        }
    }

    /** Null when no service could be reached. */
    private fun find(artist: String, title: String, notes: MutableList<String>): Found? {
        val term = URLEncoder.encode("$artist $title".trim(), "UTF-8")
        val alone = artist.isBlank()
        val limit = if (alone) 5 else 1
        val deezer = ask("Deezer", "https://api.deezer.com/search?limit=$limit&q=$term") { json ->
            val data = json.optJSONArray("data") ?: return@ask emptyList()
            (0 until data.length()).mapNotNull { i ->
                val o = data.optJSONObject(i) ?: return@mapNotNull null
                Hit(o.optString("title"), o.optJSONObject("artist")?.optString("name").orEmpty(), o.optJSONObject("album")?.optString("cover_big").orEmpty())
            }
        }
        val needApple = alone || deezer.hits.isNullOrEmpty()
        val apple = if (!needApple) null else ask("Apple", "https://itunes.apple.com/search?media=music&entity=song&limit=$limit&term=$term") { json ->
            val results = json.optJSONArray("results") ?: return@ask emptyList()
            (0 until results.length()).mapNotNull { i ->
                val o = results.optJSONObject(i) ?: return@mapNotNull null
                Hit(o.optString("trackName"), o.optString("artistName"), o.optString("artworkUrl100").replace("100x100bb", "600x600bb"))
            }
        }
        if (alone) {
            notes += deezer.note + matches(deezer, title)
            notes += apple!!.note + matches(apple, title)
        } else {
            notes += deezer.note
            apple?.let { notes += it.note }
        }
        if (deezer.hits == null && (apple == null || apple.hits == null)) return null

        val pick: Hit? = if (!alone) {
            deezer.hits?.firstOrNull() ?: apple?.hits?.firstOrNull()
        } else {
            // Covers by other singers share famous titles too, so: both services' first song with this title by the
            // same artist; or, with one service, every song it has by this title by one artist.
            val dz = deezer.hits.orEmpty().filter { sameTitle(it.title, title) }
            val ap = apple!!.hits.orEmpty().filter { sameTitle(it.title, title) }
            val dzTop = dz.firstOrNull()
            val apTop = ap.firstOrNull()
            when {
                dzTop == null && apTop == null -> null.also { notes += "no song with this title" }
                dzTop != null && apTop != null ->
                    if (primary(dzTop.artist) == primary(apTop.artist)) {
                        if (dzTop.cover.isNotEmpty()) dzTop else Hit(dzTop.title, dzTop.artist, apTop.cover)
                    } else {
                        null.also { notes += "Deezer and Apple name different artists, so none shown" }
                    }
                else -> {
                    val only = dz.ifEmpty { ap }
                    if (only.map { primary(it.artist) }.distinct().size == 1) only.first()
                    else null.also { notes += "different artists have this title, so none shown" }
                }
            }
        }
        if (pick == null) return Found(null, null)
        val bytes = pick.cover.takeIf { it.isNotEmpty() }?.let { httpGet(it) }
        val bitmap = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        notes += if (bitmap != null) "cover found" else "no cover picture"
        return Found(bitmap, if (alone) pick.artist else null)
    }

    private fun matches(a: Answer, title: String): String {
        val hits = a.hits ?: return ""
        val by = hits.filter { sameTitle(it.title, title) }.map { it.artist }.distinct().take(3)
        return if (by.isEmpty()) "" else ", this title by " + by.joinToString(", ")
    }

    private fun ask(name: String, url: String, parse: (JSONObject) -> List<Hit>): Answer {
        val c = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return Answer(null, "$name: ${e.javaClass.simpleName}")
        }
        c.connectTimeout = 4000
        c.readTimeout = 6000
        return try {
            val code = c.responseCode
            if (code != 200) return Answer(null, "$name: HTTP $code")
            val hits = parse(JSONObject(String(c.inputStream.use { it.readBytes() }, Charsets.UTF_8)))
            Answer(hits, "$name: ${hits.size} found")
        } catch (e: Exception) {
            Answer(null, "$name: unreachable (${e.javaClass.simpleName})")
        } finally {
            c.disconnect()
        }
    }

    /** Titles alike once case, punctuation and a "(Remastered)"-like tail are set aside. */
    private fun sameTitle(a: String, b: String): Boolean {
        fun plain(s: String) = s.lowercase().replace(Regex("[(\\[].*?[)\\]]"), "").filter { it.isLetterOrDigit() }
        return plain(a).isNotEmpty() && plain(a) == plain(b)
    }

    /** The first-named artist, in plain letters: "Amir Tataloo & Hassan Baba" and "Amir Tataloo" are one. */
    private fun primary(artist: String): String =
        artist.split(Regex("&|,|\\bfeat\\.?|\\bft\\.?|\\bx\\b", RegexOption.IGNORE_CASE)).first()
            .lowercase().filter { it.isLetterOrDigit() }
}

/** A plain GET with short timeouts; null unless the server answers 200. Call it off the main thread. */
internal fun httpGet(url: String): ByteArray? {
    val c = URL(url).openConnection() as HttpURLConnection
    c.connectTimeout = 4000
    c.readTimeout = 6000
    return try {
        if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else null
    } finally {
        c.disconnect()
    }
}

/** The cover's main colour, made calm and readable on the dark card; null for black-and-white covers. */
object CoverColor {
    fun of(cover: Bitmap): Int? {
        val small = try {
            Bitmap.createScaledBitmap(cover, 24, 24, true)
        } catch (e: Exception) {
            return null
        }
        val weight = FloatArray(36)
        val satSum = FloatArray(36)
        val hsv = FloatArray(3)
        var counted = 0
        for (y in 0 until small.height) for (x in 0 until small.width) {
            Color.colorToHSV(small.getPixel(x, y), hsv)
            val s = hsv[1]
            val v = hsv[2]
            if (s < 0.25f || v < 0.2f) continue
            val w = s * v
            val bucket = (hsv[0] / 10f).toInt().coerceIn(0, 35)
            weight[bucket] += w
            satSum[bucket] += s * w
            counted++
        }
        if (small !== cover) small.recycle()
        if (counted < 40) return null // mostly grey, black or white: keep the champagne accent
        // The strongest hue, counting its neighbours so a gradient isn't split in two.
        var best = 0
        var bestScore = -1f
        for (i in 0 until 36) {
            val score = weight[(i + 35) % 36] * 0.5f + weight[i] + weight[(i + 1) % 36] * 0.5f
            if (score > bestScore) {
                bestScore = score
                best = i
            }
        }
        val hue = best * 10f + 5f
        val blue = hue in 200f..280f // blues read darker, so lift them
        val sat = (satSum[best] / weight[best].coerceAtLeast(0.001f)).coerceIn(0.3f, if (blue) 0.5f else 0.65f)
        return Color.HSVToColor(floatArrayOf(hue, sat, if (blue) 0.97f else 0.9f))
    }
}
