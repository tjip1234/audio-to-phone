package dev.audiolink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Foreground service that owns the transmitter or receiver, so streaming survives screen lock.
 * Holds a partial wake lock (CPU keeps running) and a Wi-Fi lock (radio stays out of deep power save).
 */
class LinkService : Service() {
    companion object {
        const val EXTRA_ROLE = "role"        // "rx" | "tx"
        const val EXTRA_SOURCE = "source"    // "song" | "tone" | "mic" | "laptop"
        const val EXTRA_BUFFER_MS = "bufferMs"
        const val EXTRA_TRANSPORT = "transport"  // "auto" | "aware" | "direct"
        const val EXTRA_SONG = "song"        // content:// URI from the file picker
        private const val CHANNEL = "link"
        private const val NOTIF_ID = 1
    }

    private var role: Role? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifiLocks = emptyList<WifiManager.WifiLock>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (role != null || intent == null) return START_NOT_STICKY
        val isTx = intent.getStringExtra(EXTRA_ROLE) == "tx"
        val source = intent.getStringExtra(EXTRA_SOURCE) ?: "tone"
        val bufferMs = intent.getIntExtra(EXTRA_BUFFER_MS, 80)

        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Audio link", NotificationManager.IMPORTANCE_LOW))
        var type = if (isTx) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                   else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (isTx && source == "mic" && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        startForeground(NOTIF_ID, notification(if (isTx) "Transmitter starting…" else "Receiver starting…"), type)

        wake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioLink:stream").apply { acquire() }
        val wm = getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        wifiLocks = listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF)
            .map { wm.createWifiLock(it, "AudioLink:$it").apply { setReferenceCounted(false); acquire() } }

        Hub.notifier = { s -> getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(s)) }
        Hub.running = true
        val transport = intent.getStringExtra(EXTRA_TRANSPORT) ?: "auto"
        val hasAware = packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_AWARE)
        Hub.clear()
        role = when {
            isTx -> Transmitter(this, AudioSource.create(source, this, intent.getStringExtra(EXTRA_SONG)?.let(Uri::parse)), transport)
            transport == "aware" && hasAware -> AwareReceiver(this, bufferMs)
            else -> DirectReceiver(this, bufferMs)
        }.also { it.start() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        role?.stop(); role = null
        wake?.takeIf { it.isHeld }?.release()
        wifiLocks.forEach { if (it.isHeld) it.release() }
        Hub.notifier = null
        Hub.running = false
        Hub.clear()
        Hub.status("Stopped")
        super.onDestroy()
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("AudioLink")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
