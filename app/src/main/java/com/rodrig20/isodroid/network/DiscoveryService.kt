package com.rodrig20.isodroid.network

import com.rodrig20.isodroid.tr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.rodrig20.isodroid.R
import com.rodrig20.isodroid.util.IsoLog
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Keeps the WS-Discovery responder alive while the SMB server runs, so the phone shows up
 * in the Windows "Network" folder. It has to be a foreground service: a plain background
 * process loses its sockets soon after the app leaves the screen.
 *
 * Started and stopped by [SmbManager]; all socket work runs on one worker thread because
 * network calls are not allowed on the main thread.
 */
class DiscoveryService : Service() {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private var wsd: WsDiscovery? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        enterForeground()
        val name = intent?.getStringExtra(EXTRA_NAME) ?: SmbConfig.defaultDeviceName()
        val uuid = intent?.getStringExtra(EXTRA_UUID) ?: java.util.UUID.randomUUID().toString()
        acquireMulticastLock()
        worker.execute { restart(name, uuid) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val running = wsd
        wsd = null
        // Sends Bye and closes the sockets off the main thread; queued work finishes first.
        worker.execute { running?.stop() }
        worker.shutdown()
        try { multicastLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun restart(name: String, uuid: String) {
        wsd?.stop()
        wsd = null
        val candidate = WsDiscovery(name, uuid, log = { IsoLog.i(it) })
        // A previous instance may still be releasing port 5357; give it a moment.
        var lastError: Exception? = null
        repeat(5) { attempt ->
            try {
                candidate.start()
                wsd = candidate
                return
            } catch (e: Exception) {
                lastError = e
                try { Thread.sleep(400L * (attempt + 1)) } catch (_: InterruptedException) { return }
            }
        }
        IsoLog.w("wsd: could not start: ${lastError?.message}")
        stopSelf()
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = multicastLock ?: wifi.createMulticastLock("isodroid-wsd").also {
                it.setReferenceCounted(false)
                multicastLock = it
            }
            if (!lock.isHeld) lock.acquire()
        } catch (e: Exception) {
            IsoLog.w("wsd: multicast lock unavailable: ${e.message}")
        }
    }

    private fun enterForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Network discovery", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle("ISOdroid")
            .setContentText(tr("Visible in the Windows Network folder while SMB sharing is on"))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "smb_discovery"
        private const val NOTIFICATION_ID = 4455
        private const val EXTRA_NAME = "name"
        private const val EXTRA_UUID = "uuid"

        /** Starts (or re-announces with new values) the responder. Never throws. */
        fun start(context: Context, name: String, uuid: String) {
            val intent = Intent(context, DiscoveryService::class.java)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_UUID, uuid)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: Exception) {
                // e.g. started while the app is in the background on Android 12+.
                IsoLog.w("wsd: service not started: ${e.message}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, DiscoveryService::class.java))
            } catch (e: Exception) {
                IsoLog.w("wsd: service stop failed: ${e.message}")
            }
        }
    }
}
