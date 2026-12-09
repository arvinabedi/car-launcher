package app.dash.home

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.Random
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The v3 home screen, built in code from the design's 1280x720 measurements.
 * Every size is scaled to the real screen, so it fits a 1024x600 unit as well as a wide 1920x720 one.
 */
class HomeUi(private val ctx: Context, width: Int, height: Int, private val actions: Actions) {

    interface Actions {
        fun openSlot(slot: Slot)
        fun chooseFor(slot: Slot)
        fun openDrawer()
        fun openSettings()
        fun openHomeSettings()
        fun openMusicAccess()
        fun openAppInfo()
    }

    val scale = min(width / 1280f, height / 720f)
    private fun u(v: Int): Int = if (v == 0) 0 else max(1, (v * scale).roundToInt())
    private fun px(v: Int): Float = v * scale

    private val match = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
    private fun ll(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
    private fun gap(w: Int, h: Int, weight: Float = 0f) = View(ctx).apply { layoutParams = ll(w, h, weight) }
    private fun row() = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
    private fun column() = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private fun text(size: Int, color: Int, face: android.graphics.Typeface, spacing: Float = 0f, tabular: Boolean = false) =
        ctx.label(px(size), color, face, spacing, tabular)

    val root = FrameLayout(ctx)
    private val hills = SceneView(ctx)
    private val streak = StreakView(ctx)
    private val content = column()
    private val drive = FrameLayout(ctx)
    private val nightDim = View(ctx).apply { setBackgroundColor(Palette.NIGHT_DIM); visibility = View.GONE }
    private val picker = FrameLayout(ctx)
    private val curtain = View(ctx).apply { setBackgroundColor(Palette.CURTAIN); visibility = View.GONE }
    private val glow = GlowView(ctx).apply { alpha = 0f }
    private lateinit var leftCol: View
    private lateinit var rightCol: View
    private lateinit var dockView: View

    private val date = text(16, Palette.MUTED, Fonts.semi, 0.28f)
    private val weather = text(16, Palette.MUTED, Fonts.semi, 0.28f)
    private val time = text(248, Palette.INK, Fonts.thin, -0.04f, tabular = true)
    private val ampm = text(26, Palette.MUTED, Fonts.semi, 0.12f)
    private val secBar = BarView(ctx, Palette.HAIR, Palette.ACCENT)
    private val secs = text(15, Palette.MUTED, Fonts.semi, 0.06f, tabular = true)
    private val tripLine = text(16, Palette.MUTED, Fonts.semi, 0.28f, tabular = true)
    private val speed = text(96, Palette.INK, Fonts.extraLight, -0.03f, tabular = true)
    private val speedBar = BarView(ctx, Palette.HAIR, Palette.ACCENT)

    private val art = ImageView(ctx)
    private val artIcon = ctx.tintedIcon(R.drawable.ic_music, Palette.MUTED)
    private val npLabel = text(14, Palette.ACCENT, Fonts.semi, 0.22f)
    private val npTitle = text(34, Palette.INK, Fonts.medium, -0.005f)
    private val npArtist = text(20, Palette.ON_ART, Fonts.regular)
    private val placeholder = FrameLayout(ctx)
    private val artScrim = View(ctx).apply {
        // Clear over the top of the cover, darkening under the song so white text reads on any cover.
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0x00000000, 0x4D000000, 0xC7000000.toInt(), 0xF2000000.toInt()))
    }
    private val check = FrameLayout(ctx)
    private val checkText = text(16, Palette.INK, Fonts.regular).apply {
        setSingleLine(false)
        maxLines = Int.MAX_VALUE
        ellipsize = null
        setLineSpacing(0f, 1.25f)
    }
    private val npBar = BarView(ctx, Palette.HAIR, Palette.ACCENT)
    private lateinit var playButton: FrameLayout
    private lateinit var playIcon: ImageView

    private val driveClock = text(40, Palette.INK, Fonts.light, 0f, tabular = true)
    private val driveSpeed = text(400, Palette.INK, Fonts.thin, -0.04f, tabular = true)
    private val driveInfo = text(16, Palette.MUTED, Fonts.semi, 0.28f, tabular = true)
    private val driveBar = BarView(ctx, Palette.HAIR, Palette.ACCENT)

    private val dateFormat = SimpleDateFormat("EEEE  d MMMM", Locale.getDefault())
    private var lastClockKey = -1
    private var current: NowPlaying? = null
    private var shownArt: Bitmap? = null
    private var playing: Boolean? = null
    private var accent = Palette.ACCENT
    private var shownAccent = Palette.ACCENT
    private var accentAnim: ValueAnimator? = null
    private val rnd = Random()
    private var nextShot = 0L
    private var glowOn = false
    private var limit = ctx.dashPrefs().getInt("speed_limit", 120) // km/h, 120 until changed; 0 = no alert
    private var kmh: Int? = null
    private var over = false
    private var alertLevel = 0f
    private var alertAnim: ValueAnimator? = null
    private val chips = ArrayList<Pair<Int, TextView>>()

    init {
        root.addView(hills, FrameLayout.LayoutParams(match, match))
        root.addView(streak, FrameLayout.LayoutParams(match, match))
        content.setPadding(u(48), u(40), u(48), u(16))
        // The cover glow spills past the music card, into the gaps and the padding.
        content.clipChildren = false
        content.clipToPadding = false
        root.addView(content, FrameLayout.LayoutParams(match, match))

        val main = row().apply { clipChildren = false }
        content.addView(main, ll(match, 0, 1f))
        content.addView(gap(match, u(28)))
        dockView = buildDock()
        content.addView(dockView, ll(match, u(92)))

        leftCol = buildLeft()
        main.addView(leftCol, ll(0, match, 1f))
        main.addView(gap(u(48), match))
        rightCol = buildRight()
        main.addView(rightCol, ll(u(500), match))

        buildDrive()
        root.addView(drive, FrameLayout.LayoutParams(match, match))
        buildPicker()
        root.addView(picker, FrameLayout.LayoutParams(match, match))
        buildCheck()
        root.addView(check, FrameLayout.LayoutParams(match, match))
        root.addView(nightDim, FrameLayout.LayoutParams(match, match)) // touches pass through it
        root.addView(curtain, FrameLayout.LayoutParams(match, match))
        applyLimit()
    }

    // Left: date and weather, clock, seconds line, heading and trip, speed.
    private fun buildLeft(): View {
        val col = column()
        val dateRow = row()
        dateRow.addView(date, ll(wrap, wrap))
        dateRow.addView(weather, ll(0, wrap, 1f).apply { leftMargin = u(18) })
        col.addView(dateRow, ll(match, wrap))

        val clockRow = row()
        val clockInsets = time.digitInsets()
        clockRow.addView(time, ll(wrap, wrap).apply { topMargin = -clockInsets[0]; bottomMargin = -clockInsets[1] })
        clockRow.addView(ampm, ll(wrap, wrap).apply { leftMargin = u(12); topMargin = u(8) })
        ampm.visibility = View.GONE
        col.addView(clockRow, ll(wrap, wrap).apply { topMargin = u(22) })

        val secRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        secRow.addView(secBar, ll(0, u(1), 1f))
        secs.gravity = Gravity.END
        secRow.addView(secs, ll(u(30), wrap).apply { leftMargin = u(14) })
        col.addView(secRow, ll(match, wrap).apply { topMargin = u(30) })

        col.addView(gap(match, 0, 1f))
        col.addView(tripLine, ll(match, wrap))
        // Tap the speed for the drive view, hold it for the speed alert.
        val speedCol = column().apply {
            isClickable = true
            clipChildren = false // the alert's tick reaches above and below the bar
            contentDescription = "Speed. Tap for the drive view, hold to set a speed alert."
            setOnClickListener { showDrive(true) }
            setOnLongClickListener { showPicker(true); true }
        }
        val speedRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL } // baseline aligned
        speedRow.addView(speed, ll(wrap, wrap))
        speedRow.addView(text(18, Palette.MUTED, Fonts.semi, 0.18f).apply { text = "KM/H" }, ll(wrap, wrap).apply { leftMargin = u(12) })
        speed.text = "—"
        val speedInsets = speed.digitInsets()
        speedCol.addView(speedRow, ll(wrap, wrap).apply { topMargin = u(18) - speedInsets[0]; bottomMargin = -speedInsets[1] })
        speedCol.addView(speedBar, ll(match, u(2)).apply { topMargin = u(20) })
        val scaleRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("0", "60", "120", "180").forEachIndexed { i, mark ->
            if (i > 0) scaleRow.addView(gap(0, 1, 1f))
            scaleRow.addView(text(14, Palette.MUTED, Fonts.semi, 0.08f, tabular = true).apply { text = mark }, ll(wrap, wrap))
        }
        speedCol.addView(scaleRow, ll(match, wrap).apply { topMargin = u(10) })
        col.addView(speedCol, ll(u(360), wrap))
        return col
    }

    // Right: what's playing, on a card that fills the side.
    private fun buildRight(): View {
        val card = buildNowPlaying()
        // The cover's light: a wide, soft oval behind the card reaching about 150 past each edge, in the colours of
        // the cover's matching parts, so the cover seems to light the sky around it.
        val frame = FrameLayout(ctx).apply { clipChildren = false }
        val spill = u(150)
        frame.addView(glow, FrameLayout.LayoutParams(match, match).apply { setMargins(-spill, -spill, -spill, -spill) })
        frame.addView(card, FrameLayout.LayoutParams(match, match))
        return frame
    }

    // The cover across the whole card, the song over a dark fade at its foot. Tap to open the playing app, swipe
    // sideways to skip, hold to see what Dash can read of the music (the check screen).
    private fun buildNowPlaying(): View {
        val radius = px(28)
        val card = SwipeRow(ctx, px(56)) { next -> skip(next) }.apply {
            background = roundRect(Palette.CARD, radius)
            foreground = roundRect(0, radius, Palette.BORDER, u(1))
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
            clipToOutline = true
        }
        val stage = FrameLayout(ctx).apply {
            isClickable = true
            foreground = ripple(roundRect(Palette.WHITE, radius))
            contentDescription = "What's playing. Tap to open it, hold to see what Dash can read."
            setOnClickListener { if (!MediaHub.access && MediaHub.now == null) actions.openMusicAccess() else openPlaying() }
            setOnLongClickListener { showCheck(true); true }
        }
        card.addView(stage, ll(0, match, 1f))

        art.scaleType = ImageView.ScaleType.CENTER_CROP
        art.visibility = View.GONE
        art.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        stage.addView(art, FrameLayout.LayoutParams(match, match))
        artScrim.visibility = View.GONE
        stage.addView(artScrim, FrameLayout.LayoutParams(match, match))

        val col = column()
        col.addView(gap(match, 0, 1f))
        // Without a cover: a thin ring with a note, in the middle of the space the cover would fill.
        placeholder.background = oval(0, Palette.HAIR, u(1))
        placeholder.addView(artIcon, FrameLayout.LayoutParams(u(52), u(52), Gravity.CENTER))
        col.addView(placeholder, ll(u(168), u(168)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        col.addView(gap(match, 0, 1f))

        val info = column().apply { setPadding(u(32), 0, u(32), u(10)) }
        npLabel.text = "NOW PLAYING"
        info.addView(npLabel, ll(wrap, wrap))
        npTitle.setSingleLine(false)
        npTitle.maxLines = 2
        npTitle.setLineSpacing(0f, 1.05f)
        for (t in arrayOf(npTitle, npArtist)) t.setShadowLayer(px(10), 0f, px(1), 0x59000000)
        info.addView(npTitle, ll(match, wrap).apply { topMargin = u(12) })
        info.addView(npArtist, ll(match, wrap).apply { topMargin = u(6) })
        info.addView(npBar, ll(match, u(2)).apply { topMargin = u(24) })
        // Each button sits in a 76x84 touch area; the row starts 12 left so the first circle lines up with the text.
        val controls = row().apply { gravity = Gravity.CENTER_VERTICAL }
        controls.addView(roundButton(R.drawable.ic_prev, 56, 0, Palette.INK, "Previous track") { skip(next = false) }, ll(u(76), u(84)).apply { leftMargin = -u(10) })
        playButton = roundButton(R.drawable.ic_play, 64, Palette.INK, Palette.DARK, "Play") { MediaHub.playPause() }
        playIcon = (playButton.getChildAt(0) as ViewGroup).getChildAt(0) as ImageView
        // Hold play: music when the car starts, on or off.
        playButton.setOnLongClickListener {
            val on = !AutoPlay.isOn(ctx)
            AutoPlay.setOn(ctx, on)
            flashLabel(if (on) "PLAYS WHEN THE CAR STARTS" else "WAITS FOR YOU WHEN THE CAR STARTS")
            true
        }
        controls.addView(playButton, ll(u(76), u(84)))
        controls.addView(roundButton(R.drawable.ic_next, 56, 0, Palette.INK, "Next track") { skip(next = true) }, ll(u(76), u(84)))
        info.addView(controls, ll(wrap, wrap).apply { topMargin = u(8) })
        col.addView(info, ll(match, wrap))
        stage.addView(col, FrameLayout.LayoutParams(match, match))
        return card
    }

    /** Next or previous track; the song name slides the way the finger went. */
    private fun skip(next: Boolean) {
        if (next) MediaHub.next() else MediaHub.previous()
        val d = px(28) * if (next) -1 else 1
        for (v in arrayOf(npTitle, npArtist)) {
            v.animate().cancel()
            v.animate().translationX(d).alpha(0f).setDuration(110).withEndAction {
                v.translationX = -d
                v.animate().translationX(0f).alpha(1f).setDuration(220).start()
            }.start()
        }
    }

    /** A short word in the card's label, then back to "NOW PLAYING". */
    private fun flashLabel(message: String) {
        npLabel.removeCallbacks(restoreLabel)
        npLabel.animate().cancel()
        npLabel.alpha = 0f
        npLabel.text = message
        npLabel.animate().alpha(1f).setDuration(160).start()
        npLabel.postDelayed(restoreLabel, 2600)
    }

    private val restoreLabel = Runnable {
        npLabel.animate().alpha(0f).setDuration(160).withEndAction {
            npLabel.text = "NOW PLAYING"
            npLabel.animate().alpha(1f).setDuration(200).start()
        }.start()
    }

    /** The app that is playing (often the Bluetooth app), else the Music button's app. */
    private fun openPlaying() {
        if (!MediaHub.openPlayingApp(ctx)) actions.openSlot(Slot.BLUETOOTH)
    }

    /** A circle [size] across, centred in a larger touch area; the circle shows the press. */
    private fun roundButton(icon: Int, size: Int, fill: Int, iconColor: Int, label: String, onTap: () -> Unit): FrameLayout {
        val face = FrameLayout(ctx).apply {
            background = oval(fill)
            foreground = ripple(oval(Palette.WHITE))
            isDuplicateParentStateEnabled = true
            val iconSize = (size * if (fill != 0) 0.36f else 0.42f).roundToInt()
            addView(ctx.tintedIcon(icon, iconColor), FrameLayout.LayoutParams(u(iconSize), u(iconSize), Gravity.CENTER))
        }
        return FrameLayout(ctx).apply {
            isClickable = true
            contentDescription = label
            setOnClickListener { onTap() }
            addView(face, FrameLayout.LayoutParams(u(size), u(size), Gravity.CENTER))
        }
    }

    // Bottom: six buttons split by hairlines. Holding Maps, Music, Bluetooth or Phone picks its app.
    private fun buildDock(): View {
        val dock = column()
        dock.addView(View(ctx).apply { setBackgroundColor(Palette.DOCK_LINE) }, ll(match, u(1)))
        val items = row()
        val specs = listOf(
            DockItem("Bluetooth", R.drawable.ic_bluetooth, { actions.openSlot(Slot.BLUETOOTH) }, { actions.chooseFor(Slot.BLUETOOTH) }),
            DockItem("Phone", R.drawable.ic_phone, { actions.openSlot(Slot.PHONE) }, { actions.chooseFor(Slot.PHONE) }),
            DockItem("Apps", R.drawable.ic_apps, { actions.openDrawer() }, null),
            DockItem("Settings", R.drawable.ic_sliders, { actions.openSettings() }, { actions.openHomeSettings() })
        )
        specs.forEachIndexed { i, spec ->
            if (i > 0) items.addView(View(ctx).apply { setBackgroundColor(Palette.DOCK_SEP) }, ll(u(1), match))
            val button = row().apply {
                gravity = Gravity.CENTER
                foreground = ripple(ColorDrawable(Palette.WHITE))
                isClickable = true
                contentDescription = spec.label
                setOnClickListener { spec.onTap() }
                spec.onHold?.let { hold -> setOnLongClickListener { hold(); true } }
            }
            button.addView(ctx.tintedIcon(spec.icon, Palette.INK), ll(u(24), u(24)))
            button.addView(text(16, Palette.INK, Fonts.semi, 0.18f).apply { text = spec.label.uppercase(Locale.ROOT) }, ll(wrap, wrap).apply { leftMargin = u(14) })
            items.addView(button, ll(0, match, 1f))
        }
        dock.addView(items, ll(match, 0, 1f))
        return dock
    }

    private class DockItem(val label: String, val icon: Int, val onTap: () -> Unit, val onHold: (() -> Unit)?)

    // Drive view: the speed huge over the sky, heading and trip under it, the clock in the corner.
    private fun buildDrive() {
        drive.visibility = View.GONE
        drive.setBackgroundColor(Palette.DRIVE_SCRIM) // the sky stays faintly behind, the speed stands out
        drive.isClickable = true
        drive.contentDescription = "Drive view. Tap to go back."
        drive.setOnClickListener { showDrive(false) }
        drive.addView(driveClock, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START).apply { leftMargin = u(48); topMargin = u(40) })
        drive.addView(ctx.tintedIcon(R.drawable.ic_close, Palette.MUTED), FrameLayout.LayoutParams(u(28), u(28), Gravity.TOP or Gravity.END).apply { rightMargin = u(48); topMargin = u(46) })
        val center = column().apply { gravity = Gravity.CENTER_HORIZONTAL; clipChildren = false }
        driveSpeed.text = "—"
        val insets = driveSpeed.digitInsets()
        center.addView(driveSpeed, ll(wrap, wrap).apply { topMargin = -insets[0]; bottomMargin = -insets[1] })
        center.addView(text(20, Palette.MUTED, Fonts.semi, 0.28f).apply { text = "KM/H" }, ll(wrap, wrap).apply { topMargin = u(30) })
        center.addView(driveBar, ll(u(640), u(2)).apply { topMargin = u(34) })
        center.addView(driveInfo, ll(wrap, wrap).apply { topMargin = u(22) })
        drive.addView(center, FrameLayout.LayoutParams(wrap, wrap, Gravity.CENTER))
    }

    private fun showDrive(on: Boolean) {
        val show = if (on) drive else content
        val hide = if (on) content else drive
        if (show.visibility == View.VISIBLE && show.alpha == 1f && hide.visibility != View.VISIBLE) return
        show.animate().cancel()
        hide.animate().cancel()
        show.alpha = 0f
        show.visibility = View.VISIBLE
        show.animate().alpha(1f).setDuration(220).withLayer().start()
        hide.animate().alpha(0f).setDuration(160).withLayer().withEndAction {
            hide.visibility = View.INVISIBLE
            hide.alpha = 1f
        }.start()
    }

    /** Back or Home close the check screen or the speed alert picker, then the drive view. True when something closed. */
    fun closeOverlay(): Boolean {
        if (check.visibility == View.VISIBLE) {
            showCheck(false)
            return true
        }
        if (picker.visibility == View.VISIBLE) {
            showPicker(false)
            return true
        }
        if (drive.visibility != View.VISIBLE) return false
        showDrive(false)
        return true
    }

    // The check screen: everything Dash can see of the music and the unit, to photograph when the song doesn't show.
    private fun buildCheck() {
        check.visibility = View.GONE
        check.setBackgroundColor(Palette.PICKER_SCRIM)
        check.isClickable = true
        check.setOnClickListener { showCheck(false) }
        val panel = column().apply {
            background = roundRect(Palette.PANEL or 0xFF000000.toInt(), px(24), Palette.BORDER, u(1)) // solid: it gets photographed
            setPadding(u(32), u(24), u(32), u(22))
            isClickable = true
        }
        panel.addView(text(14, Palette.MUTED, Fonts.semi, 0.22f).apply { text = "WHAT DASH SEES" }, ll(wrap, wrap))
        panel.addView(text(20, Palette.INK, Fonts.regular).apply { text = "Take a photo of this and send it. Scroll for more." }, ll(wrap, wrap).apply { topMargin = u(8) })
        val scroll = ScrollView(ctx).apply { isVerticalScrollBarEnabled = true }
        scroll.addView(checkText, FrameLayout.LayoutParams(match, wrap))
        panel.addView(scroll, ll(match, 0, 1f).apply { topMargin = u(16) })
        val buttons = row()
        listOf<Pair<String, () -> Unit>>(
            "ALLOW MUSIC INFO" to { actions.openMusicAccess() },
            "APP INFO" to { actions.openAppInfo() },
            "BLUETOOTH APP" to { showCheck(false); actions.chooseFor(Slot.BLUETOOTH) },
            "CLOSE" to { showCheck(false) },
        ).forEachIndexed { i, (label, onTap) ->
            val b = text(16, Palette.INK, Fonts.semi, 0.12f).apply {
                text = label
                gravity = Gravity.CENTER
                setPadding(u(26), 0, u(26), 0)
                background = roundRect(0, px(28), Palette.BORDER, u(1))
                foreground = ripple(roundRect(Palette.WHITE, px(28)))
                isClickable = true
                setOnClickListener { onTap() }
            }
            buttons.addView(b, ll(wrap, u(56)).apply { if (i > 0) leftMargin = u(12) })
        }
        panel.addView(buttons, ll(wrap, wrap).apply { topMargin = u(18) })
        check.addView(panel, FrameLayout.LayoutParams(match, match).apply { setMargins(u(56), u(32), u(56), u(32)) })
    }

    private fun showCheck(on: Boolean) {
        check.animate().cancel()
        if (on) {
            checkText.text = "Looking…"
            MusicCheck.build(ctx, "${root.width}×${root.height} at ${ctx.resources.displayMetrics.densityDpi} dpi") { report ->
                if (check.visibility == View.VISIBLE) checkText.text = report
            }
            check.alpha = 0f
            check.visibility = View.VISIBLE
            check.animate().alpha(1f).setDuration(160).withLayer().start()
        } else if (check.visibility == View.VISIBLE) {
            check.animate().alpha(0f).setDuration(140).withLayer().withEndAction { check.visibility = View.GONE }.start()
        }
    }

    // Speed alert: a small panel above the speed with a few limits. Above the limit the speed turns amber.
    private fun buildPicker() {
        picker.visibility = View.GONE
        picker.setBackgroundColor(Palette.PICKER_SCRIM)
        picker.isClickable = true
        picker.setOnClickListener { showPicker(false) }
        val panel = column().apply {
            background = roundRect(Palette.PANEL, px(24), Palette.BORDER, u(1))
            setPadding(u(28), u(24), u(28), u(28))
            isClickable = true // a tap on the panel itself keeps it open
        }
        panel.addView(text(14, Palette.MUTED, Fonts.semi, 0.22f).apply { text = "SPEED ALERT" }, ll(wrap, wrap))
        panel.addView(text(20, Palette.INK, Fonts.regular).apply { text = "The speed turns amber above this." }, ll(wrap, wrap).apply { topMargin = u(10) })
        val choices = row()
        listOf(0, 50, 80, 100, 120, 140).forEachIndexed { i, value ->
            val chip = text(18, Palette.INK, Fonts.semi, 0.08f, tabular = true).apply {
                text = if (value == 0) "OFF" else value.toString()
                gravity = Gravity.CENTER
                isClickable = true
                contentDescription = if (value == 0) "No speed alert" else "Alert above $value km/h"
                foreground = ripple(roundRect(Palette.WHITE, px(28)))
                setOnClickListener { chooseLimit(value) }
            }
            chips.add(value to chip)
            choices.addView(chip, ll(u(76), u(56)).apply { if (i > 0) leftMargin = u(10) })
        }
        panel.addView(choices, ll(wrap, wrap).apply { topMargin = u(22) })
        picker.addView(panel, FrameLayout.LayoutParams(wrap, wrap, Gravity.BOTTOM or Gravity.START).apply { leftMargin = u(48); bottomMargin = u(300) })
    }

    private fun paintChips() {
        for ((value, chip) in chips) {
            val on = value == limit
            chip.background = if (on) roundRect(Palette.INK, px(28)) else roundRect(0, px(28), Palette.BORDER, u(1))
            chip.setTextColor(if (on) Palette.DARK else Palette.INK)
        }
    }

    private fun showPicker(on: Boolean) {
        picker.animate().cancel()
        if (on) {
            paintChips()
            picker.alpha = 0f
            picker.visibility = View.VISIBLE
            picker.animate().alpha(1f).setDuration(160).withLayer().start()
        } else if (picker.visibility == View.VISIBLE) {
            picker.animate().alpha(0f).setDuration(140).withLayer().withEndAction { picker.visibility = View.GONE }.start()
        }
    }

    private fun chooseLimit(value: Int) {
        limit = value
        ctx.dashPrefs().edit().putInt("speed_limit", value).apply()
        paintChips()
        applyLimit()
        picker.postDelayed({ showPicker(false) }, 220) // long enough to see the choice land
    }

    /** The limit's tick on both speed bars, and the colour for the current speed. */
    private fun applyLimit() {
        val mark = if (limit > 0) limit / 180f else -1f
        speedBar.mark = mark
        driveBar.mark = mark
        checkAlert()
    }

    /** Amber above the limit. It turns back only below the limit, so a speed hovering on it doesn't flicker. */
    private fun checkAlert() {
        val k = kmh
        val next = when {
            limit <= 0 || k == null -> false
            k > limit -> true
            k < limit -> false
            else -> over
        }
        if (next == over) return
        over = next
        alertAnim?.cancel()
        alertAnim = ValueAnimator.ofFloat(alertLevel, if (next) 1f else 0f).apply {
            duration = 300L
            addUpdateListener { paintAlert(it.animatedValue as Float) }
            start()
        }
    }

    private fun paintAlert(level: Float) {
        alertLevel = level
        val argb = ArgbEvaluator()
        val textColor = argb.evaluate(level, Palette.INK, Palette.ALERT) as Int
        val barColor = argb.evaluate(level, Palette.ACCENT, Palette.ALERT) as Int
        speed.setTextColor(textColor)
        driveSpeed.setTextColor(textColor)
        speedBar.fill = barColor
        driveBar.fill = barColor
    }

    /** A dark screen until [intro] fades it, so the first frame after the screen wakes isn't the old one. */
    fun raiseCurtain() {
        curtain.animate().cancel()
        curtain.alpha = 1f
        curtain.visibility = View.VISIBLE
    }

    fun lowerCurtain() {
        curtain.animate().cancel()
        curtain.visibility = View.GONE
    }

    /**
     * The start-up moment: the sky fades in from dark, then the clock side, the cards and the dock rise into
     * place one after another, and the cover glow blooms last. About a second and a half.
     */
    fun intro() {
        if (drive.visibility == View.VISIBLE) {
            drive.animate().cancel()
            drive.visibility = View.GONE
            content.animate().cancel()
            content.alpha = 1f
            content.visibility = View.VISIBLE
        }
        for (overlay in arrayOf(picker, check)) {
            overlay.animate().cancel()
            overlay.visibility = View.GONE
        }
        raiseCurtain()
        curtain.animate().alpha(0f).setDuration(900).setInterpolator(DecelerateInterpolator())
            .withEndAction { curtain.visibility = View.GONE }.start()
        val ease = DecelerateInterpolator(1.6f)
        arrayOf(leftCol, rightCol, dockView).forEachIndexed { i, v ->
            v.animate().cancel()
            v.alpha = 0f
            v.translationY = px(16)
            v.animate().alpha(1f).translationY(0f).setStartDelay(250L + 150L * i).setDuration(600).setInterpolator(ease).withLayer().start()
        }
        // The right side's layer would cut the glow off at the column's edge, so the glow waits until it's done.
        glow.animate().cancel()
        glow.alpha = 0f
        if (glowOn) glow.animate().alpha(GLOW).setStartDelay(1000).setDuration(600).start()
    }

    /** Called once a second. Layout only changes once a minute, when the clock text does. */
    fun tick(now: Calendar, use24h: Boolean) {
        val ms = now.timeInMillis
        val hour = now.get(Calendar.HOUR_OF_DAY)
        val minute = now.get(Calendar.MINUTE)
        val key = hour * 60 + minute + if (use24h) 0 else 10_000
        if (key != lastClockKey) {
            lastClockKey = key
            val shownHour = if (use24h) String.format(Locale.ROOT, "%02d", hour) else (if (hour % 12 == 0) 12 else hour % 12).toString()
            val clock = String.format(Locale.ROOT, "%s:%02d", shownHour, minute)
            time.text = clock
            if (use24h) {
                ampm.visibility = View.GONE
                driveClock.text = clock
            } else {
                ampm.visibility = View.VISIBLE
                ampm.text = if (hour < 12) "AM" else "PM"
                driveClock.text = "$clock ${ampm.text}"
            }
            date.text = dateFormat.format(now.time).uppercase(Locale.getDefault())
            updateSky(ms, hour)
            updateTrip(ms)
        }
        val second = now.get(Calendar.SECOND)
        secs.text = String.format(Locale.ROOT, "%02d", second)
        secBar.fraction = second / 60f
        npBar.fraction = current?.progress() ?: 0f
        maybeShoot(ms)
    }

    /** The real sky for this minute and place: sun, dawn and dusk at their true times, tonight's moon. */
    private fun updateSky(ms: Long, hour: Int) {
        val lat = Place.lat
        val scene = Sky.scene(ms, lat, Place.lon, hour)
        hills.show(scene, Sky.moonPhase(ms), (lat ?: 0.0) < 0.0)
        nightDim.visibility = if (scene === Scenes.night) View.VISIBLE else View.GONE
    }

    /** The position moved: redo the sky now rather than at the next minute. */
    fun placeChanged() {
        val now = Calendar.getInstance()
        updateSky(now.timeInMillis, now.get(Calendar.HOUR_OF_DAY))
    }

    /** Every few minutes at night, a shooting star. */
    private fun maybeShoot(ms: Long) {
        if (hills.scene !== Scenes.night) {
            nextShot = 0L
            return
        }
        if (nextShot == 0L) {
            nextShot = ms + (60 + rnd.nextInt(120)) * 1000L
        } else if (ms >= nextShot) {
            streak.shoot(scale)
            nextShot = ms + (180 + rnd.nextInt(300)) * 1000L
        }
    }

    fun setSpeed(kmh: Int?) {
        this.kmh = kmh
        val shown = kmh?.toString() ?: "—"
        speed.setIfChanged(shown)
        driveSpeed.setIfChanged(shown)
        val f = (kmh ?: 0) / 180f
        speedBar.fraction = f
        driveBar.fraction = f
        checkAlert()
    }

    /** Heading and trip, after a new GPS fix. */
    fun updateTrip(ms: Long = System.currentTimeMillis()) {
        val parts = ArrayList<String>(3)
        Trip.heading?.let { parts.add(compass(it)) }
        parts.addAll(Trip.parts(ms))
        val line = parts.joinToString("  ·  ")
        tripLine.setIfChanged(line)
        driveInfo.setIfChanged(line)
    }

    private fun compass(degrees: Float): String {
        val d = ((degrees % 360f) + 360f) % 360f
        val names = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        return "${names[((d + 22.5f) / 45f).toInt() % 8]} ${d.roundToInt() % 360}°"
    }

    fun setWeather(value: String?) {
        weather.setIfChanged(if (value.isNullOrEmpty()) "" else "·  $value")
    }

    fun setNowPlaying(np: NowPlaying?, access: Boolean, lookedUp: Bitmap?) {
        current = np
        when {
            np == null && !access -> {
                npTitle.setIfChanged("Music info is off")
                npArtist.setIfChanged("Tap to allow it, hold to see more")
            }
            np == null || np.title.isBlank() -> {
                npTitle.setIfChanged("Nothing playing")
                npArtist.setIfChanged("Start music on your phone or the radio")
            }
            else -> {
                npTitle.setIfChanged(np.title)
                // A title alone (Topway's MCU channel): the artist the cover lookup is sure of, if any.
                npArtist.setIfChanged(np.artist.ifEmpty { ArtLookup.artist.orEmpty() })
            }
        }
        val bitmap = np?.art ?: lookedUp
        if (bitmap !== shownArt) {
            shownArt = bitmap
            if (bitmap != null) {
                art.setImageBitmap(bitmap)
                art.visibility = View.VISIBLE
                artScrim.visibility = View.VISIBLE
                placeholder.visibility = View.INVISIBLE
            } else {
                art.setImageDrawable(null)
                art.visibility = View.GONE
                artScrim.visibility = View.GONE
                placeholder.visibility = View.VISIBLE
            }
            val tint = bitmap?.let { try { CoverColor.of(it) } catch (e: Exception) { null } } ?: Palette.ACCENT
            setAccent(tint)
            setGlow(bitmap, tint)
        }
        val isPlaying = np?.playing == true
        if (isPlaying != playing) {
            playing = isPlaying
            playIcon.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            playButton.contentDescription = if (isPlaying) "Pause" else "Play"
        }
        npBar.fraction = np?.progress() ?: 0f
    }

    /** The glow behind the card fades out, takes the new cover's colours and fades back in. */
    private fun setGlow(cover: Bitmap?, tint: Int) {
        val grid = GlowView.gridOf(cover, tint) // now: the cover may be gone by the time the fade ends
        glowOn = grid != null
        glow.animate().cancel()
        glow.animate().alpha(0f).setStartDelay(0).setDuration(if (glow.alpha > 0f) 180L else 0L).withEndAction {
            glow.setGrid(grid)
            if (grid != null) glow.animate().alpha(GLOW).setStartDelay(0).setDuration(500).start()
        }.start()
    }

    /** The music card's label and progress bar take the cover's colour, easing over in under half a second. */
    private fun setAccent(target: Int) {
        if (target == accent) return
        accent = target
        accentAnim?.cancel()
        accentAnim = ValueAnimator.ofArgb(shownAccent, target).apply {
            duration = 450L
            addUpdateListener {
                val c = it.animatedValue as Int
                shownAccent = c
                npLabel.setTextColor(c)
                npBar.fill = c
            }
            start()
        }
    }

    private companion object {
        const val GLOW = 0.7f
    }
}
