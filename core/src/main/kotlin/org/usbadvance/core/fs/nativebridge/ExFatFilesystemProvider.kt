package org.usbadvance.core.fs.nativebridge

import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.storage.model.FormatOptions

class ExFatFilesystemProvider : BaseNativeFilesystemProvider() {
    override val id: String = "exfat"
    override val filesystemType: FilesystemType = FilesystemType.EXFAT
    override val displayName: String = "exFAT"
    override val description: String =
        "Modern standard for flash drives and external disks. Supports individual files larger than 4 GB."
    override val supportedClusterSizes: List<Int> = listOf(4096, 8192, 16384, 32768, 65536, 131072, 262144)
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
        if (diskCapacityBytes < 10L * 1024 * 1024) { // 10 MB
            errors.add("Partition size is too small for exFAT (minimum 10 MB required).")
            errorKeys.add("validation_err_partition_too_small_exfat")
        }
    }
}
