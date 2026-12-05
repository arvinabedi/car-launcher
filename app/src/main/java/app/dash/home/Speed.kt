package app.dash.home

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import java.util.Locale
import kotlin.math.roundToInt

internal fun Context.dashPrefs() = getSharedPreferences("dash", Context.MODE_PRIVATE)

/** Speed and position from the unit's GPS, once a second, only while the home screen is showing. */
class SpeedSource(
    context: Context,
    private val onChange: (Int?) -> Unit,
    private val onLocation: (Location) -> Unit,
) : LocationListener {
    var kmh: Int? = null
        private set

    private val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var running = false

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        try {
            if (manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
                running = true
            }
        } catch (e: Exception) {
            running = false
        }
    }

    fun stop() {
        if (!running) return
        manager.removeUpdates(this)
        running = false
    }

    /** The newest position any app has had: enough for the sky and the weather before GPS has a fix. */
    @SuppressLint("MissingPermission")
    fun lastKnown(): Location? =
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { try { manager.getLastKnownLocation(it) } catch (e: Exception) { null } }
            .maxByOrNull { it.time }

    override fun onLocationChanged(location: Location) {
        onLocation(location)
        val raw = if (location.hasSpeed()) (location.speed * 3.6f).roundToInt() else 0
        val value = if (raw < 2) 0 else raw // GPS drifts a little when parked
        if (value != kmh) {
            kmh = value
            onChange(value)
        }
    }

    // Older Android (head units often run 9 or 10) needs these three spelled out.
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    override fun onProviderEnabled(provider: String) {}

    override fun onProviderDisabled(provider: String) {
        kmh = null
        onChange(null)
    }
}

/** Where the car roughly is, for the sky and the weather. Kept between starts; only moves after 5 km. */
object Place {
    var lat: Double? = null
        private set
    var lon: Double? = null
        private set

    fun load(context: Context) {
        val parts = context.dashPrefs().getString("place", null)?.split(',') ?: return
        if (parts.size == 2) {
            lat = parts[0].toDoubleOrNull()
            lon = parts[1].toDoubleOrNull()
        }
    }

    /** True when the stored position moved. */
    fun update(context: Context, loc: Location): Boolean {
        val la = lat
        val lo = lon
        if (la != null && lo != null) {
            val apart = FloatArray(1)
            Location.distanceBetween(la, lo, loc.latitude, loc.longitude, apart)
            if (apart[0] < 5000f) return false
        }
        lat = loc.latitude
        lon = loc.longitude
        context.dashPrefs().edit().putString("place", String.format(Locale.ROOT, "%.3f,%.3f", loc.latitude, loc.longitude)).apply()
        return true
    }
}

/**
 * Distance and time since the car last set off after a long stop: 30 minutes parked starts a new trip.
 * Distance is counted fix by fix while Dash is on screen; time away in another app is bridged in a straight line.
 */
object Trip {
    private const val PARKED_MS = 30 * 60_000L

    private var meters = 0.0
    private var startedAt = 0L
    private var lastMoveAt = 0L
    private var last: Location? = null

    /** Direction of travel in degrees, from the last fix taken at a proper speed. */
    var heading: Float? = null
        private set

    fun load(context: Context) {
        val p = context.dashPrefs()
        meters = p.getFloat("trip_m", 0f).toDouble()
        startedAt = p.getLong("trip_start", 0L)
        lastMoveAt = p.getLong("trip_move", 0L)
    }

    fun save(context: Context) {
        context.dashPrefs().edit()
            .putFloat("trip_m", meters.toFloat())
            .putLong("trip_start", startedAt)
            .putLong("trip_move", lastMoveAt)
            .apply()
    }

    fun onFix(loc: Location) {
        val now = System.currentTimeMillis()
        val kmh = if (loc.hasSpeed()) loc.speed * 3.6f else 0f
        if (loc.hasBearing() && kmh >= 8f) heading = loc.bearing
        val moving = kmh >= 5f
        if (moving && (startedAt == 0L || now - lastMoveAt > PARKED_MS)) {
            meters = 0.0
            startedAt = now
            last = null
        }
        if (loc.hasAccuracy() && loc.accuracy > 50f) return
        val prev = last
        if (moving && prev != null) {
            val d = prev.distanceTo(loc)
            val seconds = (loc.time - prev.time) / 1000.0
            if (seconds > 0 && d / seconds < 70.0) meters += d // a jump faster than 250 km/h is a bad fix
        }
        if (moving) lastMoveAt = now
        last = loc
    }

    /** ["12.4 KM", "0:23"], or nothing when no trip is under way. */
    fun parts(now: Long): List<String> {
        if (startedAt == 0L || now - lastMoveAt > PARKED_MS) return emptyList()
        val km = meters / 1000.0
        val distance = if (km < 100) String.format(Locale.ROOT, "%.1f KM", km) else "${km.roundToInt()} KM"
        val minutes = ((now - startedAt) / 60_000L).toInt().coerceAtLeast(0)
        return listOf(distance, String.format(Locale.ROOT, "%d:%02d", minutes / 60, minutes % 60))
    }
}
