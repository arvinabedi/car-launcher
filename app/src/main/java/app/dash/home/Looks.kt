package app.dash.home

import android.content.Context

/**
 * The colours the driver chose: Auto follows the sun and the headlights, Day and Night stay put whatever the time.
 * And which colour set for the day and which for the night.
 */
object Looks {
    enum class Mode(val key: String, val label: String, val hint: String) {
        AUTO("auto", "Auto", "Day colours while the sun is up and the headlights are off."),
        DAY("day", "Day", "Day colours all the time."),
        NIGHT("night", "Night", "Night colours all the time."),
    }

    /**
     * One set of colours: the background, the text, the play button. [muted]: how far the small grey text sits
     * from the text colour toward the background (checked at 4.5:1 or better, dusk included, Ember aside).
     */
    class Colours(val key: String, val name: String, val bg: Int, val ink: Int, val accent: Int, val muted: Float)

    private const val SOFT_WHITE = 0xFFF3F1EA.toInt()

    val DAYS = listOf(
        Colours("bone", "Bone", 0xFFECE7DD.toInt(), 0xFF121212.toInt(), 0xFF121212.toInt(), 0.34f),
        Colours("white", "White", 0xFFF5F5F3.toInt(), 0xFF111111.toInt(), 0xFF111111.toInt(), 0.34f),
        Colours("sand", "Sand", 0xFFE7DAC4.toInt(), 0xFF1E1912.toInt(), 0xFF8E4224.toInt(), 0.34f),
        Colours("mist", "Mist", 0xFFDCE3E9.toInt(), 0xFF0F161D.toInt(), 0xFF2A5680.toInt(), 0.34f),
    )

    val NIGHTS = listOf(
        Colours("navy", "Navy", 0xFF0F1424.toInt(), SOFT_WHITE, 0xFFFFB547.toInt(), 0.4f),
        Colours("black", "Black", 0xFF000000.toInt(), SOFT_WHITE, SOFT_WHITE, 0.4f),
        Colours("graphite", "Graphite", 0xFF1B1C1F.toInt(), 0xFFF1F1EF.toInt(), 0xFF7FD8C8.toInt(), 0.4f),
        Colours("forest", "Forest", 0xFF0D1A14.toInt(), 0xFFEEF2EA.toInt(), 0xFFA6DD7A.toInt(), 0.4f),
        Colours("wine", "Wine", 0xFF1D0E16.toInt(), 0xFFF5EDEF.toInt(), 0xFFFF8FA8.toInt(), 0.4f),
        // Red text on black: the least glare on an unlit road.
        Colours("ember", "Ember", 0xFF0B0505.toInt(), 0xFFFF7051.toInt(), 0xFFFF7051.toInt(), 0.26f),
    )

    var mode = Mode.AUTO
        private set
    var day = DAYS[0]
        private set
    var night = NIGHTS[0]
        private set

    /** How much day the screen shows now, 0 to 1, for the check screen. */
    var dayness = 0f

    fun load(ctx: Context) {
        val prefs = ctx.dashPrefs()
        val m = prefs.getString("look_mode", null)
        mode = Mode.values().firstOrNull { it.key == m } ?: Mode.AUTO
        val d = prefs.getString("look_day", null)
        day = DAYS.firstOrNull { it.key == d } ?: DAYS[0]
        val n = prefs.getString("look_night", null)
        night = NIGHTS.firstOrNull { it.key == n } ?: NIGHTS[0]
    }

    fun setMode(ctx: Context, value: Mode) {
        mode = value
        ctx.dashPrefs().edit().putString("look_mode", value.key).apply()
    }

    /** A day set or a night set, whichever list it is from. */
    fun choose(ctx: Context, value: Colours) {
        if (value in DAYS) {
            day = value
            ctx.dashPrefs().edit().putString("look_day", value.key).apply()
        } else {
            night = value
            ctx.dashPrefs().edit().putString("look_night", value.key).apply()
        }
    }

    fun line(): String = "Colours: ${mode.label}, day ${day.name}, night ${night.name}; now ${(dayness * 100).toInt()} % day"
}
