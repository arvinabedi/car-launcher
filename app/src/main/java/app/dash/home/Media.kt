package app.dash.home

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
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
        MediaHub.refresh(this)
        MediaHub.songSourceChanged()
        MediaHub.onNotifications(this, try { activeNotifications } catch (e: Exception) { null })
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        MediaHub.onNotifications(this, null)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) = MediaHub.onNotificationPosted(this, sbn)

    override fun onNotificationRemoved(sbn: StatusBarNotification) = MediaHub.onNotificationRemoved(sbn)
}

/**
 * Follows whichever app is playing (the Bluetooth app, a music player, the radio) through Android's media sessions.
 * When no app shares a song that way, it falls back to the song the Bluetooth app shows in its notification.
 */
object MediaHub {
    var access = false
        private set
    var now: NowPlaying? = null
        private set
    var onChange: (() -> Unit)? = null

    private var appContext: Context? = null
    private var manager: MediaSessionManager? = null
    private var controller: MediaController? = null
    private var watching = false
    private val main = Handler(Looper.getMainLooper())

    /** A song read from a notification: shown only while no media session has one. */
    private class NoteSong(val key: String, val pkg: String, val title: String, val artist: String, val open: PendingIntent?, val posted: Long)
    private var note: NoteSong? = null
    private var usingNote = false
    private var sourceKnown = false
    private var sourcePkg: String? = null
    private var sourceLabel: String? = null

    private val callback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish()
        override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
        override fun onSessionDestroyed() = rescan()
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        pick(list ?: emptyList())
    }

    fun refresh(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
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
            pick(m.getActiveSessions(component))
        } catch (e: SecurityException) {
            access = false
            drop()
        }
    }

    private fun pick(list: List<MediaController>) {
        val best = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: list.firstOrNull()
        if (best?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(callback)
            controller = best
            best?.registerCallback(callback, main)
        }
        publish()
    }

    private fun drop() {
        controller?.unregisterCallback(callback)
        controller = null
        note = null
        usingNote = false
        now = null
        ArtLookup.clear()
        onChange?.invoke()
    }

    private fun publish() {
        val session = fromSession()
        val n = note
        val np = session ?: n?.let { NowPlaying(it.title, it.artist, null, true, 0L, 0L, 0L, 1f) }
        usingNote = session == null && n != null
        now = np
        if (np != null && np.art == null) ArtLookup.request(np.artist, np.title) else ArtLookup.clear()
        onChange?.invoke()
    }

    private fun fromSession(): NowPlaying? {
        val c = controller ?: return null
        val md = c.metadata ?: return null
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
     * A song in a notification from the Bluetooth app (or any app that marks it as playback).
     * Its title is the song and its text the artist; the app's own status lines ("Connected to …") are skipped.
     */
    private fun songFrom(sbn: StatusBarNotification): NoteSong? {
        val ctx = appContext ?: return null
        val n = sbn.notification ?: return null
        val extras = n.extras ?: return null
        if (sbn.packageName == ctx.packageName || n.category == Notification.CATEGORY_CALL) return null
        if (extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return null // its media session already covers it
        if (!sourceKnown) {
            sourceKnown = true
            sourcePkg = Apps.bluetoothPackage(ctx)
            sourceLabel = sourcePkg?.let { appLabel(ctx, it) }
        }
        val label = when {
            sbn.packageName == sourcePkg -> sourceLabel
            n.category == Notification.CATEGORY_TRANSPORT -> appLabel(ctx, sbn.packageName)
            else -> return null
        }
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val artist = (extras.getCharSequence(Notification.EXTRA_TEXT) ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
            ?.toString()?.trim().orEmpty()
        if (title.isEmpty() || title.equals(label, ignoreCase = true)) return null
        if (CONNECTION.containsMatchIn(title) || CONNECTION.containsMatchIn(artist)) return null
        return NoteSong(sbn.key, sbn.packageName, title, artist, n.contentIntent, sbn.postTime)
    }

    private val CONNECTION = Regex("\\b(dis)?connect(ed|ing)?\\b|\\bpaired\\b", RegexOption.IGNORE_CASE)

    private fun appLabel(ctx: Context, pkg: String): String? = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: Exception) {
        null
    }

    /** Opens the app behind what's playing (the Bluetooth app, the radio, a player). False when nothing is playing. */
    fun openPlayingApp(context: Context): Boolean {
        val n = note
        if (usingNote && n != null) {
            if (n.open != null && send(context, n.open)) return true
            return launchPackage(context, n.pkg)
        }
        val c = controller ?: return false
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
    private fun sessionControls(): MediaController.TransportControls? = if (usingNote) null else controller?.transportControls

    fun playPause() {
        val controls = sessionControls()
        when {
            controls == null -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            controller?.playbackState?.state == PlaybackState.STATE_PLAYING -> controls.pause()
            else -> controls.play()
        }
    }

    fun next() {
        sessionControls()?.skipToNext() ?: mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
    }

    fun previous() {
        sessionControls()?.skipToPrevious() ?: mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
    }

    private fun mediaKey(code: Int) {
        val audio = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
}

/**
 * Most head-unit Bluetooth chips pass on only the song and artist, never the cover.
 * This finds the cover online from those two (Deezer first, then Apple), and remembers recent ones.
 */
object ArtLookup {
    var art: Bitmap? = null
        private set
    var onChange: (() -> Unit)? = null

    private var key: String? = null
    private val cache = object : LinkedHashMap<String, Bitmap?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap?>?): Boolean = size > 24
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun clear() {
        key = null
        art = null
    }

    fun request(artist: String, title: String) {
        val k = "$artist|$title".lowercase()
        if (k == key) return
        key = k
        if (cache.containsKey(k)) {
            art = cache[k]
            return
        }
        art = null
        worker.execute {
            var found: Bitmap? = null
            var reached = true
            try {
                found = find(artist, title)
            } catch (e: Exception) {
                reached = false // offline: try again on the next song change
            }
            main.post {
                if (reached) cache[k] = found
                if (key == k) {
                    if (!reached) key = null
                    art = found
                    onChange?.invoke()
                }
            }
        }
    }

    private fun find(artist: String, title: String): Bitmap? {
        val term = URLEncoder.encode("$artist $title".trim(), "UTF-8")
        var url = httpGet("https://api.deezer.com/search?limit=1&q=$term")
            ?.let { JSONObject(String(it, Charsets.UTF_8)) }
            ?.optJSONArray("data")?.optJSONObject(0)?.optJSONObject("album")?.optString("cover_big")
            .orEmpty()
        if (url.isEmpty()) {
            url = httpGet("https://itunes.apple.com/search?media=music&entity=song&limit=1&term=$term")
                ?.let { JSONObject(String(it, Charsets.UTF_8)) }
                ?.optJSONArray("results")?.optJSONObject(0)?.optString("artworkUrl100")
                .orEmpty()
                .replace("100x100bb", "600x600bb")
        }
        if (url.isEmpty()) return null
        val bytes = httpGet(url) ?: return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }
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
