package app.dash.home

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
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
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The home screen, "Big type" (picked by the user, 2026-12-09): the song's title as large as it fits, the time and
 * speed small at the top, the music buttons bottom left (the driver's side) and four round app buttons bottom right.
 * The colours follow the time of day (or stay day or night, as chosen), in the day and night sets the driver picked.
 * With nothing playing the clock takes the title's place. Tap the title for play/pause, swipe it for the next or
 * previous song, hold it for the check screen. Built in code from the 1024x600 design, scaled to the real screen.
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
        fun openAndroidAuto()
        fun openAutoLog()
    }

    val scale = min(width / 1024f, height / 600f)
    private fun u(v: Int): Int = if (v == 0) 0 else max(1, (v * scale).roundToInt())
    private fun px(v: Int): Float = v * scale

    private val match = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
    private fun ll(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)
    private fun gap(w: Int, h: Int, weight: Float = 0f) = View(ctx).apply { layoutParams = ll(w, h, weight) }
    private fun row() = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; isBaselineAligned = false }
    private fun column() = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

    // The system's own Roboto: nothing to bundle, and Black is the weight the big title needs.
    private val black = Typeface.create("sans-serif-black", Typeface.NORMAL)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)
    private fun text(size: Int, face: Typeface, spacing: Float = 0f, tabular: Boolean = false): TextView =
        ctx.label(px(size), Palette.INK, face, spacing, tabular)

    /** One set of colours for the whole screen. */
    private data class Look(val bg: Int, val ink: Int, val muted: Int, val accent: Int, val onAccent: Int, val button: Int, val hair: Int)

    val root = FrameLayout(ctx)
    private val content = column()
    private val drive = FrameLayout(ctx)
    private val picker = FrameLayout(ctx)
    private val lookPicker = FrameLayout(ctx)
    private val curtain = View(ctx).apply { setBackgroundColor(Palette.CURTAIN); visibility = View.GONE }
    private lateinit var header: View
    private lateinit var stage: FrameLayout
    private lateinit var footer: View

    private val headerTime = text(30, medium, -0.02f, tabular = true)
    private val headerDate = text(16, regular)
    private val speed = text(30, medium, -0.02f, tabular = true)
    private val kmh = text(16, regular).apply { text = "km/h" }

    private val hero = column()
    private val cover = ImageView(ctx)
    private val caption = text(14, medium, 0.12f)
    private val title = BigTitle(ctx, px(200), px(64), black, -0.03f)
    private val sub = text(30, regular)

    private val buttons = ArrayList<Pair<GradientDrawable, ImageView>>()
    private val autoDotFill = oval(Palette.MUTED)
    private val autoDot = View(ctx).apply { background = autoDotFill }
    private var autoState = 0
    private lateinit var playBg: GradientDrawable
    private lateinit var controlsRow: View
    private lateinit var callButton: LinearLayout
    private lateinit var callBg: GradientDrawable
    private lateinit var callIcon: ImageView
    private val callText = text(18, medium, 0.02f).apply { text = "Open call" }
    private var inCall = false
    private lateinit var playIcon: ImageView
    private lateinit var playButton: FrameLayout

    private val check = FrameLayout(ctx)
    private val checkText = ctx.label(px(16), Palette.INK, Fonts.regular).apply {
        setSingleLine(false)
        maxLines = Int.MAX_VALUE
        ellipsize = null
        setLineSpacing(0f, 1.25f)
    }

    private val driveClock = text(34, medium, 0f, tabular = true)
    private val driveSpeed = text(320, black, -0.05f, tabular = true)
    private val driveKmh = text(20, medium, 0.2f).apply { text = "KM/H" }
    private val driveInfo = text(16, regular, 0.1f, tabular = true)
    private val driveBar = BarView(ctx, Palette.HAIR, Palette.ACCENT)
    private val driveClose = ctx.tintedIcon(R.drawable.ic_close, Palette.MUTED)

    private val shortDate = SimpleDateFormat("EEE d MMM", Locale.getDefault())
    private val longDate = SimpleDateFormat("EEEE d MMMM", Locale.getDefault())
    private var lastClockKey = -1
    private var clockText = ""
    private var ampmText = ""
    private var weatherText = ""
    private var now = Calendar.getInstance()

    init { Looks.load(ctx) }
    private var dayness = if (Looks.mode == Looks.Mode.DAY) 1f else 0f // 1 day colours, 0 night, between at dusk
    private var preview: Float? = null // while the colours panel is open: the side just tapped
    private var shownArt: Bitmap? = null
    private var look = lookFor(dayness)
    private var shown = look
    private var lookAnim: ValueAnimator? = null

    private var idle = true
    private var musicAccess = true
    private var dim = false
    private var playing: Boolean? = null
    private var heroText = ""
    private var heroSub = ""
    private var labelText = ""
    private var flashing = false
    private var skipAt = 0L
    private var skipNext = true

    private var limit = ctx.dashPrefs().getInt("speed_limit", 120) // km/h, 120 until changed; 0 = no alert
    private var kmhNow: Int? = null
    private var over = false
    private var alertLevel = 0f
    private var alertAnim: ValueAnimator? = null
    private val chips = ArrayList<Pair<Int, TextView>>()
    private val modeChips = ArrayList<Pair<Looks.Mode, TextView>>()
    private val swatches = ArrayList<Triple<Looks.Colours, GradientDrawable, TextView>>()
    private val modeHint = ctx.label(px(17), Palette.INK, Fonts.regular)

    init {
        content.setPadding(u(40), u(32), u(40), u(32))
        root.addView(content, FrameLayout.LayoutParams(match, match))
        header = buildHeader()
        content.addView(header, ll(match, wrap))
        stage = buildStage()
        content.addView(stage, ll(match, 0, 1f))
        footer = buildFooter()
        content.addView(footer, ll(match, wrap))

        buildDrive()
        root.addView(drive, FrameLayout.LayoutParams(match, match))
        buildPicker()
        root.addView(picker, FrameLayout.LayoutParams(match, match))
        buildLookPicker()
        root.addView(lookPicker, FrameLayout.LayoutParams(match, match))
        buildCheck()
        root.addView(check, FrameLayout.LayoutParams(match, match))
        root.addView(curtain, FrameLayout.LayoutParams(match, match))
        paint(look)
        applyLimit()
    }

    // ---- Colours ----

    /**
     * [t] of the way from [a] to [b], channel by channel. Not ArgbEvaluator: since Android 8 it blends in linear light,
     * which made the day screen's grey text far too pale (2.2:1 on bone instead of 5:1).
     */
    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(shift: Int): Int {
            val x = (a shr shift) and 0xFF
            val y = (b shr shift) and 0xFF
            return (x + (y - x) * t).roundToInt().coerceIn(0, 255)
        }
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /**
     * The chosen day set at [f] 1, the night set at 0. In between (dusk and dawn) the background moves slowly while the
     * text keeps its colour: the day background darkens a little toward the night one, then at the halfway point the
     * text flips and the background goes on from a slightly lifted night colour. So text is never grey on grey.
     */
    private fun lookFor(f: Float): Look {
        val d = Looks.day
        val n = Looks.night
        return if (f >= 0.5f) {
            val bg = mix(d.bg, n.bg, (1f - f) * 2f * 0.16f)
            lookOf(bg, d, 0x14000000)
        } else {
            val bg = mix(n.bg, d.bg, f * 2f * 0.15f)
            lookOf(bg, n, 0x17000000)
        }
    }

    private fun lookOf(bg: Int, c: Looks.Colours, buttonAlpha: Int) = Look(
        bg, c.ink, mix(c.ink, bg, c.muted), c.accent, bg,
        (c.ink and 0x00FFFFFF) or buttonAlpha, (c.ink and 0x00FFFFFF) or 0x24000000,
    )

    private fun showLook() = applyLook(lookFor(preview ?: dayness), animate = root.isShown)

    private fun blend(a: Look, b: Look, t: Float) = Look(
        mix(a.bg, b.bg, t), mix(a.ink, b.ink, t), mix(a.muted, b.muted, t), mix(a.accent, b.accent, t),
        mix(a.onAccent, b.onAccent, t), mix(a.button, b.button, t), mix(a.hair, b.hair, t),
    )

    /** Eases to [target] in about half a second; a cover or the sunset changing the colours never jumps. */
    private fun applyLook(target: Look, animate: Boolean) {
        if (target == look) return
        look = target
        lookAnim?.cancel()
        if (!animate) {
            shown = target
            paint(target)
            return
        }
        val from = shown
        lookAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600L
            addUpdateListener {
                shown = blend(from, target, it.animatedValue as Float)
                paint(shown)
            }
            start()
        }
    }

    private fun paint(l: Look) {
        root.setBackgroundColor(l.bg)
        drive.setBackgroundColor(l.bg)
        for (t in arrayOf(headerTime, driveClock)) t.setTextColor(l.ink)
        for (t in arrayOf(headerDate, kmh, caption, sub, driveKmh, driveInfo)) t.setTextColor(l.muted)
        title.color = if (dim) mix(l.ink, l.bg, 0.55f) else l.ink
        val muted = ColorStateList.valueOf(l.muted)
        driveClose.imageTintList = muted
        val ink = ColorStateList.valueOf(l.ink)
        for ((bg, icon) in buttons) {
            bg.setColor(l.button)
            icon.imageTintList = ink
        }
        playBg.setColor(l.accent)
        playIcon.imageTintList = ColorStateList.valueOf(l.onAccent)
        callBg.setColor(l.accent)
        callIcon.imageTintList = ColorStateList.valueOf(l.onAccent)
        callText.setTextColor(l.onAccent)
        driveBar.track = l.hair
        autoDotFill.setColor(if (autoState == 2) l.accent else l.muted)
        paintAlert(alertLevel)
    }

    // ---- Layout ----

    // Top: the time with the date and weather on the left, the speed on the right (tap: drive view, hold: speed alert).
    private fun buildHeader(): View {
        val bar = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val left = LinearLayout(ctx).apply { // baseline aligned
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, u(12), u(20), u(12))
            isClickable = true
            contentDescription = "Time and date. Hold to choose day or night colours."
            setOnLongClickListener { showLookPicker(true); true }
        }
        left.addView(headerTime, ll(wrap, wrap).apply { rightMargin = u(18) })
        left.addView(headerDate, ll(wrap, wrap))
        bar.addView(LinearLayout(ctx).apply { addView(left, ll(wrap, wrap)) }, ll(0, wrap, 1f).apply { topMargin = -u(12); bottomMargin = -u(12) })
        val speedBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(20), u(12), 0, u(12))
            isClickable = true
            contentDescription = "Speed. Tap for the drive view, hold to set a speed alert."
            setOnClickListener { showDrive(true) }
            setOnLongClickListener { showPicker(true); true }
        }
        speed.text = "—"
        speedBox.addView(speed, ll(wrap, wrap))
        speedBox.addView(kmh, ll(wrap, wrap).apply { leftMargin = u(6) })
        bar.addView(speedBox, ll(wrap, wrap).apply { topMargin = -u(12); bottomMargin = -u(12) })
        return bar
    }

    // Middle: the source and state, the title as large as it fits, the artist. The whole middle takes the gestures.
    private fun buildStage(): FrameLayout {
        val area = FrameLayout(ctx).apply {
            contentDescription = "What's playing. Tap for play or pause, swipe for the next or previous song, hold to see what Dash can read."
        }
        val labelRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val radius = px(10)
        cover.scaleType = ImageView.ScaleType.CENTER_CROP
        cover.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
        cover.clipToOutline = true
        cover.visibility = View.GONE
        cover.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        labelRow.addView(cover, ll(u(48), u(48)).apply { rightMargin = u(14) })
        labelRow.addView(caption, ll(wrap, wrap))
        hero.addView(labelRow, ll(match, wrap))
        title.reserveBelow = u(54)
        hero.addView(title, ll(match, wrap).apply { topMargin = u(10) })
        hero.addView(sub, ll(match, wrap).apply { topMargin = u(14) })
        area.addView(hero, FrameLayout.LayoutParams(match, wrap, Gravity.CENTER_VERTICAL))

        val detector = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                heroTap()
                return true
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                val dx = e2.x - (e1?.x ?: e2.x)
                if (abs(dx) < px(56) || abs(vx) < abs(vy)) return false
                skip(next = dx < 0)
                return true
            }
            override fun onLongPress(e: MotionEvent) = showCheck(true)
        })
        @Suppress("ClickableViewAccessibility") // the play, next and previous buttons stay the accessible way
        area.setOnTouchListener { _, e -> detector.onTouchEvent(e) }
        return area
    }

    // Bottom: the music buttons on the left, nearest the driver; the four app buttons on the right.
    private fun buildFooter(): View {
        val bar = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val controls = row().apply { gravity = Gravity.CENTER_VERTICAL }
        controls.addView(roundButton(R.drawable.ic_prev, 72, 0.36f, "Previous song") { skip(next = false) }, ll(u(72), u(72)))
        playButton = FrameLayout(ctx).apply {
            playBg = oval(NIGHT_ACCENT)
            background = playBg
            foreground = ripple(oval(Palette.WHITE))
            isClickable = true
            contentDescription = "Play"
            playIcon = ctx.tintedIcon(R.drawable.ic_play, NIGHT_BG)
            addView(playIcon, FrameLayout.LayoutParams(u(34), u(34), Gravity.CENTER))
            setOnClickListener { MediaHub.playPause() }
            // Hold play: music when the car starts, on or off.
            setOnLongClickListener {
                val on = !AutoPlay.isOn(ctx)
                AutoPlay.setOn(ctx, on)
                flashLabel(if (on) "PLAYS WHEN THE CAR STARTS" else "WAITS FOR YOU WHEN THE CAR STARTS")
                true
            }
        }
        controls.addView(playButton, ll(u(96), u(96)).apply { leftMargin = u(16); rightMargin = u(16) })
        controls.addView(roundButton(R.drawable.ic_next, 72, 0.36f, "Next song") { skip(next = true) }, ll(u(72), u(72)))
        controlsRow = controls
        bar.addView(controls, ll(wrap, wrap))
        // During a call: one button to the Bluetooth app's call screen, where answering and hanging up happen.
        callButton = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            callBg = roundRect(NIGHT_ACCENT, px(48))
            background = callBg
            foreground = ripple(roundRect(Palette.WHITE, px(48)))
            setPadding(u(30), 0, u(34), 0)
            isClickable = true
            contentDescription = "Open the call"
            visibility = View.GONE
            setOnClickListener { actions.openSlot(Slot.BLUETOOTH) }
            callIcon = ctx.tintedIcon(R.drawable.ic_phone, NIGHT_BG)
            addView(callIcon, ll(u(26), u(26)))
            addView(callText, ll(wrap, wrap).apply { leftMargin = u(12) })
        }
        bar.addView(callButton, ll(wrap, u(96)))
        bar.addView(gap(0, 1, 1f))
        // Holding Bluetooth or Phone picks its app; holding Android Auto opens its log; holding Settings opens the home-app chooser.
        val apps = listOf(
            Triple(R.drawable.ic_car, "Android Auto", Pair<() -> Unit, (() -> Unit)?>({ actions.openAndroidAuto() }, { actions.openAutoLog() })),
            Triple(R.drawable.ic_bluetooth, "Bluetooth", Pair<() -> Unit, (() -> Unit)?>({ actions.openSlot(Slot.BLUETOOTH) }, { actions.chooseFor(Slot.BLUETOOTH) })),
            Triple(R.drawable.ic_phone, "Phone", Pair<() -> Unit, (() -> Unit)?>({ actions.openSlot(Slot.PHONE) }, { actions.chooseFor(Slot.PHONE) })),
            Triple(R.drawable.ic_apps, "Apps", Pair<() -> Unit, (() -> Unit)?>({ actions.openDrawer() }, null)),
            Triple(R.drawable.ic_sliders, "Settings", Pair<() -> Unit, (() -> Unit)?>({ actions.openSettings() }, { actions.openHomeSettings() })),
        )
        apps.forEachIndexed { i, (icon, name, todo) ->
            val b = roundButton(icon, 64, 0.34f, name) { todo.first() }
            if (icon == R.drawable.ic_car) {
                autoDot.visibility = View.GONE
                b.addView(autoDot, FrameLayout.LayoutParams(u(12), u(12), Gravity.TOP or Gravity.END).apply { topMargin = u(6); rightMargin = u(6) })
                setAutoState(AutoLink.stateNumber)
            }
            todo.second?.let { hold -> b.setOnLongClickListener { hold(); true } }
            bar.addView(b, ll(u(64), u(64)).apply { if (i > 0) leftMargin = u(10) })
        }
        return bar
    }

    /** A filled circle [size] across with an icon; its fill and icon follow the colours. */
    private fun roundButton(icon: Int, size: Int, iconShare: Float, name: String, onTap: () -> Unit): FrameLayout {
        val bg = oval(0x17FFFFFF)
        val image = ctx.tintedIcon(icon, Palette.INK)
        buttons.add(bg to image)
        val iconSize = (size * iconShare).roundToInt()
        return FrameLayout(ctx).apply {
            background = bg
            foreground = ripple(oval(Palette.WHITE))
            isClickable = true
            contentDescription = name
            setOnClickListener { onTap() }
            addView(image, FrameLayout.LayoutParams(u(iconSize), u(iconSize), Gravity.CENTER))
        }
    }

    // ---- What's playing ----

    private fun heroTap() {
        if (inCall) {
            actions.openSlot(Slot.BLUETOOTH)
            return
        }
        if (!MediaHub.access && MediaHub.now == null) {
            actions.openMusicAccess()
            return
        }
        MediaHub.playPause()
        title.animate().cancel()
        title.animate().scaleX(0.97f).scaleY(0.97f).setDuration(80).withEndAction {
            title.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        }.start()
    }

    /** Next or previous song: the title nudges the way the finger went, then slides when the new name comes. */
    private fun skip(next: Boolean) {
        if (inCall) return
        if (next) MediaHub.next() else MediaHub.previous()
        skipAt = SystemClock.uptimeMillis()
        skipNext = next
        val d = px(24) * if (next) -1 else 1
        hero.animate().cancel()
        hero.animate().translationX(d).setDuration(90).withEndAction {
            hero.animate().translationX(0f).setDuration(200).start()
        }.start()
    }

    /** A short word in place of the caption, then back. */
    private fun flashLabel(message: String, ms: Long = 2600) {
        flashing = true
        caption.removeCallbacks(restoreLabel)
        caption.text = message
        caption.postDelayed(restoreLabel, ms)
    }

    /** The dot on the Android Auto button: none when off, grey while connecting, the accent colour when on. */
    fun setAutoState(state: Int) {
        autoState = state
        autoDot.visibility = if (state == 0) View.GONE else View.VISIBLE
        autoDotFill.setColor(if (state == 2) shown.accent else shown.muted)
    }

    /** A line from outside the home screen (Android Auto's state), held long enough to read while driving. */
    fun notice(message: String) = flashLabel(message, 6000)

    private val restoreLabel = Runnable {
        flashing = false
        caption.text = labelText
    }

    fun setNowPlaying(np: NowPlaying?, access: Boolean, lookedUp: Bitmap?) {
        musicAccess = access
        val call = Calls.state
        val wasCall = inCall
        inCall = call != Calls.State.NONE
        controlsRow.visibility = if (inCall) View.GONE else View.VISIBLE
        callButton.visibility = if (inCall) View.VISIBLE else View.GONE
        if (inCall) {
            // A call: the caller as big as the song was, in the plain colours, the song's cover out of the way.
            cover.visibility = View.GONE
            if (dim) {
                dim = false
                title.color = shown.ink
            }
            headerTime.visibility = View.VISIBLE
            val who = Calls.name ?: Calls.number ?: "Unknown number"
            showHero(callLabel(call), who, if (Calls.name != null) Calls.number.orEmpty() else "", slide = !wasCall)
            return
        }
        if (wasCall) {
            shownArt = null // the cover comes back
            heroText = ""
        }
        val wasIdle = idle
        idle = np == null || np.title.isBlank()
        val isPlaying = np?.playing == true

        val bitmap = if (idle) null else np?.art ?: lookedUp
        if (bitmap !== shownArt) {
            shownArt = bitmap
            cover.setImageBitmap(bitmap)
            cover.visibility = if (bitmap != null) View.VISIBLE else View.GONE
        }

        if (isPlaying != playing) {
            playing = isPlaying
            playIcon.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            playButton.contentDescription = if (isPlaying) "Pause" else "Play"
        }
        val nextDim = !idle && !isPlaying
        if (nextDim != dim) {
            dim = nextDim
            title.color = if (dim) mix(shown.ink, shown.bg, 0.55f) else shown.ink
        }
        headerTime.visibility = if (idle) View.GONE else View.VISIBLE

        val source = MediaHub.sourceName(ctx)
        val nextLabel = when {
            idle && !access -> "MUSIC INFO IS OFF"
            idle -> "NOTHING PLAYING"
            else -> (if (source.isEmpty()) "" else "$source · ").uppercase(Locale.getDefault()) + if (isPlaying) "PLAYING" else "PAUSED"
        }
        if (np != null && !idle) {
            // A title alone (Topway's MCU channel): the artist the cover lookup is sure of, if any.
            showHero(nextLabel, np.title, np.artist.ifEmpty { ArtLookup.artist.orEmpty() }, slide = !wasIdle || heroText.isNotEmpty())
        } else {
            showHero(nextLabel, clockText, if (!access) "Tap here to allow it" else idleSub(), slide = !wasIdle)
        }
    }

    private fun callLabel(call: Calls.State) = when (call) {
        Calls.State.RINGING -> "INCOMING CALL"
        Calls.State.DIALING -> "CALLING"
        Calls.State.TALKING -> "ON A CALL · " + Calls.duration()
        Calls.State.NONE -> ""
    }

    private fun idleSub() = (if (ampmText.isEmpty()) "" else "$ampmText · ") + longDate.format(now.time)

    /** The caption, the big text and the line under it; a new song slides in, the way the last skip went. */
    private fun showHero(nextLabel: String, text: String, nextSub: String, slide: Boolean) {
        val changed = text != heroText
        labelText = nextLabel
        heroText = text
        heroSub = nextSub
        if (!changed || !slide || !root.isShown || title.text.isEmpty()) {
            if (!flashing) caption.text = nextLabel
            title.text = text
            sub.setIfChanged(nextSub)
            return
        }
        val next = SystemClock.uptimeMillis() - skipAt > 4000 || skipNext
        val d = px(48) * if (next) -1 else 1
        hero.animate().cancel()
        hero.animate().translationX(d).alpha(0f).setDuration(140).withLayer().withEndAction {
            if (!flashing) caption.text = labelText
            title.text = heroText
            sub.setIfChanged(heroSub)
            hero.translationX = -d
            hero.animate().translationX(0f).alpha(1f).setDuration(260).setInterpolator(DecelerateInterpolator()).withLayer().start()
        }.start()
    }

    // ---- Drive view, speed alert, check screen ----

    // Drive view: the speed huge, heading and trip under it, the clock in the corner. Tap anywhere to go back.
    private fun buildDrive() {
        drive.visibility = View.GONE
        drive.isClickable = true
        drive.contentDescription = "Drive view. Tap to go back."
        drive.setOnClickListener { showDrive(false) }
        drive.addView(driveClock, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START).apply { leftMargin = u(40); topMargin = u(32) })
        drive.addView(driveClose, FrameLayout.LayoutParams(u(28), u(28), Gravity.TOP or Gravity.END).apply { rightMargin = u(40); topMargin = u(36) })
        val center = column().apply { gravity = Gravity.CENTER_HORIZONTAL; clipChildren = false }
        driveSpeed.text = "—"
        val insets = driveSpeed.digitInsets()
        center.addView(driveSpeed, ll(wrap, wrap).apply { topMargin = -insets[0]; bottomMargin = -insets[1] })
        center.addView(driveKmh, ll(wrap, wrap).apply { topMargin = u(26) })
        center.addView(driveBar, ll(u(520), u(2)).apply { topMargin = u(28) })
        center.addView(driveInfo, ll(wrap, wrap).apply { topMargin = u(18) })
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
        if (lookPicker.visibility == View.VISIBLE) {
            showLookPicker(false)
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
            setPadding(u(26), u(20), u(26), u(18))
            isClickable = true
        }
        panel.addView(ctx.label(px(12), Palette.MUTED, Fonts.semi, 0.22f).apply { text = "WHAT DASH SEES" }, ll(wrap, wrap))
        panel.addView(ctx.label(px(17), Palette.INK, Fonts.regular).apply { text = "Take a photo of this and send it. Scroll for more." }, ll(wrap, wrap).apply { topMargin = u(6) })
        val scroll = ScrollView(ctx).apply { isVerticalScrollBarEnabled = true }
        scroll.addView(checkText, FrameLayout.LayoutParams(match, wrap))
        panel.addView(scroll, ll(match, 0, 1f).apply { topMargin = u(12) })
        val row = row()
        listOf<Pair<String, () -> Unit>>(
            "ALLOW MUSIC INFO" to { actions.openMusicAccess() },
            "APP INFO" to { actions.openAppInfo() },
            "BLUETOOTH APP" to { showCheck(false); actions.chooseFor(Slot.BLUETOOTH) },
            "CLOSE" to { showCheck(false) },
        ).forEachIndexed { i, (name, onTap) ->
            val b = ctx.label(px(14), Palette.INK, Fonts.semi, 0.12f).apply {
                text = name
                gravity = Gravity.CENTER
                setPadding(u(22), 0, u(22), 0)
                background = roundRect(0, px(24), Palette.BORDER, u(1))
                foreground = ripple(roundRect(Palette.WHITE, px(24)))
                isClickable = true
                setOnClickListener { onTap() }
            }
            row.addView(b, ll(wrap, u(48)).apply { if (i > 0) leftMargin = u(10) })
        }
        panel.addView(row, ll(wrap, wrap).apply { topMargin = u(14) })
        check.addView(panel, FrameLayout.LayoutParams(match, match).apply { setMargins(u(44), u(26), u(44), u(26)) })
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

    // Speed alert: a small panel under the speed with a few limits. Above the limit the speed turns amber.
    private fun buildPicker() {
        picker.visibility = View.GONE
        picker.setBackgroundColor(Palette.PICKER_SCRIM)
        picker.isClickable = true
        picker.setOnClickListener { showPicker(false) }
        val panel = column().apply {
            background = roundRect(Palette.PANEL, px(24), Palette.BORDER, u(1))
            setPadding(u(24), u(20), u(24), u(24))
            isClickable = true // a tap on the panel itself keeps it open
        }
        panel.addView(ctx.label(px(12), Palette.MUTED, Fonts.semi, 0.22f).apply { text = "SPEED ALERT" }, ll(wrap, wrap))
        panel.addView(ctx.label(px(17), Palette.INK, Fonts.regular).apply { text = "The speed turns amber above this." }, ll(wrap, wrap).apply { topMargin = u(8) })
        val choices = row()
        listOf(0, 50, 80, 100, 120, 140).forEachIndexed { i, value ->
            val chip = ctx.label(px(16), Palette.INK, Fonts.semi, 0.08f, tabular = true).apply {
                text = if (value == 0) "OFF" else value.toString()
                gravity = Gravity.CENTER
                isClickable = true
                contentDescription = if (value == 0) "No speed alert" else "Alert above $value km/h"
                foreground = ripple(roundRect(Palette.WHITE, px(24)))
                setOnClickListener { chooseLimit(value) }
            }
            chips.add(value to chip)
            choices.addView(chip, ll(u(64), u(48)).apply { if (i > 0) leftMargin = u(8) })
        }
        panel.addView(choices, ll(wrap, wrap).apply { topMargin = u(18) })
        picker.addView(panel, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.END).apply { rightMargin = u(40); topMargin = u(84) })
    }

    private fun paintChips() {
        for ((value, chip) in chips) {
            val on = value == limit
            chip.background = if (on) roundRect(Palette.INK, px(24)) else roundRect(0, px(24), Palette.BORDER, u(1))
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

    /** The limit's tick on the drive view's bar, and the colour for the current speed. */
    private fun applyLimit() {
        driveBar.mark = if (limit > 0) limit / 180f else -1f
        checkAlert()
    }

    /** Amber above the limit. It turns back only below the limit, so a speed hovering on it doesn't flicker. */
    private fun checkAlert() {
        val k = kmhNow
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
        val textColor = mix(shown.ink, Palette.ALERT, level)
        speed.setTextColor(textColor)
        driveSpeed.setTextColor(textColor)
        driveBar.fill = mix(shown.ink, Palette.ALERT, level)
    }

    // Colours: a panel under the time. Auto, Day or Night, and which day and night colours. It stays open to compare;
    // the screen behind shows a set as soon as it is tapped, a day set by day colours even at night, and goes back to
    // what the time calls for when the panel closes.
    private fun buildLookPicker() {
        lookPicker.visibility = View.GONE
        lookPicker.setBackgroundColor(0x33000000) // light: the colours behind are the preview
        lookPicker.isClickable = true
        lookPicker.setOnClickListener { showLookPicker(false) }
        val panel = column().apply {
            background = roundRect(Palette.PANEL, px(24), Palette.BORDER, u(1))
            setPadding(u(24), u(20), u(24), u(22))
            isClickable = true
        }
        panel.addView(ctx.label(px(12), Palette.MUTED, Fonts.semi, 0.22f).apply { text = "COLOURS" }, ll(wrap, wrap))
        val modes = row()
        Looks.Mode.values().forEachIndexed { i, m ->
            val chip = ctx.label(px(16), Palette.INK, Fonts.semi, 0.08f).apply {
                text = m.label.uppercase(Locale.ROOT)
                gravity = Gravity.CENTER
                isClickable = true
                contentDescription = m.label + ". " + m.hint
                foreground = ripple(roundRect(Palette.WHITE, px(24)))
                setOnClickListener { chooseMode(m) }
            }
            modeChips.add(m to chip)
            modes.addView(chip, ll(u(104), u(48)).apply { if (i > 0) leftMargin = u(8) })
        }
        panel.addView(modes, ll(wrap, wrap).apply { topMargin = u(14) })
        panel.addView(modeHint, ll(wrap, wrap).apply { topMargin = u(12) })

        for ((heading, sets) in listOf("DAY COLOURS" to Looks.DAYS, "NIGHT COLOURS" to Looks.NIGHTS)) {
            panel.addView(ctx.label(px(12), Palette.MUTED, Fonts.semi, 0.22f).apply { text = heading }, ll(wrap, wrap).apply { topMargin = u(20) })
            val choices = row()
            sets.forEachIndexed { i, c ->
                val cell = column().apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    isClickable = true
                    contentDescription = "${c.name} " + heading.lowercase(Locale.ROOT)
                    setOnClickListener { chooseColours(c) }
                }
                // The swatch is the colours themselves: the background with the button colour in the middle. The ring
                // of the chosen one sits outside it with a gap, so it shows on light sets as well as dark ones.
                val ring = oval(0)
                val swatch = FrameLayout(ctx).apply {
                    foreground = ring
                    val disc = FrameLayout(ctx).apply {
                        background = oval(c.bg, 0x33FFFFFF, u(1))
                        addView(View(ctx).apply { background = oval(c.accent) }, FrameLayout.LayoutParams(u(16), u(16), Gravity.CENTER))
                    }
                    addView(disc, FrameLayout.LayoutParams(u(44), u(44), Gravity.CENTER))
                }
                cell.addView(swatch, ll(u(56), u(56)))
                val name = ctx.label(px(13), Palette.MUTED, Fonts.medium).apply { text = c.name; gravity = Gravity.CENTER }
                cell.addView(name, ll(wrap, wrap).apply { topMargin = u(8) })
                swatches.add(Triple(c, ring, name))
                choices.addView(cell, ll(u(68), wrap).apply { if (i > 0) leftMargin = u(6) })
            }
            panel.addView(choices, ll(wrap, wrap).apply { topMargin = u(12) })
        }
        lookPicker.addView(panel, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START).apply { leftMargin = u(40); topMargin = u(84) })
    }

    private fun paintLookChoices() {
        for ((m, chip) in modeChips) {
            val on = m == Looks.mode
            chip.background = if (on) roundRect(Palette.INK, px(24)) else roundRect(0, px(24), Palette.BORDER, u(1))
            chip.setTextColor(if (on) Palette.DARK else Palette.INK)
        }
        modeHint.text = Looks.mode.hint
        for ((c, ring, name) in swatches) {
            val on = c === Looks.day || c === Looks.night
            ring.setStroke(u(2), if (on) Palette.INK else 0)
            name.setTextColor(if (on) Palette.INK else Palette.MUTED)
        }
    }

    private fun showLookPicker(on: Boolean) {
        lookPicker.animate().cancel()
        if (on) {
            paintLookChoices()
            lookPicker.alpha = 0f
            lookPicker.visibility = View.VISIBLE
            lookPicker.animate().alpha(1f).setDuration(160).withLayer().start()
        } else if (lookPicker.visibility == View.VISIBLE) {
            lookPicker.animate().alpha(0f).setDuration(140).withLayer().withEndAction { lookPicker.visibility = View.GONE }.start()
            if (preview != null) {
                preview = null
                showLook()
            }
        }
    }

    private fun chooseMode(m: Looks.Mode) {
        Looks.setMode(ctx, m)
        preview = null
        paintLookChoices()
        updateSky(Calendar.getInstance(), force = true)
    }

    private fun chooseColours(c: Looks.Colours) {
        Looks.choose(ctx, c)
        preview = if (c in Looks.DAYS) 1f else 0f
        paintLookChoices()
        showLook()
    }

    // ---- Start-up, clock, sky, speed ----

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

    /** The start-up moment: the colour fades in from dark, then the top, the title and the buttons rise into place. */
    fun intro() {
        if (drive.visibility == View.VISIBLE) {
            drive.animate().cancel()
            drive.visibility = View.GONE
            content.animate().cancel()
            content.alpha = 1f
            content.visibility = View.VISIBLE
        }
        for (overlay in arrayOf(picker, lookPicker, check)) {
            overlay.animate().cancel()
            overlay.visibility = View.GONE
        }
        if (preview != null) {
            preview = null
            showLook()
        }
        raiseCurtain()
        curtain.animate().alpha(0f).setDuration(900).setInterpolator(DecelerateInterpolator())
            .withEndAction { curtain.visibility = View.GONE }.start()
        val ease = DecelerateInterpolator(1.6f)
        arrayOf(header, stage, footer).forEachIndexed { i, v ->
            v.animate().cancel()
            v.alpha = 0f
            v.translationY = px(16)
            v.animate().alpha(1f).translationY(0f).setStartDelay(250L + 150L * i).setDuration(600).setInterpolator(ease).withLayer().start()
        }
    }

    /** Called once a second. Text only changes once a minute, when the clock does. */
    fun tick(now: Calendar, use24h: Boolean) {
        this.now = now
        if (inCall && Calls.state == Calls.State.TALKING && !flashing) {
            labelText = callLabel(Calls.state)
            caption.setIfChanged(labelText)
        }
        val hour = now.get(Calendar.HOUR_OF_DAY)
        val minute = now.get(Calendar.MINUTE)
        val key = hour * 60 + minute + if (use24h) 0 else 10_000
        if (key == lastClockKey) return
        lastClockKey = key
        val shownHour = if (use24h) String.format(Locale.ROOT, "%02d", hour) else (if (hour % 12 == 0) 12 else hour % 12).toString()
        clockText = String.format(Locale.ROOT, "%s:%02d", shownHour, minute)
        ampmText = if (use24h) "" else if (hour < 12) "AM" else "PM"
        headerTime.setIfChanged(clockText + if (ampmText.isEmpty()) "" else " $ampmText")
        driveClock.setIfChanged(headerTime.text)
        dateLine()
        if (idle) {
            heroText = clockText
            heroSub = if (!musicAccess) "Tap here to allow it" else idleSub()
            title.text = heroText
            sub.setIfChanged(heroSub)
        }
        updateSky(now)
        updateTrip(now.timeInMillis)
    }

    private fun dateLine() {
        headerDate.setIfChanged(shortDate.format(now.time) + if (weatherText.isEmpty()) "" else " · $weatherText")
    }

    /**
     * Auto: day colours while the sun is well up at the car's position, night colours once it is low, and about
     * 20 minutes of slow change between (one small step a minute). Headlights on mean night colours at once (a
     * tunnel, a garage). Day or Night: always that.
     */
    private fun updateSky(c: Calendar, force: Boolean = false) {
        val f = when (Looks.mode) {
            Looks.Mode.DAY -> 1f
            Looks.Mode.NIGHT -> 0f
            Looks.Mode.AUTO -> if (Lights.on == true) 0f else
                Sky.dayness(c.timeInMillis, Place.lat, Place.lon, c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE))
        }
        Looks.dayness = f
        if (f == dayness && !force) return
        dayness = f
        showLook()
    }

    /** The position moved or the headlights changed: redo the colours now rather than at the next minute. */
    fun placeChanged() {
        updateSky(Calendar.getInstance())
    }

    fun setSpeed(kmh: Int?) {
        this.kmhNow = kmh
        val shownSpeed = kmh?.toString() ?: "—"
        speed.setIfChanged(shownSpeed)
        driveSpeed.setIfChanged(shownSpeed)
        driveBar.fraction = (kmh ?: 0) / 180f
        checkAlert()
    }

    /** Heading and trip, after a new GPS fix: shown in the drive view. */
    fun updateTrip(ms: Long = System.currentTimeMillis()) {
        val parts = ArrayList<String>(3)
        Trip.heading?.let { parts.add(compass(it)) }
        parts.addAll(Trip.parts(ms))
        driveInfo.setIfChanged(parts.joinToString("  ·  "))
    }

    private fun compass(degrees: Float): String {
        val d = ((degrees % 360f) + 360f) % 360f
        val names = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        return "${names[((d + 22.5f) / 45f).toInt() % 8]} ${d.roundToInt() % 360}°"
    }

    /** "3°  CLEAR" from the weather service, shown as "3° clear" after the date. */
    fun setWeather(value: String?) {
        weatherText = value.orEmpty().replace(Regex("\\s+"), " ").trim().lowercase(Locale.getDefault())
        dateLine()
    }

    private companion object {
        val NIGHT_BG = 0xFF0F1424.toInt()
        val NIGHT_ACCENT = 0xFFFFB547.toInt()
    }
}
