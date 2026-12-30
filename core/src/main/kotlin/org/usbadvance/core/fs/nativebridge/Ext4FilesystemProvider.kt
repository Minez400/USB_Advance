package org.usbadvance.core.fs.nativebridge

import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.storage.model.FormatOptions

class Ext4FilesystemProvider : BaseNativeFilesystemProvider() {
    override val id: String = "ext4"
    override val filesystemType: FilesystemType = FilesystemType.EXT4
    override val displayName: String = "ext4"
    override val description: String =
        "Standard Linux filesystem. POSIX permissions and flash-friendly zero-journal layout."
    override val supportedClusterSizes: List<Int> = listOf(1024, 2048, 4096)
    override val defaultClusterSize: Int = 4096
    override val maxVolumeLabelLength: Int = 16

    override fun validateFilesystemSpecific(
        options: FormatOptions,
        diskCapacityBytes: Long,
        errors: MutableList<String>,
        errorKeys: MutableList<String>,
        warnings: MutableList<String>,
        warningKeys: MutableList<String>
    ) {
        if (diskCapacityBytes < 32L * 1024 * 1024) {
            errors.add("Minimum partition size for ext4 is 32 MB.")
            errorKeys.add("validation_err_partition_too_small_ext4")
        }
        warnings.add("Ensure your destination device (computer, TV, media center) supports ext4 partitions.")
        warningKeys.add("validation_warn_ext4_compatibility")
    }
}
