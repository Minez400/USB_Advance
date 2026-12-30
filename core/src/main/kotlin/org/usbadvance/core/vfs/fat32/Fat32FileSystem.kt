package org.usbadvance.core.vfs.fat32

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
import java.nio.ByteOrder
import java.util.Arrays
import java.util.Locale
import kotlin.math.min

/**
 * Pure Kotlin userspace FAT32 / VFAT (LFN) Virtual File System driver.
 * Delegates BPB/FAT/FSInfo management to [Fat32FatTable] and LFN/SFN/DOS-time coding to [Fat32NameCodec].
 */
class Fat32FileSystem : IVirtualFileSystem {

    companion object {
        private const val FAT32_MAX_FILE_SIZE = 0xFFFFFFFFL
    }

    override val filesystemType: FilesystemType = FilesystemType.FAT32
    @Volatile
    override var volumeLabel: String = "FAT32 DRIVE"
        private set
    @Volatile
    override var totalSpaceBytes: Long = 0L
        private set
    override val freeSpaceBytes: Long
        get() = fatTable?.estimatedFreeSpaceBytes ?: 0L
    @Volatile
    override var clusterSizeBytes: Int = 4096
        private set
    override val isReadOnly: Boolean = false

    private val fsMutex = Mutex()
    @Volatile
    private var fatTable: Fat32FatTable? = null

    private data class EntryLocation(val cluster: Long, val sectorLba: Long, val offsetInSector: Int)
    private data class SlotRef(val sectorLba: Long, val offsetInSector: Int)
    private data class ScannedDirEntry(
        val fsEntry: FsEntry,
        val sfnKey: String,
        val sfnLocation: EntryLocation,
        val allSlots: List<SlotRef>
    )

    override suspend fun mount(
        blockDevice: IBlockDevice,
        startLba: Long,
        sectorCount: Long
    ): Boolean = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            fatTable = null
            val table = Fat32FatTable.parseAndCreate(blockDevice, startLba, sectorCount)
                ?: return@withLock false

            fatTable = table
            volumeLabel = table.initialVolumeLabel
            totalSpaceBytes = table.totalSpaceBytes
            clusterSizeBytes = table.clusterSizeBytes
            true
        }
    }

    override suspend fun listEntries(directoryPath: String): List<FsEntry> = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = requireMounted()
            val normalizedDir = VfsPathUtils.normalize(directoryPath)
            val targetDirCluster = resolveDirectoryClusterLocked(table, normalizedDir)
            scanDirectoryEntriesLocked(table, targetDirCluster, normalizedDir).map { it.fsEntry }
        }
    }

    override suspend fun getEntry(path: String): FsEntry? = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = fatTable ?: return@withLock null
            getScannedEntryLocked(table, VfsPathUtils.normalize(path))?.fsEntry
        }
    }

    override suspend fun createFile(path: String): FsEntry? = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = fatTable ?: return@withLock null
            createFileScannedLocked(table, VfsPathUtils.normalize(path))?.fsEntry
        }
    }

    override suspend fun openFile(path: String, writeMode: Boolean): IVfsFileHandle = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = requireMounted()
            val normalized = VfsPathUtils.normalize(path)
            var scanned = getScannedEntryLocked(table, normalized)

            if (scanned == null) {
                if (!writeMode) throw FileNotFoundException("File not found: $path")
                scanned = createFileScannedLocked(table, normalized)
                    ?: throw IOException("Failed to create file: $path")
            } else if (scanned.fsEntry.isDirectory) {
                throw IOException("Path is a directory: $path")
            }

            Fat32FileHandle(
                fileSystem = this@Fat32FileSystem,
                entry = scanned.fsEntry,
                dirSectorLba = scanned.sfnLocation.sectorLba,
                sfnOffsetInSector = scanned.sfnLocation.offsetInSector
            )
        }
    }

    override suspend fun createDirectory(path: String): Boolean = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = fatTable ?: return@withLock false
            val normalized = VfsPathUtils.normalize(path)
            if (normalized == "/") return@withLock false

            val (parentPath, dirName) = VfsPathUtils.splitParentAndName(normalized)
            try {
                Fat32NameCodec.validateFileName(dirName)
            } catch (_: IllegalArgumentException) {
                return@withLock false
            }
            if (getScannedEntryLocked(table, normalized) != null) return@withLock false

            val targetParentCluster = resolveDirectoryClusterOrNullLocked(table, parentPath)
                ?: return@withLock false

            val newDirCluster = table.allocateCluster(zeroDataOnDisk = true)
            val dirBuf = ByteBuffer.allocate(table.clusterSizeBytes).order(ByteOrder.LITTLE_ENDIAN)
            val dirBytes = dirBuf.array()
            val (dosTime, dosDate) = Fat32NameCodec.encodeDosDateTime()

            writeDotEntry(dirBytes, 0, ".          ", newDirCluster, dosTime, dosDate)
            val parentClusterRef = if (targetParentCluster == table.rootCluster) 0L else targetParentCluster
            writeDotEntry(dirBytes, 32, "..         ", parentClusterRef, dosTime, dosDate)

            dirBuf.position(0)
            table.dev.writeSectors(table.clusterToLba(newDirCluster), table.sectorsPerCluster, dirBuf)

            val inserted = try {
                insertDirectoryEntryLocked(
                    table = table,
                    parentDirCluster = targetParentCluster,
                    parentPath = parentPath,
                    name = dirName,
                    isDirectory = true,
                    firstCluster = newDirCluster,
                    fileSizeBytes = 0L
                ) != null
            } catch (e: CancellationException) {
                table.setNextCluster(newDirCluster, 0L)
                table.flushAllMetadata()
                throw e
            } catch (e: Exception) {
                table.setNextCluster(newDirCluster, 0L)
                table.flushAllMetadata()
                throw e
            }

            if (inserted) {
                table.flushAllMetadata()
                table.dev.sync()
                true
            } else {
                table.setNextCluster(newDirCluster, 0L)
                table.flushAllMetadata()
                false
            }
        }
    }

    override suspend fun deleteEntry(path: String): Boolean = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = fatTable ?: return@withLock false
            val normalized = VfsPathUtils.normalize(path)
            if (normalized == "/") return@withLock false

            val (parentPath, targetName) = VfsPathUtils.splitParentAndName(normalized)
            val parentCluster = resolveDirectoryClusterOrNullLocked(table, parentPath) ?: return@withLock false

            val scanned = scanDirectoryEntriesLocked(table, parentCluster, parentPath)
                .firstOrNull { it.fsEntry.name.equals(targetName, ignoreCase = true) }
                ?: return@withLock false

            if (scanned.fsEntry.isDirectory) {
                val children = scanDirectoryEntriesLocked(table, scanned.fsEntry.firstCluster, normalized)
                if (children.isNotEmpty()) {
                    throw IOException("Directory is not empty: $path")
                }
            }

            markSlotsDeletedLocked(table, scanned.allSlots)

            val freed = HashSet<Long>()
            var c = scanned.fsEntry.firstCluster
            while (c in 2L until table.maxValidCluster && freed.add(c)) {
                val next = table.getNextCluster(c)
                table.setNextCluster(c, 0L)
                if (next < 2L || next >= Fat32FatTable.EOC_THRESHOLD) break
                c = next
            }

            table.flushAllMetadata()
            table.dev.sync()
            true
        }
    }

    override suspend fun renameEntry(oldPath: String, newPath: String): Boolean = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = fatTable ?: return@withLock false
            val normOld = VfsPathUtils.normalize(oldPath)
            val normNew = VfsPathUtils.normalize(newPath)
            if (normOld == "/" || normNew == "/" || normOld.equals(normNew, ignoreCase = true)) return@withLock false

            val (oldParentPath, oldName) = VfsPathUtils.splitParentAndName(normOld)
            val (newParentPath, newName) = VfsPathUtils.splitParentAndName(normNew)
            try {
                Fat32NameCodec.validateFileName(newName)
            } catch (_: IllegalArgumentException) {
                return@withLock false
            }

            val oldParentCluster = resolveDirectoryClusterOrNullLocked(table, oldParentPath) ?: return@withLock false
            val newParentCluster = resolveDirectoryClusterOrNullLocked(table, newParentPath) ?: return@withLock false
            if (getScannedEntryLocked(table, normNew) != null) return@withLock false

            val oldScanned = scanDirectoryEntriesLocked(table, oldParentCluster, oldParentPath)
                .firstOrNull { it.fsEntry.name.equals(oldName, ignoreCase = true) }
                ?: return@withLock false

            // Prevent moving a directory inside itself
            if (oldScanned.fsEntry.isDirectory && normNew.startsWith("$normOld/", ignoreCase = true)) {
                return@withLock false
            }

            insertDirectoryEntryLocked(
                table = table,
                parentDirCluster = newParentCluster,
                parentPath = newParentPath,
                name = newName,
                isDirectory = oldScanned.fsEntry.isDirectory,
                firstCluster = oldScanned.fsEntry.firstCluster,
                fileSizeBytes = oldScanned.fsEntry.sizeBytes
            ) ?: return@withLock false

            markSlotsDeletedLocked(table, oldScanned.allSlots)

            if (oldScanned.fsEntry.isDirectory && oldParentCluster != newParentCluster && oldScanned.fsEntry.firstCluster >= 2L) {
                val dirBuf = ByteBuffer.allocate(table.sectorSize).order(ByteOrder.LITTLE_ENDIAN)
                val lba = table.clusterToLba(oldScanned.fsEntry.firstCluster)
                table.dev.readSectors(lba, 1, dirBuf)
                val parentRef = if (newParentCluster == table.rootCluster) 0L else newParentCluster
                val bytes = dirBuf.array()
                bytes[32 + 20] = ((parentRef ushr 16) and 0xFF).toByte()
                bytes[32 + 21] = ((parentRef ushr 24) and 0xFF).toByte()
                bytes[32 + 26] = (parentRef and 0xFF).toByte()
                bytes[32 + 27] = ((parentRef ushr 8) and 0xFF).toByte()
                dirBuf.position(0)
                table.dev.writeSectors(lba, 1, dirBuf)
            }

            table.flushAllMetadata()
            table.dev.sync()
            true
        }
    }

    override suspend fun checkContiguity(path: String): ContiguityInfo = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = requireMounted()
            val normalized = VfsPathUtils.normalize(path)
            val entry = getScannedEntryLocked(table, normalized)?.fsEntry
                ?: throw FileNotFoundException("File not found: $path")
            if (entry.sizeBytes == 0L) {
                return@withLock ContiguityInfo(entry.name, 0L, 0, emptyList())
            }
            if (entry.firstCluster < 2L) {
                return@withLock ContiguityInfo(entry.name, 0L, 2, emptyList())
            }

            val totalClusters = ((entry.sizeBytes - 1L) / table.clusterSizeBytes) + 1L
            val fragments = mutableListOf<ClusterExtent>()

            var currentCluster = entry.firstCluster
            var extentStart = currentCluster
            var extentCount = 1L
            var visited = 1L
            val seen = HashSet<Long>().apply { add(currentCluster) }
            var chainTruncated = false

            while (visited < totalClusters) {
                val next = table.getNextCluster(currentCluster)
                if (next < 2L || next >= Fat32FatTable.EOC_THRESHOLD || !seen.add(next)) {
                    chainTruncated = true
                    break
                }
                if (next == currentCluster + 1L) {
                    extentCount++
                } else {
                    fragments.add(ClusterExtent(extentStart, extentCount, table.clusterToLba(extentStart)))
                    extentStart = next
                    extentCount = 1L
                }
                currentCluster = next
                visited++
            }

            fragments.add(ClusterExtent(extentStart, extentCount, table.clusterToLba(extentStart)))
            val reportedFragments = if (chainTruncated) maxOf(2, fragments.size + 1) else fragments.size

            ContiguityInfo(
                fileName = entry.name,
                totalClusters = totalClusters,
                fragmentCount = reportedFragments,
                fragments = fragments
            )
        }
    }

    internal suspend fun syncFileEntry(handle: Fat32FileHandle) = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = fatTable ?: return@withLock
            syncFileEntryLocked(table, handle)
            table.flushAllMetadata()
            table.dev.sync()
        }
    }

    private suspend fun syncFileEntryLocked(table: Fat32FatTable, handle: Fat32FileHandle) {
        if (handle.dirSectorLba <= 0L) return
        val buf = ByteBuffer.allocate(table.sectorSize).order(ByteOrder.LITTLE_ENDIAN)
        table.dev.readSectors(handle.dirSectorLba, 1, buf)

        val firstCluster = handle.entry.firstCluster
        val offset = handle.sfnOffsetInSector
        val (dosTime, dosDate) = Fat32NameCodec.encodeDosDateTime()

        buf.putShort(offset + 20, ((firstCluster ushr 16) and 0xFFFF).toShort())
        buf.putShort(offset + 22, dosTime.toShort())
        buf.putShort(offset + 24, dosDate.toShort())
        buf.putShort(offset + 26, (firstCluster and 0xFFFF).toShort())
        buf.putInt(offset + 28, (handle.sizeBytes and 0xFFFFFFFFL).toInt())

        buf.position(0)
        table.dev.writeSectors(handle.dirSectorLba, 1, buf)
        handle.isDirty = false
    }

    internal suspend fun writeFileBytes(
        handle: Fat32FileHandle,
        fileOffset: Long,
        source: ByteBuffer
    ): Int = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = requireMounted()
            if (fileOffset < 0L) throw IllegalArgumentException("fileOffset must be non-negative: $fileOffset")

            val bytesToWrite = source.remaining()
            if (bytesToWrite == 0) return@withLock 0
            // Overflow-safe 4 GiB - 1 guard
            if (fileOffset > FAT32_MAX_FILE_SIZE || bytesToWrite.toLong() > FAT32_MAX_FILE_SIZE - fileOffset) {
                throw IOException("FAT32 maximum file size (4 GB - 1) exceeded")
            }

            val existingSize = handle.sizeBytes
            var firstCluster = handle.entry.firstCluster
            if (firstCluster < 2L) {
                val needsZero = fileOffset > 0L || bytesToWrite < table.clusterSizeBytes
                firstCluster = table.allocateCluster(zeroDataOnDisk = needsZero)
                handle.updateEntryLocked(handle.entry.copy(firstCluster = firstCluster), dirty = true)
                handle.lastClusterIdx = 0
                handle.lastClusterVal = firstCluster
            }

            val targetClusterIdx = (fileOffset / table.clusterSizeBytes).toInt()
            var currentCluster = firstCluster
            var startIdx = 0
            if (handle.lastClusterVal >= 2L && handle.lastClusterIdx <= targetClusterIdx) {
                currentCluster = handle.lastClusterVal
                startIdx = handle.lastClusterIdx
            }

            val visited = HashSet<Long>()
            for (i in startIdx until targetClusterIdx) {
                if (!visited.add(currentCluster)) throw IOException("FAT cluster cycle detected")
                var next = table.getNextCluster(currentCluster)
                if (next < 2L || next >= Fat32FatTable.EOC_THRESHOLD) {
                    // Sparse gap clusters before fileOffset MUST be zeroed
                    next = table.allocateCluster(zeroDataOnDisk = true)
                    table.setNextCluster(currentCluster, next)
                }
                currentCluster = next
            }

            handle.lastClusterIdx = targetClusterIdx
            handle.lastClusterVal = currentCluster

            var offsetInCluster = (fileOffset % table.clusterSizeBytes).toInt()
            var transferred = 0
            val clusterBuf = ByteBuffer.allocate(table.clusterSizeBytes)
            val writeVisited = HashSet<Long>()

            while (transferred < bytesToWrite) {
                if (!writeVisited.add(currentCluster)) {
                    throw IOException("FAT cluster cycle detected during write")
                }
                val available = table.clusterSizeBytes - offsetInCluster
                val chunk = min(bytesToWrite - transferred, available)
                val lba = table.clusterToLba(currentCluster)

                if (offsetInCluster == 0 && chunk == table.clusterSizeBytes) {
                    val slice = source.slice()
                    slice.limit(chunk)
                    table.dev.writeSectors(lba, table.sectorsPerCluster, slice)
                    source.position(source.position() + chunk)
                } else {
                    clusterBuf.clear()
                    val clusterStartFileOffset = (handle.lastClusterIdx.toLong()) * table.clusterSizeBytes.toLong()
                    if (clusterStartFileOffset < existingSize) {
                        table.dev.readSectors(lba, table.sectorsPerCluster, clusterBuf)
                    } else {
                        Arrays.fill(clusterBuf.array(), 0.toByte())
                    }
                    source.get(clusterBuf.array(), offsetInCluster, chunk)
                    clusterBuf.position(0)
                    table.dev.writeSectors(lba, table.sectorsPerCluster, clusterBuf)
                }

                transferred += chunk
                offsetInCluster = 0

                if (transferred < bytesToWrite) {
                    var next = table.getNextCluster(currentCluster)
                    if (next < 2L || next >= Fat32FatTable.EOC_THRESHOLD) {
                        val remainingAfter = bytesToWrite - transferred
                        val needsZero = remainingAfter < table.clusterSizeBytes
                        next = table.allocateCluster(zeroDataOnDisk = needsZero)
                        table.setNextCluster(currentCluster, next)
                    }
                    currentCluster = next
                    handle.lastClusterIdx++
                    handle.lastClusterVal = currentCluster
                }
            }

            val newEnd = fileOffset + transferred.toLong()
            if (newEnd > handle.sizeBytes) {
                handle.updateEntryLocked(handle.entry.copy(sizeBytes = newEnd), dirty = true)
            } else {
                handle.isDirty = true
            }
            transferred
        }
    }

    internal suspend fun readFileBytes(
        handle: Fat32FileHandle,
        fileOffset: Long,
        destination: ByteBuffer
    ): Int = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val table = fatTable ?: return@withLock -1
            if (fileOffset < 0L) throw IllegalArgumentException("fileOffset must be non-negative: $fileOffset")
            val totalFileSize = handle.sizeBytes
            if (fileOffset >= totalFileSize) return@withLock -1

            val remaining = destination.remaining()
            if (remaining <= 0) return@withLock 0

            val bytesToRead = min(remaining.toLong(), totalFileSize - fileOffset).toInt()
            val targetClusterIdx = (fileOffset / table.clusterSizeBytes).toInt()
            var offsetInCluster = (fileOffset % table.clusterSizeBytes).toInt()

            var currentCluster = handle.entry.firstCluster
            var startIdx = 0
            if (handle.lastClusterVal >= 2L && handle.lastClusterIdx <= targetClusterIdx) {
                currentCluster = handle.lastClusterVal
                startIdx = handle.lastClusterIdx
            }

            val seekVisited = HashSet<Long>()
            for (i in startIdx until targetClusterIdx) {
                if (!seekVisited.add(currentCluster)) return@withLock -1
                currentCluster = table.getNextCluster(currentCluster)
                if (currentCluster < 2L || currentCluster >= Fat32FatTable.EOC_THRESHOLD) return@withLock -1
            }

            handle.lastClusterIdx = targetClusterIdx
            handle.lastClusterVal = currentCluster

            val clusterBuf = ByteBuffer.allocate(table.clusterSizeBytes)
            var transferred = 0
            val readVisited = HashSet<Long>()

            while (transferred < bytesToRead && currentCluster in 2L until table.maxValidCluster) {
                if (!readVisited.add(currentCluster)) break
                val lba = table.clusterToLba(currentCluster)
                clusterBuf.clear()
                table.dev.readSectors(lba, table.sectorsPerCluster, clusterBuf)

                val available = table.clusterSizeBytes - offsetInCluster
                val chunk = min(bytesToRead - transferred, available)
                destination.put(clusterBuf.array(), offsetInCluster, chunk)
                transferred += chunk
                offsetInCluster = 0

                if (transferred < bytesToRead) {
                    val next = table.getNextCluster(currentCluster)
                    if (next < 2L || next >= Fat32FatTable.EOC_THRESHOLD) break
                    currentCluster = next
                    handle.lastClusterIdx++
                    handle.lastClusterVal = currentCluster
                }
            }

            if (transferred > 0) transferred else -1
        }
    }

    override suspend fun unmount() = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            fatTable?.let { table ->
                try {
                    table.flushAllMetadata()
                    table.dev.sync()
                } catch (_: Exception) {
                }
            }
            fatTable = null
        }
    }

    override fun close() {
        fatTable = null
    }

    // --- Directory Helpers ---

    private fun requireMounted(): Fat32FatTable =
        fatTable ?: throw IOException("FAT32 filesystem is not mounted")

    private suspend fun resolveDirectoryClusterLocked(table: Fat32FatTable, normalizedDir: String): Long {
        if (normalizedDir == "/") return table.rootCluster
        val dirEntry = getScannedEntryLocked(table, normalizedDir)?.fsEntry
            ?: throw FileNotFoundException("Directory not found: $normalizedDir")
        if (!dirEntry.isDirectory) throw IOException("Path is not a directory: $normalizedDir")
        return dirEntry.firstCluster
    }

    private suspend fun resolveDirectoryClusterOrNullLocked(table: Fat32FatTable, normalizedDir: String): Long? {
        if (normalizedDir == "/") return table.rootCluster
        val dirEntry = getScannedEntryLocked(table, normalizedDir)?.fsEntry ?: return null
        return if (dirEntry.isDirectory) dirEntry.firstCluster else null
    }

    private suspend fun getScannedEntryLocked(table: Fat32FatTable, normalizedPath: String): ScannedDirEntry? {
        if (normalizedPath == "/") {
            return ScannedDirEntry(
                fsEntry = FsEntry("/", "/", 0L, true, firstCluster = table.rootCluster),
                sfnKey = "/",
                sfnLocation = EntryLocation(table.rootCluster, 0L, 0),
                allSlots = emptyList()
            )
        }
        val (parentPath, targetName) = VfsPathUtils.splitParentAndName(normalizedPath)
        val parentCluster = resolveDirectoryClusterOrNullLocked(table, parentPath) ?: return null
        return scanDirectoryEntriesLocked(table, parentCluster, parentPath)
            .firstOrNull { it.fsEntry.name.equals(targetName, ignoreCase = true) }
    }

    private suspend fun createFileScannedLocked(table: Fat32FatTable, normalized: String): ScannedDirEntry? {
        if (normalized == "/") return null
        getScannedEntryLocked(table, normalized)?.let { return it }

        val (parentPath, fileName) = VfsPathUtils.splitParentAndName(normalized)
        Fat32NameCodec.validateFileName(fileName)
        val parentCluster = resolveDirectoryClusterOrNullLocked(table, parentPath) ?: return null

        val insertedLoc = insertDirectoryEntryLocked(
            table = table,
            parentDirCluster = parentCluster,
            parentPath = parentPath,
            name = fileName,
            isDirectory = false,
            firstCluster = 0L,
            fileSizeBytes = 0L
        ) ?: return null

        table.flushAllMetadata()
        return ScannedDirEntry(
            fsEntry = FsEntry(
                name = fileName,
                fullPath = normalized,
                sizeBytes = 0L,
                isDirectory = false,
                modifiedTimestamp = System.currentTimeMillis(),
                firstCluster = 0L
            ),
            sfnKey = fileName.uppercase(Locale.ROOT),
            sfnLocation = insertedLoc,
            allSlots = listOf(SlotRef(insertedLoc.sectorLba, insertedLoc.offsetInSector))
        )
    }

    private suspend fun scanDirectoryEntriesLocked(
        table: Fat32FatTable,
        startCluster: Long,
        normalizedDir: String
    ): List<ScannedDirEntry> {
        val entries = mutableListOf<ScannedDirEntry>()
        val clusterBuf = ByteBuffer.allocate(table.clusterSizeBytes).order(ByteOrder.LITTLE_ENDIAN)
        val visitedClusters = HashSet<Long>()

        val lfnParts = HashMap<Int, String>()
        val lfnSlots = mutableListOf<SlotRef>()
        var expectedChecksum = -1
        var expectedNextSeq = -1
        var totalLfnCount = 0

        fun clearLfn() {
            lfnParts.clear()
            lfnSlots.clear()
            expectedChecksum = -1
            expectedNextSeq = -1
            totalLfnCount = 0
        }

        var currentCluster = startCluster
        while (currentCluster in 2L until table.maxValidCluster && visitedClusters.add(currentCluster)) {
            val lba = table.clusterToLba(currentCluster)
            clusterBuf.clear()
            table.dev.readSectors(lba, table.sectorsPerCluster, clusterBuf)
            val bytes = clusterBuf.array()

            var offset = 0
            while (offset + 32 <= table.clusterSizeBytes) {
                val firstByte = bytes[offset].toInt() and 0xFF
                if (firstByte == 0x00) return entries

                val sectorLba = lba + (offset / table.sectorSize)
                val offsetInSector = offset % table.sectorSize

                if (firstByte == 0xE5) {
                    clearLfn()
                    offset += 32
                    continue
                }

                val attr = bytes[offset + 11].toInt() and 0xFF
                if (attr == 0x0F) {
                    val seq = firstByte and 0x3F
                    val isLastOrd = (firstByte and 0x40) != 0
                    val checksum = bytes[offset + 13].toInt() and 0xFF

                    if (seq !in 1..20) {
                        clearLfn()
                    } else if (isLastOrd) {
                        clearLfn()
                        totalLfnCount = seq
                        expectedChecksum = checksum
                        expectedNextSeq = seq - 1
                        lfnParts[seq] = Fat32NameCodec.parseLfnSlice(bytes, offset)
                        lfnSlots.add(SlotRef(sectorLba, offsetInSector))
                    } else if (expectedChecksum == checksum && seq == expectedNextSeq) {
                        lfnParts[seq] = Fat32NameCodec.parseLfnSlice(bytes, offset)
                        lfnSlots.add(SlotRef(sectorLba, offsetInSector))
                        expectedNextSeq = seq - 1
                    } else {
                        clearLfn()
                    }
                    offset += 32
                    continue
                }

                if ((attr and 0x08) != 0 && (attr and 0x10) == 0) {
                    // Only capture volume label from the root directory (never subdirectories)
                    if (startCluster == table.rootCluster) {
                        val lbl = String(bytes, offset, 11, Charsets.US_ASCII).trim()
                        if (lbl.isNotBlank()) volumeLabel = lbl
                    }
                    clearLfn()
                    offset += 32
                    continue
                }

                val sfnBytes = ByteArray(11)
                System.arraycopy(bytes, offset, sfnBytes, 0, 11)
                val sfnChecksum = Fat32NameCodec.calculateSfnChecksum(sfnBytes)
                val rawName = String(bytes, offset, 8, Charsets.US_ASCII).trim()
                val rawExt = String(bytes, offset + 8, 3, Charsets.US_ASCII).trim()
                val sfnName = if (rawExt.isNotEmpty()) "$rawName.$rawExt" else rawName

                val validLfn = totalLfnCount > 0 &&
                    expectedNextSeq == 0 &&
                    lfnParts.size == totalLfnCount &&
                    expectedChecksum == sfnChecksum

                val entryName = if (validLfn) {
                    (1..totalLfnCount).joinToString("") { lfnParts[it].orEmpty() }
                } else {
                    sfnName
                }
                val entrySlots = if (validLfn) {
                    lfnSlots.toList() + SlotRef(sectorLba, offsetInSector)
                } else {
                    listOf(SlotRef(sectorLba, offsetInSector))
                }
                clearLfn()

                val isDir = (attr and 0x10) != 0
                val clusterHigh = (bytes[offset + 20].toInt() and 0xFF) or ((bytes[offset + 21].toInt() and 0xFF) shl 8)
                val wrtTime = (bytes[offset + 22].toInt() and 0xFF) or ((bytes[offset + 23].toInt() and 0xFF) shl 8)
                val wrtDate = (bytes[offset + 24].toInt() and 0xFF) or ((bytes[offset + 25].toInt() and 0xFF) shl 8)
                val clusterLow = (bytes[offset + 26].toInt() and 0xFF) or ((bytes[offset + 27].toInt() and 0xFF) shl 8)
                val entryFirstCluster = ((clusterHigh.toLong() shl 16) or clusterLow.toLong()) and 0x0FFFFFFFL

                val sizeBuf = ByteBuffer.wrap(bytes, offset + 28, 4).order(ByteOrder.LITTLE_ENDIAN)
                val fileSize = if (isDir) 0L else sizeBuf.getInt().toLong() and 0xFFFFFFFFL

                if (entryName != "." && entryName != "..") {
                    val fsEntry = FsEntry(
                        name = entryName,
                        fullPath = VfsPathUtils.join(normalizedDir, entryName),
                        sizeBytes = fileSize,
                        isDirectory = isDir,
                        modifiedTimestamp = Fat32NameCodec.decodeDosDateTime(wrtTime, wrtDate),
                        firstCluster = entryFirstCluster,
                        isReadOnly = (attr and 0x01) != 0,
                        isHidden = (attr and 0x02) != 0,
                        isSystem = (attr and 0x04) != 0
                    )
                    entries.add(
                        ScannedDirEntry(
                            fsEntry = fsEntry,
                            sfnKey = sfnName.uppercase(Locale.ROOT),
                            sfnLocation = EntryLocation(currentCluster, sectorLba, offsetInSector),
                            allSlots = entrySlots
                        )
                    )
                }
                offset += 32
            }

            val next = table.getNextCluster(currentCluster)
            if (next < 2L || next >= Fat32FatTable.EOC_THRESHOLD) break
            currentCluster = next
        }
        return entries
    }

    private suspend fun insertDirectoryEntryLocked(
        table: Fat32FatTable,
        parentDirCluster: Long,
        parentPath: String,
        name: String,
        isDirectory: Boolean,
        firstCluster: Long,
        fileSizeBytes: Long
    ): EntryLocation? {
        val existingSfnKeys = scanDirectoryEntriesLocked(table, parentDirCluster, parentPath)
            .mapTo(HashSet()) { it.sfnKey }
        val (sfnBytes, lfnList) = Fat32NameCodec.encodeSfnAndLfn(name, existingSfnKeys)
        val totalSlotsNeeded = lfnList.size + 1
        if (totalSlotsNeeded * 32 > table.clusterSizeBytes) {
            throw IOException("Filename '$name' requires more directory slots than fit in one cluster")
        }

        var currentCluster = parentDirCluster
        var lastCluster = parentDirCluster
        val clusterBuf = ByteBuffer.allocate(table.clusterSizeBytes).order(ByteOrder.LITTLE_ENDIAN)
        val lastClusterBytes = ByteArray(table.clusterSizeBytes)
        val visited = HashSet<Long>()

        while (currentCluster in 2L until table.maxValidCluster && visited.add(currentCluster)) {
            lastCluster = currentCluster
            val lba = table.clusterToLba(currentCluster)
            clusterBuf.clear()
            table.dev.readSectors(lba, table.sectorsPerCluster, clusterBuf)
            val bytes = clusterBuf.array()
            System.arraycopy(bytes, 0, lastClusterBytes, 0, table.clusterSizeBytes)

            var freeCount = 0
            var freeStartIndex = -1
            var offset = 0
            while (offset + 32 <= table.clusterSizeBytes) {
                val firstByte = bytes[offset].toInt() and 0xFF
                if (firstByte == 0x00 || firstByte == 0xE5) {
                    if (freeCount == 0) freeStartIndex = offset
                    freeCount++
                    if (freeCount == totalSlotsNeeded) {
                        writeEntrySlots(bytes, freeStartIndex, lfnList, sfnBytes, isDirectory, firstCluster, fileSizeBytes)
                        clusterBuf.position(0)
                        table.dev.writeSectors(lba, table.sectorsPerCluster, clusterBuf)
                        val sfnByteOff = freeStartIndex + lfnList.size * 32
                        return EntryLocation(
                            cluster = currentCluster,
                            sectorLba = lba + (sfnByteOff / table.sectorSize),
                            offsetInSector = sfnByteOff % table.sectorSize
                        )
                    }
                } else {
                    freeCount = 0
                    freeStartIndex = -1
                }
                offset += 32
            }

            val next = table.getNextCluster(currentCluster)
            if (next < 2L || next >= Fat32FatTable.EOC_THRESHOLD) break
            currentCluster = next
        }

        // CRITICAL: Replace any trailing 0x00 end-of-directory slots in lastCluster with 0xE5
        // BEFORE linking the new cluster so scanners traverse past lastCluster into newDirCluster!
        var patchedLastCluster = false
        var off = 0
        while (off + 32 <= table.clusterSizeBytes) {
            if ((lastClusterBytes[off].toInt() and 0xFF) == 0x00) {
                lastClusterBytes[off] = 0xE5.toByte()
                patchedLastCluster = true
            }
            off += 32
        }
        if (patchedLastCluster) {
            val patchBuf = ByteBuffer.wrap(lastClusterBytes)
            table.dev.writeSectors(table.clusterToLba(lastCluster), table.sectorsPerCluster, patchBuf)
        }

        val newDirCluster = table.allocateCluster(zeroDataOnDisk = true)
        table.setNextCluster(lastCluster, newDirCluster)

        val newLba = table.clusterToLba(newDirCluster)
        clusterBuf.clear()
        val newBytes = clusterBuf.array()
        Arrays.fill(newBytes, 0.toByte())
        writeEntrySlots(newBytes, 0, lfnList, sfnBytes, isDirectory, firstCluster, fileSizeBytes)
        clusterBuf.position(0)
        table.dev.writeSectors(newLba, table.sectorsPerCluster, clusterBuf)

        val sfnByteOff = lfnList.size * 32
        return EntryLocation(
            cluster = newDirCluster,
            sectorLba = newLba + (sfnByteOff / table.sectorSize),
            offsetInSector = sfnByteOff % table.sectorSize
        )
    }

    private suspend fun markSlotsDeletedLocked(table: Fat32FatTable, slots: List<SlotRef>) {
        val sectorBuf = ByteBuffer.allocate(table.sectorSize).order(ByteOrder.LITTLE_ENDIAN)
        for ((sectorLba, slotsInSector) in slots.groupBy { it.sectorLba }) {
            sectorBuf.clear()
            table.dev.readSectors(sectorLba, 1, sectorBuf)
            val bytes = sectorBuf.array()
            for (slot in slotsInSector) {
                bytes[slot.offsetInSector] = 0xE5.toByte()
            }
            sectorBuf.position(0)
            table.dev.writeSectors(sectorLba, 1, sectorBuf)
        }
    }

    private fun writeEntrySlots(
        bytes: ByteArray,
        startOffset: Int,
        lfnList: List<ByteArray>,
        sfnBytes: ByteArray,
        isDirectory: Boolean,
        firstCluster: Long,
        fileSizeBytes: Long
    ) {
        var curOffset = startOffset
        for (lfn in lfnList) {
            System.arraycopy(lfn, 0, bytes, curOffset, 32)
            curOffset += 32
        }

        // Zero entire 32-byte SFN slot so reused 0xE5 slots never retain stale NTRes/timestamps
        Arrays.fill(bytes, curOffset, curOffset + 32, 0.toByte())
        System.arraycopy(sfnBytes, 0, bytes, curOffset, 11)
        bytes[curOffset + 11] = if (isDirectory) 0x10.toByte() else 0x20.toByte()

        val (dosTime, dosDate) = Fat32NameCodec.encodeDosDateTime()
        bytes[curOffset + 14] = (dosTime and 0xFF).toByte()
        bytes[curOffset + 15] = ((dosTime ushr 8) and 0xFF).toByte()
        bytes[curOffset + 16] = (dosDate and 0xFF).toByte()
        bytes[curOffset + 17] = ((dosDate ushr 8) and 0xFF).toByte()
        bytes[curOffset + 18] = (dosDate and 0xFF).toByte()
        bytes[curOffset + 19] = ((dosDate ushr 8) and 0xFF).toByte()
        bytes[curOffset + 20] = ((firstCluster ushr 16) and 0xFF).toByte()
        bytes[curOffset + 21] = ((firstCluster ushr 24) and 0xFF).toByte()
        bytes[curOffset + 22] = (dosTime and 0xFF).toByte()
        bytes[curOffset + 23] = ((dosTime ushr 8) and 0xFF).toByte()
        bytes[curOffset + 24] = (dosDate and 0xFF).toByte()
        bytes[curOffset + 25] = ((dosDate ushr 8) and 0xFF).toByte()
        bytes[curOffset + 26] = (firstCluster and 0xFF).toByte()
        bytes[curOffset + 27] = ((firstCluster ushr 8) and 0xFF).toByte()

        val sizeBuf = ByteBuffer.wrap(bytes, curOffset + 28, 4).order(ByteOrder.LITTLE_ENDIAN)
        sizeBuf.putInt((fileSizeBytes and 0xFFFFFFFFL).toInt())
    }

    private fun writeDotEntry(bytes: ByteArray, offset: Int, name11: String, cluster: Long, dosTime: Int, dosDate: Int) {
        Arrays.fill(bytes, offset, offset + 32, 0.toByte())
        System.arraycopy(name11.toByteArray(Charsets.US_ASCII), 0, bytes, offset, 11)
        bytes[offset + 11] = 0x10.toByte()
        bytes[offset + 20] = ((cluster ushr 16) and 0xFF).toByte()
        bytes[offset + 21] = ((cluster ushr 24) and 0xFF).toByte()
        bytes[offset + 22] = (dosTime and 0xFF).toByte()
        bytes[offset + 23] = ((dosTime ushr 8) and 0xFF).toByte()
        bytes[offset + 24] = (dosDate and 0xFF).toByte()
        bytes[offset + 25] = ((dosDate ushr 8) and 0xFF).toByte()
        bytes[offset + 26] = (cluster and 0xFF).toByte()
        bytes[offset + 27] = ((cluster ushr 8) and 0xFF).toByte()
    }
}
