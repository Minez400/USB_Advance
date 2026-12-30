package org.usbadvance.core.fs.nativebridge

import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.storage.model.FormatOptions

/**
 * High-performance rootless NTFS filesystem provider for USB Advance.
 * Dispatches formatting directly through C++20 NtfsFormatter over JNI.
 */
class NtfsFilesystemProvider : BaseNativeFilesystemProvider() {
    override val id: String = "ntfs"
    override val filesystemType: FilesystemType = FilesystemType.NTFS
    override val displayName: String = "NTFS"
    override val description: String =
        "Standard Windows NT file system. Supports large files and high reliability."
    override val supportedClusterSizes: List<Int> = listOf(4096, 8192, 16384, 32768, 65536)
    override val defaultClusterSize: Int = 4096
    override val maxVolumeLabelLength: Int = 32

    override fun validateFilesystemSpecific(
        options: FormatOptions,
        diskCapacityBytes: Long,
        errors: MutableList<String>,
        errorKeys: MutableList<String>,
        warnings: MutableList<String>,
        warningKeys: MutableList<String>
    ) {
        if (diskCapacityBytes < 10L * 1024 * 1024) { // 10 MB minimum
            errors.add("Partition size is too small for NTFS (minimum 10 MB required).")
            errorKeys.add("validation_err_partition_too_small")
        }
    }
}
