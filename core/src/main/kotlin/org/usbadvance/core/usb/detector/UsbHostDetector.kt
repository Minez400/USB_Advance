package org.usbadvance.core.usb.detector

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.usbadvance.core.partition.PartitionScanner
import org.usbadvance.core.storage.api.GenericStorageDevice
import org.usbadvance.core.storage.api.IPartition
import org.usbadvance.core.storage.api.IStorageDevice
import org.usbadvance.core.storage.api.StorageBusType
import org.usbadvance.core.storage.model.DiskGeometry
import org.usbadvance.core.storage.model.PartitionTableType
import org.usbadvance.core.usb.bot.BotProtocolHandler
import org.usbadvance.core.usb.bot.CommandStatusWrapper
import org.usbadvance.core.usb.device.UsbBlockDevice
import org.usbadvance.core.usb.permission.UsbPermissionManager
import org.usbadvance.core.usb.scsi.ScsiCommands
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware detector responsible for scanning the USB OTG bus and notifying
 * connection and disconnection events of flash drives, external SSDs, and card readers.
 */
class UsbHostDetector(context: Context) {

    private val appContext = context.applicationContext
    private val usbManager = appContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val permissionManager = UsbPermissionManager(appContext)
    private val detectorScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val refreshMutex = Mutex()
    private val geometryCache = ConcurrentHashMap<String, DiskGeometry>()
    private val partitionCache = ConcurrentHashMap<String, Pair<List<IPartition>, PartitionTableType>>()
    private val ejectedDeviceIds = ConcurrentHashMap.newKeySet<String>()
    private val partitionScanner = PartitionScanner()

    private val _connectedDevices = MutableStateFlow<List<IStorageDevice>>(emptyList())
    val connectedDevices: StateFlow<List<IStorageDevice>> = _connectedDevices.asStateFlow()

    private val isListening = AtomicBoolean(false)

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    device?.deviceName?.let { ejectedDeviceIds.remove(it) }
                    refreshDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    device?.deviceName?.let {
                        geometryCache.remove(it)
                        partitionCache.remove(it)
                        ejectedDeviceIds.remove(it)
                    }
                    refreshDevices()
                }
            }
        }
    }

    fun startListening() {
        if (!isListening.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        // System USB broadcasts are protected broadcasts; RECEIVER_NOT_EXPORTED is safe on API 33+
        ContextCompat.registerReceiver(
            appContext,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        refreshDevices()
    }

    fun stopListening() {
        if (!isListening.compareAndSet(true, false)) return
        try {
            appContext.unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
    }

    /**
     * Invalidates cached geometry and partition layout for [deviceId] (e.g. after format or ISO flash).
     */
    fun invalidateDeviceCache(deviceId: String) {
        geometryCache.remove(deviceId)
        partitionCache.remove(deviceId)
        ejectedDeviceIds.remove(deviceId)
    }

    suspend fun requestPermission(device: IStorageDevice): Boolean {
        val usbDevice = usbManager.deviceList.values.firstOrNull { it.deviceName == device.id } ?: return false
        val granted = permissionManager.requestPermission(usbDevice)
        if (granted) {
            invalidateDeviceCache(device.id)
            refreshDevicesAsync()
        }
        return granted
    }

    suspend fun ejectDevice(device: IStorageDevice): Boolean = withContext(Dispatchers.IO) {
        val result = try {
            device.openBlockDevice().use { blockDevice ->
                blockDevice.eject()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        geometryCache.remove(device.id)
        partitionCache.remove(device.id)
        // Mark ejected so we do NOT immediately reopen and spin the drive back up until physical replug
        ejectedDeviceIds.add(device.id)
        _connectedDevices.value = _connectedDevices.value.filterNot { it.id == device.id }
        result
    }

    fun refreshDevices(clearEjected: Boolean = false) {
        if (clearEjected) {
            ejectedDeviceIds.clear()
        }
        detectorScope.launch {
            refreshDevicesInternal()
        }
    }

    suspend fun refreshDevicesAsync(clearEjected: Boolean = false): List<IStorageDevice> = withContext(Dispatchers.IO) {
        if (clearEjected) {
            ejectedDeviceIds.clear()
        }
        refreshDevicesInternal()
    }

    private suspend fun refreshDevicesInternal(): List<IStorageDevice> = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val detectedList = mutableListOf<IStorageDevice>()
            val deviceList = try {
                usbManager.deviceList
            } catch (_: Exception) {
                emptyMap()
            }

            // Drop ejected entries for devices that have physically disappeared
            val activeIds = deviceList.values.map { it.deviceName }.toSet()
            ejectedDeviceIds.retainAll(activeIds)

            for ((_, usbDevice) in deviceList) {
                if (usbDevice.deviceName in ejectedDeviceIds) continue
                val massStorageIntf = findMassStorageInterface(usbDevice) ?: continue

                val hasPermission = try {
                    usbManager.hasPermission(usbDevice)
                } catch (_: Exception) {
                    false
                }

                var geometry = geometryCache[usbDevice.deviceName]
                var cachedPartitions = partitionCache[usbDevice.deviceName]

                // Probe geometry and partitions in a SINGLE USB open/close cycle when uncached
                if (hasPermission && (geometry == null || cachedPartitions == null)) {
                    try {
                        openUsbBlockDevice(usbDevice, massStorageIntf).use { dev ->
                            val probedGeometry = DiskGeometry(dev.sectorSize, dev.totalSectors)
                            geometryCache[usbDevice.deviceName] = probedGeometry
                            geometry = probedGeometry

                            val parts = partitionScanner.scanPartitions(dev)
                            val tableType = parts.firstOrNull()?.partitionTableType ?: PartitionTableType.MBR
                            val partPair = parts to tableType
                            // Only cache non-empty scan or valid geometry so transient errors retry next refresh
                            partitionCache[usbDevice.deviceName] = partPair
                            cachedPartitions = partPair
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Do NOT poison geometryCache/partitionCache on transient USB spin-up errors
                    }
                }

                val effectiveGeometry = geometry ?: DiskGeometry(512, 0L)
                val (partitions, tableType) = cachedPartitions ?: (emptyList<IPartition>() to PartitionTableType.MBR)

                val vendorName = try {
                    usbDevice.manufacturerName?.takeIf { it.isNotBlank() }
                } catch (_: SecurityException) {
                    null
                } ?: "USB Storage (0x%04X)".format(usbDevice.vendorId)

                val productName = try {
                    usbDevice.productName?.takeIf { it.isNotBlank() }
                } catch (_: SecurityException) {
                    null
                } ?: "OTG Drive (0x%04X)".format(usbDevice.productId)

                val serial = try {
                    usbDevice.serialNumber?.takeIf { it.isNotBlank() }
                } catch (_: SecurityException) {
                    null
                } ?: "USB-${usbDevice.deviceId}"

                val storageDevice = GenericStorageDevice(
                    id = usbDevice.deviceName,
                    name = "$vendorName $productName",
                    vendor = vendorName,
                    product = productName,
                    revision = "1.00",
                    serialNumber = serial,
                    busType = StorageBusType.USB,
                    geometry = effectiveGeometry,
                    partitionTableType = tableType,
                    partitions = partitions,
                    isRemovable = true,
                    isWriteProtected = false,
                    blockDeviceProvider = {
                        withContext(Dispatchers.IO) {
                            openUsbBlockDevice(usbDevice, massStorageIntf)
                        }
                    }
                )
                detectedList.add(storageDevice)
            }

            _connectedDevices.value = detectedList
            detectedList
        }
    }

    private fun openUsbBlockDevice(device: UsbDevice, usbInterface: UsbInterface): UsbBlockDevice {
        val (connection, botHandler, capInfo) = openBotAndQueryCapacity(device, usbInterface)
        val validSectorSize = capInfo.sectorSize > 0 && (capInfo.sectorSize and (capInfo.sectorSize - 1)) == 0
        if (!validSectorSize || capInfo.totalSectors <= 0L) {
            try {
                connection.releaseInterface(usbInterface)
            } catch (_: Exception) {
            }
            try {
                connection.close()
            } catch (_: Exception) {
            }
            throw IOException(
                "Invalid media geometry reported by USB device (sectorSize=${capInfo.sectorSize}, totalSectors=${capInfo.totalSectors})"
            )
        }
        return UsbBlockDevice(
            connection = connection,
            usbInterface = usbInterface,
            botHandler = botHandler,
            sectorSize = capInfo.sectorSize,
            totalSectors = capInfo.totalSectors
        )
    }

    private fun openBotAndQueryCapacity(
        device: UsbDevice,
        usbInterface: UsbInterface
    ): Triple<UsbDeviceConnection, BotProtocolHandler, ScsiCommands.CapacityInfo> {
        val connection = usbManager.openDevice(device)
            ?: throw IllegalStateException("Could not open USB connection. Was permission granted?")

        try {
            if (!connection.claimInterface(usbInterface, true)) {
                throw IllegalStateException("Failed to claim USB interface via claimInterface(force = true)")
            }

            var inEndpoint: UsbEndpoint? = null
            var outEndpoint: UsbEndpoint? = null
            for (i in 0 until usbInterface.endpointCount) {
                val ep = usbInterface.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN) inEndpoint = ep else outEndpoint = ep
                }
            }

            if (inEndpoint == null || outEndpoint == null) {
                throw IllegalStateException("Bulk IN/OUT endpoints not found on target USB interface.")
            }

            val botHandler = BotProtocolHandler(connection, usbInterface, inEndpoint, outEndpoint)

            for (attempt in 0 until 3) {
                try {
                    val turCsw = botHandler.executeCommand(
                        ScsiCommands.testUnitReady(),
                        null,
                        directionIn = false,
                        timeoutMs = 1000
                    )
                    if (turCsw.status == CommandStatusWrapper.Status.COMMAND_PASSED) {
                        break
                    }
                    val senseBuf = ByteBuffer.allocate(18)
                    botHandler.executeCommand(
                        ScsiCommands.requestSense(18),
                        senseBuf,
                        directionIn = true,
                        timeoutMs = 1000
                    )
                } catch (_: Exception) {
                }
            }

            val capBuf = ByteBuffer.allocate(8)
            val csw = botHandler.executeCommand(
                ScsiCommands.readCapacity10(),
                capBuf,
                directionIn = true,
                timeoutMs = 2000
            )
            if (csw.status != CommandStatusWrapper.Status.COMMAND_PASSED) {
                throw IOException("SCSI READ CAPACITY 10 failed with status: ${csw.status}")
            }
            var capInfo = ScsiCommands.parseReadCapacity10Response(capBuf.array())

            // Drives > 2 TiB return lastLba == 0xFFFFFFFF (totalSectors == 0x100000000L);
            // READ CAPACITY 16 is mandatory and must not silently fall back to a truncated 2 TiB size.
            if (capInfo.totalSectors >= 0x100000000L) {
                val cap16Buf = ByteBuffer.allocate(32)
                val csw16 = botHandler.executeCommand(
                    ScsiCommands.readCapacity16(allocationLength = 32),
                    cap16Buf,
                    directionIn = true,
                    timeoutMs = 2000
                )
                if (csw16.status != CommandStatusWrapper.Status.COMMAND_PASSED) {
                    throw IOException("SCSI READ CAPACITY 16 required for >2 TiB drive failed: ${csw16.status}")
                }
                capInfo = ScsiCommands.parseReadCapacity16Response(cap16Buf.array())
            }

            return Triple(connection, botHandler, capInfo)
        } catch (e: Exception) {
            try {
                connection.releaseInterface(usbInterface)
            } catch (_: Exception) {
            }
            try {
                connection.close()
            } catch (_: Exception) {
            }
            throw e
        }
    }

    private fun findMassStorageInterface(device: UsbDevice): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                intf.interfaceSubclass == 0x06 &&
                intf.interfaceProtocol == 0x50
            ) {
                return intf
            }
        }
        return null
    }
}
