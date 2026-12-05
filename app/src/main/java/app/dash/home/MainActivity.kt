package app.dash.home

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
    private lateinit var speed: SpeedSource
    private val handler = Handler(Looper.getMainLooper())
    private var askedLocation = false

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
        frame = object : FrameLayout(this) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (w > 0 && h > 0) post { build(w, h) }
            }
        }
        setContentView(frame)
    }

    private fun build(w: Int, h: Int) {
        closeDrawer()
        frame.removeAllViews()
        val home = HomeUi(this, w, h, this)
        ui = home
        frame.addView(home.root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        home.setSpeed(speed.kmh)
        home.setWeather(Weather.text)
        showMedia()
        home.tick(Calendar.getInstance(), DateFormat.is24HourFormat(this))
    }

    private fun onFix(loc: android.location.Location) {
        if (Place.update(this, loc)) ui?.placeChanged()
        Trip.onFix(loc)
        ui?.updateTrip()
    }

    private fun showMedia() {
        ui?.setNowPlaying(MediaHub.now, MediaHub.access, ArtLookup.art)
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        MediaHub.refresh(this)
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
        // Pressing Home on the home screen closes the app list, then the drive view.
        if (drawer != null) closeDrawer() else ui?.closeDrive()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // The home screen itself never closes.
        if (drawer != null) closeDrawer() else ui?.closeDrive()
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

    override fun openHomeSettings() {
        if (!Apps.start(this, Intent(Settings.ACTION_HOME_SETTINGS))) openSettings()
    }

    override fun openMusicAccess() {
        Apps.start(this, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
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
}
