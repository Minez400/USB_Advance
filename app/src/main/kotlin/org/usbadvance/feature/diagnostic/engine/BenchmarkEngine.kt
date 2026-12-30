package org.usbadvance.feature.diagnostic.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.usbadvance.core.storage.api.IBlockDevice
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext

data class BenchmarkResult(
    val readSpeedMbPerSec: Double,
    val writeSpeedMbPerSec: Double,
    val totalTestedMb: Double,
    val restoreWarning: Boolean = false
)

enum class BenchmarkStage {
    READING,
    WRITING,
    RESTORING,
    COMPLETED
}

/**
 * Sequential read and write throughput benchmarking engine for USB Mass Storage devices.
 *
 * Non-destructive: original sector data is backed up into memory during the read pass
 * (capped strictly at [MAX_BACKUP_RAM_BYTES] to prevent OOM on Android), and restored inside
 * a [NonCancellable] `finally` block even if cancelled mid-write.
 */
class BenchmarkEngine {

    companion object {
        const val MAX_SINGLE_BLOCK_BYTES = 16 * 1024 * 1024 // 16 MiB cap prevents 192 MiB OOM
        private const val MAX_BACKUP_RAM_BYTES = 16L * 1024 * 1024
        private const val MAX_CONSECUTIVE_RESTORE_ERRORS = 3
    }

    suspend fun runBenchmark(
        blockDevice: IBlockDevice,
        testSizeMb: Int = 32,
        blockSizeBytes: Int = 1048576,
        onProgress: (Float, BenchmarkStage) -> Unit
    ): BenchmarkResult = withContext(Dispatchers.IO) {
        val sectorSize = maxOf(512, blockDevice.sectorSize)
        val clampedBlockBytes = blockSizeBytes.coerceIn(sectorSize, MAX_SINGLE_BLOCK_BYTES)
        val chunkSizeSectors = maxOf(1, clampedBlockBytes / sectorSize)
        val chunkSizeBytes = chunkSizeSectors * sectorSize
        val startLba = maxOf(2048L, (1024L * 1024L) / sectorSize)

        val maxUsableSectors = maxOf(0L, blockDevice.totalSectors - startLba)
        val maxTestBytes = if (maxUsableSectors <= Long.MAX_VALUE / sectorSize) {
            maxUsableSectors * sectorSize
        } else {
            Long.MAX_VALUE
        }
        val requestedTestBytes = maxOf(chunkSizeBytes.toLong(), testSizeMb.toLong() * 1024 * 1024)
        val totalTestBytes = minOf(requestedTestBytes, maxTestBytes)
        if (totalTestBytes < chunkSizeBytes || chunkSizeBytes <= 0) {
            return@withContext BenchmarkResult(0.0, 0.0, 0.0)
        }

        val maxChunks = when {
            clampedBlockBytes <= 4096 -> 2048L
            clampedBlockBytes <= 65536 -> 256L
            else -> 64L
        }
        val maxChunksForRam = maxOf(1L, MAX_BACKUP_RAM_BYTES / chunkSizeBytes)
        val rawChunks = totalTestBytes / chunkSizeBytes
        val totalChunks = maxOf(1L, minOf(rawChunks, maxChunks, maxChunksForRam))
        val actualTestBytes = totalChunks * chunkSizeBytes

        val buffer = ByteBuffer.allocateDirect(chunkSizeBytes)
        val backupChunks = ArrayList<ByteArray>(totalChunks.toInt())

        // 1. Sequential Read Test & In-Memory Sector Backup
        onProgress(5.0f, BenchmarkStage.READING)
        val readStartTime = System.currentTimeMillis()
        var currentLba = startLba
        var lastProgressTime = readStartTime

        for (i in 0 until totalChunks) {
            coroutineContext.ensureActive()
            buffer.clear()
            blockDevice.readSectors(currentLba, chunkSizeSectors, buffer)
            buffer.flip()

            val backup = ByteArray(chunkSizeBytes)
            buffer.get(backup)
            backupChunks.add(backup)

            currentLba += chunkSizeSectors
            val now = System.currentTimeMillis()
            if (now - lastProgressTime >= 100 || i == totalChunks - 1L) {
                val pct = 5.0f + (40.0f * ((i + 1).toFloat() / totalChunks))
                onProgress(pct, BenchmarkStage.READING)
                lastProgressTime = now
            }
        }
        val readElapsedSec = maxOf(0.001, (System.currentTimeMillis() - readStartTime) / 1000.0)
        val readSpeedMb = (actualTestBytes / (1024.0 * 1024.0)) / readElapsedSec

        // 2. Sequential Write Test with Non-Destructive Restoration
        onProgress(45.0f, BenchmarkStage.WRITING)
        val testPattern = ByteBuffer.allocateDirect(chunkSizeBytes)
        val patternChunk = ByteArray(minOf(chunkSizeBytes, 65536)) { (it xor 0x5A).toByte() }
        var patternPos = 0
        while (patternPos < chunkSizeBytes) {
            val len = minOf(chunkSizeBytes - patternPos, patternChunk.size)
            testPattern.put(patternChunk, 0, len)
            patternPos += len
        }
        testPattern.flip()

        var writeSpeedMb = 0.0
        var chunksModified = 0
        var restoreWarning = false

        try {
            val writeStartTime = System.currentTimeMillis()
            currentLba = startLba
            lastProgressTime = writeStartTime

            for (i in 0 until totalChunks) {
                coroutineContext.ensureActive()
                testPattern.position(0)
                chunksModified = (i + 1).toInt()
                blockDevice.writeSectors(currentLba, chunkSizeSectors, testPattern)
                currentLba += chunkSizeSectors
                val now = System.currentTimeMillis()
                if (now - lastProgressTime >= 100 || i == totalChunks - 1L) {
                    val pct = 45.0f + (40.0f * ((i + 1).toFloat() / totalChunks))
                    onProgress(pct, BenchmarkStage.WRITING)
                    lastProgressTime = now
                }
            }
            try {
                blockDevice.sync()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            val writeElapsedSec = maxOf(0.001, (System.currentTimeMillis() - writeStartTime) / 1000.0)
            writeSpeedMb = (actualTestBytes / (1024.0 * 1024.0)) / writeElapsedSec
        } finally {
            if (chunksModified > 0) {
                withContext(NonCancellable) {
                    onProgress(85.0f, BenchmarkStage.RESTORING)
                    val restoreCount = minOf(chunksModified, backupChunks.size)
                    currentLba = startLba
                    lastProgressTime = System.currentTimeMillis()
                    var consecutiveErrors = 0

                    for (i in 0 until restoreCount) {
                        buffer.clear()
                        buffer.put(backupChunks[i])
                        buffer.flip()
                        try {
                            blockDevice.writeSectors(currentLba, chunkSizeSectors, buffer)
                            consecutiveErrors = 0
                        } catch (_: Exception) {
                            restoreWarning = true
                            consecutiveErrors++
                            if (consecutiveErrors >= MAX_CONSECUTIVE_RESTORE_ERRORS) {
                                // Drive was likely physically unplugged; abort cleanly instead of hanging
                                break
                            }
                        }
                        currentLba += chunkSizeSectors
                        val now = System.currentTimeMillis()
                        if (now - lastProgressTime >= 100 || i == restoreCount - 1) {
                            val pct = 85.0f + (14.0f * ((i + 1).toFloat() / restoreCount))
                            onProgress(pct, BenchmarkStage.RESTORING)
                            lastProgressTime = now
                        }
                    }
                    try {
                        blockDevice.sync()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        onProgress(100.0f, BenchmarkStage.COMPLETED)

        BenchmarkResult(
            readSpeedMbPerSec = readSpeedMb,
            writeSpeedMbPerSec = writeSpeedMb,
            totalTestedMb = actualTestBytes / (1024.0 * 1024.0),
            restoreWarning = restoreWarning
        )
    }
}
