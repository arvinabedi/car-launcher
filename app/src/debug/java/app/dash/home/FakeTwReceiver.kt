package app.dash.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.tw.john.TWUtil

/**
 * Debug builds only: sends a message into the emulator's stand-in MCU channel, e.g.
 * adb shell "am broadcast -n app.dash.home/.FakeTwReceiver --es what 9f00 --ei arg1 8 --es text 'A song'"
 */
class FakeTwReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val what = intent.getStringExtra("what")?.toIntOrNull(16) ?: return
        TWUtil.send(what, intent.getIntExtra("arg1", 0), intent.getIntExtra("arg2", 0), intent.getStringExtra("text"))
    }
}
