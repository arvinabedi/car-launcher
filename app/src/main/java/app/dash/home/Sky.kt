package app.dash.home

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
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
        val (alt, rising) = sun(ms, lat, lon)
        return when {
            alt >= 8.0 -> Scenes.day
            alt <= -6.0 -> Scenes.night
            rising -> Scenes.dawn
            else -> Scenes.dusk
        }
    }

    /** How far the moon is through its month: 0 new, 0.25 first quarter, 0.5 full, 0.75 last quarter. */
    fun moonPhase(ms: Long): Float {
        val sinceNewMoon = ms / DAY_MS + UNIX_EPOCH_JD - 2451550.26 // new moon of 6 January 2000
        val p = (sinceNewMoon / 29.530588853) % 1.0
        return (if (p < 0) p + 1 else p).toFloat()
    }
}
