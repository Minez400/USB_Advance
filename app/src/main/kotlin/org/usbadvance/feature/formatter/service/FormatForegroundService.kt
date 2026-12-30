package org.usbadvance.feature.formatter.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import org.usbadvance.R

/**
 * Foreground Service keeping low-level USB OTG I/O operations alive while formatting,
 * flashing raw ISO images, or running full-disk diagnostics.
 *
 * Compliant with Android 14+ typed FGS (`connectedDevice|dataSync`) and Android 15 `onTimeout()`.
 */
class FormatForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var isForegroundActive = false

    companion object {
        const val CHANNEL_ID = "usb_format_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "org.usbadvance.action.START_FORMAT"
        const val EXTRA_DEVICE_NAME = "extra_device_name"
        const val EXTRA_OPERATION_TITLE = "extra_operation_title"

        fun start(context: Context, deviceName: String, operationTitle: String? = null) {
            val intent = Intent(context, FormatForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_DEVICE_NAME, deviceName)
                if (operationTitle != null) {
                    putExtra(EXTRA_OPERATION_TITLE, operationTitle)
                }
            }
            try {
                context.startForegroundService(intent)
            } catch (_: Exception) {
                // Prevent ForegroundServiceStartNotAllowedException crash if invoked from background
            }
        }

        /**
         * Safely stops the service from any lifecycle state (including background) using
         * [Context.stopService], avoiding Android 12+ background start restrictions.
         */
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, FormatForegroundService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val deviceName = intent?.getStringExtra(EXTRA_DEVICE_NAME) ?: "USB"
        val title = intent?.getStringExtra(EXTRA_OPERATION_TITLE)
            ?: getString(R.string.service_formatting_device, deviceName)
        val notification = buildNotification(title, getString(R.string.service_in_progress))

        if (!promoteToForeground(notification)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        acquireWakeLockIfNeeded()
        return START_NOT_STICKY
    }

    private fun promoteToForeground(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isForegroundActive = true
            true
        } catch (_: Exception) {
            isForegroundActive = false
            false
        }
    }

    private fun acquireWakeLockIfNeeded() {
        if (wakeLock?.isHeld == true) return
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "UsbAdvance::DiskOperationWakeLock"
            ).apply {
                setReferenceCounted(false)
                acquire(120 * 60 * 1000L) // 2-hour safety ceiling
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    /**
     * Required on Android 15 (API 35) for `dataSync` foreground services to avoid
     * RemoteServiceException when the OS time limit expires.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        releaseWakeLock()
        if (isForegroundActive) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            isForegroundActive = false
        }
        stopSelf(startId)
    }

    private fun buildNotification(title: String, content: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(content)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.service_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.service_channel_desc)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isForegroundActive) {
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
            isForegroundActive = false
        }
        releaseWakeLock()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
