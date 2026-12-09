package app.dash.home

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The car's headlights, as the unit tells its own apps. Topway's MCU sends 0x0204 when they change (arg1 1 = on,
 * 0 = off), and com.tw.service tells the ZLink phone-link app to go dark (com.zjinnova.zlink.action.OUT_DARK_START,
 * heard on the unit after dark, 2026-12-09). While they're on, Dash uses its night colours whatever the sun does.
 * Nothing is asked of the unit: until it says, the sun decides.
 */
object Lights {
    var on: Boolean? = null
        private set
    private var from = ""
    private var at = 0L
    var onChange: (() -> Unit)? = null

    fun set(value: Boolean, source: String) {
        from = source
        at = System.currentTimeMillis()
        if (value == on) return
        on = value
        onChange?.invoke()
    }

    /** A ZLink day or night message, by its name: …DARK_START is night; …DARK_END/STOP/EXIT or …LIGHT_START is day. */
    fun fromZlink(action: String): Boolean {
        if (!action.contains("zlink", ignoreCase = true)) return false
        val a = action.uppercase(Locale.ROOT)
        val name = "ZLink " + action.substringAfterLast('.')
        when {
            "DARK_START" in a || ("NIGHT" in a && "START" in a) -> set(true, name)
            ("DARK" in a && ("END" in a || "STOP" in a || "EXIT" in a)) || "LIGHT_START" in a || ("DAY" in a && "START" in a) -> set(false, name)
            else -> return false
        }
        return true
    }

    /** For the check screen. */
    fun line(): String = "Headlights: " + when (on) {
        true -> "on"
        false -> "off"
        null -> "not said yet"
    } + if (at > 0L) " (from $from at ${SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(at))})" else ""
}
