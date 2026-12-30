package org.usbadvance.core.root

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class RootBlockDeviceTest {

    @Test
    fun testAllowsExternalRemovableBlockNodes() {
        val identity: (String) -> String = { it }
        assertEquals("/dev/block/sdg", RootBlockDevice.validateSafeBlockPath("/dev/block/sdg", identity))
        assertEquals("/dev/block/sdg1", RootBlockDevice.validateSafeBlockPath("/dev/block/sdg1", identity))
        assertEquals("/dev/block/mmcblk1", RootBlockDevice.validateSafeBlockPath("/dev/block/mmcblk1", identity))
        assertEquals("/dev/block/mmcblk1p1", RootBlockDevice.validateSafeBlockPath("/dev/block/mmcblk1p1", identity))
    }

    @Test
    fun testBlocksInternalUfsEmmcNvmeDmAndSymlinkEscapes() {
        val identity: (String) -> String = { it }
        val forbidden = listOf(
            "/dev/block/sda",
            "/dev/block/sda20",
            "/dev/block/sdf",
            "/dev/block/mmcblk0",
            "/dev/block/mmcblk0p1",
            "/dev/block/dm-0",
            "/dev/block/nvme0n1",
            "/dev/block/by-name/userdata",
            "/dev/block/loop0",
            "/etc/passwd"
        )

        for (path in forbidden) {
            try {
                RootBlockDevice.validateSafeBlockPath(path, identity)
                fail("Expected SecurityException for forbidden block path: $path")
            } catch (_: SecurityException) {
                // expected
            }
        }

        // Symlink resolving an allowed-looking path onto an internal UFS LUN must be blocked
        try {
            RootBlockDevice.validateSafeBlockPath("/dev/block/sdg") { "/dev/block/sda1" }
            fail("Expected SecurityException for symlink escape to /dev/block/sda1")
        } catch (_: SecurityException) {
            // expected
        }
    }
}
