package org.usbadvance.core.fs.nativebridge

import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.api.IPartition
import org.usbadvance.core.storage.model.FormatOptions
import org.usbadvance.core.storage.model.FormatProgressCallback
import org.usbadvance.core.storage.model.FormatResult
import org.usbadvance.core.storage.model.ValidationResult
import org.usbadvance.core.storage.provider.FilesystemProvider

/**
 * Shared base implementation for native C++20 [FilesystemProvider]s, eliminating
 * duplicated label validation, result assembly, and JNI format delegation.
 */
abstract class BaseNativeFilesystemProvider : FilesystemProvider {
    override val isRootRequired: Boolean = false
    override val supportsVolumeLabel: Boolean = true

    override fun validateOptions(options: FormatOptions, diskCapacityBytes: Long): ValidationResult {
        val errors = mutableListOf<String>()
        val errorKeys = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val warningKeys = mutableListOf<String>()

        if (options.volumeLabel.length > maxVolumeLabelLength) {
            errors.add("Volume label cannot exceed $maxVolumeLabelLength characters for $displayName.")
            errorKeys.add("validation_err_label_too_long")
        }

        if (options.clusterSizeBytes != 0 && options.clusterSizeBytes !in supportedClusterSizes) {
            errors.add("Cluster size ${options.clusterSizeBytes} bytes is not supported for $displayName.")
            errorKeys.add("validation_err_invalid_cluster_size")
        }

        validateFilesystemSpecific(options, diskCapacityBytes, errors, errorKeys, warnings, warningKeys)

        return if (errors.isEmpty()) {
            ValidationResult.valid(warnings, warningKeys)
        } else {
            ValidationResult.invalidWithKeys(errors, errorKeys, warnings, warningKeys)
        }
    }

    /**
     * Hook for subclasses to append filesystem-specific capacity or compatibility checks.
     */
    protected open fun validateFilesystemSpecific(
        options: FormatOptions,
        diskCapacityBytes: Long,
        errors: MutableList<String>,
        errorKeys: MutableList<String>,
        warnings: MutableList<String>,
        warningKeys: MutableList<String>
    ) = Unit

    override suspend fun format(
        blockDevice: IBlockDevice,
        partition: IPartition,
        options: FormatOptions,
        progressCallback: FormatProgressCallback
    ): FormatResult {
        return NativeFormatBridge.executeFormat(
            fsType = filesystemType,
            blockDevice = blockDevice,
            partition = partition,
            options = options,
            progressCallback = progressCallback
        )
    }
}
