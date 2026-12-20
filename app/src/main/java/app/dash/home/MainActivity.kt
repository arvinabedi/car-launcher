package app.dash.home

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.format.DateFormat
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import java.util.Calendar

/**
 * The home screen. Nothing runs while another app is in front: the clock, GPS and
 * screen updates stop in onPause and start again in onResume.
 */
class MainActivity : Activity(), HomeUi.Actions {
    private lateinit var frame: FrameLayout
    private var ui: HomeUi? = null
    private var drawer: AppDrawer? = null
    private var autoLog: AutoDebug? = null
    private lateinit var speed: SpeedSource
    private val handler = Handler(Looper.getMainLooper())
    private var askedLocation = false
    private var askedMic = false
    private var resumed = false

    // The start-up moment plays when the unit boots, or when the screen wakes after a minute or more off
    // (most head units sleep with the ignition rather than power down).
    private var introPending = false
    private var screenOffAt = 0L
    private val raiseCurtain = Runnable {
        // A minute off: darken now, while the screen is still off, so it wakes to the dark rather than the old frame.
        if (getSystemService(PowerManager::class.java)?.isInteractive == false) ui?.raiseCurtain()
    }
    private val dropIntro = Runnable {
        // The screen woke on another app: no start-up moment when Dash comes up later.
        if (introPending) {
            introPending = false
            ui?.lowerCurtain()
        }
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOffAt = SystemClock.elapsedRealtime()
                    handler.removeCallbacks(raiseCurtain)
                    handler.postDelayed(raiseCurtain, LONG_OFF_MS)
                }
                Intent.ACTION_SCREEN_ON -> {
                    handler.removeCallbacks(raiseCurtain)
                    if (screenOffAt > 0L && SystemClock.elapsedRealtime() - screenOffAt >= LONG_OFF_MS) {
                        introPending = true
                        AutoPlay.arm(this@MainActivity)
                        if (resumed) {
                            playIntro()
                        } else {
                            ui?.raiseCurtain()
                            handler.removeCallbacks(dropIntro)
                            handler.postDelayed(dropIntro, 1500L)
                        }
                    }
                    screenOffAt = 0L
                }
            }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            ui?.tick(Calendar.getInstance(), DateFormat.is24HourFormat(this@MainActivity))
            Weather.refresh(Place.lat, Place.lon) // returns at once unless 30 minutes have passed
            handler.postDelayed(this, 1010L - System.currentTimeMillis() % 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Fonts.load(this)
        Place.load(this)
        Trip.load(this)
        speed = SpeedSource(this, onChange = { kmh -> ui?.setSpeed(kmh) }, onLocation = { loc -> onFix(loc) })
        MediaHub.onChange = { showMedia() }
        ArtLookup.onChange = { showMedia() }
        Weather.onChange = { ui?.setWeather(Weather.text) }
        Calls.onChange = { showMedia() }
        Lights.onChange = { ui?.placeChanged(); AutoLink.checkNight() }
        AutoLog.init(this)
        AutoLink.init(this)
        AutoLink.onNotice = { ui?.notice(it) }
        AutoLink.onState = { ui?.setAutoState(it); showMedia() }
        AutoLink.onSong = { showMedia() }
        frame = object : FrameLayout(this) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (w > 0 && h > 0) post { build(w, h) }
            }
        }
        setContentView(frame)
        if (!bootIntroDone && SystemClock.elapsedRealtime() < BOOT_WINDOW_MS) {
            bootIntroDone = true
            introPending = true
            AutoPlay.arm(this)
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(screen, filter)
    }

    override fun onDestroy() {
        super.onDestroy()
        unregisterReceiver(screen)
        handler.removeCallbacks(raiseCurtain)
        handler.removeCallbacks(dropIntro)
    }

    private fun build(w: Int, h: Int) {
        closeDrawer()
        closeAutoLog()
        frame.removeAllViews()
        val home = HomeUi(this, w, h, this)
        ui = home
        if (introPending) home.raiseCurtain() // the first frame is already dark
        frame.addView(home.root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        home.setSpeed(speed.kmh)
        home.setWeather(Weather.text)
        showMedia()
        home.tick(Calendar.getInstance(), DateFormat.is24HourFormat(this))
        if (introPending && resumed) playIntro()
    }

    private fun playIntro() {
        val home = ui ?: return // build() plays it once the screen has its size
        introPending = false
        handler.removeCallbacks(dropIntro)
        home.intro()
    }

    private fun onFix(loc: android.location.Location) {
        if (Place.update(this, loc)) ui?.placeChanged()
        Trip.onFix(loc)
        ui?.updateTrip()
    }

    private fun showMedia() {
        // Android Auto's song first: it comes with the artist and the cover.
        // While it is connected it is the only music path: the Bluetooth title never shows through.
        if (AutoLink.isOn) ui?.setNowPlaying(AutoLink.song, true, null) else ui?.setNowPlaying(MediaHub.now, MediaHub.access, ArtLookup.art)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (introPending) playIntro()
        hideSystemBars()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        MediaHub.refresh(this)
        Casts.setFront(true)
        AutoLink.dashResumed(this)
        showMedia()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            speed.lastKnown()?.let { if (Place.update(this, it)) ui?.placeChanged() }
            speed.start()
        } else if (!askedLocation) {
            askedLocation = true
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        }
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        Casts.setFront(false)
        handler.removeCallbacks(ticker)
        speed.stop()
        Trip.save(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Back from Android Auto: nothing to close.
        if (intent.getBooleanExtra(EXTRA_QUIET, false)) return
        // Pressing Home on the home screen closes the log or the app list, then the speed alert, then the drive view.
        if (autoLog != null) closeAutoLog() else if (drawer != null) closeDrawer() else ui?.closeOverlay()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // The home screen itself never closes.
        if (autoLog != null) closeAutoLog() else if (drawer != null) closeDrawer() else ui?.closeOverlay()
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        }
    }

    override fun openSlot(slot: Slot) {
        if (!Apps.open(this, slot)) chooseFor(slot)
    }

    override fun chooseFor(slot: Slot) = showDrawer(slot)

    override fun openDrawer() = showDrawer(null)

    override fun openSettings() {
        Apps.start(this, Intent(Settings.ACTION_SETTINGS))
    }

    override fun openAndroidAuto() {
        // Asked once: the microphone, for "Hey Google" and voice replies through the car.
        if (!askedMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askedMic = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
            return
        }
        AutoLink.open(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2) AutoLink.open(this) // with or without the microphone
    }

    private fun openWifi() {
        if (!Apps.start(this, Intent(Settings.ACTION_WIFI_SETTINGS))) openSettings()
    }

    override fun openAutoLog() {
        closeAutoLog()
        val home = ui ?: return
        val d = AutoDebug(this, home.scale, onConnect = { AutoLink.open(this) }, onWifi = { openWifi() }, onClose = { closeAutoLog() })
        autoLog = d
        frame.addView(d.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun closeAutoLog() {
        autoLog?.let {
            frame.removeView(it.view)
            it.dispose()
        }
        autoLog = null
    }

    override fun openHomeSettings() {
        if (!Apps.start(this, Intent(Settings.ACTION_HOME_SETTINGS))) openSettings()
    }

    /** Notification access, by whichever page this unit's Settings has; app info as the last resort. */
    override fun openMusicAccess() {
        val listener = ComponentName(this, MediaListener::class.java).flattenToString()
        val pages = ArrayList<Intent>()
        pages.add(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        if (Build.VERSION.SDK_INT >= 30) {
            pages.add(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, listener))
        }
        if (pages.none { Apps.start(this, it) }) openAppInfo()
    }

    /** Dash's app info: on Android 13+ its ⋮ menu has "Allow restricted settings" for apps installed from a file. */
    override fun openAppInfo() {
        if (!Apps.start(this, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))) openSettings()
    }

    private fun showDrawer(slot: Slot?) {
        closeDrawer()
        val home = ui ?: return
        val d = AppDrawer(this, home.scale, slot, onPick = { app ->
            closeDrawer()
            if (slot != null) Apps.assign(this, slot, app.component)
            Apps.launch(this, app.component)
        }, onClose = { closeDrawer() })
        drawer = d
        frame.addView(d.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun closeDrawer() {
        drawer?.let {
            frame.removeView(it.view)
            it.dispose()
        }
        drawer = null
    }

    companion object {
        /** Set when Android Auto hands the screen back: Dash comes forward without closing anything. */
        const val EXTRA_QUIET = "quiet"
        private const val LONG_OFF_MS = 60_000L
        private const val BOOT_WINDOW_MS = 10 * 60_000L
        private var bootIntroDone = false // once per process, so the activity coming back doesn't replay it
    }
}
