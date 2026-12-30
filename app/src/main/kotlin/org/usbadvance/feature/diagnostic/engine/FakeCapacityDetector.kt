package org.usbadvance.feature.diagnostic.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.usbadvance.core.storage.api.IBlockDevice
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.Locale
import kotlin.coroutines.coroutineContext

data class FakeDetectionResult(
    val isAuthentic: Boolean,
    val declaredCapacityBytes: Long,
    val realCapacityBytes: Long,
    val testedCapacityBytes: Long = declaredCapacityBytes,
    val testedCheckpoints: Int,
    val corruptedCheckpoints: Int,
    val details: String
)

/**
 * Detection engine for counterfeit flash drives and tampered NAND flash controllers
 * using signed boundary probes and full sequential fill verification.
 */
class FakeCapacityDetector {

    companion object {
        private const val MAGIC_TOKEN = 0x55414456L // "UADV" in Little Endian
        private const val MAX_CONSECUTIVE_RESTORE_ERRORS = 3
        private val secureRandom = SecureRandom()
    }

    /**
     * Smart Boundary Probe:
     * Evaluates logarithmic power-of-2 capacity boundaries (512 MiB, 1 GiB, 2 GiB, ...) plus
     * a near-tail boundary. Original boundary sectors are backed up and restored on exit,
     * and ALL checkpoints (including the final tail boundary) are verified after a full sync.
     */
    suspend fun runQuickProbe(
        blockDevice: IBlockDevice,
        onProgress: (Float, String) -> Unit
    ): FakeDetectionResult = withContext(Dispatchers.IO) {
        val sectorSize = maxOf(512, blockDevice.sectorSize)
        val totalSectors = blockDevice.totalSectors
        val declaredCapacity = blockDevice.capacityBytes
        val sessionNonce = secureRandom.nextLong()

        val checkpointsBytes = mutableListOf<Long>()
        var currentBytes = 512L * 1024 * 1024
        while (currentBytes < declaredCapacity) {
            checkpointsBytes.add(currentBytes)
            if (currentBytes > Long.MAX_VALUE / 2) break
            currentBytes *= 2
        }
        val tailOffsetBytes = maxOf(2048L * sectorSize, declaredCapacity - (16L * 1024 * 1024))
        if (tailOffsetBytes < declaredCapacity &&
            (checkpointsBytes.isEmpty() || checkpointsBytes.last() < tailOffsetBytes)
        ) {
            checkpointsBytes.add(tailOffsetBytes)
        }

        val checkpointsLba = checkpointsBytes.map { it / sectorSize }
            .filter { it in 1 until totalSectors }
            .distinct()

        if (checkpointsLba.isEmpty()) {
            return@withContext FakeDetectionResult(
                isAuthentic = false,
                declaredCapacityBytes = declaredCapacity,
                realCapacityBytes = 0L,
                testedCapacityBytes = 0L,
                testedCheckpoints = 0,
                corruptedCheckpoints = 0,
                details = "Device capacity is too small to run boundary probe."
            )
        }

        val buffer = ByteBuffer.allocateDirect(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
        val backups = LinkedHashMap<Long, ByteArray>(checkpointsLba.size)
        var detectedRealCapacity = declaredCapacity
        var isFake = false
        var corruptedCount = 0

        onProgress(5.0f, "Starting fast authenticity scan...")

        try {
            // Phase 1: Backup original boundary sectors and write signed probe tokens
            for (i in checkpointsLba.indices) {
                coroutineContext.ensureActive()
                val targetLba = checkpointsLba[i]
                val pct = 5.0f + (50.0f * ((i + 1).toFloat() / checkpointsLba.size))
                val currentGb = (targetLba * sectorSize) / (1024.0 * 1024.0 * 1024.0)
                onProgress(pct, String.format(Locale.US, "Testing %.1f GB boundary (LBA %d)...", currentGb, targetLba))

                // Back up original sector contents before writing probe marker
                buffer.clear()
                try {
                    blockDevice.readSectors(targetLba, 1, buffer)
                    buffer.flip()
                    val orig = ByteArray(sectorSize)
                    buffer.get(orig)
                    backups[targetLba] = orig
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    isFake = true
                    corruptedCount++
                    detectedRealCapacity = minOf(detectedRealCapacity, targetLba * sectorSize)
                    break
                }

                // Write unique signed probe sector
                buffer.clear()
                buffer.putLong(MAGIC_TOKEN)
                buffer.putLong(targetLba)
                buffer.putLong(sessionNonce)
                buffer.putLong(targetLba xor sessionNonce)
                while (buffer.hasRemaining()) buffer.put(0xAA.toByte())
                buffer.flip()

                try {
                    blockDevice.writeSectors(targetLba, 1, buffer)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    isFake = true
                    corruptedCount++
                    detectedRealCapacity = minOf(detectedRealCapacity, targetLba * sectorSize)
                    break
                }

                // Verify all previously written checkpoints AND this checkpoint immediately
                for (prevIdx in 0..i) {
                    coroutineContext.ensureActive()
                    val prevLba = checkpointsLba[prevIdx]
                    val verifyResult = verifyProbeSector(blockDevice, buffer, prevLba, sessionNonce)
                    if (!verifyResult.valid) {
                        isFake = true
                        corruptedCount++
                        val estimated = if (verifyResult.wrappedLba != null && verifyResult.wrappedLba > prevLba) {
                            (verifyResult.wrappedLba - prevLba) * sectorSize
                        } else if (prevIdx < i) {
                            (targetLba - prevLba) * sectorSize
                        } else {
                            // Current checkpoint itself dropped or failed readback
                            if (i > 0) checkpointsLba[i - 1] * sectorSize else 0L
                        }
                        detectedRealCapacity = minOf(detectedRealCapacity, maxOf(0L, estimated))
                        break
                    }
                }

                if (isFake) break
            }

            // Flush controller write cache and perform a final verification across ALL checkpoints
            try {
                blockDevice.sync()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }

            if (!isFake) {
                for (idx in checkpointsLba.indices) {
                    coroutineContext.ensureActive()
                    val pct = 60.0f + (25.0f * ((idx + 1).toFloat() / checkpointsLba.size))
                    onProgress(pct, "Verifying boundary ${idx + 1}/${checkpointsLba.size}...")
                    val lba = checkpointsLba[idx]
                    val verifyResult = verifyProbeSector(blockDevice, buffer, lba, sessionNonce)
                    if (!verifyResult.valid) {
                        isFake = true
                        corruptedCount++
                        val estimated = if (verifyResult.wrappedLba != null && verifyResult.wrappedLba > lba) {
                            (verifyResult.wrappedLba - lba) * sectorSize
                        } else {
                            if (idx > 0) checkpointsLba[idx - 1] * sectorSize else 0L
                        }
                        detectedRealCapacity = minOf(detectedRealCapacity, maxOf(0L, estimated))
                        break
                    }
                }
            }
        } finally {
            // Restore original boundary sectors in reverse order so earlier checkpoints are restored last
            if (backups.isNotEmpty()) {
                withContext(NonCancellable) {
                    onProgress(90.0f, "Restoring boundary sectors...")
                    var consecutiveErrors = 0
                    for ((lba, origBytes) in backups.entries.reversed()) {
                        buffer.clear()
                        buffer.put(origBytes)
                        buffer.flip()
                        try {
                            blockDevice.writeSectors(lba, 1, buffer)
                            consecutiveErrors = 0
                        } catch (_: Exception) {
                            consecutiveErrors++
                            if (consecutiveErrors >= MAX_CONSECUTIVE_RESTORE_ERRORS) break
                        }
                    }
                    try {
                        blockDevice.sync()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        val details = if (isFake) {
            val declaredGb = declaredCapacity / (1024.0 * 1024.0 * 1024.0)
            val realGb = detectedRealCapacity / (1024.0 * 1024.0 * 1024.0)
            String.format(
                Locale.US,
                "ALERT: Counterfeit drive! Declared capacity: %.1f GB, but real physical flash memory is only ~%.1f GB. Files written past this boundary will be corrupted!",
                declaredGb,
                realGb
            )
        } else {
            val declaredGb = declaredCapacity / (1024.0 * 1024.0 * 1024.0)
            String.format(
                Locale.US,
                "100%% Authentic drive! All %d tested physical memory boundaries retain data with proven integrity (%.1f GB).",
                checkpointsLba.size,
                declaredGb
            )
        }

        onProgress(100.0f, if (isFake) "Counterfeit detected!" else "Drive authentic!")

        FakeDetectionResult(
            isAuthentic = !isFake,
            declaredCapacityBytes = declaredCapacity,
            realCapacityBytes = detectedRealCapacity,
            testedCapacityBytes = declaredCapacity,
            testedCheckpoints = checkpointsLba.size,
            corruptedCheckpoints = corruptedCount,
            details = details
        )
    }

    private data class ProbeVerifyResult(
        val valid: Boolean,
        val wrappedLba: Long? = null
    )

    private suspend fun verifyProbeSector(
        blockDevice: IBlockDevice,
        buffer: ByteBuffer,
        expectedLba: Long,
        sessionNonce: Long
    ): ProbeVerifyResult {
        buffer.clear()
        return try {
            blockDevice.readSectors(expectedLba, 1, buffer)
            buffer.flip()
            val token = buffer.long
            val readLba = buffer.long
            val readNonce = buffer.long
            val checkVal = buffer.long

            if (token == MAGIC_TOKEN && readLba == expectedLba && readNonce == sessionNonce && checkVal == (expectedLba xor sessionNonce)) {
                ProbeVerifyResult(valid = true)
            } else if (token == MAGIC_TOKEN && readNonce == sessionNonce && checkVal == (readLba xor sessionNonce)) {
                ProbeVerifyResult(valid = false, wrappedLba = readLba)
            } else {
                ProbeVerifyResult(valid = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ProbeVerifyResult(valid = false)
        }
    }

    /**
     * Sequential Full Fill & Verify Algorithm:
     * Systematically fills disk sectors up to [maxTestBytes] with a deterministic pseudo-random sequence,
     * then reads back all sectors to verify byte-exact integrity and accurately estimates physical capacity
     * for BOTH write-drop and address wrap-around counterfeit controllers.
     */
    suspend fun runFullFillTest(
        blockDevice: IBlockDevice,
        blockSizeBytes: Int = 1048576,
        maxTestBytes: Long = blockDevice.capacityBytes,
        onProgress: (Float, String) -> Unit
    ): FakeDetectionResult = withContext(Dispatchers.IO) {
        val sectorSize = maxOf(512, blockDevice.sectorSize)
        val clampedBlockBytes = blockSizeBytes.coerceIn(sectorSize, BenchmarkEngine.MAX_SINGLE_BLOCK_BYTES)
        val chunkSizeSectors = maxOf(1, clampedBlockBytes / sectorSize)
        val chunkSizeBytes = chunkSizeSectors * sectorSize
        val totalCapacity = blockDevice.capacityBytes
        val targetTestBytes = minOf(maxTestBytes, totalCapacity)

        if (targetTestBytes < chunkSizeBytes || chunkSizeBytes <= 0) {
            return@withContext FakeDetectionResult(
                isAuthentic = false,
                declaredCapacityBytes = totalCapacity,
                realCapacityBytes = 0L,
                testedCapacityBytes = 0L,
                testedCheckpoints = 0,
                corruptedCheckpoints = 1,
                details = "Device capacity is too small or invalid for fill test."
            )
        }

        val totalChunks = maxOf(1L, targetTestBytes / chunkSizeBytes)
        val actualTestBytes = totalChunks * chunkSizeBytes
        val sessionNonce = secureRandom.nextLong()

        val writeBuffer = ByteBuffer.allocateDirect(chunkSizeBytes).order(ByteOrder.LITTLE_ENDIAN)
        val readBuffer = ByteBuffer.allocateDirect(chunkSizeBytes).order(ByteOrder.LITTLE_ENDIAN)

        // Phase 1: Sequential Write / Fill
        val writeStartTime = System.currentTimeMillis()
        var currentLba = 0L
        var lastProgressTime = writeStartTime
        var isFake = false
        var detectedRealCapacity = actualTestBytes
        var corruptedChunks = 0

        onProgress(2.0f, "Phase 1/2: Initializing drive fill...")

        for (chunkIndex in 0 until totalChunks) {
            coroutineContext.ensureActive()
            writeBuffer.clear()
            var sectorLba = currentLba
            for (s in 0 until chunkSizeSectors) {
                fillSector(writeBuffer, sectorLba, sessionNonce, sectorSize)
                sectorLba++
            }
            writeBuffer.flip()

            try {
                blockDevice.writeSectors(currentLba, chunkSizeSectors, writeBuffer)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                isFake = true
                corruptedChunks++
                detectedRealCapacity = minOf(detectedRealCapacity, currentLba * sectorSize)
                break
            }

            currentLba += chunkSizeSectors

            val now = System.currentTimeMillis()
            if (now - lastProgressTime >= 150 || chunkIndex == totalChunks - 1) {
                val bytesWritten = (chunkIndex + 1L) * chunkSizeBytes
                val elapsedSec = maxOf(0.001, (now - writeStartTime) / 1000.0)
                val speedMb = (bytesWritten / (1024.0 * 1024.0)) / elapsedSec
                val currentGb = bytesWritten / (1024.0 * 1024.0 * 1024.0)
                val targetGb = actualTestBytes / (1024.0 * 1024.0 * 1024.0)
                val pct = 2.0f + (48.0f * ((chunkIndex + 1L).toFloat() / totalChunks))
                onProgress(
                    pct,
                    String.format(Locale.US, "Phase 1/2 (Write): %.1f / %.1f GB (%.1f MB/s)", currentGb, targetGb, speedMb)
                )
                lastProgressTime = now
            }
        }

        try {
            blockDevice.sync()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }

        // Phase 2: Sequential Read & Verification
        if (!isFake) {
            val verifyStartTime = System.currentTimeMillis()
            currentLba = 0L
            lastProgressTime = verifyStartTime
            onProgress(50.0f, "Phase 2/2: Starting sector verification...")

            for (chunkIndex in 0 until totalChunks) {
                coroutineContext.ensureActive()
                readBuffer.clear()
                try {
                    blockDevice.readSectors(currentLba, chunkSizeSectors, readBuffer)
                    readBuffer.flip()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    isFake = true
                    corruptedChunks++
                    detectedRealCapacity = minOf(detectedRealCapacity, currentLba * sectorSize)
                    break
                }

                var sectorLba = currentLba
                var chunkValid = true
                var wrapDetectedAtFirstSector: Long? = null
                for (s in 0 until chunkSizeSectors) {
                    val sectorStartPos = readBuffer.position()
                    if (!verifySector(readBuffer, sectorLba, sessionNonce, sectorSize)) {
                        chunkValid = false
                        // Detect controller wrap-around: valid session token belonging to a higher LBA
                        if (sectorStartPos + 32 <= readBuffer.limit()) {
                            val token = readBuffer.getLong(sectorStartPos)
                            val readLba = readBuffer.getLong(sectorStartPos + 8)
                            val readNonce = readBuffer.getLong(sectorStartPos + 16)
                            val checkVal = readBuffer.getLong(sectorStartPos + 24)
                            if (token == MAGIC_TOKEN && readNonce == sessionNonce &&
                                checkVal == (readLba xor sessionNonce) && readLba > sectorLba
                            ) {
                                wrapDetectedAtFirstSector = readLba
                            }
                        }
                        break
                    }
                    sectorLba++
                }

                if (!chunkValid) {
                    isFake = true
                    corruptedChunks++
                    if (wrapDetectedAtFirstSector != null) {
                        // On wrap-around drives, the tail of the fill pass survives intact in physical flash.
                        // Estimate real capacity by measuring the intact tail via binary search on chunks.
                        detectedRealCapacity = estimateWrapAroundCapacity(
                            blockDevice = blockDevice,
                            readBuffer = readBuffer,
                            totalChunks = totalChunks,
                            chunkSizeSectors = chunkSizeSectors,
                            sectorSize = sectorSize,
                            sessionNonce = sessionNonce,
                            fallbackBytes = maxOf(0L, actualTestBytes - (wrapDetectedAtFirstSector * sectorSize))
                        )
                    } else {
                        detectedRealCapacity = minOf(detectedRealCapacity, currentLba * sectorSize)
                    }
                    break
                }

                currentLba += chunkSizeSectors

                val now = System.currentTimeMillis()
                if (now - lastProgressTime >= 150 || chunkIndex == totalChunks - 1) {
                    val bytesVerified = (chunkIndex + 1L) * chunkSizeBytes
                    val elapsedSec = maxOf(0.001, (now - verifyStartTime) / 1000.0)
                    val speedMb = (bytesVerified / (1024.0 * 1024.0)) / elapsedSec
                    val currentGb = bytesVerified / (1024.0 * 1024.0 * 1024.0)
                    val targetGb = actualTestBytes / (1024.0 * 1024.0 * 1024.0)
                    val pct = 50.0f + (50.0f * ((chunkIndex + 1L).toFloat() / totalChunks))
                    onProgress(
                        pct,
                        String.format(Locale.US, "Phase 2/2 (Verify): %.1f / %.1f GB (%.1f MB/s)", currentGb, targetGb, speedMb)
                    )
                    lastProgressTime = now
                }
            }
        }

        val totalGb = actualTestBytes / (1024.0 * 1024.0 * 1024.0)
        val realGb = detectedRealCapacity / (1024.0 * 1024.0 * 1024.0)

        val details = if (isFake) {
            String.format(
                Locale.US,
                "ALERT: Counterfeit drive! Corrupted during verification. Real physical flash memory is ~%.1f GB of %.1f GB tested.",
                realGb, totalGb
            )
        } else {
            String.format(
                Locale.US,
                "100%% Authentic across tested range! All %.1f GB written and verified with 0 corrupted sectors.",
                totalGb
            )
        }

        onProgress(100.0f, if (isFake) "Counterfeit detected!" else "All sectors verified!")

        FakeDetectionResult(
            isAuthentic = !isFake,
            declaredCapacityBytes = totalCapacity,
            realCapacityBytes = detectedRealCapacity,
            testedCapacityBytes = actualTestBytes,
            testedCheckpoints = totalChunks.toInt(),
            corruptedCheckpoints = corruptedChunks,
            details = details
        )
    }

    /**
     * For a wrap-around fake drive, binary-searches the first intact chunk of the final write pass:
     * all chunks in `[firstIntactChunk .. totalChunks - 1]` survived intact, so their span equals
     * the controller's physical flash window.
     */
    private suspend fun estimateWrapAroundCapacity(
        blockDevice: IBlockDevice,
        readBuffer: ByteBuffer,
        totalChunks: Long,
        chunkSizeSectors: Int,
        sectorSize: Int,
        sessionNonce: Long,
        fallbackBytes: Long
    ): Long {
        if (totalChunks <= 1L) return fallbackBytes
        var lo = 0L
        var hi = totalChunks - 1L
        var firstIntactChunk = totalChunks

        while (lo <= hi) {
            coroutineContext.ensureActive()
            val mid = lo + ((hi - lo) / 2L)
            val midLba = mid * chunkSizeSectors.toLong()
            val intact = try {
                readBuffer.clear()
                blockDevice.readSectors(midLba, chunkSizeSectors, readBuffer)
                readBuffer.flip()
                verifySector(readBuffer, midLba, sessionNonce, sectorSize)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (intact) {
                firstIntactChunk = mid
                hi = mid - 1L
            } else {
                lo = mid + 1L
            }
        }

        val intactChunks = totalChunks - firstIntactChunk
        val chunkBytes = chunkSizeSectors.toLong() * sectorSize.toLong()
        return if (intactChunks in 1L until totalChunks) {
            intactChunks * chunkBytes
        } else {
            fallbackBytes
        }
    }

    private fun fillSector(buffer: ByteBuffer, lba: Long, sessionNonce: Long, sectorSize: Int) {
        val startPos = buffer.position()
        buffer.putLong(MAGIC_TOKEN)
        buffer.putLong(lba)
        buffer.putLong(sessionNonce)
        buffer.putLong(lba xor sessionNonce)
        var state = lba * 6364136223846793005L + sessionNonce
        while (buffer.position() < startPos + sectorSize) {
            state = state * 6364136223846793005L + 1442695040888963407L
            buffer.putLong(state)
        }
        buffer.position(startPos + sectorSize)
    }

    private fun verifySector(buffer: ByteBuffer, lba: Long, sessionNonce: Long, sectorSize: Int): Boolean {
        val startPos = buffer.position()
        if (buffer.remaining() < sectorSize) {
            return false
        }
        val token = buffer.long
        val readLba = buffer.long
        val readNonce = buffer.long
        val checkVal = buffer.long
        if (token != MAGIC_TOKEN || readLba != lba || readNonce != sessionNonce || checkVal != (lba xor sessionNonce)) {
            buffer.position(startPos + sectorSize)
            return false
        }
        var state = lba * 6364136223846793005L + sessionNonce
        while (buffer.position() < startPos + sectorSize) {
            state = state * 6364136223846793005L + 1442695040888963407L
            if (buffer.long != state) {
                buffer.position(startPos + sectorSize)
                return false
            }
        }
        buffer.position(startPos + sectorSize)
        return true
    }
}
