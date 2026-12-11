package app.dash.home

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The real sky over the car, worked out from the clock and a rough position: no internet needed.
 * Accurate to a few minutes, which is all a painted landscape needs.
 */
object Sky {
    private const val DAY_MS = 86_400_000.0
    private const val UNIX_EPOCH_JD = 2440587.5

    /** Days since 1 January 2000, 12:00 UTC. */
    private fun j2000(ms: Long) = ms / DAY_MS + UNIX_EPOCH_JD - 2451545.0

    /** The sun's height above the horizon in degrees, and whether it is still climbing (morning). */
    fun sun(ms: Long, lat: Double, lon: Double): Pair<Double, Boolean> {
        val d = j2000(ms)
        val g = Math.toRadians((357.529 + 0.98560028 * d) % 360.0)
        val q = (280.459 + 0.98564736 * d) % 360.0
        val l = Math.toRadians(q + 1.915 * sin(g) + 0.020 * sin(2 * g))
        val e = Math.toRadians(23.439 - 0.00000036 * d)
        val ra = atan2(cos(e) * sin(l), cos(l))
        val dec = asin(sin(e) * sin(l))
        val gmstHours = (18.697374558 + 24.06570982441908 * d) % 24.0
        var ha = Math.toRadians(gmstHours * 15.0 + lon) - ra
        ha = ((ha + PI) % (2 * PI) + 2 * PI) % (2 * PI) - PI
        val la = Math.toRadians(lat)
        val alt = Math.toDegrees(asin(sin(la) * sin(dec) + cos(la) * cos(dec) * cos(ha)))
        return alt to (ha < 0)
    }

    /**
     * Night once the sun is 6° under the horizon (when the sky goes properly dark), day once it is 8° up,
     * dawn or dusk in between. Without a position yet, fixed hours stand in.
     */
    fun scene(ms: Long, lat: Double?, lon: Double?, hour: Int): Scene {
        if (lat == null || lon == null) return Scenes.forHour(hour)
        val (alt, rising) = sun(sunTime(ms, lon), lat, lon)
        return when {
            alt >= 8.0 -> Scenes.day
            alt <= -6.0 -> Scenes.night
            rising -> Scenes.dawn
            else -> Scenes.dusk
        }
    }

    /**
     * How much day the colours show: 1 once the sun is 10° up, 0 below 6°, eased in between, which takes about
     * 20 minutes at sunrise and sunset. Without a position yet, 7:50–8:10 and 16:50–17:10 stand in.
     */
    fun dayness(ms: Long, lat: Double?, lon: Double?, minuteOfDay: Int): Float {
        val t = if (lat == null || lon == null) {
            min((minuteOfDay - 470) / 20f, (1030 - minuteOfDay) / 20f)
        } else {
            ((sun(sunTime(ms, lon), lat, lon).first - 6.0) / 4.0).toFloat()
        }.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * The moment the sun is read for. Head units often keep a wrong time zone (China's, or UTC) and have their clock
     * set by hand until it reads right, which leaves the real time hours off. When the zone is more than 3 hours from
     * the one the car's longitude suggests, the clock's face is taken as true local time instead.
     */
    fun sunTime(ms: Long, lon: Double): Long {
        val zone = TimeZone.getDefault().getOffset(ms).toLong()
        val solar = (lon / 15.0 * 3_600_000.0).toLong()
        return if (abs(zone - solar) > 3 * 3_600_000L) ms + zone - solar else ms
    }

    private fun name(s: Scene) = when (s) {
        Scenes.day -> "day"
        Scenes.night -> "night"
        Scenes.dawn -> "dawn"
        else -> "dusk"
    }

    /** For the check screen: what the sky shows now and why. */
    fun status(ms: Long, lat: Double?, lon: Double?): String {
        val tz = TimeZone.getDefault()
        val off = tz.getOffset(ms) / 60_000
        val zone = "${tz.id} (UTC${if (off < 0) "-" else "+"}${abs(off) / 60}:${"%02d".format(abs(off) % 60)})"
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (lat == null || lon == null) return "Sky: ${name(scene(ms, null, null, hour))} by the hour, no position yet;  time zone $zone"
        val t = sunTime(ms, lon)
        val (alt, rising) = sun(t, lat, lon)
        return "Sky: ${name(scene(ms, lat, lon, hour))}, sun ${alt.toInt()}° ${if (rising) "rising" else "setting"};  " +
            "position ${"%.2f, %.2f".format(lat, lon)};  time zone $zone" +
            if (t != ms) " (doesn't fit the position: the clock's face is used)" else ""
    }

    /** How far the moon is through its month: 0 new, 0.25 first quarter, 0.5 full, 0.75 last quarter. */
    fun moonPhase(ms: Long): Float {
        val sinceNewMoon = ms / DAY_MS + UNIX_EPOCH_JD - 2451550.26 // new moon of 6 January 2000
        val p = (sinceNewMoon / 29.530588853) % 1.0
        return (if (p < 0) p + 1 else p).toFloat()
    }
}
