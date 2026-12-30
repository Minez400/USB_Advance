package org.usbadvance.core.usb.permission

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Asynchronous USB permission manager hardened against broadcast spoofing,
 * multi-device request collisions, and infinite hangs when a device is unplugged mid-dialog.
 */
class UsbPermissionManager(private val context: Context) {

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager

    companion object {
        private const val ACTION_USB_PERMISSION = "org.usbadvance.USB_PERMISSION"
        private const val PERMISSION_TIMEOUT_MS = 60_000L
    }

    suspend fun requestPermission(device: UsbDevice): Boolean {
        if (usbManager.hasPermission(device)) {
            return true
        }

        val targetDeviceId = device.deviceId

        return withTimeoutOrNull(PERMISSION_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val unregistered = AtomicBoolean(false)

                fun safeUnregister(receiver: BroadcastReceiver) {
                    if (unregistered.compareAndSet(false, true)) {
                        try {
                            appContext.unregisterReceiver(receiver)
                        } catch (_: Exception) {
                        }
                    }
                }

                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context, intent: Intent) {
                        val eventDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                        }

                        when (intent.action) {
                            ACTION_USB_PERMISSION -> {
                                // Ignore broadcasts targeting a different USB device
                                if (eventDevice != null && eventDevice.deviceId != targetDeviceId) {
                                    return
                                }
                                safeUnregister(this)
                                // Always verify authoritative permission state via UsbManager (prevents broadcast spoofing)
                                val granted = try {
                                    usbManager.hasPermission(device)
                                } catch (_: Exception) {
                                    false
                                }
                                if (continuation.isActive) {
                                    continuation.resume(granted)
                                }
                            }
                            UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                                if (eventDevice == null || eventDevice.deviceId == targetDeviceId) {
                                    safeUnregister(this)
                                    if (continuation.isActive) {
                                        continuation.resume(false)
                                    }
                                }
                            }
                        }
                    }
                }

                val filter = IntentFilter().apply {
                    addAction(ACTION_USB_PERMISSION)
                    addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                }

                // UsbManager delivers the system PendingIntent broadcast across processes;
                // ContextCompat handles API 29-35 cleanly without Lint UnspecifiedRegisterReceiverFlag.
                ContextCompat.registerReceiver(
                    appContext,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )

                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0

                val permissionIntent = PendingIntent.getBroadcast(
                    appContext,
                    targetDeviceId,
                    Intent(ACTION_USB_PERMISSION).setPackage(appContext.packageName),
                    flags
                )

                try {
                    usbManager.requestPermission(device, permissionIntent)
                } catch (_: Exception) {
                    safeUnregister(receiver)
                    if (continuation.isActive) {
                        continuation.resume(false)
                    }
                }

                continuation.invokeOnCancellation {
                    safeUnregister(receiver)
                }
            }
        } ?: false
    }
}
