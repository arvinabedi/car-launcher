package app.dash.home.auto

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import app.dash.home.AutoLog
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException

/**
 * Android Auto over a cable. A phone on the unit's USB port is asked to become an "Android accessory" device
 * (Android Open Accessory, as Open Headunit does it); it then comes back as Google's accessory device, and the
 * same Android Auto messages as over Wi-Fi travel over its two bulk endpoints. No head unit server on the phone.
 */
object Aoa {
    private const val GOOGLE = 0x18D1
    // OnePlus, OPPO/realme, Google, Samsung, Xiaomi, Motorola, Sony: phones only, so a USB stick is never asked.
    private val PHONE_MAKERS = setOf(0x2A70, 0x22D9, GOOGLE, 0x04E8, 0x2717, 0x22B8, 0x0FCE)

    fun isAccessory(d: UsbDevice) = d.vendorId == GOOGLE && d.productId in 0x2D00..0x2D05
    fun isPhone(d: UsbDevice) = d.vendorId in PHONE_MAKERS && !isAccessory(d)
    fun name(d: UsbDevice) = "%04x:%04x".format(d.vendorId, d.productId)

    /** Asks the phone to come back as an accessory. Null when it accepted, else what went wrong. */
    fun switch(ctx: Context, device: UsbDevice): String? {
        val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val conn = um.openDevice(device) ?: return "could not open the phone"
        try {
            val buf = ByteArray(2)
            val n = conn.controlTransfer(UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_VENDOR, 51, 0, 0, buf, 2, 1000)
            val version = if (n == 2) (buf[0].toInt() and 0xff) or ((buf[1].toInt() and 0xff) shl 8) else 0
            if (version < 1) return "the phone does not answer as an Android phone (got $n)"
            val strings = listOf("Android", "Android Auto", "Android Auto", "2.0.1", "https://github.com/arvinabedi/car-launcher", "DASH-0001")
            for ((index, text) in strings.withIndex()) {
                val bytes = text.toByteArray() + 0
                if (conn.controlTransfer(UsbConstants.USB_TYPE_VENDOR, 52, 0, index, bytes, bytes.size, 1000) < 0) return "the phone refused name $index"
            }
            if (conn.controlTransfer(UsbConstants.USB_TYPE_VENDOR, 53, 0, 0, null, 0, 1000) < 0) return "the phone refused to switch"
            return null
        } finally {
            conn.close()
        }
    }

    /** Opens a phone that is in accessory mode. */
    fun open(ctx: Context, device: UsbDevice): UsbPipe? {
        val um = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        if (!um.hasPermission(device)) {
            AutoLog.line("usb: no permission for ${name(device)}")
            return null
        }
        val conn = um.openDevice(device) ?: return null
        for (i in 0 until device.interfaceCount) {
            val f = device.getInterface(i)
            var input: UsbEndpoint? = null
            var output: UsbEndpoint? = null
            for (e in 0 until f.endpointCount) {
                val ep = f.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) { if (input == null) input = ep } else if (output == null) output = ep
            }
            // The accessory interface comes first; a second one with the same shape is adb.
            if (input != null && output != null && conn.claimInterface(f, true)) {
                AutoLog.line("usb: interface $i, packets of ${output.maxPacketSize} bytes")
                return UsbPipe(conn, f, input, output)
            }
        }
        conn.close()
        return null
    }
}

/** The cable as two streams. A read with nothing for [quietMs] ends like a silent socket; a pulled cable ends at once. */
class UsbPipe(
    private val conn: UsbDeviceConnection,
    private val face: UsbInterface,
    private val inEp: UsbEndpoint,
    private val outEp: UsbEndpoint,
) {
    @Volatile var quietMs = 10_000
    @Volatile private var closed = false

    val input: InputStream = object : InputStream() {
        private val buf = ByteArray(16384)
        private var pos = 0
        private var len = 0
        private val one = ByteArray(1)

        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff

        override fun read(b: ByteArray, off: Int, n: Int): Int {
            if (n == 0) return 0
            if (pos >= len) fill()
            val c = minOf(n, len - pos)
            System.arraycopy(buf, pos, b, off, c)
            pos += c
            return c
        }

        private fun fill() {
            var quiet = 0L
            var fast = 0
            while (true) {
                if (closed) throw EOFException("usb closed")
                val t = SystemClock.elapsedRealtime()
                val r = conn.bulkTransfer(inEp, buf, buf.size, 500)
                if (r > 0) { pos = 0; len = r; return }
                val took = SystemClock.elapsedRealtime() - t
                if (r < 0 && took < 100) {
                    // Fails at once, again and again: the cable is out.
                    if (++fast >= 10) throw EOFException("usb gone")
                    Thread.sleep(30)
                } else {
                    fast = 0
                }
                quiet += maxOf(took, 30L)
                if (quiet >= quietMs) throw SocketTimeoutException("usb quiet")
            }
        }
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, n: Int) {
            var o = off
            val end = off + n
            while (o < end) {
                if (closed) throw IOException("usb closed")
                val r = conn.bulkTransfer(outEp, b, o, minOf(16384, end - o), 2000)
                if (r <= 0) throw IOException("usb write failed ($r)")
                o += r
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try { conn.releaseInterface(face) } catch (e: Exception) { }
        try { conn.close() } catch (e: Exception) { }
    }
}
