package app.dash.home

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phone calls, from the messages Topway's Bluetooth app sends the voice assistants: AISpeech's
 * action.bt.AIOS_{INCOMING,OUTGOING}_{RINGING,OFFHOOK,IDLE} (names found in com.tw.bt's code on the unit) and
 * Unisound's SEND_CALL_INFO (callName, callNumber; seen on a Topway TW11). The caller's name comes with the call, or
 * from the contacts the phone syncs on every connection (TXZ's call.action.recv with action "bluetooth.contact": a
 * JSON list of number and name, kept in memory only). Not yet seen on the unit during a call: the check screen lists
 * what arrives. Answering stays with the Bluetooth app: no command for it is known.
 */
object Calls {
    enum class State { NONE, RINGING, DIALING, TALKING }

    var state = State.NONE
        private set
    var name: String? = null
        private set
    var number: String? = null
        private set
    var talkingSince = 0L
        private set
    var onChange: (() -> Unit)? = null

    val ACTIONS = listOf(
        "action.bt.AIOS_INCOMING_RINGING", "action.bt.AIOS_INCOMING_OFFHOOK", "action.bt.AIOS_INCOMING_IDLE",
        "action.bt.AIOS_OUTGOING_RINGING", "action.bt.AIOS_OUTGOING_OFFHOOK", "action.bt.AIOS_OUTGOING_IDLE",
        "com.unisound.intent.action.SEND_CALL_INFO", "com.unisound.intent.action.SEND_CALL_INFO2",
    )

    private val contacts = HashMap<String, String>()
    private val main = Handler(Looper.getMainLooper())
    private var last = ""
    private val NAME_KEY = Regex("name", RegexOption.IGNORE_CASE)
    private val NUMBER_KEY = Regex("num|phone|tel", RegexOption.IGNORE_CASE)

    /** The phone's contacts, from TXZ's contacts message: [{"number": "…", "name": "…"}]. */
    fun onContacts(extras: Bundle?) {
        val json = (try { extras?.getString("contact") } catch (e: Throwable) { null }) ?: return
        try {
            val list = JSONArray(json)
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val k = key(o.optString("number"))
                val n = o.optString("name").trim()
                if (k != null && n.isNotEmpty()) contacts[k] = n
            }
        } catch (e: Exception) {
            // not the list we know: leave the names as they were
        }
    }

    /** The last 10 digits, so +98 912…, 0912… and 912… are one number. */
    private fun key(number: String?): String? = number?.filter { it.isDigit() }?.takeLast(10)?.takeIf { it.length >= 6 }

    /** True when [action] was a call message; the state and the caller are updated from it. */
    fun onCast(action: String, extras: Bundle?): Boolean {
        if (action !in ACTIONS) return false
        var foundName: String? = null
        var foundNumber: String? = null
        if (extras != null) for (k in extras.keySet()) {
            @Suppress("DEPRECATION")
            val text = ((try { extras.get(k) } catch (e: Throwable) { null }) as? CharSequence)?.toString()?.trim()
            if (text.isNullOrEmpty() || text.equals("null", true)) continue
            when {
                NAME_KEY.containsMatchIn(k) -> foundName = text
                NUMBER_KEY.containsMatchIn(k) -> foundNumber = text
            }
        }
        val next = when {
            action.endsWith("INCOMING_RINGING") -> State.RINGING
            action.endsWith("OUTGOING_RINGING") -> State.DIALING
            action.endsWith("_OFFHOOK") -> State.TALKING
            action.endsWith("_IDLE") -> State.NONE
            else -> state // Unisound's message says who, not what
        }
        if (foundNumber != null) number = foundNumber
        name = foundName ?: number?.let { contacts[key(it)] } ?: name
        if (next == State.TALKING && state != State.TALKING) talkingSince = SystemClock.elapsedRealtime()
        last = action.substringAfterLast('.') + " at " + SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        setState(next)
        return true
    }

    /** The phone went away: no call either. */
    fun reset() = setState(State.NONE)

    private fun setState(next: State) {
        main.removeCallbacks(giveUp)
        if (next == State.NONE) {
            name = null
            number = null
        } else if (next != State.TALKING) {
            main.postDelayed(giveUp, RING_MS) // a missed "idle" can't leave the ringing screen up for good
        }
        if (next == state && next == State.NONE) return
        state = next
        onChange?.invoke()
    }

    private val giveUp = Runnable { setState(State.NONE) }

    /** "0:42" since the call was answered. */
    fun duration(): String {
        val s = ((SystemClock.elapsedRealtime() - talkingSince) / 1000L).coerceAtLeast(0L)
        return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
    }

    /** For the check screen. */
    fun lines(): List<String> = listOf(
        "Calls: " + when (state) {
            State.NONE -> "none"
            State.RINGING -> "ringing"
            State.DIALING -> "calling"
            State.TALKING -> "talking, ${duration()}"
        } + (name?.let { ", \"$it\"" } ?: "") + (number?.let { ", $it" } ?: "") +
            ";  contacts from the phone: ${contacts.size}" + if (last.isEmpty()) ";  no call message heard yet" else ";  last: $last"
    )

    private const val RING_MS = 120_000L
}
