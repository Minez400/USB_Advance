package org.usbadvance.core.fs.nativebridge

import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.storage.model.FormatOptions

class Fat16FilesystemProvider : BaseNativeFilesystemProvider() {
    override val id: String = "fat16"
    override val filesystemType: FilesystemType = FilesystemType.FAT16
    override val displayName: String = "FAT16"
    override val description: String =
        "For legacy electronics, vintage synthesizers, CNC machines, and older media under 2 GB."
    override val supportedClusterSizes: List<Int> = listOf(2048, 4096, 8192, 16384, 32768, 65536)
    override val defaultClusterSize: Int = 16384
    override val maxVolumeLabelLength: Int = 11

    override fun validateFilesystemSpecific(
        options: FormatOptions,
        diskCapacityBytes: Long,
        errors: MutableList<String>,
        errorKeys: MutableList<String>,
        warnings: MutableList<String>,
        warningKeys: MutableList<String>
    ) {
        if (diskCapacityBytes > 4L * 1024 * 1024 * 1024) {
            errors.add("FAT16 supports a maximum partition capacity of 4 GB.")
            errorKeys.add("validation_err_fat16_over_4gb")
        }
    }
}
