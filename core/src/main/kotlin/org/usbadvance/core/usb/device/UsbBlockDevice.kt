package org.usbadvance.core.usb.device

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.usb.bot.BotProtocolHandler
import org.usbadvance.core.usb.bot.CommandStatusWrapper
import org.usbadvance.core.usb.scsi.ScsiCommands
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Concrete implementation of [IBlockDevice] operating on top of Android USB Host API
 * without requiring Root privileges (userspace USB Mass Storage / SCSI over BOT).
 */
class UsbBlockDevice(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val botHandler: BotProtocolHandler,
    override val sectorSize: Int,
    override val totalSectors: Long
) : IBlockDevice {

    init {
        require(sectorSize > 0 && (sectorSize and (sectorSize - 1)) == 0) {
            "Invalid sectorSize for UsbBlockDevice: $sectorSize"
        }
        require(totalSectors > 0L) {
            "Invalid totalSectors for UsbBlockDevice: $totalSectors"
        }
    }

    private val closed = AtomicBoolean(false)

    override suspend fun readSectors(lba: Long, count: Int, destination: ByteBuffer) =
        transferSectors(lba, count, destination, directionIn = true)

    override suspend fun writeSectors(lba: Long, count: Int, source: ByteBuffer) =
        transferSectors(lba, count, source, directionIn = false)

    private suspend fun transferSectors(
        lba: Long,
        count: Int,
        buffer: ByteBuffer,
        directionIn: Boolean
    ) = withContext(Dispatchers.IO) {
        if (closed.get()) throw IOException("UsbBlockDevice is closed")
        if (count <= 0) return@withContext
        require(lba >= 0L) { "LBA cannot be negative: $lba" }
        require(lba <= totalSectors - count.toLong()) {
            "Sector transfer [$lba, ${lba + count}) exceeds totalSectors ($totalSectors)"
        }
        val requiredBytes = count.toLong() * sectorSize.toLong()
        require(buffer.remaining().toLong() >= requiredBytes) {
            "Buffer remaining (${buffer.remaining()}) is smaller than required bytes ($requiredBytes)"
        }

        val maxSectorsPerCmd = maxOf(1, (64 * 1024) / sectorSize)
        var remaining = count
        var currentLba = lba
        while (remaining > 0) {
            ensureActive()
            if (closed.get()) throw IOException("UsbBlockDevice was closed during transfer")

            val chunk = minOf(remaining, maxSectorsPerCmd)
            val chunkBytes = chunk * sectorSize
            val slice = buffer.duplicate().apply {
                limit(position() + chunkBytes)
            }
            val cdb = if (directionIn) {
                ScsiCommands.readForLba(currentLba, chunk)
            } else {
                ScsiCommands.writeForLba(currentLba, chunk)
            }
            val csw = botHandler.executeCommand(cdb, slice, directionIn = directionIn)
            if (csw.status != CommandStatusWrapper.Status.COMMAND_PASSED) {
                val op = if (directionIn) "READ" else "WRITE"
                throw IOException("SCSI $op command failed for LBA $currentLba (CSW status: ${csw.status})")
            }
            if (csw.dataResidue != 0 || slice.remaining() != 0) {
                val op = if (directionIn) "READ" else "WRITE"
                throw IOException(
                    "Incomplete SCSI $op transfer at LBA $currentLba (residue=${csw.dataResidue}, unconsumed=${slice.remaining()})"
                )
            }
            buffer.position(buffer.position() + chunkBytes)
            remaining -= chunk
            currentLba += chunk
        }
    }

    override suspend fun eraseSectors(lba: Long, count: Int) = withContext(Dispatchers.IO) {
        if (closed.get()) throw IOException("UsbBlockDevice is closed")
        if (count <= 0) return@withContext
        val maxChunkSectors = maxOf(1, (64 * 1024) / sectorSize)
        // JVM allocateDirect guarantees zero-initialized memory
        val zeroBuffer = ByteBuffer.allocateDirect(maxChunkSectors * sectorSize)

        var sectorsRemaining = count
        var currentLba = lba

        while (sectorsRemaining > 0) {
            ensureActive()
            val chunk = minOf(sectorsRemaining, maxChunkSectors)
            zeroBuffer.position(0)
            zeroBuffer.limit(chunk * sectorSize)

            writeSectors(currentLba, chunk, zeroBuffer)
            sectorsRemaining -= chunk
            currentLba += chunk
        }
    }

    override suspend fun sync(): Unit = withContext(Dispatchers.IO) {
        if (closed.get()) return@withContext
        try {
            val cdb = ScsiCommands.synchronizeCache10()
            botHandler.executeCommand(cdb, null, directionIn = false, timeoutMs = 3000)
        } catch (_: Exception) {
            // Non-fatal: many USB flash controllers do not implement SYNCHRONIZE CACHE(10)
        }
    }

    override suspend fun isWriteProtected(): Boolean = withContext(Dispatchers.IO) {
        false
    }

    override suspend fun eject(): Boolean = withContext(Dispatchers.IO) {
        if (closed.get()) return@withContext false
        return@withContext try {
            sync()
            val cdb = ScsiCommands.startStopUnit(start = false, loadEject = true)
            botHandler.executeCommand(cdb, null, directionIn = false, timeoutMs = 3000)
            close()
            true
        } catch (_: Exception) {
            close()
            false
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            connection.releaseInterface(usbInterface)
        } catch (_: Exception) {
        }
        try {
            connection.close()
        } catch (_: Exception) {
        }
    }
}
