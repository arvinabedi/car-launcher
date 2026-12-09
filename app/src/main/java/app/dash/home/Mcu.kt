package app.dash.home

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Topway's MCU channel (android.tw.john.TWUtil, in the unit's own framework, reached by reflection; no permission).
 * Topway's Bluetooth app writes the phone's song title there for the unit's display (0x9f00, arg1 = 8), and takes
 * music commands from it (0x9e08: 1 play/pause, 3 next, 4 previous, 5 play, 6 pause); media keys never reach it.
 * Only the main channel is opened, never channel 8 (the Bluetooth module's own line): opening that one broke pairing
 * on a Topway TW11 until it was closed again. Learned from the Sandero launcher (github.com/TiTooom/Topway-TW11-1280-480),
 * checked there in a car. Dash writes nothing on its own, only when a button is pressed or music starts with the car.
 */
object Mcu {
    private const val DISPLAY = 0x9f00
    private const val BT_CONTROL = 0x9e08
    private const val SOURCE = 0x0301
    private const val APP = 0x9e00
    private const val LIGHTS = 0x0204
    private const val BT = 8
    /**
     * Only these four. 1.10 and 1.11 also listened to 0x9e00-0x9e1f and 0x9f00-0x9f1f, hoping for the artist; on the
     * unit the title then stuck and the buttons stopped reaching the Bluetooth app (2026-12-09), so a listener on its
     * command messages (0x9e08 among them) may take them from it. Never listen to 0x9e08. 0x0204 (the headlights,
     * 2.1) is the MCU's own news like 0x0301; the stock home screen still showed the song while Dash listened to
     * 0x9f00, so a message Dash listens to still reaches the unit's own apps.
     */
    private val IDS = shortArrayOf(SOURCE.toShort(), 0x0302, APP.toShort(), DISPLAY.toShort(), LIGHTS.toShort())

    const val PLAY_PAUSE = 1
    const val NEXT = 3
    const val PREVIOUS = 4
    const val PLAY = 5

    /** Open and listening. */
    var ok = false
        private set
    var state = "not opened yet"
        private set

    /** The active sound source as the MCU says (1 radio, 3 Android, 8 Bluetooth); -1 until it says. */
    var source = -1
        private set
    var titles = 0
        private set

    private var util: Any? = null
    private var cls: Class<*>? = null
    private val heard = ArrayDeque<String>()

    /** Every text that came over the channel, one line per message and arg1: where an artist would show. */
    private val texts = ArrayDeque<String>()
    private val sent = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    /**
     * Opens the main channel once. If opening it ever takes Dash down, Dash would restart into the same crash; so each
     * try is counted first and the count cleared after. Two tries in a row that never finished keep the channel shut
     * until Dash updates; a single one (the unit switched off mid-start, say) is tried again.
     */
    fun start(ctx: Context) {
        if (ok || util != null) return
        val prefs = ctx.dashPrefs()
        val version = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty() } catch (e: Exception) { "?" }
        val key = "mcu_tries_$version"
        val tries = prefs.getInt(key, 0)
        prefs.edit().remove("mcu_opening").apply() // 1.8-1.11's mark
        if (tries >= 2) {
            state = "shut: opening it stopped Dash twice"
            return
        }
        val c = try {
            Class.forName("android.tw.john.TWUtil")
        } catch (e: Throwable) {
            state = "not on this unit"
            return
        }
        prefs.edit().putInt(key, tries + 1).commit()
        try {
            val u = c.getConstructor().newInstance()
            val r = c.getMethod("open", ShortArray::class.java).invoke(u, IDS) as? Int ?: -1
            if (r != 0) {
                state = "open failed ($r)"
            } else {
                c.getMethod("start").invoke(u)
                val h = Handler(Looper.getMainLooper()) { msg -> onMessage(msg); true }
                c.getMethod("addHandler", String::class.java, Handler::class.java).invoke(u, "dash_main", h)
                util = u
                cls = c
                ok = true
                state = "open (main channel only)"
            }
        } catch (e: Throwable) {
            state = "open failed: ${(e.cause ?: e).javaClass.simpleName}"
            Log.w("Dash", "TWUtil", e)
        }
        prefs.edit().remove(key).apply()
    }

    private fun onMessage(msg: Message) {
        val id = msg.what and 0xffff
        val obj = msg.obj
        note(heard, "0x%04x %d %d %s".format(id, msg.arg1, msg.arg2, describe(obj)), "0x%04x %d".format(id, msg.arg1))
        if (obj is CharSequence && obj.isNotBlank()) {
            note(texts, "0x%04x %d \"%s\"".format(id, msg.arg1, obj.toString().trim().take(60)), "0x%04x %d".format(id, msg.arg1), 10)
        }
        when (id) {
            SOURCE -> source = msg.arg1
            LIGHTS -> when (msg.arg1) {
                1 -> Lights.set(true, "MCU 0x0204")
                0 -> Lights.set(false, "MCU 0x0204")
            }
            DISPLAY -> if (msg.arg1 == BT) {
                val text = when (obj) {
                    is CharSequence -> obj.toString()
                    is ByteArray -> String(obj, Charsets.UTF_8).trimEnd('\u0000')
                    else -> null
                }
                if (text != null) {
                    titles++
                    Casts.onMcuTitle(text.trim())
                }
            }
        }
    }

    /** A music command for Topway's Bluetooth app. False when the channel isn't open. */
    fun control(code: Int): Boolean {
        val c = cls ?: return false
        val u = util ?: return false
        return try {
            c.getMethod("write", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(u, BT_CONTROL, code)
            note(sent, "${clock.format(Date())} " + when (code) {
                PLAY_PAUSE -> "play/pause"
                NEXT -> "next"
                PREVIOUS -> "previous"
                PLAY -> "play"
                else -> "command $code"
            } + if (source >= 0) " (source $source)" else "", null)
            true
        } catch (e: Throwable) {
            note(sent, "${clock.format(Date())} command $code failed: ${(e.cause ?: e).javaClass.simpleName}", null)
            false
        }
    }

    /** Newest first; a line whose key matches an older one replaces it, so a message sent every second keeps one line. */
    private fun note(list: ArrayDeque<String>, line: String, key: String?, keep: Int = 6) {
        if (key != null) list.removeAll { it.startsWith("$key ") || it == key }
        list.addFirst(line)
        while (list.size > keep) list.removeLast()
    }

    private fun describe(obj: Any?): String = when (obj) {
        null -> ""
        is CharSequence -> "\"" + obj.toString().take(50) + "\""
        is ByteArray -> obj.take(16).joinToString(" ", "[", if (obj.size > 16) " …]" else "]") { "%02x".format(it) }
        else -> obj.javaClass.simpleName
    }

    /** For the check screen. */
    fun lines(): List<String> {
        val out = ArrayList<String>()
        out += "Topway MCU channel: $state" + if (ok) ",  song titles from it: $titles,  sound source: " +
            when (source) { -1 -> "not said yet"; 1 -> "1 radio"; 3 -> "3 Android"; 8 -> "8 Bluetooth"; else -> "$source" } else ""
        if (texts.isNotEmpty()) {
            out += "   texts heard:"
            texts.forEach { out += "      $it" }
        }
        if (heard.isNotEmpty()) {
            out += "   heard:"
            heard.forEach { out += "      $it" }
        }
        if (sent.isNotEmpty()) {
            out += "   sent:"
            sent.forEach { out += "      $it" }
        }
        return out
    }
}
