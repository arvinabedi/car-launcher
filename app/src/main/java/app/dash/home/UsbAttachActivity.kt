package app.dash.home

import android.app.Activity
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle

/**
 * Android starts this, unseen, when a phone is plugged into the unit. Being started this way is also what gives
 * Dash the USB permission without a question each time (after "always" is ticked once).
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AutoLink.init(applicationContext)
        @Suppress("DEPRECATION")
        val device = intent?.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        if (device != null) AutoLink.usbAttached(device)
        finish()
    }
}
