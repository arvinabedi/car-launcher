package app.dash.home

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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

/** Android needs this service to exist (and be allowed under Notification access) before an app may read what's playing. */
class MediaListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        MediaHub.refresh(this)
    }
}

/** Follows whichever app is playing (the Bluetooth app, a music player, the radio) through Android's media sessions. */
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
        now = null
        ArtLookup.clear()
        onChange?.invoke()
    }

    private fun publish() {
        val c = controller
        val md = c?.metadata
        if (c == null || md == null) {
            now = null
            ArtLookup.clear()
            onChange?.invoke()
            return
        }
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: ""
        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: ""
        val art = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val state = c.playbackState
        now = NowPlaying(
            title = title,
            artist = artist,
            art = art,
            playing = state?.state == PlaybackState.STATE_PLAYING,
            durationMs = md.getLong(MediaMetadata.METADATA_KEY_DURATION),
            positionMs = state?.position ?: 0L,
            updatedAt = state?.lastPositionUpdateTime ?: 0L,
            speed = state?.playbackSpeed ?: 1f,
        )
        if (art == null && title.isNotBlank()) ArtLookup.request(artist, title) else ArtLookup.clear()
        onChange?.invoke()
    }

    /** Opens the app behind what's playing (the Bluetooth app, the radio, a player). False when nothing is playing. */
    fun openPlayingApp(context: Context): Boolean {
        val c = controller ?: return false
        try {
            c.sessionActivity?.let {
                if (Build.VERSION.SDK_INT >= 34) {
                    // Android 14+ only lets the player's screen open if we say so; we're in front, so we may.
                    val options = ActivityOptions.makeBasic()
                        .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                        .toBundle()
                    it.send(context, 0, null, null, null, null, options)
                } else {
                    it.send()
                }
                return true
            }
        } catch (e: Exception) {
            // fall through to the app's own launch intent
        }
        val launch = context.packageManager.getLaunchIntentForPackage(c.packageName) ?: return false
        return Apps.start(context, launch)
    }

    fun playPause() {
        val c = controller ?: return
        if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause() else c.transportControls.play()
    }

    fun next() {
        controller?.transportControls?.skipToNext()
    }

    fun previous() {
        controller?.transportControls?.skipToPrevious()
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
        var url = fetch("https://api.deezer.com/search?limit=1&q=$term")
            ?.let { JSONObject(String(it, Charsets.UTF_8)) }
            ?.optJSONArray("data")?.optJSONObject(0)?.optJSONObject("album")?.optString("cover_big")
            .orEmpty()
        if (url.isEmpty()) {
            url = fetch("https://itunes.apple.com/search?media=music&entity=song&limit=1&term=$term")
                ?.let { JSONObject(String(it, Charsets.UTF_8)) }
                ?.optJSONArray("results")?.optJSONObject(0)?.optString("artworkUrl100")
                .orEmpty()
                .replace("100x100bb", "600x600bb")
        }
        if (url.isEmpty()) return null
        val bytes = fetch(url) ?: return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private fun fetch(url: String): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 6000
        return try {
            if (c.responseCode == 200) c.inputStream.use { it.readBytes() } else null
        } finally {
            c.disconnect()
        }
    }
}
