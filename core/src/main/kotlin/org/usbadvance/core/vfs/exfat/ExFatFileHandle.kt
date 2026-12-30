package org.usbadvance.core.vfs.exfat

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.usbadvance.core.fs.nativebridge.ExFatNativeBridge
import org.usbadvance.core.vfs.api.IVfsFileHandle
import org.usbadvance.core.vfs.model.FsEntry
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ReadOnlyBufferException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.math.min

/**
 * Handle to an opened file on an exFAT filesystem supporting zero-copy streaming,
 * O(1) contiguous block retrieval, and mount-generation safety against remounts.
 */
class ExFatFileHandle(
    private val engineHandleRef: AtomicLong,
    private val mountGenerationRef: AtomicLong,
    private val expectedHandle: Long,
    private val expectedGeneration: Long,
    private val nativeLock: ReentrantReadWriteLock,
    override val entry: FsEntry,
    private val validDataLength: Long,
    private val noFatChain: Boolean
) : IVfsFileHandle {

    companion object {
        private const val MAX_STAGING_BUFFER_BYTES = 1024 * 1024
    }

    private val isClosed = AtomicBoolean(false)

    override suspend fun read(fileOffset: Long, destination: ByteBuffer): Int = withContext(Dispatchers.IO) {
        if (isClosed.get()) throw IOException("File handle is closed")
        if (destination.isReadOnly) throw ReadOnlyBufferException()
        if (fileOffset < 0L) throw IllegalArgumentException("fileOffset must be non-negative: $fileOffset")
        if (fileOffset >= sizeBytes) return@withContext -1

        val remainingCapacity = destination.remaining()
        if (remainingCapacity == 0) return@withContext 0

        val maxAllowed = min(remainingCapacity.toLong(), sizeBytes - fileOffset).toInt()

        if (destination.isDirect) {
            val bytesRead = readNativeLocked(fileOffset, destination, destination.position(), maxAllowed)
            if (bytesRead > 0) {
                destination.position(destination.position() + bytesRead)
            }
            bytesRead
        } else {
            val stagingSize = min(maxAllowed, MAX_STAGING_BUFFER_BYTES)
            val directBuffer = ByteBuffer.allocateDirect(stagingSize)
            var totalRead = 0
            while (totalRead < maxAllowed) {
                val chunkLen = min(maxAllowed - totalRead, stagingSize)
                directBuffer.clear()
                val bytesRead = readNativeLocked(fileOffset + totalRead, directBuffer, 0, chunkLen)
                if (bytesRead <= 0) {
                    return@withContext if (totalRead > 0) totalRead else bytesRead
                }
                directBuffer.position(0)
                directBuffer.limit(bytesRead)
                destination.put(directBuffer)
                totalRead += bytesRead
                if (bytesRead < chunkLen) break
            }
            totalRead
        }
    }

    private fun readNativeLocked(
        fileOffset: Long,
        destinationBuffer: ByteBuffer,
        bufferOffset: Int,
        readLength: Int
    ): Int = nativeLock.read {
        if (isClosed.get()) throw IOException("File handle is closed")
        val handle = engineHandleRef.get()
        if (handle == 0L || handle != expectedHandle || mountGenerationRef.get() != expectedGeneration) {
            throw IOException("exFAT engine has been unmounted or remounted")
        }
        ExFatNativeBridge.nativeReadFile(
            handle = handle,
            firstCluster = entry.firstCluster,
            fileSize = entry.sizeBytes,
            validDataLength = validDataLength,
            noFatChain = noFatChain,
            fileOffset = fileOffset,
            destinationBuffer = destinationBuffer,
            bufferOffset = bufferOffset,
            readLength = readLength
        )
    }

    override suspend fun write(fileOffset: Long, source: ByteBuffer): Int {
        throw UnsupportedOperationException("exFAT write operation is not supported in read-only mode")
    }

    override suspend fun sync() = Unit

    override fun close() {
        isClosed.set(true)
    }
}
