package app.dash.home

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Android Auto's log screen, opened by holding the Android Auto button: what the car sees of the phone,
 * the session's live numbers and its last lines, in type large enough to photograph. Refreshes every second.
 */
class AutoDebug(
    private val ctx: Context,
    private val scale: Float,
    private val onConnect: () -> Unit,
    private val onWifi: () -> Unit,
    onClose: () -> Unit,
) {
    private fun u(v: Int): Int = max(1, (v * scale).roundToInt())

    private val match = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
    private val mono = Typeface.MONOSPACE

    val view = FrameLayout(ctx)
    private val stats = ctx.label(u(17).toFloat(), Palette.INK, mono).apply { setSingleLine(false); ellipsize = null }
    private val log = ctx.label(u(15).toFloat(), Palette.INK, mono).apply { setSingleLine(false); ellipsize = null }
    private val scroll = ScrollView(ctx)
    private lateinit var touchPill: TextView
    private lateinit var videoPill: TextView
    private val videoSwitch = java.io.File(ctx.filesDir, app.dash.home.auto.AaSession.VIDEO_SWITCH)

    // The lighter picture for a struggling unit or weak Wi-Fi; used from the next connection.
    private fun videoLabel() = if (videoSwitch.exists()) "480p" else "720p"

    private fun switchVideo() {
        if (videoSwitch.exists()) videoSwitch.delete() else videoSwitch.createNewFile()
        videoPill.text = videoLabel()
        AutoLog.line("dash: video ${videoLabel()} from the next connection")
    }
    private val touchSwitch = java.io.File(ctx.filesDir, app.dash.home.auto.AaSession.TOUCH_SWITCH)

    // If taps land off by a margin, this sends them in whole-video pixels instead; takes effect at once.
    private fun touchLabel() = if (touchSwitch.exists()) "Touch B" else "Touch A"

    private fun switchTouch() {
        if (touchSwitch.exists()) touchSwitch.delete() else touchSwitch.createNewFile()
        touchPill.text = touchLabel()
        AutoLog.line("dash: touch now ${touchLabel()}")
    }
    private var disposed = false

    private val refresh = object : Runnable {
        override fun run() {
            if (disposed) return
            show()
            view.postDelayed(this, 1000)
        }
    }

    init {
        view.setBackgroundColor(Palette.DRAWER_BG)
        view.isClickable = true
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(40), u(22), u(40), u(16))
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        header.addView(ctx.label(u(30).toFloat(), Palette.INK, Fonts.light).apply { text = "Android Auto log" }, LinearLayout.LayoutParams(0, wrap, 1f))
        header.addView(pill("Connect") { onConnect() }, LinearLayout.LayoutParams(wrap, u(56)))
        header.addView(pill("Wi-Fi") { onWifi() }, LinearLayout.LayoutParams(wrap, u(56)).apply { leftMargin = u(10) })
        header.addView(pill("Clear") { AutoLog.clear(); show() }, LinearLayout.LayoutParams(wrap, u(56)).apply { leftMargin = u(10) })
        videoPill = pill(videoLabel()) { switchVideo() }
        header.addView(videoPill, LinearLayout.LayoutParams(wrap, u(56)).apply { leftMargin = u(10) })
        touchPill = pill(touchLabel()) { switchTouch() }
        header.addView(touchPill, LinearLayout.LayoutParams(wrap, u(56)).apply { leftMargin = u(10) })
        val close = FrameLayout(ctx).apply {
            background = ripple(oval(Palette.WHITE))
            isClickable = true
            contentDescription = "Close"
            setOnClickListener { onClose() }
            addView(ctx.tintedIcon(R.drawable.ic_close, Palette.INK), FrameLayout.LayoutParams(u(28), u(28), Gravity.CENTER))
        }
        header.addView(close, LinearLayout.LayoutParams(u(56), u(56)).apply { leftMargin = u(10) })
        col.addView(header, LinearLayout.LayoutParams(match, wrap))

        col.addView(stats, LinearLayout.LayoutParams(match, wrap).apply { topMargin = u(12) })
        col.addView(View(ctx).apply { setBackgroundColor(Palette.HAIR) }, LinearLayout.LayoutParams(match, u(1)).apply { topMargin = u(10); bottomMargin = u(8) })
        log.setLineSpacing(0f, 1.05f)
        scroll.addView(log, FrameLayout.LayoutParams(match, wrap))
        col.addView(scroll, LinearLayout.LayoutParams(match, 0, 1f))
        view.addView(col, FrameLayout.LayoutParams(match, match))
        view.post(refresh)
    }

    private fun pill(text: String, onTap: () -> Unit): TextView =
        ctx.label(u(18).toFloat(), Palette.INK, Fonts.regular).apply {
            this.text = text
            gravity = Gravity.CENTER
            setPadding(u(22), 0, u(22), 0)
            background = roundRect(0x17FFFFFF, u(28).toFloat())
            foreground = ripple(roundRect(Palette.WHITE, u(28).toFloat()))
            isClickable = true
            setOnClickListener { onTap() }
        }

    private fun show() {
        val wifi = PhoneWifi.ssid(ctx) ?: "(name hidden or none)"
        val ip = PhoneWifi.phoneIp(ctx) ?: "none"
        stats.text = (listOf("wifi: $wifi   phone: $ip") + AutoLog.readStats()).joinToString("\n")
        val atEnd = scroll.scrollY + scroll.height >= log.height - u(24)
        log.text = AutoLog.tail(80).joinToString("\n").ifEmpty { "Nothing yet. Tap Connect." }
        if (atEnd) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    fun dispose() {
        disposed = true
        view.removeCallbacks(refresh)
    }
}
