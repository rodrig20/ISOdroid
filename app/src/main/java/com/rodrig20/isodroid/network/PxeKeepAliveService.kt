package com.rodrig20.isodroid.network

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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.rodrig20.isodroid.R
import com.rodrig20.isodroid.tr
import com.rodrig20.isodroid.util.IsoLog

/**
 * Keeps the phone awake and the Wi-Fi radio in high-performance mode while the
 * PXE server runs.
 *
 * This is not just a convenience: Android's Wi-Fi firmware drops broadcast and
 * multicast frames when the screen is off (APF / packet filter), and a DHCP
 * DISCOVER from a booting PC is exactly such a broadcast. Without a
 * MulticastLock + WifiLock the netboot daemon binds port 67 successfully but
 * never sees a single packet - the log stays at "Ready ..." forever.
 *
 * It also shows an ongoing notification (foreground service) and keeps the
 * screen on, so the daemon is not killed when the app leaves the foreground.
 */
class PxeKeepAliveService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        enterForeground()
        acquireLocks()
        return START_STICKY
    }

    override fun onDestroy() {
        releaseLocks()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            // PARTIAL_WAKE_LOCK keeps the CPU alive while the daemon runs.
            //
            // The old code used SCREEN_DIM_WAKE_LOCK, which is the wrong lock:
            // a screen wake lock is only honoured while the app is visible, and
            // a foreground service no longer keeps the display on. That is why
            // the notification showed up but the screen still went dark - and
            // with the display dark the Wi-Fi firmware filters broadcast frames,
            // so the DHCP DISCOVER of a booting PC never reached us.
            //
            // The display itself is kept on by FLAG_KEEP_SCREEN_ON on the
            // activity window (PxeScreen) and by the root side setting
            // "screen_off_timeout" that netboot_pxe_start.sh raises.
            wakeLock = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "isodroid:pxe-cpu"
            )?.also {
                it.setReferenceCounted(false)
                if (!it.isHeld) it.acquire(12 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            IsoLog.w("pxe: wake lock unavailable: ${e.message}")
        }
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifi != null) {
                wifiLock = wifi.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF, "isodroid-pxe-wifi"
                ).also {
                    it.setReferenceCounted(false)
                    if (!it.isHeld) it.acquire()
                }
                // The important one for DHCP: let broadcast/multicast through
                // the Wi-Fi firmware filter.
                multicastLock = wifi.createMulticastLock("isodroid-pxe-mcast").also {
                    it.setReferenceCounted(false)
                    if (!it.isHeld) it.acquire()
                }
            }
        } catch (e: Exception) {
            IsoLog.w("pxe: wifi locks unavailable: ${e.message}")
        }
        IsoLog.i("pxe: keep-alive locks acquired (screen + wifi + multicast)")
    }

    private fun releaseLocks() {
        listOf(
            { multicastLock?.takeIf { it.isHeld }?.release() },
            { wifiLock?.takeIf { it.isHeld }?.release() },
            { wakeLock?.takeIf { it.isHeld }?.release() }
        ).forEach { action -> try { action() } catch (_: Exception) {} }
        multicastLock = null
        wifiLock = null
        wakeLock = null
    }

    private fun enterForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, tr("PXE server"), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(tr("PXE server running"))
            .setContentText(tr("Screen stays on and Wi-Fi keeps receiving boot broadcasts"))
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
        private const val CHANNEL_ID = "pxe_server"
        private const val NOTIFICATION_ID = 4456

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, PxeKeepAliveService::class.java))
            } catch (e: Exception) {
                IsoLog.w("pxe: keep-alive service not started: ${e.message}")
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, PxeKeepAliveService::class.java))
            } catch (e: Exception) {
                IsoLog.w("pxe: keep-alive service stop failed: ${e.message}")
            }
        }
    }
}
