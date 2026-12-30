package org.usbadvance.core.partition

import org.usbadvance.core.partition.gpt.GptEngine
import org.usbadvance.core.partition.mbr.MbrEngine
import org.usbadvance.core.storage.api.GenericPartition
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.api.IPartition
import org.usbadvance.core.storage.model.DiskGeometry
import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.storage.model.PartitionTableType
import java.nio.ByteBuffer

/**
 * Unified partition manager responsible for orchestrating
 * the creation, validation, and layout of MBR, GPT, and Superfloppy disks.
 */
class PartitionManager(
    private val mbrEngine: MbrEngine = MbrEngine(),
    private val gptEngine: GptEngine = GptEngine(),
    private val scanner: PartitionScanner = PartitionScanner(mbrEngine, gptEngine)
) {
    suspend fun scanPartitions(blockDevice: IBlockDevice): List<IPartition> {
        return scanner.scanPartitions(blockDevice)
    }

    suspend fun createSinglePartition(
        blockDevice: IBlockDevice,
        tableType: PartitionTableType,
        fsType: FilesystemType,
        volumeLabel: String
    ): IPartition {
        return when (tableType) {
            PartitionTableType.MBR -> {
                val record = mbrEngine.writeSinglePartition(blockDevice, fsType)
                GenericPartition(
                    index = 1,
                    startLba = record.startLba,
                    sectorCount = record.sectorCount,
                    sizeBytes = DiskGeometry.computeCapacityBytes(record.sectorCount, blockDevice.sectorSize),
                    partitionTableType = PartitionTableType.MBR,
                    mbrType = record.typeByte,
                    filesystem = fsType,
                    label = volumeLabel,
                    isBootable = record.bootable
                )
            }
            PartitionTableType.GPT -> {
                val entry = gptEngine.writeSinglePartitionGpt(blockDevice, fsType, volumeLabel)
                val sectorCount = (entry.endingLba - entry.startingLba) + 1L
                GenericPartition(
                    index = 1,
                    startLba = entry.startingLba,
                    sectorCount = sectorCount,
                    sizeBytes = DiskGeometry.computeCapacityBytes(sectorCount, blockDevice.sectorSize),
                    partitionTableType = PartitionTableType.GPT,
                    typeGuid = entry.typeGuid.toString(),
                    uuid = entry.uniqueGuid.toString(),
                    filesystem = fsType,
                    label = entry.name
                )
            }
            PartitionTableType.RAW_SUPERFLOPPY -> {
                // Wipe stale MBR (LBA 0), Primary GPT (LBA 1), and Backup GPT (last LBA) before formatting
                val zeroSector = ByteBuffer.allocateDirect(blockDevice.sectorSize)
                blockDevice.writeSectors(0L, 1, zeroSector)
                if (blockDevice.totalSectors > 2L) {
                    zeroSector.clear()
                    blockDevice.writeSectors(1L, 1, zeroSector)
                    zeroSector.clear()
                    blockDevice.writeSectors(blockDevice.totalSectors - 1L, 1, zeroSector)
                }
                blockDevice.sync()
                GenericPartition(
                    index = 0,
                    startLba = 0L,
                    sectorCount = blockDevice.totalSectors,
                    sizeBytes = blockDevice.capacityBytes,
                    partitionTableType = PartitionTableType.RAW_SUPERFLOPPY,
                    filesystem = fsType,
                    label = volumeLabel
                )
            }
        }
    }

    companion object {
        private val defaultManager = PartitionManager()
        suspend fun scanPartitions(blockDevice: IBlockDevice): List<IPartition> {
            return defaultManager.scanPartitions(blockDevice)
        }
    }
}
