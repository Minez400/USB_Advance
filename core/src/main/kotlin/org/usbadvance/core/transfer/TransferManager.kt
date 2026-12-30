package org.usbadvance.core.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.usbadvance.core.vfs.api.IVirtualFileSystem
import org.usbadvance.core.vfs.common.VfsPathUtils
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlin.math.min

/**
 * Orchestrates high-throughput, cancellable transfers between Android storage streams (SAF/File I/O)
 * and Virtual File Systems on physical USB OTG storage.
 */
class TransferManager {

    companion object {
        private const val CHUNK_SIZE = 256 * 1024 // 256 KB
        private const val PROGRESS_INTERVAL_MS = 400L
    }

    private val activeTransferIds = ConcurrentHashMap.newKeySet<String>()
    private val cancelledTransferIds = ConcurrentHashMap.newKeySet<String>()

    /**
     * Imports a file from [inputStream] into USB [vfs]. Caller retains or shares stream ownership;
     * partial target files are cleaned up on cancellation AND on I/O errors.
     */
    suspend fun importFile(
        vfs: IVirtualFileSystem,
        destinationDir: String,
        fileName: String,
        inputStream: InputStream,
        totalBytes: Long,
        onProgress: ((TransferItem) -> Unit)? = null
    ): Boolean {
        val cleanName = fileName.trimStart('/')
        val targetPath = VfsPathUtils.join(destinationDir, cleanName)

        val item = TransferItem(
            direction = TransferDirection.IMPORT,
            sourceName = cleanName,
            destinationPath = targetPath,
            totalBytes = totalBytes,
            status = TransferStatus.IN_PROGRESS
        )

        return runTrackedTransfer(
            item = item,
            onProgress = onProgress,
            onIncompleteCleanup = {
                withContext(NonCancellable) {
                    try {
                        vfs.deleteEntry(targetPath)
                    } catch (_: Exception) {
                    }
                }
            }
        ) { reportBytes ->
            val tempArray = ByteArray(CHUNK_SIZE)
            val buffer = ByteBuffer.allocateDirect(CHUNK_SIZE)
            var transferred = 0L
            var cancelled = false

            val handle = vfs.openFile(targetPath, writeMode = true)
            handle.use { h ->
                while (true) {
                    coroutineContext.ensureActive()
                    if (isCancelled(item.id)) {
                        cancelled = true
                        break
                    }

                    val bytesRead = inputStream.read(tempArray, 0, CHUNK_SIZE)
                    if (bytesRead <= 0) break

                    buffer.clear()
                    buffer.put(tempArray, 0, bytesRead)
                    buffer.flip()

                    while (buffer.hasRemaining()) {
                        coroutineContext.ensureActive()
                        val written = h.write(transferred, buffer)
                        if (written <= 0) throw IOException("Failed writing to destination VFS")
                        transferred += written
                    }

                    reportBytes(transferred)
                }
                if (!cancelled) {
                    h.sync()
                }
            }
            !cancelled
        }
    }

    /**
     * Exports a file from USB [vfs] to [outputStream].
     * Strictly verifies that all [entry.sizeBytes] were transferred before reporting completion.
     */
    suspend fun exportFile(
        vfs: IVirtualFileSystem,
        sourceVfsPath: String,
        outputStream: OutputStream,
        onProgress: ((TransferItem) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val entry = vfs.getEntry(sourceVfsPath) ?: return@withContext false
        val item = TransferItem(
            direction = TransferDirection.EXPORT,
            sourceName = entry.name,
            destinationPath = sourceVfsPath,
            totalBytes = entry.sizeBytes,
            status = TransferStatus.IN_PROGRESS
        )

        runTrackedTransfer(item = item, onProgress = onProgress) { reportBytes ->
            val buffer = ByteBuffer.allocateDirect(CHUNK_SIZE)
            val tempArray = ByteArray(CHUNK_SIZE)
            var transferred = 0L
            var cancelled = false

            val handle = vfs.openFile(sourceVfsPath, writeMode = false)
            handle.use { h ->
                while (transferred < entry.sizeBytes) {
                    coroutineContext.ensureActive()
                    if (isCancelled(item.id)) {
                        cancelled = true
                        break
                    }

                    val toRead = min(entry.sizeBytes - transferred, CHUNK_SIZE.toLong()).toInt()
                    buffer.clear()
                    buffer.limit(toRead)

                    val read = h.read(transferred, buffer)
                    if (read <= 0) {
                        throw IOException(
                            "Unexpected EOF exporting ${entry.name}: read $transferred of ${entry.sizeBytes} bytes"
                        )
                    }

                    buffer.position(0)
                    buffer.get(tempArray, 0, read)
                    outputStream.write(tempArray, 0, read)

                    transferred += read
                    reportBytes(transferred)
                }
                if (!cancelled) {
                    outputStream.flush()
                }
            }
            !cancelled
        }
    }

    private suspend fun runTrackedTransfer(
        item: TransferItem,
        onProgress: ((TransferItem) -> Unit)?,
        onIncompleteCleanup: (suspend () -> Unit)? = null,
        block: suspend (reportBytes: (Long) -> Unit) -> Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        activeTransferIds.add(item.id)
        onProgress?.invoke(item)

        val startTime = System.currentTimeMillis()
        var lastReportTime = startTime
        var lastTransferred = 0L
        var latestTransferred = 0L

        val reportBytes: (Long) -> Unit = { totalTransferred ->
            latestTransferred = totalTransferred
            if (!isCancelled(item.id)) {
                val now = System.currentTimeMillis()
                val deltaMs = now - lastReportTime
                if (deltaMs >= PROGRESS_INTERVAL_MS) {
                    val speed = ((totalTransferred - lastTransferred) * 1000L) / maxOf(deltaMs, 1L)
                    lastReportTime = now
                    lastTransferred = totalTransferred

                    onProgress?.invoke(
                        item.copy(
                            transferredBytes = totalTransferred,
                            speedBytesPerSec = speed,
                            status = TransferStatus.IN_PROGRESS
                        )
                    )
                }
            }
        }

        return@withContext try {
            val completed = block(reportBytes)
            val elapsedMs = maxOf(1L, System.currentTimeMillis() - startTime)
            val avgSpeed = (latestTransferred * 1000L) / elapsedMs
            if (!completed) {
                onIncompleteCleanup?.invoke()
                onProgress?.invoke(
                    item.copy(
                        transferredBytes = latestTransferred,
                        speedBytesPerSec = 0L,
                        status = TransferStatus.CANCELLED
                    )
                )
                false
            } else {
                onProgress?.invoke(
                    item.copy(
                        transferredBytes = latestTransferred,
                        speedBytesPerSec = avgSpeed,
                        status = TransferStatus.COMPLETED
                    )
                )
                true
            }
        } catch (e: CancellationException) {
            onIncompleteCleanup?.invoke()
            onProgress?.invoke(
                item.copy(
                    transferredBytes = latestTransferred,
                    speedBytesPerSec = 0L,
                    status = TransferStatus.CANCELLED
                )
            )
            throw e
        } catch (e: Exception) {
            onIncompleteCleanup?.invoke()
            onProgress?.invoke(
                item.copy(
                    transferredBytes = latestTransferred,
                    speedBytesPerSec = 0L,
                    status = TransferStatus.FAILED,
                    errorMessage = e.message ?: "Transfer failed"
                )
            )
            false
        } finally {
            activeTransferIds.remove(item.id)
            cancelledTransferIds.remove(item.id)
        }
    }

    private fun isCancelled(id: String): Boolean = cancelledTransferIds.contains(id)

    fun cancelTransfer(id: String) {
        if (activeTransferIds.contains(id)) {
            cancelledTransferIds.add(id)
        }
    }
}
