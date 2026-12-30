package org.usbadvance.core.root

import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Android Volume Daemon (vold) communication controller for safe external volume unmounting.
 */
class VoldController {

    companion object {
        private val FORBIDDEN_MOUNTPOINTS = setOf("/", "/system", "/data", "/vendor", "/product", "/apex", "/proc", "/sys", "/dev")
        private val SAFE_VOLUME_ID_REGEX = Regex("^[A-Za-z0-9_.:-]+$")
    }

    suspend fun unmountVolume(volumeId: String): Boolean = withContext(Dispatchers.IO) {
        require(volumeId.isNotBlank() && !volumeId.startsWith("-") && SAFE_VOLUME_ID_REGEX.matches(volumeId)) {
            "Invalid volumeId: $volumeId"
        }
        val safeArg = quoteShellArg(volumeId)
        val result = Shell.cmd("sm unmount $safeArg").exec()
        if (result.isSuccess) return@withContext true

        val vdcResult = Shell.cmd("vdc volume unmount $safeArg").exec()
        vdcResult.isSuccess
    }

    suspend fun unmountMountPoint(mountPoint: String): Boolean = withContext(Dispatchers.IO) {
        require(
            mountPoint.startsWith("/") &&
                '\u0000' !in mountPoint &&
                mountPoint.trimEnd('/') !in FORBIDDEN_MOUNTPOINTS
        ) {
            "Refusing to unmount unsafe mount point: $mountPoint"
        }
        val safeArg = quoteShellArg(mountPoint)
        val result = Shell.cmd("umount -f -- $safeArg").exec()
        result.isSuccess
    }

    private fun quoteShellArg(arg: String): String = "'" + arg.replace("'", "'\\''") + "'"
}
