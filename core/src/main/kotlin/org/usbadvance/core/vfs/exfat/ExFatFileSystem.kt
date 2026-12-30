package org.usbadvance.core.vfs.exfat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.usbadvance.core.fs.nativebridge.ExFatContiguityVisitor
import org.usbadvance.core.fs.nativebridge.ExFatDirectoryVisitor
import org.usbadvance.core.fs.nativebridge.ExFatNativeBridge
import org.usbadvance.core.fs.nativebridge.NativeVfsBlockReader
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.vfs.api.IVfsFileHandle
import org.usbadvance.core.vfs.api.IVirtualFileSystem
import org.usbadvance.core.vfs.common.VfsPathUtils
import org.usbadvance.core.vfs.model.ClusterExtent
import org.usbadvance.core.vfs.model.ContiguityInfo
import org.usbadvance.core.vfs.model.FsEntry
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Userspace exFAT Virtual File System driver powered by the native C++20 engine.
 */
class ExFatFileSystem : IVirtualFileSystem {

    override val filesystemType: FilesystemType = FilesystemType.EXFAT
    @Volatile
    override var volumeLabel: String = "USB ADVANCE"
        private set
    @Volatile
    override var totalSpaceBytes: Long = 0L
        private set
    @Volatile
    override var freeSpaceBytes: Long = 0L
        private set
    @Volatile
    override var clusterSizeBytes: Int = 32768
        private set
    override val isReadOnly: Boolean = true

    private val engineHandleRef = AtomicLong(0L)
    private val mountGenerationRef = AtomicLong(0L)
    private val nativeLock = ReentrantReadWriteLock()

    private data class ResolvedExFatEntry(
        val entry: FsEntry,
        val validDataLength: Long
    )

    override suspend fun mount(
        blockDevice: IBlockDevice,
        startLba: Long,
        sectorCount: Long
    ): Boolean = withContext(Dispatchers.IO) {
        if (startLba < 0L || sectorCount <= 0L || startLba >= blockDevice.totalSectors) {
            return@withContext false
        }

        val reader = object : NativeVfsBlockReader {
            override fun onReadSectors(lba: Long, count: Int, destination: ByteBuffer): Boolean {
                return try {
                    kotlinx.coroutines.runBlocking {
                        blockDevice.readSectors(lba, count, destination)
                    }
                    true
                } catch (_: CancellationException) {
                    false
                } catch (e: Exception) {
                    System.err.println("ExFatFileSystem: error reading sectors at LBA $lba: ${e.message}")
                    false
                }
            }
        }

        val handle = try {
            ExFatNativeBridge.nativeMount(
                startLba = startLba,
                totalSectors = sectorCount,
                sectorSize = blockDevice.sectorSize,
                reader = reader
            )
        } catch (_: UnsatisfiedLinkError) {
            return@withContext false
        }

        if (handle == 0L) {
            return@withContext false
        }

        val mountedSectorSize = ExFatNativeBridge.nativeGetSectorSize(handle)
        if (mountedSectorSize != blockDevice.sectorSize) {
            ExFatNativeBridge.nativeUnmount(handle)
            return@withContext false
        }

        nativeLock.write {
            val previous = engineHandleRef.getAndSet(handle)
            if (previous != 0L) {
                ExFatNativeBridge.nativeUnmount(previous)
            }
            mountGenerationRef.incrementAndGet()
            volumeLabel = ExFatNativeBridge.nativeGetVolumeLabel(handle)
            clusterSizeBytes = ExFatNativeBridge.nativeGetClusterSize(handle)
        }

        totalSpaceBytes = if (sectorCount <= Long.MAX_VALUE / blockDevice.sectorSize.toLong()) {
            sectorCount * blockDevice.sectorSize.toLong()
        } else {
            Long.MAX_VALUE
        }
        freeSpaceBytes = totalSpaceBytes

        true
    }

    private fun listResolvedEntries(normalizedDir: String): List<ResolvedExFatEntry> {
        val results = mutableListOf<ResolvedExFatEntry>()

        val visitor = object : ExFatDirectoryVisitor {
            override fun onEntry(
                name: String,
                sizeBytes: Long,
                isDirectory: Boolean,
                modifiedTimestamp: Long,
                isContiguous: Boolean,
                firstCluster: Long,
                isReadOnly: Boolean,
                isHidden: Boolean,
                isSystem: Boolean,
                validDataLength: Long
            ) {
                results.add(
                    ResolvedExFatEntry(
                        entry = FsEntry(
                            name = name,
                            fullPath = VfsPathUtils.join(normalizedDir, name),
                            sizeBytes = sizeBytes,
                            isDirectory = isDirectory,
                            modifiedTimestamp = modifiedTimestamp,
                            isContiguous = isContiguous,
                            isContiguityKnown = true,
                            firstCluster = firstCluster,
                            isReadOnly = isReadOnly,
                            isHidden = isHidden,
                            isSystem = isSystem
                        ),
                        validDataLength = validDataLength
                    )
                )
            }
        }

        val success = nativeLock.read {
            val handle = engineHandleRef.get()
            if (handle == 0L) throw IOException("exFAT filesystem is not mounted")
            ExFatNativeBridge.nativeListDirectory(
                handle = handle,
                path = normalizedDir,
                visitor = visitor
            )
        }

        if (!success) {
            throw FileNotFoundException("Directory not found or could not be read: $normalizedDir")
        }

        return results
    }

    override suspend fun listEntries(directoryPath: String): List<FsEntry> = withContext(Dispatchers.IO) {
        val normalizedDir = VfsPathUtils.normalize(directoryPath)
        listResolvedEntries(normalizedDir).map { it.entry }
    }

    private fun resolveEntry(path: String): ResolvedExFatEntry? {
        val normalized = VfsPathUtils.normalize(path)
        if (normalized == "/") {
            return ResolvedExFatEntry(
                entry = FsEntry(
                    name = "/",
                    fullPath = "/",
                    sizeBytes = 0L,
                    isDirectory = true,
                    firstCluster = 2L
                ),
                validDataLength = 0L
            )
        }

        val (parentPath, targetName) = VfsPathUtils.splitParentAndName(normalized)
        val entries = try {
            listResolvedEntries(parentPath)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }

        return entries.firstOrNull { it.entry.name.equals(targetName, ignoreCase = true) }
    }

    override suspend fun getEntry(path: String): FsEntry? = withContext(Dispatchers.IO) {
        resolveEntry(path)?.entry
    }

    override suspend fun openFile(path: String, writeMode: Boolean): IVfsFileHandle = withContext(Dispatchers.IO) {
        if (writeMode) {
            throw UnsupportedOperationException("exFAT writeMode is currently not supported")
        }

        val resolved = resolveEntry(path) ?: throw FileNotFoundException("File not found: $path")
        if (resolved.entry.isDirectory) {
            throw IOException("Path is a directory, not a regular file: $path")
        }

        val (handle, generation) = nativeLock.read {
            val h = engineHandleRef.get()
            if (h == 0L) throw IOException("exFAT filesystem is not mounted")
            h to mountGenerationRef.get()
        }

        ExFatFileHandle(
            engineHandleRef = engineHandleRef,
            mountGenerationRef = mountGenerationRef,
            expectedHandle = handle,
            expectedGeneration = generation,
            nativeLock = nativeLock,
            entry = resolved.entry,
            validDataLength = resolved.validDataLength,
            noFatChain = resolved.entry.isContiguous
        )
    }

    override suspend fun checkContiguity(path: String): ContiguityInfo = withContext(Dispatchers.IO) {
        val entry = getEntry(path) ?: throw FileNotFoundException("File not found: $path")
        if (entry.sizeBytes == 0L) {
            return@withContext ContiguityInfo(
                fileName = entry.name,
                totalClusters = 0L,
                fragmentCount = 0,
                fragments = emptyList()
            )
        }

        val fragments = mutableListOf<ClusterExtent>()
        val visitor = object : ExFatContiguityVisitor {
            override fun onExtent(startCluster: Long, clusterCount: Long, physicalLba: Long) {
                fragments.add(
                    ClusterExtent(
                        startCluster = startCluster,
                        clusterCount = clusterCount,
                        physicalStartLba = physicalLba
                    )
                )
            }
        }

        val totalClusters = if (clusterSizeBytes > 0) {
            ((entry.sizeBytes - 1L) / clusterSizeBytes) + 1L
        } else 0L

        val success = nativeLock.read {
            val handle = engineHandleRef.get()
            if (handle == 0L) throw IOException("exFAT filesystem is not mounted")
            ExFatNativeBridge.nativeAnalyzeContiguity(
                handle = handle,
                firstCluster = entry.firstCluster,
                fileSize = entry.sizeBytes,
                noFatChain = entry.isContiguous,
                visitor = visitor
            )
        }

        if (!success) {
            return@withContext ContiguityInfo(
                fileName = entry.name,
                totalClusters = totalClusters,
                fragmentCount = if (entry.isContiguous) 1 else 2,
                fragments = emptyList()
            )
        }

        ContiguityInfo(
            fileName = entry.name,
            totalClusters = totalClusters,
            fragmentCount = fragments.size,
            fragments = fragments
        )
    }

    override suspend fun createDirectory(path: String): Boolean {
        throw UnsupportedOperationException("exFAT filesystem is mounted read-only")
    }

    override suspend fun deleteEntry(path: String): Boolean {
        throw UnsupportedOperationException("exFAT filesystem is mounted read-only")
    }

    override suspend fun renameEntry(oldPath: String, newPath: String): Boolean {
        throw UnsupportedOperationException("exFAT filesystem is mounted read-only")
    }

    override suspend fun unmount() = withContext(Dispatchers.IO) {
        close()
    }

    override fun close() {
        nativeLock.write {
            val handle = engineHandleRef.getAndSet(0L)
            mountGenerationRef.incrementAndGet()
            if (handle != 0L) {
                ExFatNativeBridge.nativeUnmount(handle)
            }
        }
    }
}
