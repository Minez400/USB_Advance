package org.usbadvance.feature.formatter.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.usbadvance.core.storage.api.IBlockDevice
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer

class IsoWriterEngineTest {

    private class SimpleDisk(
        override val sectorSize: Int = 512,
        override val totalSectors: Long = 2048,
        private val writeProtected: Boolean = false
    ) : IBlockDevice {
        val data = ByteArray((totalSectors * sectorSize).toInt()) { 0xFF.toByte() }
        var syncCalled = false

        override suspend fun readSectors(lba: Long, count: Int, destination: ByteBuffer) {
            destination.put(data, (lba * sectorSize).toInt(), count * sectorSize)
        }

        override suspend fun writeSectors(lba: Long, count: Int, source: ByteBuffer) {
            source.get(data, (lba * sectorSize).toInt(), count * sectorSize)
        }

        override suspend fun eraseSectors(lba: Long, count: Int) {}
        override suspend fun sync() { syncCalled = true }
        override suspend fun isWriteProtected(): Boolean = writeProtected
        override fun close() {}
    }

    @Test
    fun testBurnStreamSucceedsPadsFinalSectorAndSyncs() = runBlocking {
        val payload = ByteArray(1300) { ((it * 7) % 256).toByte() }
        val disk = SimpleDisk()

        val result = IsoWriterEngine().burnStream(
            inputStream = ByteArrayInputStream(payload),
            imageSizeBytes = payload.size.toLong(),
            blockDevice = disk
        ) {}

        assertTrue(result.success)
        assertEquals(1300L, result.totalBytesWritten)
        assertTrue(disk.syncCalled)
        assertArrayEquals(payload, disk.data.copyOfRange(0, 1300))
        // Remainder of final 512B sector (bytes 1300..1535) must be zero-padded
        assertArrayEquals(ByteArray(236), disk.data.copyOfRange(1300, 1536))
    }

    @Test
    fun testBurnStreamFailsOnTruncatedStream() = runBlocking {
        val truncated = ByteArray(512) { 0x42 }
        val disk = SimpleDisk()

        val result = IsoWriterEngine().burnStream(
            inputStream = ByteArrayInputStream(truncated),
            imageSizeBytes = 4096L,
            blockDevice = disk
        ) {}

        assertFalse("Truncated input stream MUST fail burn", result.success)
        assertFalse("Sync should not be called on failed burn", disk.syncCalled)
        assertEquals(512L, result.totalBytesWritten)
    }

    @Test
    fun testBurnStreamFailsOnEmptyStreamAndWriteProtectedDrive() = runBlocking {
        val disk = SimpleDisk()
        val emptyResult = IsoWriterEngine().burnStream(
            inputStream = ByteArrayInputStream(ByteArray(0)),
            imageSizeBytes = 0L,
            blockDevice = disk
        ) {}
        assertFalse(emptyResult.success)

        val wpDisk = SimpleDisk(writeProtected = true)
        val wpResult = IsoWriterEngine().burnStream(
            inputStream = ByteArrayInputStream(ByteArray(512)),
            imageSizeBytes = 512L,
            blockDevice = wpDisk
        ) {}
        assertFalse(wpResult.success)
    }
}
