package app.dash.home

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.net.Uri

/** The buttons whose app can be chosen by holding them. */
enum class Slot(val key: String, val title: String) {
    MAPS("slot_maps", "Maps"),
    MUSIC("slot_music", "Music"),
    BLUETOOTH("slot_bluetooth", "Bluetooth"),
    PHONE("slot_phone", "Phone"),
}

class AppEntry(val label: String, val component: ComponentName, val icon: Bitmap)

object Apps {
    private fun prefs(context: Context) = context.getSharedPreferences("dash", Context.MODE_PRIVATE)

    /** Opens the slot's chosen app, else a sensible default. False when nothing could open: ask the user to choose. */
    fun open(context: Context, slot: Slot): Boolean {
        val saved = prefs(context).getString(slot.key, null)?.let { ComponentName.unflattenFromString(it) }
        if (saved != null && launch(context, saved)) return true
        val fallback: Intent? = when (slot) {
            Slot.MAPS -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?z=15"))
            Slot.MUSIC -> Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC)
            Slot.BLUETOOTH -> findBluetoothApp(context)
            Slot.PHONE -> Intent(Intent.ACTION_DIAL)
        }
        return fallback != null && start(context, fallback)
    }

    private val BT_LABEL = Regex("(^|[^a-z])bt([^a-z]|$)", RegexOption.IGNORE_CASE)
    private val BT_PACKAGE = Regex("(^|[._])(bt|bluetooth|a2dp|avrcp)[a-z0-9]*([._]|$)", RegexOption.IGNORE_CASE)

    /** An app that looks like the head unit's Bluetooth app, by its package or its name. */
    fun looksBluetooth(pkg: String, label: String?): Boolean =
        BT_PACKAGE.containsMatchIn(pkg) || label != null && (label.contains("bluetooth", ignoreCase = true) || BT_LABEL.containsMatchIn(label))

    /**
     * Head units ship their own Bluetooth app under different names, so look for one by name:
     * "Bluetooth" in the app's name beats "bluetooth" in its package, which beats a name like "BT Music".
     */
    private fun findBluetoothApp(context: Context): Intent? {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val best = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { info ->
                val label = info.loadLabel(pm).toString()
                val pkg = info.activityInfo.packageName
                val score = when {
                    label.contains("bluetooth", ignoreCase = true) -> 3
                    pkg.contains("bluetooth", ignoreCase = true) -> 2
                    BT_LABEL.containsMatchIn(label) -> 1
                    else -> 0
                }
                score to info
            }
            .filter { it.first > 0 }
            .maxByOrNull { it.first }
            ?.second ?: return null
        return Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(best.activityInfo.packageName, best.activityInfo.name))
    }

    /** The package of the Bluetooth button's app: the one chosen by holding the button, else the one found by name. */
    fun bluetoothPackage(context: Context): String? =
        prefs(context).getString(Slot.BLUETOOTH.key, null)?.let { ComponentName.unflattenFromString(it) }?.packageName
            ?: findBluetoothApp(context)?.component?.packageName

    fun assign(context: Context, slot: Slot, component: ComponentName) {
        prefs(context).edit().putString(slot.key, component.flattenToString()).apply()
        if (slot == Slot.BLUETOOTH) MediaHub.songSourceChanged()
    }

    fun launch(context: Context, component: ComponentName): Boolean =
        start(
            context,
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        )

    fun start(context: Context, intent: Intent): Boolean =
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) {
            false
        }

    /** Every app with an icon in the app list. Slow on weak units: call it off the main thread. */
    fun load(context: Context, iconPx: Int): List<AppEntry> {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val found = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        return found
            .filter { it.activityInfo.packageName != context.packageName }
            .map {
                AppEntry(
                    it.loadLabel(pm).toString(),
                    ComponentName(it.activityInfo.packageName, it.activityInfo.name),
                    toBitmap(it.loadIcon(pm), iconPx)
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    private fun toBitmap(drawable: Drawable, px: Int): Bitmap {
        val size = px.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(Canvas(bitmap))
        return bitmap
    }
}
