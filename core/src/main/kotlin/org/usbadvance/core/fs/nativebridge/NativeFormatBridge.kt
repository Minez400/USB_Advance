package org.usbadvance.core.fs.nativebridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.api.IPartition
import org.usbadvance.core.storage.model.ErrorCode
import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.storage.model.FormatOptions
import org.usbadvance.core.storage.model.FormatProgress
import org.usbadvance.core.storage.model.FormatProgressCallback
import org.usbadvance.core.storage.model.FormatResult
import org.usbadvance.core.storage.model.FormatStage
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * JNI Bridge between Kotlin storage orchestration layers and high-performance native C++20 formatting engines.
 * Dispatches zero-copy direct [ByteBuffer] writes from C++ directly to [IBlockDevice].
 */
object NativeFormatBridge {

    private const val FS_ID_FAT16 = 0
    private const val FS_ID_FAT32 = 1
    private const val FS_ID_EXFAT = 2
    private const val FS_ID_EXT4 = 3
    private const val FS_ID_NTFS = 4

    init {
        NativeLibraryLoader.ensureLoaded()
    }

    private external fun nativeFormat(
        fsTypeId: Int,
        startLba: Long,
        sectorCount: Long,
        sectorSize: Int,
        clusterSizeBytes: Int,
        volumeLabel: String,
        quickFormat: Boolean,
        disableJournal: Boolean,
        callback: NativeIoCallback
    ): Boolean

    private fun toNativeFsId(fsType: FilesystemType): Int = when (fsType) {
        FilesystemType.FAT16 -> FS_ID_FAT16
        FilesystemType.FAT32 -> FS_ID_FAT32
        FilesystemType.EXFAT -> FS_ID_EXFAT
        FilesystemType.EXT4 -> FS_ID_EXT4
        FilesystemType.NTFS -> FS_ID_NTFS
    }

    suspend fun executeFormat(
        fsType: FilesystemType,
        blockDevice: IBlockDevice,
        partition: IPartition,
        options: FormatOptions,
        progressCallback: FormatProgressCallback
    ): FormatResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val totalBytesWritten = AtomicLong(0L)
        val cancellationRef = AtomicReference<CancellationException?>(null)
        val parentContext = currentCoroutineContext()

        val callback = object : NativeIoCallback {
            override fun onWriteSectors(lba: Long, count: Int, data: ByteBuffer): Boolean {
                if (!parentContext.isActive) {
                    cancellationRef.compareAndSet(null, CancellationException("Format operation cancelled"))
                    return false
                }
                return try {
                    val bytes = data.remaining().toLong()
                    kotlinx.coroutines.runBlocking {
                        blockDevice.writeSectors(lba, count, data)
                    }
                    totalBytesWritten.addAndGet(bytes)
                    true
                } catch (e: CancellationException) {
                    cancellationRef.compareAndSet(null, e)
                    false
                } catch (e: Exception) {
                    System.err.println("JNI block write error at LBA $lba: ${e.message}")
                    false
                }
            }

            override fun onProgress(percentage: Float, description: String) {
                val written = totalBytesWritten.get()
                val elapsedSec = (System.currentTimeMillis() - startTime) / 1000.0
                val speed = if (elapsedSec > 0) (written / elapsedSec).toLong() else 0L

                progressCallback.onProgress(
                    FormatProgress(
                        stage = FormatStage.INITIALIZING_METADATA,
                        stageDescription = description,
                        percentage = percentage,
                        bytesProcessed = written,
                        currentSpeedBytesPerSec = speed
                    )
                )
            }
        }

        progressCallback.onProgress(
            FormatProgress(
                stage = FormatStage.INITIALIZING,
                stageDescription = "Initializing native C++20 engine...",
                percentage = 0.0f
            )
        )

        val success = try {
            nativeFormat(
                fsTypeId = toNativeFsId(fsType),
                startLba = partition.startLba,
                sectorCount = partition.sectorCount,
                sectorSize = blockDevice.sectorSize,
                clusterSizeBytes = options.clusterSizeBytes,
                volumeLabel = options.volumeLabel,
                quickFormat = options.quickFormat,
                disableJournal = options.disableJournal,
                callback = callback
            )
        } catch (e: UnsatisfiedLinkError) {
            return@withContext FormatResult.Failure(
                errorCode = ErrorCode.INTERNAL_NATIVE_ERROR,
                errorMessage = "Native library fsnative not available: ${e.message}",
                cause = e
            )
        }

        cancellationRef.get()?.let { throw it }

        if (!success) {
            return@withContext FormatResult.Failure(
                errorCode = ErrorCode.IO_ERROR,
                errorMessage = "Failure during writing of filesystem metadata structures."
            )
        }

        progressCallback.onProgress(
            FormatProgress(
                stage = FormatStage.SYNCHRONIZING_CACHE,
                stageDescription = "Flushing Flash hardware cache (SCSI SYNC)...",
                percentage = 99.0f
            )
        )
        try {
            blockDevice.sync()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext FormatResult.Failure(
                errorCode = ErrorCode.IO_ERROR,
                errorMessage = "Failure flushing device cache after format: ${e.message}",
                cause = e
            )
        }

        val totalWritten = totalBytesWritten.get()
        val totalTimeMs = System.currentTimeMillis() - startTime
        val avgSpeed = if (totalTimeMs > 0) (totalWritten * 1000L) / totalTimeMs else 0L

        FormatResult.Success(
            totalTimeMs = totalTimeMs,
            bytesWritten = totalWritten,
            averageSpeedBytesPerSec = avgSpeed,
            filesystem = fsType,
            partitionTable = partition.partitionTableType,
            volumeLabel = options.volumeLabel
        )
    }
}

interface NativeIoCallback {
    fun onWriteSectors(lba: Long, count: Int, data: ByteBuffer): Boolean
    fun onProgress(percentage: Float, description: String)
}
