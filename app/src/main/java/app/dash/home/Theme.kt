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

/** A thin track with a filled part; changing it only redraws this view. */
class BarView(context: Context, track: Int, fill: Int) : View(context) {
    var track = track
        set(value) {
            if (value != field) {
                field = value
                invalidate()
            }
        }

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
