package org.usbadvance.feature.diagnostic.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.usbadvance.core.storage.api.IBlockDevice
import java.io.IOException
import java.nio.ByteBuffer

class BenchmarkEngineTest {

    private class MemoryBlockDevice(
        override val sectorSize: Int = 512,
        override val totalSectors: Long,
        private val failAfterWrites: Int = Int.MAX_VALUE
    ) : IBlockDevice {
        val backing = ByteArray((totalSectors * sectorSize).toInt()) { (it % 199).toByte() }
        private var writeCount = 0

        override suspend fun readSectors(lba: Long, count: Int, destination: ByteBuffer) {
            destination.put(backing, (lba * sectorSize).toInt(), count * sectorSize)
        }

        override suspend fun writeSectors(lba: Long, count: Int, source: ByteBuffer) {
            writeCount++
            if (writeCount > failAfterWrites) {
                throw IOException("Simulated USB disconnect")
            }
            source.get(backing, (lba * sectorSize).toInt(), count * sectorSize)
        }

        override suspend fun eraseSectors(lba: Long, count: Int) {}
        override suspend fun sync() {}
        override suspend fun isWriteProtected(): Boolean = false
        override fun close() {}
    }

    @Test
    fun testBenchmarkRestoresOriginalSectorsAndCapsOversizedBlock() = runBlocking {
        // 20 MiB virtual disk
        val totalSectors = (20L * 1024 * 1024) / 512
        val dev = MemoryBlockDevice(sectorSize = 512, totalSectors = totalSectors)
        val snapshot = dev.backing.copyOf()

        // Request an oversized 64 MiB block — must clamp safely to <= 16 MiB without OOM!
        val result = BenchmarkEngine().runBenchmark(
            blockDevice = dev,
            testSizeMb = 4,
            blockSizeBytes = 64 * 1024 * 1024
        ) { _, _ -> }

        assertTrue("Read speed must be positive", result.readSpeedMbPerSec > 0.0)
        assertTrue("Write speed must be positive", result.writeSpeedMbPerSec > 0.0)
        assertFalse("Restore must complete cleanly", result.restoreWarning)
        assertArrayEquals("All sectors must be restored byte-for-byte", snapshot, dev.backing)
    }

    @Test
    fun testBenchmarkAbortsRestoreGracefullyOnDisconnect() = runBlocking {
        val totalSectors = (8L * 1024 * 1024) / 512
        // Allow 4 write chunks (4 * 256 KB = 1 MB), then fail during restore pass
        val dev = MemoryBlockDevice(sectorSize = 512, totalSectors = totalSectors, failAfterWrites = 4)

        val result = BenchmarkEngine().runBenchmark(
            blockDevice = dev,
            testSizeMb = 1,
            blockSizeBytes = 256 * 1024
        ) { _, _ -> }

        assertTrue("Disconnect during restore must flag restoreWarning", result.restoreWarning)
    }
}
