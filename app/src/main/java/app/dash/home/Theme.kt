package app.dash.home

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

object Palette {
    val ACCENT = 0xFFD4B47A.toInt()
    val INK = 0xFFEDEEF0.toInt()
    val MUTED = 0xFF8A8F98.toInt()
    val CARD = 0xD60E1013.toInt()
    val BORDER = 0x17FFFFFF
    val HAIR = 0x24FFFFFF
    val DARK = 0xFF060708.toInt()
    val ART_BG = 0xFF1A1D22.toInt()
    val DOCK_LINE = 0x1AFFFFFF
    val DOCK_SEP = 0x14FFFFFF
    val DRAWER_BG = 0xF5060708.toInt()
    val WHITE = 0xFFFFFFFF.toInt()
    val NIGHT_DIM = 0x38000000 // laid over the home screen at night, so white text doesn't glare
    val DRIVE_SCRIM = 0xB3060708.toInt()
    val ALERT = 0xFFF0A23C.toInt() // amber: the speed above the alert limit
    val PANEL = 0xF5101216.toInt()
    val PICKER_SCRIM = 0x80000000.toInt()
    val CURTAIN = 0xFF040506.toInt() // the start-up moment fades in from this
    val ON_ART = 0xBFEDEEF0.toInt() // second line of text, readable on a cover as well as on the dark card
}

/**
 * The cover's light: a soft oval in the cover's colours that fills this view, strongest in the middle and
 * fading smoothly to nothing at its rim. The cover is averaged down to 3x3 colours and painted once per song
 * into a picture the size of the view; each frame only draws that picture.
 */
class GlowView(context: Context) : View(context) {
    private var grid: Bitmap? = null
    private var picture: Bitmap? = null

    override fun hasOverlappingRendering() = false // fading it costs nothing extra

    /** Shows a grid made by [gridOf]; null clears the glow. */
    fun setGrid(next: Bitmap?) {
        if (next === grid) return
        grid?.recycle()
        grid = next
        render()
        invalidate()
    }

    companion object {
        /**
         * The cover as 3x3 colours, each the average of its part of the cover (a plain downscale to 3x3 would
         * sample only a few pixels), at an even brightness so dark covers glow too. Grey or black parts take
         * [tint], the card's accent.
         */
        fun gridOf(cover: Bitmap?, tint: Int): Bitmap? {
            if (cover == null) return null
            return try {
                val small = Bitmap.createScaledBitmap(cover, 24, 24, true)
                val px = IntArray(24 * 24)
                small.getPixels(px, 0, 24, 0, 0, 24, 24)
                if (small !== cover) small.recycle()
                val tintHsv = FloatArray(3).also { Color.colorToHSV(tint, it) }
                val hsv = FloatArray(3)
                val out = IntArray(9)
                for (gy in 0..2) for (gx in 0..2) {
                    var r = 0
                    var g = 0
                    var b = 0
                    for (y in gy * 8 until gy * 8 + 8) for (x in gx * 8 until gx * 8 + 8) {
                        val c = px[y * 24 + x]
                        r += (c shr 16) and 255
                        g += (c shr 8) and 255
                        b += c and 255
                    }
                    Color.colorToHSV(Color.rgb(r / 64, g / 64, b / 64), hsv)
                    if (hsv[1] < 0.22f || hsv[2] < 0.12f) {
                        hsv[0] = tintHsv[0]
                        hsv[1] = tintHsv[1]
                    }
                    hsv[1] = hsv[1].coerceIn(0.25f, 0.6f) // light, not neon
                    hsv[2] = 0.55f + 0.35f * hsv[2]
                    out[gy * 3 + gx] = Color.HSVToColor(hsv)
                }
                Bitmap.createBitmap(out, 3, 3, Bitmap.Config.ARGB_8888)
            } catch (e: Exception) {
                null
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        render()
    }

    private fun render() {
        picture?.recycle()
        picture = null
        val g = grid ?: return
        if (width <= 0 || height <= 0) return
        val w = width
        val h = height
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawBitmap(g, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG))
        // Strength (1 - t²)², t from the middle to the rim: like light, no edge anywhere. Dithered, so the faint
        // outer part doesn't band on a dark sky.
        val ts = floatArrayOf(0f, 0.2f, 0.4f, 0.6f, 0.8f, 1f)
        val alphas = IntArray(ts.size) { i ->
            val k = 1f - ts[i] * ts[i]
            ((k * k * 255f).roundToInt() shl 24)
        }
        val radius = w / 2f
        val mask = RadialGradient(radius, h / 2f, radius, alphas, ts, Shader.TileMode.CLAMP)
        mask.setLocalMatrix(Matrix().apply { setScale(1f, h.toFloat() / w, radius, h / 2f) })
        val fade = Paint(Paint.DITHER_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            shader = mask
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), fade)
        picture = bmp
    }

    override fun onDraw(canvas: Canvas) {
        picture?.let { canvas.drawBitmap(it, 0f, 0f, null) }
    }
}

/** A row that turns a sideways swipe into [onSwipe] (true when swiped left, for the next track); taps still reach its children. */
class SwipeRow(context: Context, private val minDistance: Float, private val onSwipe: (next: Boolean) -> Unit) : LinearLayout(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop * 2
    private var downX = 0f
    private var downY = 0f
    private var swiping = false

    init {
        orientation = HORIZONTAL
        isBaselineAligned = false
    }

    private fun track(e: MotionEvent) {
        val dx = abs(e.x - downX)
        if (!swiping && dx > slop && dx > abs(e.y - downY) * 1.5f) {
            swiping = true
            parent?.requestDisallowInterceptTouchEvent(true)
        }
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; swiping = false }
            MotionEvent.ACTION_MOVE -> track(e)
        }
        return swiping
    }

    @SuppressLint("ClickableViewAccessibility") // the buttons inside stay the accessible way to skip
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; swiping = false }
            MotionEvent.ACTION_MOVE -> track(e)
            MotionEvent.ACTION_UP -> {
                if (swiping && abs(e.x - downX) >= minDistance) onSwipe(e.x < downX)
                swiping = false
            }
            MotionEvent.ACTION_CANCEL -> swiping = false
        }
        return true
    }
}

object Fonts {
    lateinit var thin: Typeface
    lateinit var extraLight: Typeface
    lateinit var light: Typeface
    lateinit var regular: Typeface
    lateinit var medium: Typeface
    lateinit var semi: Typeface

    fun load(context: Context) {
        if (::thin.isInitialized) return
        val a = context.assets
        thin = Typeface.createFromAsset(a, "fonts/barlow_thin.ttf")
        extraLight = Typeface.createFromAsset(a, "fonts/barlow_extralight.ttf")
        light = Typeface.createFromAsset(a, "fonts/barlow_light.ttf")
        regular = Typeface.createFromAsset(a, "fonts/barlow_regular.ttf")
        medium = Typeface.createFromAsset(a, "fonts/barlow_medium.ttf")
        semi = Typeface.createFromAsset(a, "fonts/barlow_semicondensed_medium.ttf")
    }
}

/** Sun or moon, in design units (1280x720). */
class Body(val x: Float, val y: Float, val r: Float, val color: Int, val halo: Int)

/** One time of day: sky from top to horizon, a glow on the horizon, four ridges far to near, light on the ridge tops. */
class Scene(
    val skyTop: Int,
    val skyHorizon: Int,
    val glow: Int,
    val ridges: IntArray,
    val rim: Int,
    val body: Body,
    val stars: Float,
)

private fun argb(v: Long) = v.toInt()

object Scenes {
    val night = Scene(
        argb(0xFF04060B), argb(0xFF101A28), argb(0x592C4468),
        intArrayOf(argb(0xFF121B27), argb(0xFF0C121A), argb(0xFF080C12), argb(0xFF040608)),
        argb(0x406F86A8), Body(560f, 345f, 24f, argb(0xF0E6EAF0), argb(0x2EE6EAF0)), 1f
    )
    val dawn = Scene(
        argb(0xFF0D0E1B), argb(0xFF3B2B40), argb(0x59C9826A),
        intArrayOf(argb(0xFF261F30), argb(0xFF19161F), argb(0xFF100E15), argb(0xFF07070B)),
        argb(0x40E0A98C), Body(470f, 398f, 30f, argb(0xFFF4C9A0), argb(0x40F4C9A0)), 0.35f
    )
    // Day reads as day on a car screen in daylight: a soft blue sky and a warm sun. The first day sky, dark slate
    // with a pale sun, looked like night with a moon on the unit (user, 2026-12-09). The near ridges stay dark
    // under the dock and the cards.
    val day = Scene(
        argb(0xFF1A2E45), argb(0xFF6283A1), argb(0x4DD3E3F0),
        intArrayOf(argb(0xFF425870), argb(0xFF2E4054), argb(0xFF1C2836), argb(0xFF0C121A)),
        argb(0x4DEAF1F7), Body(600f, 300f, 20f, argb(0xFFFFF7E6), argb(0x66FFF1D6)), 0f
    )
    val dusk = Scene(
        argb(0xFF120A0F), argb(0xFF4C2517), argb(0x4DFF7A3D),
        intArrayOf(argb(0xFF2B1812), argb(0xFF1C100D), argb(0xFF120A08), argb(0xFF080505)),
        argb(0x4DFF9A62), Body(565f, 392f, 34f, argb(0xFFFF8A4C), argb(0x55FF8A4C)), 0.2f
    )

    fun forHour(hour: Int): Scene = when (hour) {
        in 5..7 -> dawn
        in 8..16 -> day
        in 17..19 -> dusk
        else -> night
    }
}

/**
 * The landscape behind everything: sky, stars, sun or moon, four mountain ridges with light on their tops.
 * It is painted once into a picture whenever the time of day changes, so each frame only copies that picture.
 */
class SceneView(context: Context) : View(context) {
    var scene: Scene = Scenes.night
        private set
    private var moonPhase = 0.5f
    private var south = false

    /** Repaints only when the time of day changes, or when tonight's moon would look different. */
    fun show(next: Scene, phase: Float, southern: Boolean) {
        val moonChanged = next === Scenes.night && (abs(phase - moonPhase) > 0.01f || southern != south)
        if (next === scene && !moonChanged) return
        scene = next
        moonPhase = phase
        south = southern
        render()
        invalidate()
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var picture: Bitmap? = null

    // Start point, then cubic segments (two control points and an end point each), far ridge first.
    private val ridges = arrayOf(
        floatArrayOf(
            0f, 420f, 140f, 395f, 260f, 410f, 380f, 392f, 500f, 374f, 620f, 400f, 760f, 402f,
            900f, 404f, 1010f, 370f, 1120f, 380f, 1230f, 390f, 1250f, 382f, 1280f, 385f
        ),
        floatArrayOf(
            0f, 470f, 120f, 430f, 220f, 455f, 330f, 420f, 440f, 385f, 560f, 380f, 690f, 410f,
            820f, 440f, 930f, 450f, 1040f, 405f, 1150f, 360f, 1220f, 380f, 1280f, 400f
        ),
        floatArrayOf(
            0f, 540f, 150f, 500f, 260f, 530f, 400f, 505f, 540f, 480f, 650f, 470f, 800f, 500f,
            950f, 530f, 1050f, 545f, 1180f, 510f, 1310f, 475f, 1260f, 495f, 1280f, 500f
        ),
        floatArrayOf(
            0f, 612f, 180f, 586f, 330f, 602f, 480f, 590f, 630f, 578f, 760f, 566f, 920f, 586f,
            1080f, 606f, 1160f, 610f, 1280f, 590f
        )
    )

    // Stars in design units: x, y, radius, brightness. Fixed, so the sky never jumps between redraws.
    private val starField: FloatArray = Random(7).let { rnd ->
        FloatArray(150 * 4).also { a ->
            for (i in 0 until 150) {
                a[i * 4] = rnd.nextFloat() * 1280f
                a[i * 4 + 1] = rnd.nextFloat() * rnd.nextFloat() * 400f // thicker near the top
                a[i * 4 + 2] = 0.5f + rnd.nextFloat() * (if (rnd.nextInt(12) == 0) 1.3f else 0.7f)
                a[i * 4 + 3] = 0.25f + rnd.nextFloat() * 0.65f
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        render()
    }

    private fun render() {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val bmp = picture?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                picture?.recycle()
                picture = it
            }
        val c = Canvas(bmp)
        val sx = w / 1280f
        val sy = h / 720f
        val sr = min(sx, sy)
        val s = scene
        paint.reset()
        paint.isAntiAlias = true

        // Sky, darkest at the top.
        paint.shader = LinearGradient(0f, 0f, 0f, 450f * sy, s.skyTop, s.skyHorizon, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)

        // Glow on the horizon: a wide, flat ellipse behind the mountains, kept low so text above stays readable.
        val gx = s.body.x * sx
        val gy = 430f * sy
        c.save()
        c.scale(1f, 0.45f, gx, gy)
        paint.shader = RadialGradient(gx, gy, 420f * sx, s.glow, s.glow and 0x00FFFFFF, Shader.TileMode.CLAMP)
        c.drawCircle(gx, gy, 420f * sx, paint)
        c.restore()
        paint.shader = null

        // Stars.
        if (s.stars > 0f) {
            for (i in 0 until starField.size / 4) {
                val alpha = (starField[i * 4 + 3] * s.stars * 255).toInt().coerceIn(0, 255)
                paint.color = Color.argb(alpha, 235, 240, 248)
                c.drawCircle(starField[i * 4] * sx, starField[i * 4 + 1] * sy, starField[i * 4 + 2] * sr, paint)
            }
        }

        // Sun, or tonight's moon, with a soft halo.
        val b = s.body
        val bx = b.x * sx
        val by = b.y * sy
        val br = b.r * sr
        if (s === Scenes.night) {
            drawMoon(c, bx, by, br, b)
        } else {
            paint.shader = RadialGradient(bx, by, br * 3.6f, b.halo, b.halo and 0x00FFFFFF, Shader.TileMode.CLAMP)
            c.drawCircle(bx, by, br * 3.6f, paint)
            paint.shader = null
            paint.color = b.color
            c.drawCircle(bx, by, br, paint)
        }

        // Ridges far to near; the far ones catch a thin line of light along the top.
        val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = max(1f, 1.2f * sr)
            strokeJoin = Paint.Join.ROUND
            color = s.rim
        }
        for (i in ridges.indices) {
            val edge = edgePath(ridges[i], sx, sy)
            val fill = Path(edge).apply {
                lineTo(w.toFloat(), h.toFloat())
                lineTo(0f, h.toFloat())
                close()
            }
            paint.color = s.ridges[i]
            c.drawPath(fill, paint)
            when (i) {
                0, 1 -> c.drawPath(edge, rim)
                2 -> {
                    rim.alpha = Color.alpha(s.rim) / 2
                    c.drawPath(edge, rim)
                }
            }
        }
    }

    /**
     * The moon as it looks tonight: the lit part bounded by the edge on one side and the terminator (an ellipse
     * that sweeps across as the month goes on) on the other; the dark part faintly visible, as earthshine.
     */
    private fun drawMoon(c: Canvas, x: Float, y: Float, r: Float, b: Body) {
        val angle = moonPhase * 2.0 * PI
        val lit = ((1.0 - cos(angle)) / 2.0).toFloat() // 0 new … 1 full
        val haloAlpha = (Color.alpha(b.halo) * (0.25f + 0.75f * lit)).toInt()
        val halo = (b.halo and 0x00FFFFFF) or (haloAlpha shl 24)
        paint.shader = RadialGradient(x, y, r * 3.6f, halo, halo and 0x00FFFFFF, Shader.TileMode.CLAMP)
        c.drawCircle(x, y, r * 3.6f, paint)
        paint.shader = null
        paint.color = (b.color and 0x00FFFFFF) or (0x1C shl 24)
        c.drawCircle(x, y, r, paint)
        if (lit < 0.01f) return
        val terminator = cos(angle).toFloat()
        val waxing = moonPhase < 0.5f
        val side = if (waxing != south) 1f else -1f // north of the equator a waxing moon is lit on the right
        val path = Path()
        val steps = 24
        for (i in 0..steps) {
            val t = PI * i / steps
            val px = x + side * r * sin(t).toFloat()
            val py = y - r * cos(t).toFloat()
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        for (i in steps downTo 0) {
            val t = PI * i / steps
            path.lineTo(x + side * terminator * r * sin(t).toFloat(), y - r * cos(t).toFloat())
        }
        path.close()
        paint.color = b.color
        c.drawPath(path, paint)
    }

    private fun edgePath(r: FloatArray, sx: Float, sy: Float): Path = Path().apply {
        moveTo(r[0] * sx, r[1] * sy)
        var j = 2
        while (j + 5 < r.size) {
            cubicTo(r[j] * sx, r[j + 1] * sy, r[j + 2] * sx, r[j + 3] * sy, r[j + 4] * sx, r[j + 5] * sy)
            j += 6
        }
    }

    override fun onDraw(canvas: Canvas) {
        picture?.let { canvas.drawBitmap(it, 0f, 0f, null) }
    }
}

/**
 * Now and then at night, a faint shooting star across the upper sky. It draws nothing the rest of the time,
 * and while it flies (under a second) only this view redraws.
 */
class StreakView(context: Context) : View(context) {
    private val tail = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val head = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val rnd = Random()
    private var animator: ValueAnimator? = null
    private var progress = -1f
    private var startX = 0f
    private var startY = 0f
    private var angle = 0f
    private var travel = 0f
    private var length = 0f

    fun shoot(scale: Float) {
        if (animator?.isRunning == true || width == 0 || height == 0) return
        val sx = width / 1280f
        val sy = height / 720f
        startX = (120f + rnd.nextFloat() * 560f) * sx
        startY = (30f + rnd.nextFloat() * 170f) * sy
        val dip = 18f + rnd.nextFloat() * 17f
        angle = if (rnd.nextBoolean()) dip else 180f - dip
        travel = (240f + rnd.nextFloat() * 120f) * scale
        length = (110f + rnd.nextFloat() * 80f) * scale
        tail.strokeWidth = max(1f, 1.4f * scale)
        tail.shader = LinearGradient(-length, 0f, 0f, 0f, 0x00FFFFFF, 0xCCFFFFFF.toInt(), Shader.TileMode.CLAMP)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 950L
            interpolator = LinearInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    progress = -1f
                    invalidate()
                }
            })
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val p = progress
        if (p < 0f) return
        val fade = when {
            p < 0.15f -> p / 0.15f
            p > 0.6f -> (1f - p) / 0.4f
            else -> 1f
        }
        val rad = Math.toRadians(angle.toDouble())
        canvas.save()
        canvas.translate(startX + travel * p * cos(rad).toFloat(), startY + travel * p * sin(rad).toFloat())
        canvas.rotate(angle)
        tail.alpha = (fade * 255).toInt()
        canvas.drawLine(-length * min(1f, p * 4f), 0f, 0f, 0f, tail)
        head.alpha = (fade * 230).toInt()
        canvas.drawCircle(0f, 0f, tail.strokeWidth * 0.9f, head)
        canvas.restore()
    }
}

/** A thin track with a filled part; changing it only redraws this view. */
class BarView(context: Context, private val track: Int, fill: Int) : View(context) {
    var fill = fill
        set(value) {
            if (value != field) {
                field = value
                invalidate()
            }
        }

    var fraction = 0f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (v != field) {
                field = v
                invalidate()
            }
        }

    /** A small tick across the track (the speed alert's limit); negative for none. */
    var mark = -1f
        set(value) {
            if (value != field) {
                field = value
                invalidate()
            }
        }

    private val paint = Paint()

    override fun onDraw(canvas: Canvas) {
        paint.color = track
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        if (fraction > 0f) {
            paint.color = fill
            canvas.drawRect(0f, 0f, width * fraction, height.toFloat(), paint)
        }
        if (mark in 0f..1f) {
            val x = width * mark
            val half = max(1f, height.toFloat())
            paint.color = Palette.ALERT
            canvas.drawRect(x - half, -height * 3f, x + half, height * 4f, paint)
        }
    }
}

fun roundRect(fill: Int, radius: Float, stroke: Int = 0, strokeWidth: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radius
        if (strokeWidth > 0) setStroke(strokeWidth, stroke)
    }

fun oval(fill: Int, stroke: Int = 0, strokeWidth: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fill)
        if (strokeWidth > 0) setStroke(strokeWidth, stroke)
    }

fun ripple(mask: Drawable?): RippleDrawable =
    RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, mask)

fun Context.label(sizePx: Float, color: Int, face: Typeface, spacingEm: Float = 0f, tabular: Boolean = false): TextView =
    TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx)
        setTextColor(color)
        typeface = face
        letterSpacing = spacingEm
        includeFontPadding = false
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        if (tabular) fontFeatureSettings = "tnum"
    }

fun Context.tintedIcon(res: Int, color: Int): ImageView =
    ImageView(this).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(color)
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

/** Empty space a TextView keeps above and below its digits, so big numbers can sit tight. */
fun TextView.digitInsets(): IntArray {
    val fm = paint.fontMetrics
    val b = Rect()
    paint.getTextBounds("0123456789", 0, 10, b)
    return intArrayOf(
        (b.top - fm.ascent).toInt().coerceAtLeast(0),
        (fm.descent - b.bottom).toInt().coerceAtLeast(0)
    )
}

fun TextView.setIfChanged(value: CharSequence) {
    if (text.toString() != value.toString()) text = value
}
