package app.dash.home

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Temperature and a word for the sky, from Open-Meteo (free, no account), for a position rounded to about 1 km.
 * Checked at most every 30 minutes, only while the home screen shows; a failed check is tried again in 5.
 */
object Weather {
    var text: String? = null
        private set
    var onChange: (() -> Unit)? = null

    private var checkedAt = 0L
    private var busy = false
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun refresh(lat: Double?, lon: Double?) {
        if (lat == null || lon == null || busy) return
        val now = SystemClock.elapsedRealtime()
        if (checkedAt != 0L && now - checkedAt < 30 * 60_000L) return
        busy = true
        val url = String.format(
            Locale.ROOT,
            "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f&current=temperature_2m,weather_code",
            lat, lon
        )
        worker.execute {
            val result = try {
                httpGet(url)?.let { parse(String(it, Charsets.UTF_8)) }
            } catch (e: Exception) {
                null
            }
            main.post {
                busy = false
                checkedAt = if (result != null) now else now - 25 * 60_000L
                if (result != null && result != text) {
                    text = result
                    onChange?.invoke()
                }
            }
        }
    }

    private fun parse(json: String): String? {
        val current = JSONObject(json).optJSONObject("current") ?: return null
        if (!current.has("temperature_2m")) return null
        val degrees = current.getDouble("temperature_2m").roundToInt()
        val word = word(current.optInt("weather_code", -1))
        return if (word.isEmpty()) "$degrees°" else "$degrees°  $word"
    }

    /** WMO weather codes, in the fewest words. */
    private fun word(code: Int): String = when (code) {
        0 -> "CLEAR"
        1 -> "MOSTLY CLEAR"
        2 -> "PARTLY CLOUDY"
        3 -> "CLOUDY"
        45, 48 -> "FOG"
        51, 53, 55, 56, 57 -> "DRIZZLE"
        61, 63, 65, 66, 67 -> "RAIN"
        71, 73, 75, 77 -> "SNOW"
        80, 81, 82 -> "SHOWERS"
        85, 86 -> "SNOW SHOWERS"
        95, 96, 99 -> "STORM"
        else -> ""
    }
}
