package app.dash.home

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import kotlin.math.roundToInt

/** Speed from the unit's GPS, once a second, only while the home screen is showing. */
class SpeedSource(context: Context, private val onChange: (Int?) -> Unit) : LocationListener {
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

    override fun onLocationChanged(location: Location) {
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
