package app.dash.home.auto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import app.dash.home.AutoLink
import app.dash.home.AutoLog
import app.dash.home.R

/**
 * Holds the Android Auto session in the ":auto" process, so music and directions keep going while Dash is in
 * front. Tells Dash's process what happens by broadcast, opens the picture when the phone is ready, and stops
 * itself when the session ends.
 */
class AutoService : Service() {

    companion object {
        private const val EXTRA_IP = "ip"
        private const val EXTRA_NIGHT = "night"
        private const val ACTION_START = "app.dash.home.auto.START"
        private const val ACTION_STOP = "app.dash.home.auto.STOP"
        private const val ACTION_NIGHT = "app.dash.home.auto.NIGHT"
        private const val ACTION_KEY = "app.dash.home.auto.KEY"
        private const val ACTION_USB = "app.dash.home.auto.USB"
        private const val EXTRA_KEY = "key"
        const val COVER_FILE = "auto-cover.jpg"
        private const val CHANNEL = "auto"

        /** The running session, for the picture's activity in the same process. */
        @Volatile var session: AaSession? = null
            private set

        fun start(ctx: Context, ip: String, night: Boolean) {
            val i = Intent(ctx, AutoService::class.java).setAction(ACTION_START).putExtra(EXTRA_IP, ip).putExtra(EXTRA_NIGHT, night)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        /** A phone on the cable, already in accessory mode. */
        fun startUsb(ctx: Context, device: android.hardware.usb.UsbDevice, night: Boolean) {
            val i = Intent(ctx, AutoService::class.java).setAction(ACTION_USB)
                .putExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, device).putExtra(EXTRA_NIGHT, night)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        /** Only while a session runs: both are dropped by a service with none. */
        fun night(ctx: Context, night: Boolean) {
            ctx.startService(Intent(ctx, AutoService::class.java).setAction(ACTION_NIGHT).putExtra(EXTRA_NIGHT, night))
        }

        fun key(ctx: Context, code: Int) {
            ctx.startService(Intent(ctx, AutoService::class.java).setAction(ACTION_KEY).putExtra(EXTRA_KEY, code))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, AutoService::class.java).setAction(ACTION_STOP))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val statsTick = object : Runnable {
        override fun run() {
            session?.let { AutoLog.stats(it.stats()) }
            // Every second only while the log screen is open; otherwise the unit's storage is left alone.
            main.postDelayed(this, if (AutoLog.watched()) 1000 else 15_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AutoLog.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            ACTION_STOP -> session?.stop("user") ?: stopSelf()
            ACTION_NIGHT -> session?.setNight(intent.getBooleanExtra(EXTRA_NIGHT, false)) ?: stopSelf()
            ACTION_KEY -> session?.key(intent.getIntExtra(EXTRA_KEY, 0)) ?: stopSelf()
            ACTION_START -> {
                val ip = intent.getStringExtra(EXTRA_IP)
                if (session == null && ip != null) begin(ip, null, intent.getBooleanExtra(EXTRA_NIGHT, false))
            }
            ACTION_USB -> {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<android.hardware.usb.UsbDevice>(android.hardware.usb.UsbManager.EXTRA_DEVICE)
                val old = session
                if (device != null && old?.usb == null) {
                    // The cable wins over a Wi-Fi try that is still going: drop that one without a word.
                    session = null
                    old?.stop("user")
                    begin("usb", device, intent.getBooleanExtra(EXTRA_NIGHT, false))
                }
            }
            else -> if (session == null) stopSelf() // restarted by the system with nothing to do
        }
        return START_NOT_STICKY
    }

    private fun begin(ip: String, device: android.hardware.usb.UsbDevice?, night: Boolean) {
        AutoLog.line("auto: session start, phone $ip")
        tell("connecting")
        var mine: AaSession? = null
        val s = AaSession(this, ip, night, object : AaSession.Listener {
            override fun onReady() {
                main.post {
                    if (session !== mine) return@post
                    tell("on")
                    AutoActivity.show(this@AutoService)
                }
            }

            override fun onEnded(reason: String) {
                main.post { if (session === mine) ended(reason) }
            }

            override fun onSong(title: String, artist: String, playing: Boolean, art: ByteArray?) {
                // The cover goes by file (too large for a broadcast); Dash reads it when told it changed.
                if (art != null) {
                    val f = java.io.File(filesDir, COVER_FILE)
                    try { if (art.isEmpty()) f.delete() else f.writeBytes(art) } catch (e: Exception) { }
                }
                sendBroadcast(
                    Intent(AutoLink.ACTION_STATE).setPackage(packageName)
                        .putExtra(AutoLink.EXTRA_STATE, "song")
                        .putExtra("title", title).putExtra("artist", artist)
                        .putExtra("playing", playing).putExtra("cover", art != null)
                )
            }
        })
        mine = s
        s.usb = device
        session = s
        main.removeCallbacks(statsTick)
        main.post(statsTick)
        s.start()
    }

    private fun ended(reason: String) {
        AutoLog.line("auto: session ended ($reason)")
        session?.let {
            if (it.ran) AutoLog.drop(it.dropLine(reason, java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())))
            AutoLog.stats(it.stats() + "ended: $reason at ${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}")
        }
        session = null
        main.removeCallbacks(statsTick)
        AutoActivity.close()
        tell("ended", reason)
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    private fun tell(state: String, reason: String? = null) {
        sendBroadcast(
            Intent(AutoLink.ACTION_STATE)
                .setPackage(packageName)
                .putExtra(AutoLink.EXTRA_STATE, state)
                .apply { if (reason != null) putExtra(AutoLink.EXTRA_REASON, reason) }
        )
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Android Auto", NotificationManager.IMPORTANCE_LOW))
            }
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val n = builder.setSmallIcon(R.drawable.ic_car).setContentTitle("Android Auto").setOngoing(true).build()
        if (Build.VERSION.SDK_INT >= 29) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            fun has(p: String) = checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (has(android.Manifest.permission.ACCESS_FINE_LOCATION)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            if (Build.VERSION.SDK_INT >= 30 && has(android.Manifest.permission.RECORD_AUDIO)) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(1, n, type)
        } else {
            startForeground(1, n)
        }
    }

    override fun onDestroy() {
        main.removeCallbacks(statsTick)
        session?.stop("user")
        super.onDestroy()
    }
}
