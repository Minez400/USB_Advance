package org.usbadvance.feature.formatter.ui

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ValidationMessageMapperTest {

    @Test
    fun testAllKnownValidationKeysResolve() {
        val knownKeys = listOf(
            "validation_err_partition_too_small",
            "validation_err_partition_too_small_exfat",
            "validation_err_partition_too_small_fat32",
            "validation_err_partition_too_small_ext4",
            "validation_err_invalid_cluster_size",
            "validation_err_label_too_long",
            "validation_err_fat16_over_4gb",
            "validation_err_device_write_protected",
            "validation_err_zero_capacity",
            "validation_warn_fat32_over_2tb",
            "validation_warn_ext4_compatibility",
            "validation_warn_small_cluster_fat32"
        )

        for (key in knownKeys) {
            assertNotNull("Expected non-null string resource for $key", ValidationMessageMapper.resolveStringRes(key))
        }
        assertNull(ValidationMessageMapper.resolveStringRes("unknown_key"))
        assertNull(ValidationMessageMapper.resolveStringRes(null))
    }
}
