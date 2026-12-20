package app.dash.home

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Android Auto's log, kept where both processes reach it: the session (":auto") and Dash write lines,
 * Dash's log screen shows them in big type to photograph, since nothing can be copied off the head unit.
 * A second small file holds the live numbers (state, address, frames, pings), rewritten each second.
 */
object AutoLog {
    private const val MAX_BYTES = 256 * 1024L
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var dir: File? = null

    fun init(ctx: Context) {
        if (dir == null) dir = ctx.applicationContext.filesDir
    }

    private fun logFile() = dir?.let { File(it, "auto-log.txt") }
    private fun statsFile() = dir?.let { File(it, "auto-stats.txt") }

    @Synchronized
    fun line(text: String) {
        android.util.Log.i("DashAuto", text)
        val f = logFile() ?: return
        try {
            if (f.length() > MAX_BYTES) {
                // Keep the newer half.
                val keep = f.readBytes().let { it.copyOfRange(it.size / 2, it.size) }
                f.writeBytes(keep)
            }
            FileOutputStream(f, true).use { it.write("${time.format(Date())} $text\n".toByteArray()) }
        } catch (e: Exception) {
        }
    }

    fun error(text: String, e: Throwable?) =
        line(if (e == null) "ERROR $text" else "ERROR $text: ${e.javaClass.simpleName}: ${e.message}")

    /** The last [count] lines, oldest first. */
    fun tail(count: Int): List<String> {
        val f = logFile() ?: return emptyList()
        return try {
            if (!f.exists()) emptyList() else f.readLines().takeLast(count)
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun clear() {
        try { logFile()?.writeText("") } catch (e: Exception) { }
    }

    /** Live numbers as "name: value" lines; the session rewrites them while it runs. */
    private fun watchFile() = dir?.let { File(it, "auto-log-open") }

    /** The log screen read the numbers in the last few seconds. */
    fun watched(): Boolean = (watchFile()?.lastModified() ?: 0L) > System.currentTimeMillis() - 5000

    fun stats(lines: List<String>) {
        try { statsFile()?.writeText(lines.joinToString("\n")) } catch (e: Exception) { }
    }

    private fun dropFile() = dir?.let { File(it, "auto-last-drop.txt") }

    /** How the last session that really ran ended; later knocks that get no answer do not replace it. */
    fun drop(line: String) {
        line(line)
        try { dropFile()?.writeText(line) } catch (e: Exception) { }
    }

    fun readStats(): List<String> {
        try { watchFile()?.writeText("1") } catch (e: Exception) { }
        val live = try { statsFile()?.takeIf { it.exists() }?.readLines() ?: emptyList() } catch (e: Exception) { emptyList() }
        val drop = try { dropFile()?.takeIf { it.exists() }?.readLines() ?: emptyList() } catch (e: Exception) { emptyList() }
        return live + drop
    }
}
