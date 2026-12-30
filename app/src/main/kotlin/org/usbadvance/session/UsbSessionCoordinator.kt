package org.usbadvance.session

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Coordinates exclusive access to physical USB Mass Storage [org.usbadvance.core.storage.api.IBlockDevice]
 * handles across features (File Explorer, PS2 Retro Hub, Formatter, ISO Burner, Diagnostics, Eject).
 *
 * Prevents two features from simultaneously claiming the same USB interface or colliding on BOT CBW tags,
 * and notifies observers whenever an operation modifies the disk's partition table or filesystem.
 */
class UsbSessionCoordinator(
    private val onPartitionsInvalidated: suspend (deviceId: String) -> Unit = {}
) {
    private val exclusiveMutex = Mutex()
    private val readerReleaseCallbacks = CopyOnWriteArrayList<suspend (String?) -> Unit>()

    fun registerReaderReleaser(callback: suspend (deviceId: String?) -> Unit) {
        readerReleaseCallbacks.add(callback)
    }

    /**
     * Releases any open read/browse sessions (File Explorer VFS, LocalMediaStreamServer, Retro Hub)
     * for [deviceId], or for all devices when [deviceId] is null.
     */
    suspend fun releaseReaders(deviceId: String? = null) {
        for (callback in readerReleaseCallbacks) {
            try {
                callback(deviceId)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Runs [block] with exclusive access to [deviceId]. Any active VFS/stream sessions on that device
     * are cleanly closed first. When [invalidatesPartitions] is true, cached geometry/partition metadata
     * is invalidated after [block] finishes.
     */
    suspend fun <T> runExclusive(
        deviceId: String,
        invalidatesPartitions: Boolean = false,
        block: suspend () -> T
    ): T {
        return exclusiveMutex.withLock {
            releaseReaders(deviceId)
            try {
                block()
            } finally {
                if (invalidatesPartitions) {
                    try {
                        onPartitionsInvalidated(deviceId)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
