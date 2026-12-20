package app.dash.home.auto

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import app.dash.home.MainActivity
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Android Auto's picture, full screen. The phone draws its screen inside margins chosen so that the drawn part
 * has this screen's shape; the margins fall just outside the screen, so the picture fills it with no bars.
 * Touches go back to the phone in the picture's own pixels. Back goes to Dash and the session keeps running.
 */
class AutoActivity : Activity(), SurfaceHolder.Callback {

    companion object {
        const val RETURN_FLAG = "auto-return"
        @Volatile private var current: AutoActivity? = null

        fun show(ctx: Context) {
            ctx.startActivity(Intent(ctx, AutoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        fun close() {
            current?.let { it.runOnUiThread { it.finish() } }
        }

        /** The exit icon inside Android Auto: Dash comes to the front, the session keeps running. */
        fun toDash() {
            current?.let { a -> a.runOnUiThread { a.goToDash() } }
        }
    }

    private lateinit var frame: FrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var status: TextView
    private var scale = 1f

    private val watch = object : Runnable {
        override fun run() {
            val s = AutoService.session
            if (s == null) {
                finish()
                return
            }
            status.visibility = if (s.framesShown > 0) View.GONE else View.VISIBLE
            frame.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        frame = object : FrameLayout(this) {
            override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                super.onSizeChanged(w, h, oldw, oldh)
                if (w > 0 && h > 0) post { place(w, h) }
            }
        }
        frame.setBackgroundColor(Color.BLACK)
        surface = SurfaceView(this)
        surface.holder.addCallback(this)
        @Suppress("ClickableViewAccessibility")
        surface.setOnTouchListener { _, e -> touch(e); true }
        frame.addView(surface, FrameLayout.LayoutParams(1, 1))
        status = TextView(this).apply {
            setTextColor(0xFFEDEEF0.toInt())
            textSize = 22f
            text = "Waiting for Android Auto's picture…"
            gravity = Gravity.CENTER
        }
        frame.addView(status, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(frame)
    }

    /** Scales the whole video so its drawn area exactly covers the screen; the margins end up off screen. */
    private fun place(w: Int, h: Int) {
        val s = AutoService.session ?: return
        val v = s.video
        scale = max(w.toFloat() / v.uiWidth, h.toFloat() / v.uiHeight)
        val lp = FrameLayout.LayoutParams((v.width * scale).roundToInt(), (v.height * scale).roundToInt())
        lp.leftMargin = ((w - v.width * scale) / 2).roundToInt()
        lp.topMargin = ((h - v.height * scale) / 2).roundToInt()
        surface.layoutParams = lp
    }

    private fun touch(e: MotionEvent) {
        val s = AutoService.session ?: return
        s.touch(e, scale)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        AutoService.session?.attachSurface(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        AutoService.session?.detachSurface()
    }

    override fun onStart() {
        super.onStart()
        frame.post(watch)
    }

    private var userLeft = false

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        userLeft = true
    }

    override fun onStop() {
        super.onStop()
        frame.removeCallbacks(watch)
        if (!userLeft && !isFinishing && AutoService.session != null) {
            // Covered by something the driver did not start (the reverse camera, a call): Dash returns here after it.
            try { java.io.File(filesDir, RETURN_FLAG).writeText("1") } catch (e: Exception) { }
            app.dash.home.AutoLog.line("auto: picture covered by something else")
        }
    }

    override fun onResume() {
        super.onResume()
        userLeft = false
        java.io.File(filesDir, RETURN_FLAG).delete()
        hideBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideBars()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // The unit's back button works inside Android Auto; Home goes to Dash.
        AutoService.session?.key(android.view.KeyEvent.KEYCODE_BACK) ?: goToDash()
    }

    /** To Dash; Android Auto keeps playing behind it. */
    private fun goToDash() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_QUIET, true))
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    private fun hideBars() {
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
}
