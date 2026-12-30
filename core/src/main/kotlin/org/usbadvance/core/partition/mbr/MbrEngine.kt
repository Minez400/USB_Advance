package org.usbadvance.core.partition.mbr

import org.usbadvance.core.partition.align.PartitionAligner
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.model.FilesystemType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * Engine for reading, validating, and writing Master Boot Record (MBR) partition tables.
 */
class MbrEngine {

    companion object {
        const val MBR_SIGNATURE: Short = 0xAA55.toShort()
        const val PARTITION_TABLE_OFFSET = 446
        const val DISK_SIGNATURE_OFFSET = 440
        const val SIGNATURE_OFFSET = 510
        private val secureRandom = SecureRandom()
    }

    suspend fun readPartitions(blockDevice: IBlockDevice): List<MbrPartitionRecord> {
        if (blockDevice.sectorSize < 512) return emptyList()
        val buffer = ByteBuffer.allocateDirect(blockDevice.sectorSize).order(ByteOrder.LITTLE_ENDIAN)

        blockDevice.readSectors(0L, 1, buffer)
        buffer.flip()
        if (buffer.limit() < 512) return emptyList()

        buffer.position(SIGNATURE_OFFSET)
        if (buffer.short != MBR_SIGNATURE) {
            return emptyList()
        }

        // Reject superfloppy VBRs at LBA 0 (exFAT, NTFS, FAT12/16/32)
        val oemBytes = ByteArray(8)
        buffer.position(3)
        buffer.get(oemBytes)
        val oemString = String(oemBytes, Charsets.US_ASCII)
        if (oemString.startsWith("EXFAT") || oemString.startsWith("NTFS")) {
            return emptyList()
        }
        val fat16Bytes = ByteArray(5)
        buffer.position(54)
        buffer.get(fat16Bytes)
        val fat16Sig = String(fat16Bytes, Charsets.US_ASCII)
        if (fat16Sig == "FAT16" || fat16Sig == "FAT12" || fat16Sig == "FAT  ") {
            return emptyList()
        }
        val fat32Bytes = ByteArray(5)
        buffer.position(82)
        buffer.get(fat32Bytes)
        if (String(fat32Bytes, Charsets.US_ASCII) == "FAT32") {
            return emptyList()
        }

        val partitions = mutableListOf<MbrPartitionRecord>()
        for (i in 0 until 4) {
            buffer.position(PARTITION_TABLE_OFFSET + (i * 16))
            val record = MbrPartitionRecord.parseFrom(buffer)
            if (record != null) {
                partitions.add(record)
            }
        }
        return partitions
    }

    /**
     * Writes a 1 MiB-aligned single-partition MBR and clears any stale Primary/Backup GPT headers.
     */
    suspend fun writeSinglePartition(
        blockDevice: IBlockDevice,
        fsType: FilesystemType,
        bootable: Boolean = false
    ): MbrPartitionRecord {
        val sectorSize = blockDevice.sectorSize
        require(sectorSize >= 512) { "Unsupported sector size for MBR: $sectorSize" }
        val totalSectors = blockDevice.totalSectors

        val startLba = PartitionAligner.getFirstAlignedLba(sectorSize)
        val minDataSectors = maxOf(1L, (1024L * 1024L) / sectorSize)
        require(totalSectors > startLba + minDataSectors) {
            "Drive capacity is too small for aligned MBR partitioning. Total: $totalSectors sectors."
        }

        val rawSectorCount = totalSectors - startLba
        val sectorCount = if (rawSectorCount > 0xFFFFFFFFL) 0xFFFFFFFFL else rawSectorCount
        val partitionRecord = MbrPartitionRecord(
            bootable = bootable,
            typeByte = MbrPartitionRecord.getTypeByteFor(fsType),
            startLba = startLba,
            sectorCount = sectorCount
        )

        // JVM allocateDirect returns zero-initialized memory of exact full sectorSize (safe for 512B & 4Kn)
        val buffer = ByteBuffer.allocateDirect(sectorSize).order(ByteOrder.LITTLE_ENDIAN)

        var diskSig = secureRandom.nextInt()
        if (diskSig == 0) diskSig = 0x55534241
        buffer.position(DISK_SIGNATURE_OFFSET)
        buffer.putInt(diskSig)

        buffer.position(PARTITION_TABLE_OFFSET)
        partitionRecord.writeTo(buffer)

        buffer.position(SIGNATURE_OFFSET)
        buffer.putShort(MBR_SIGNATURE)

        // Reset position=0, limit=sectorSize (NOT flip(), which truncates 4Kn drives to 512B!)
        buffer.clear()
        blockDevice.writeSectors(0L, 1, buffer)

        // Wipe stale Primary GPT (LBA 1) and Backup GPT (totalSectors - 1) so OSes never see old GPT
        val zeroSector = ByteBuffer.allocateDirect(sectorSize)
        if (totalSectors > 2L) {
            zeroSector.clear()
            blockDevice.writeSectors(1L, 1, zeroSector)
            zeroSector.clear()
            blockDevice.writeSectors(totalSectors - 1L, 1, zeroSector)
        }

        blockDevice.sync()
        return partitionRecord
    }
}
