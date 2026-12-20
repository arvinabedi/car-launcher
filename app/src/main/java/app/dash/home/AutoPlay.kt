package app.dash.home

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Music when the car starts: after the unit boots or wakes, the first sign of the phone (a song title on Topway's
 * MCU channel, its contacts syncing, a Bluetooth connection) gets one press of play, unless something is already playing. Without such a sign nothing
 * is pressed, so the radio or a USB player never starts by surprise. Hold the play button to turn it off or on.
 */
object AutoPlay {
    private val main = Handler(Looper.getMainLooper())
    private var armedUntil = 0L
    private var phoneAt = 0L
    private val log = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    fun isOn(ctx: Context) = ctx.dashPrefs().getBoolean("auto_play", true)

    fun setOn(ctx: Context, on: Boolean) {
        ctx.dashPrefs().edit().putBoolean("auto_play", on).apply()
        if (!on) {
            armedUntil = 0L
            main.removeCallbacks(press)
        }
    }

    /** The car just started (boot or wake): watch for the phone for two minutes. */
    fun arm(ctx: Context) {
        if (!isOn(ctx)) return
        armedUntil = SystemClock.elapsedRealtime() + WINDOW_MS
        note("car started, waiting for the phone")
        if (phoneAt > 0L && SystemClock.elapsedRealtime() - phoneAt < WINDOW_MS) soon() // the phone was quicker than Dash
    }

    /** A sign that the phone is connected. */
    fun phoneHere(why: String) {
        phoneAt = SystemClock.elapsedRealtime()
        if (phoneAt < armedUntil) {
            note("phone: $why")
            soon()
        }
    }

    private fun soon() {
        main.removeCallbacks(press)
        main.postDelayed(press, SETTLE_MS) // the phone often resumes by itself; give it the chance
    }

    private val press = Runnable {
        if (armedUntil == 0L) return@Runnable
        armedUntil = 0L
        if (AutoLink.isOn) {
            note("Android Auto is on, nothing pressed")
            return@Runnable
        }
        if (Casts.musicActive()) {
            note("already playing, nothing pressed")
        } else if (Mcu.ok) {
            // Nothing is heard, so the phone isn't playing: one play/pause on the MCU channel starts it.
            Mcu.control(Mcu.PLAY_PAUSE)
            note("pressed play on Topway's MCU channel")
        } else {
            MediaHub.play()
            note("pressed play")
            Log.i("Dash", "auto play: pressed play")
        }
    }

    private fun note(line: String) {
        log.addFirst("${clock.format(Date())} $line")
        while (log.size > 4) log.removeLast()
    }

    /** For the check screen. */
    fun lines(ctx: Context): List<String> =
        listOf("Music when the car starts: " + if (isOn(ctx)) "on (hold play to turn off)" else "off (hold play to turn on)") +
            log.map { "   $it" }

    private const val WINDOW_MS = 120_000L
    private const val SETTLE_MS = 5_000L
}
