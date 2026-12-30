package org.usbadvance.core.partition.test

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.usbadvance.core.partition.align.PartitionAligner
import org.usbadvance.core.partition.gpt.GptEngine
import org.usbadvance.core.partition.mbr.MbrEngine
import org.usbadvance.core.storage.model.FilesystemType
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PartitionTests {

    @Test
    fun testPartitionAligner() {
        assertEquals(2048L, PartitionAligner.getFirstAlignedLba(512))
        assertEquals(256L, PartitionAligner.getFirstAlignedLba(4096))

        assertEquals(2048L, PartitionAligner.alignUp(100L, 512))
        assertEquals(2048L, PartitionAligner.alignUp(2048L, 512))
        assertEquals(4096L, PartitionAligner.alignUp(2049L, 512))
    }

    @Test
    fun testMbrWriteAndRead512And4Kn() = runBlocking {
        // 512-byte sector disk
        val disk512 = VirtualBlockDevice(sectorSize = 512, totalSectors = 100000L)
        val mbrEngine = MbrEngine()

        val written512 = mbrEngine.writeSinglePartition(
            blockDevice = disk512,
            fsType = FilesystemType.FAT32,
            bootable = false
        )
        assertEquals(2048L, written512.startLba)
        assertEquals(100000L - 2048L, written512.sectorCount)
        assertEquals(0x0C.toByte(), written512.typeByte)

        val partitions512 = mbrEngine.readPartitions(disk512)
        assertEquals(1, partitions512.size)
        assertEquals(2048L, partitions512[0].startLba)
        assertEquals(100000L - 2048L, partitions512[0].sectorCount)
        assertTrue(disk512.syncCalled)

        // 4Kn (4096-byte sector) disk — previously threw BufferUnderflowException on buffer.flip()!
        val disk4k = VirtualBlockDevice(sectorSize = 4096, totalSectors = 20000L)
        val written4k = mbrEngine.writeSinglePartition(
            blockDevice = disk4k,
            fsType = FilesystemType.EXFAT,
            bootable = false
        )
        assertEquals(256L, written4k.startLba)
        assertEquals(20000L - 256L, written4k.sectorCount)

        val partitions4k = mbrEngine.readPartitions(disk4k)
        assertEquals(1, partitions4k.size)
        assertEquals(256L, partitions4k[0].startLba)
        assertEquals(20000L - 256L, partitions4k[0].sectorCount)
    }

    @Test
    fun testGptWriteRead4KnAndBackupHeaderFallback() = runBlocking {
        // 512B GPT write + Backup fallback when Primary GPT header is corrupted
        val totalSectors = 100000L
        val virtualDisk = VirtualBlockDevice(sectorSize = 512, totalSectors = totalSectors)
        val gptEngine = GptEngine()

        val entry = gptEngine.writeSinglePartitionGpt(
            blockDevice = virtualDisk,
            fsType = FilesystemType.EXFAT,
            partitionName = "TEST_EXFAT"
        )
        assertEquals(2048L, entry.startingLba)
        assertEquals("TEST_EXFAT", entry.name)
        assertTrue(virtualDisk.syncCalled)

        // Verify Backup GPT Header exists at last LBA
        val backupBuf = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
        virtualDisk.readSectors(totalSectors - 1L, 1, backupBuf)
        backupBuf.flip()
        assertEquals(GptEngine.GPT_SIGNATURE, backupBuf.long)

        // Corrupt Primary GPT Header at LBA 1 -> readPartitions must recover via Backup GPT!
        val zeroSector = ByteBuffer.allocateDirect(512)
        virtualDisk.writeSectors(1L, 1, zeroSector)
        val recovered = gptEngine.readPartitions(virtualDisk)
        assertEquals(1, recovered.size)
        assertEquals(2048L, recovered[0].startingLba)
        assertEquals("TEST_EXFAT", recovered[0].name)

        // 4Kn (4096B) GPT write & read (Protective MBR + Primary/Backup GPT)
        val disk4k = VirtualBlockDevice(sectorSize = 4096, totalSectors = 20000L)
        val entry4k = gptEngine.writeSinglePartitionGpt(
            blockDevice = disk4k,
            fsType = FilesystemType.NTFS,
            partitionName = "GPT_4KN"
        )
        assertEquals(256L, entry4k.startingLba)
        val parsed4k = gptEngine.readPartitions(disk4k)
        assertEquals(1, parsed4k.size)
        assertEquals(256L, parsed4k[0].startingLba)
        assertEquals("GPT_4KN", parsed4k[0].name)
    }

    @Test
    fun testMbrOverflowClampForDisksLargerThan2Tb() = runBlocking {
        val virtualLargeDisk = object : org.usbadvance.core.storage.api.IBlockDevice {
            override val sectorSize: Int = 512
            override val totalSectors: Long = 12884901888L
            override suspend fun readSectors(lba: Long, count: Int, destination: ByteBuffer) {}
            override suspend fun writeSectors(lba: Long, count: Int, source: ByteBuffer) {}
            override suspend fun eraseSectors(lba: Long, count: Int) {}
            override suspend fun sync() {}
            override suspend fun isWriteProtected(): Boolean = false
            override fun close() {}
        }

        val mbrEngine = MbrEngine()
        val written = mbrEngine.writeSinglePartition(
            blockDevice = virtualLargeDisk,
            fsType = FilesystemType.EXFAT,
            bootable = false
        )

        assertEquals(0xFFFFFFFFL, written.sectorCount)
    }
}
