package org.usbadvance.core.vfs.ntfs

import org.usbadvance.core.vfs.api.IVfsFileHandle
import org.usbadvance.core.vfs.model.ClusterExtent
import org.usbadvance.core.vfs.model.ContiguityInfo
import org.usbadvance.core.vfs.model.FsEntry
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Handle to an open NTFS file for streaming, InitializedSize-safe reading, and contiguity inspection.
 */
class NtfsFileHandle(
    override val entry: FsEntry,
    internal val extents: List<ClusterExtent>,
    internal val residentData: ByteArray?,
    internal val initializedSizeBytes: Long,
    private val fs: NtfsFileSystem
) : IVfsFileHandle {

    private val isClosed = AtomicBoolean(false)
    override val sizeBytes: Long = entry.sizeBytes

    override suspend fun read(fileOffset: Long, destination: ByteBuffer): Int {
        if (isClosed.get()) throw IOException("File handle is closed")
        if (fileOffset < 0L) throw IllegalArgumentException("fileOffset must be non-negative: $fileOffset")
        if (fileOffset >= sizeBytes) return -1

        val remaining = destination.remaining()
        if (remaining <= 0) return 0
        val bytesToRead = minOf(remaining.toLong(), sizeBytes - fileOffset).toInt()

        if (residentData != null) {
            val off = fileOffset.toInt()
            val available = residentData.size - off
            if (available <= 0) return -1
            val chunk = minOf(bytesToRead, available)
            destination.put(residentData, off, chunk)
            return chunk
        }

        return fs.readFromExtents(extents, fileOffset, bytesToRead, initializedSizeBytes, destination)
    }

    override suspend fun write(fileOffset: Long, source: ByteBuffer): Int {
        throw UnsupportedOperationException("NTFS write operations are not supported in read-only VFS")
    }

    override suspend fun sync() = Unit

    fun getContiguityInfo(): ContiguityInfo {
        if (sizeBytes == 0L) {
            return ContiguityInfo(entry.name, 0L, 0, emptyList())
        }
        if (residentData != null) {
            return ContiguityInfo(entry.name, 1L, 1, extents)
        }

        // Coalesce physically adjacent extents before counting fragments
        val coalesced = mutableListOf<ClusterExtent>()
        for (ext in extents) {
            if (ext.physicalStartLba < 0L || ext.clusterCount <= 0L) continue
            val prev = coalesced.lastOrNull()
            if (prev != null && prev.startCluster + prev.clusterCount == ext.startCluster) {
                coalesced[coalesced.lastIndex] = prev.copy(clusterCount = prev.clusterCount + ext.clusterCount)
            } else {
                coalesced.add(ext)
            }
        }
        val totalClusters = extents.sumOf { it.clusterCount }
        return ContiguityInfo(
            fileName = entry.name,
            totalClusters = totalClusters,
            fragmentCount = coalesced.size,
            fragments = coalesced
        )
    }

    override fun close() {
        isClosed.set(true)
    }
}
