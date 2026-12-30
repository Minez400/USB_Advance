package org.usbadvance.feature.diagnostic.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.usbadvance.core.storage.api.IBlockDevice
import java.nio.ByteBuffer

class FakeCapacityDetectorTest {

    /**
     * Sparse in-memory block device capable of simulating multi-gigabyte authentic,
     * write-drop (black-hole), or address-wrapping counterfeit USB flash drives.
     */
    private class SparseBlockDevice(
        override val sectorSize: Int = 512,
        override val totalSectors: Long,
        private val wrapModuloSectors: Long? = null,
        private val dropWritesAtOrAboveLba: Long? = null
    ) : IBlockDevice {
        val sectors = HashMap<Long, ByteArray>()

        private fun mapLba(lba: Long): Long = if (wrapModuloSectors != null) lba % wrapModuloSectors else lba

        override suspend fun readSectors(lba: Long, count: Int, destination: ByteBuffer) {
            for (i in 0 until count) {
                val cur = lba + i
                if (dropWritesAtOrAboveLba != null && cur >= dropWritesAtOrAboveLba) {
                    destination.put(ByteArray(sectorSize))
                } else {
                    val data = sectors[mapLba(cur)] ?: ByteArray(sectorSize)
                    destination.put(data)
                }
            }
        }

        override suspend fun writeSectors(lba: Long, count: Int, source: ByteBuffer) {
            for (i in 0 until count) {
                val cur = lba + i
                val buf = ByteArray(sectorSize)
                source.get(buf)
                if (dropWritesAtOrAboveLba != null && cur >= dropWritesAtOrAboveLba) {
                    continue
                }
                sectors[mapLba(cur)] = buf
            }
        }

        override suspend fun eraseSectors(lba: Long, count: Int) {
            for (i in 0 until count) sectors.remove(mapLba(lba + i))
        }

        override suspend fun sync() {}
        override suspend fun isWriteProtected(): Boolean = false
        override fun close() {}
    }

    @Test
    fun testQuickProbeAuthenticDriveRestoresOriginalSectors() = runBlocking {
        // 2 GiB authentic sparse drive
        val twoGibSectors = (2L * 1024L * 1024L * 1024L) / 512L
        val dev = SparseBlockDevice(sectorSize = 512, totalSectors = twoGibSectors)

        // Plant distinct original data at the expected boundary LBAs (512 MiB, 1 GiB, tail 2 GiB - 16 MiB)
        val probeLbas = listOf(
            (512L * 1024 * 1024) / 512,
            (1024L * 1024 * 1024) / 512,
            (2L * 1024 * 1024 * 1024 - 16L * 1024 * 1024) / 512
        )
        val originals = probeLbas.associateWith { lba ->
            ByteArray(512) { idx -> ((lba + idx) % 251).toByte() }.also { dev.sectors[lba] = it.copyOf() }
        }

        val result = FakeCapacityDetector().runQuickProbe(dev) { _, _ -> }

        assertTrue("Authentic 2 GiB drive must pass Quick Probe", result.isAuthentic)
        assertEquals(0, result.corruptedCheckpoints)
        assertEquals(probeLbas.size, result.testedCheckpoints)

        // Every boundary sector must be restored byte-for-byte
        for ((lba, expected) in originals) {
            assertArrayEquals("Boundary LBA $lba must be restored", expected, dev.sectors[lba])
        }
    }

    @Test
    fun testQuickProbeDetectsTailBoundaryWriteDrop() = runBlocking {
        // 2 GiB reported drive that drops writes at or above 1.5 GiB (fails only at final tail checkpoint!)
        val twoGibSectors = (2L * 1024L * 1024L * 1024L) / 512L
        val dropLba = (1536L * 1024L * 1024L) / 512L
        val dev = SparseBlockDevice(
            sectorSize = 512,
            totalSectors = twoGibSectors,
            dropWritesAtOrAboveLba = dropLba
        )

        val result = FakeCapacityDetector().runQuickProbe(dev) { _, _ -> }

        assertFalse("Tail checkpoint write-drop MUST be caught by Quick Probe", result.isAuthentic)
        assertTrue(result.corruptedCheckpoints > 0)
        assertTrue(result.realCapacityBytes <= 1024L * 1024L * 1024L)
    }

    @Test
    fun testFullFillDetectsWrapAroundRealCapacityAccurately() = runBlocking {
        // 16 MiB reported drive wrapping modulo 4 MiB physical flash
        val reportedBytes = 16L * 1024 * 1024
        val realBytes = 4L * 1024 * 1024
        val dev = SparseBlockDevice(
            sectorSize = 512,
            totalSectors = reportedBytes / 512,
            wrapModuloSectors = realBytes / 512
        )

        val result = FakeCapacityDetector().runFullFillTest(
            blockDevice = dev,
            blockSizeBytes = 256 * 1024,
            maxTestBytes = reportedBytes
        ) { _, _ -> }

        assertFalse("Wrap-around drive must be flagged as counterfeit", result.isAuthentic)
        assertEquals("Real physical flash capacity must be estimated accurately (4 MiB, not 0)", realBytes, result.realCapacityBytes)
    }

    @Test
    fun testFullFillDetectsBlackHoleWriteDropCapacity() = runBlocking {
        // 8 MiB reported drive dropping writes at >= 3 MiB
        val reportedBytes = 8L * 1024 * 1024
        val realBytes = 3L * 1024 * 1024
        val dev = SparseBlockDevice(
            sectorSize = 512,
            totalSectors = reportedBytes / 512,
            dropWritesAtOrAboveLba = realBytes / 512
        )

        val result = FakeCapacityDetector().runFullFillTest(
            blockDevice = dev,
            blockSizeBytes = 256 * 1024,
            maxTestBytes = reportedBytes
        ) { _, _ -> }

        assertFalse("Black-hole drive must be flagged as counterfeit", result.isAuthentic)
        assertEquals(realBytes, result.realCapacityBytes)
    }
}
