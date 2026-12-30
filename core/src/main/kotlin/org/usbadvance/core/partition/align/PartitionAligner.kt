package org.usbadvance.core.partition.align

/**
 * Partition alignment calculator optimized for NAND Flash memories (USB drives and SSDs).
 * Guarantees partitions start on an exact 1 MiB boundary (LBA 2048 for 512B, LBA 256 for 4Kn).
 */
object PartitionAligner {
    const val DEFAULT_ALIGNMENT_BYTES: Long = 1024L * 1024L // 1 MiB

    fun getFirstAlignedLba(sectorSize: Int): Long {
        require(sectorSize > 0 && sectorSize <= DEFAULT_ALIGNMENT_BYTES && (sectorSize and (sectorSize - 1)) == 0) {
            "Invalid sector size for 1 MiB alignment: $sectorSize"
        }
        return DEFAULT_ALIGNMENT_BYTES / sectorSize
    }

    fun alignUp(lba: Long, sectorSize: Int): Long {
        require(lba >= 0L) { "LBA cannot be negative: $lba" }
        val sectorsPerMib = getFirstAlignedLba(sectorSize)
        val remainder = lba % sectorsPerMib
        return if (remainder == 0L) lba else lba + (sectorsPerMib - remainder)
    }
}
