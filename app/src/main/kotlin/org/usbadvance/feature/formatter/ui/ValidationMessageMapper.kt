package org.usbadvance.feature.formatter.ui

import androidx.annotation.StringRes
import org.usbadvance.R

/**
 * Compile-time safe mapper from `:core` validation keys to localized Android string resources.
 * Avoids `Resources.getIdentifier()` reflection and guarantees `isShrinkResources` retains all strings.
 */
object ValidationMessageMapper {

    @StringRes
    fun resolveStringRes(key: String?): Int? = when (key) {
        "validation_err_partition_too_small" -> R.string.validation_err_partition_too_small
        "validation_err_partition_too_small_exfat" -> R.string.validation_err_partition_too_small_exfat
        "validation_err_partition_too_small_fat32" -> R.string.validation_err_partition_too_small_fat32
        "validation_err_partition_too_small_ext4" -> R.string.validation_err_partition_too_small_ext4
        "validation_err_invalid_cluster_size" -> R.string.validation_err_invalid_cluster_size
        "validation_err_label_too_long" -> R.string.validation_err_label_too_long
        "validation_err_fat16_over_4gb" -> R.string.validation_err_fat16_over_4gb
        "validation_err_device_write_protected" -> R.string.validation_err_device_write_protected
        "validation_err_zero_capacity" -> R.string.validation_err_zero_capacity
        "validation_warn_fat32_over_2tb" -> R.string.validation_warn_fat32_over_2tb
        "validation_warn_ext4_compatibility" -> R.string.validation_warn_ext4_compatibility
        "validation_warn_small_cluster_fat32" -> R.string.validation_warn_small_cluster_fat32
        else -> null
    }
}
