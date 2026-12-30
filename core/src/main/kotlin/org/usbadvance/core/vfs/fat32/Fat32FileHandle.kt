package org.usbadvance.core.vfs.fat32

import kotlinx.coroutines.runBlocking
import org.usbadvance.core.vfs.api.IVfsFileHandle
import org.usbadvance.core.vfs.model.FsEntry
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handle to an opened file on a FAT32 filesystem supporting random-access reads and writes.
 * Automatically flushes dirty file size/cluster metadata on [close] if [sync] was not called.
 */
class Fat32FileHandle(
    private val fileSystem: Fat32FileSystem,
    entry: FsEntry,
    internal val dirSectorLba: Long = 0L,
    internal val sfnOffsetInSector: Int = 0
) : IVfsFileHandle {

    private val isClosed = AtomicBoolean(false)

    @Volatile
    private var _entry: FsEntry = entry
    override val entry: FsEntry get() = _entry

    override val sizeBytes: Long get() = _entry.sizeBytes

    @Volatile
    internal var isDirty: Boolean = false

    internal var lastClusterIdx: Int = 0
    internal var lastClusterVal: Long = entry.firstCluster

    internal fun updateEntryLocked(updated: FsEntry, dirty: Boolean) {
        _entry = updated
        if (dirty) isDirty = true
    }

    override suspend fun read(fileOffset: Long, destination: ByteBuffer): Int {
        if (isClosed.get()) throw IOException("File handle is closed")
        if (fileOffset < 0L) throw IllegalArgumentException("fileOffset must be non-negative: $fileOffset")
        if (fileOffset >= sizeBytes) return -1
        return fileSystem.readFileBytes(this, fileOffset, destination)
    }

    override suspend fun write(fileOffset: Long, source: ByteBuffer): Int {
        if (isClosed.get()) throw IOException("File handle is closed")
        if (fileOffset < 0L) throw IllegalArgumentException("fileOffset must be non-negative: $fileOffset")
        return fileSystem.writeFileBytes(this, fileOffset, source)
    }

    override suspend fun sync() {
        if (isClosed.get()) return
        fileSystem.syncFileEntry(this)
    }

    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        if (isDirty) {
            try {
                runBlocking {
                    fileSystem.syncFileEntry(this@Fat32FileHandle)
                }
            } catch (_: Exception) {
            }
        }
    }
}
