package org.usbadvance.core.fs.nativebridge

import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.storage.model.FormatOptions

class Fat32FilesystemProvider : BaseNativeFilesystemProvider() {
    override val id: String = "fat32"
    override val filesystemType: FilesystemType = FilesystemType.FAT32
    override val displayName: String = "FAT32"
    override val description: String =
        "Maximum compatibility across PCs, consoles, TVs, and car stereos. 4 GB individual file size limit."
    override val supportedClusterSizes: List<Int> = listOf(4096, 8192, 16384, 32768, 65536)
    override val defaultClusterSize: Int = 32768
    override val maxVolumeLabelLength: Int = 11

    override fun validateFilesystemSpecific(
        options: FormatOptions,
        diskCapacityBytes: Long,
        errors: MutableList<String>,
        errorKeys: MutableList<String>,
        warnings: MutableList<String>,
        warningKeys: MutableList<String>
    ) {
        if (diskCapacityBytes < 65525L * 512L) { // ~33 MB minimum
            errors.add("Partition size is too small for FAT32 (minimum 33 MB required).")
            errorKeys.add("validation_err_partition_too_small_fat32")
        }
        if (diskCapacityBytes > 2L * 1024 * 1024 * 1024 * 1024) {
            warnings.add("FAT32 partitions larger than 2 TB may not be compatible with certain operating systems.")
            warningKeys.add("validation_warn_fat32_over_2tb")
        }
    }
}
