package org.usbadvance.core.vfs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.usbadvance.core.partition.PartitionManager
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.api.IPartition
import org.usbadvance.core.storage.cache.CachedBlockDevice
import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.vfs.api.IVirtualFileSystem
import org.usbadvance.core.vfs.exfat.ExFatFileSystem
import org.usbadvance.core.vfs.fat32.Fat32FileSystem
import org.usbadvance.core.vfs.ntfs.NtfsFileSystem
import org.usbadvance.core.vfs.sniffer.FilesystemSniffer

/**
 * Result of resolving partitions and mounting the highest-priority valid filesystem.
 */
data class MountedVfsResult(
    val vfs: IVirtualFileSystem,
    val partitions: List<IPartition>,
    val partitionIndex: Int
)

/**
 * VFS Factory that inspects partition boot sectors and mounts the optimal filesystem driver
 * (exFAT C++20, FAT32/VFAT, or NTFS) while sharing a single [CachedBlockDevice] across candidates.
 */
object VfsFactory {

    private val MOUNTABLE_FS_TYPES = setOf(
        FilesystemType.EXFAT,
        FilesystemType.FAT32,
        FilesystemType.NTFS
    )

    suspend fun mount(
        blockDevice: IBlockDevice,
        startLba: Long,
        sectorCount: Long,
        enableSectorCache: Boolean = true
    ): Result<IVirtualFileSystem> {
        val effectiveDevice = if (enableSectorCache && blockDevice !is CachedBlockDevice) {
            CachedBlockDevice(blockDevice, maxCachedSectors = 4096)
        } else {
            blockDevice
        }

        val sniffer = FilesystemSniffer()
        val sniffResult = sniffer.detectFilesystem(effectiveDevice, startLba, sectorCount)
        val detected = sniffResult?.type

        val driversToTry = when (detected) {
            FilesystemType.EXFAT -> listOf({ ExFatFileSystem() }, { Fat32FileSystem() }, { NtfsFileSystem() })
            FilesystemType.FAT32 -> listOf({ Fat32FileSystem() }, { ExFatFileSystem() }, { NtfsFileSystem() })
            FilesystemType.NTFS -> listOf({ NtfsFileSystem() }, { ExFatFileSystem() }, { Fat32FileSystem() })
            else -> listOf({ ExFatFileSystem() }, { Fat32FileSystem() }, { NtfsFileSystem() })
        }

        var lastCause: Throwable? = null
        for (driverFactory in driversToTry) {
            val driver = driverFactory()
            try {
                if (driver.mount(effectiveDevice, startLba, sectorCount)) {
                    return Result.success(driver)
                }
                driver.close()
            } catch (e: CancellationException) {
                try { driver.close() } catch (_: Exception) {}
                throw e
            } catch (e: UnsatisfiedLinkError) {
                lastCause = e
                try { driver.close() } catch (_: Exception) {}
            } catch (e: Exception) {
                lastCause = e
                try { driver.close() } catch (_: Exception) {}
            }
        }

        return Result.failure(
            IllegalStateException(
                "Could not mount partition (detected: ${detected ?: "unknown"}) at LBA $startLba.",
                lastCause
            )
        )
    }

    suspend fun mountBestPartition(
        blockDevice: IBlockDevice,
        knownPartitions: List<IPartition> = emptyList(),
        explicitPartitionIndex: Int? = null,
        enableSectorCache: Boolean = true
    ): Result<MountedVfsResult> {
        // Wrap once so all candidate probes reuse the same LRU cache instead of allocating per attempt
        val effectiveDevice = if (enableSectorCache && blockDevice !is CachedBlockDevice) {
            CachedBlockDevice(blockDevice, maxCachedSectors = 4096)
        } else {
            blockDevice
        }

        val partitions = knownPartitions.ifEmpty {
            PartitionManager.scanPartitions(effectiveDevice)
        }

        val candidates: List<Pair<Int, IPartition?>> = when {
            explicitPartitionIndex != null -> {
                val part = partitions.getOrNull(explicitPartitionIndex)
                when {
                    part != null -> listOf(explicitPartitionIndex to part)
                    partitions.isEmpty() && explicitPartitionIndex == 0 -> listOf(0 to null)
                    else -> return Result.failure(
                        IndexOutOfBoundsException("Invalid partition index: $explicitPartitionIndex")
                    )
                }
            }
            partitions.isNotEmpty() -> {
                partitions.withIndex()
                    .sortedWith(
                        compareByDescending<IndexedValue<IPartition>> { it.value.filesystem in MOUNTABLE_FS_TYPES }
                            .thenByDescending { it.value.sizeBytes }
                    )
                    .map { it.index to it.value }
            }
            else -> listOf(0 to null)
        }

        var lastError: Throwable? = null
        for ((idx, part) in candidates) {
            currentCoroutineContext().ensureActive()
            val startLba = part?.startLba ?: 0L
            val sectorCount = part?.sectorCount ?: effectiveDevice.totalSectors

            val result = mount(effectiveDevice, startLba, sectorCount, enableSectorCache = false)
            val vfs = result.getOrNull()
            if (vfs != null) {
                return Result.success(MountedVfsResult(vfs, partitions, idx))
            }
            lastError = result.exceptionOrNull()
        }

        return Result.failure(
            lastError ?: IllegalStateException(
                "Could not mount USB partition. Verify the filesystem format (exFAT, FAT32, NTFS)."
            )
        )
    }
}
