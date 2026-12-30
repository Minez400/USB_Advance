package org.usbadvance.core.partition.test

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.usbadvance.core.partition.PartitionScanner
import org.usbadvance.core.partition.gpt.GptEngine
import org.usbadvance.core.partition.mbr.MbrEngine
import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.storage.model.PartitionTableType
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PartitionScannerTest {

    @Test
    fun testGptWriteAndReadPartitions() = runBlocking {
        val totalSectors = 100000L
        val virtualDisk = VirtualBlockDevice(sectorSize = 512, totalSectors = totalSectors)
        val gptEngine = GptEngine()

        gptEngine.writeSinglePartitionGpt(
            blockDevice = virtualDisk,
            fsType = FilesystemType.EXFAT,
            partitionName = "GAMES_SSD"
        )

        val partitions = gptEngine.readPartitions(virtualDisk)
        assertEquals(1, partitions.size)
        assertEquals(2048L, partitions[0].startingLba)
        assertEquals("GAMES_SSD", partitions[0].name)
    }

    @Test
    fun testScanMbrDiskWithFat32IgnoresStaleExt4SuperblockAtLba2() = runBlocking {
        val totalSectors = 100000L
        val virtualDisk = VirtualBlockDevice(sectorSize = 512, totalSectors = totalSectors)
        val mbrEngine = MbrEngine()

        mbrEngine.writeSinglePartition(
            blockDevice = virtualDisk,
            fsType = FilesystemType.FAT32,
            bootable = false
        )

        // Plant a stale ext4 superblock magic at LBA 2 (offset 1024) — must NOT shadow MBR!
        val staleExt4 = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
        staleExt4.putInt(4, 2000)
        staleExt4.putInt(24, 2)
        staleExt4.putShort(56, 0xEF53.toShort())
        virtualDisk.writeSectors(2L, 1, staleExt4)

        // Write FAT32 VBR at LBA 2048
        val buf = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(11)
        buf.putShort(512.toShort())
        buf.put(64.toByte())
        buf.putShort(32.toShort())
        buf.put(2.toByte())
        buf.position(71)
        buf.put("RETRO_GAMES".toByteArray(Charsets.US_ASCII))
        buf.position(82)
        buf.put("FAT32   ".toByteArray(Charsets.US_ASCII))
        buf.position(510)
        buf.putShort(0xAA55.toShort())
        buf.flip()
        virtualDisk.writeSectors(2048L, 1, buf)

        val scanner = PartitionScanner()
        val detected = scanner.scanPartitions(virtualDisk)

        assertEquals(1, detected.size)
        val part = detected[0]
        assertEquals(2048L, part.startLba)
        assertEquals(PartitionTableType.MBR, part.partitionTableType)
        assertEquals(FilesystemType.FAT32, part.filesystem)
        assertEquals("RETRO_GAMES", part.label)
    }

    @Test
    fun testScanMbrWithExtendedEbrLogicalPartition() = runBlocking {
        val totalSectors = 100000L
        val virtualDisk = VirtualBlockDevice(sectorSize = 512, totalSectors = totalSectors)

        // MBR with 1 Extended partition (type 0x0F) at LBA 2048
        val mbr = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
        mbr.position(446)
        mbr.put(0x00.toByte())
        mbr.put(0); mbr.put(0); mbr.put(0)
        mbr.put(0x0F.toByte()) // Extended LBA
        mbr.put(0); mbr.put(0); mbr.put(0)
        mbr.putInt(2048)
        mbr.putInt(50000)
        mbr.position(510)
        mbr.putShort(0xAA55.toShort())
        mbr.rewind()
        virtualDisk.writeSectors(0L, 1, mbr)

        // EBR at LBA 2048 describing logical partition starting at relative offset 2048 (= absolute LBA 4096)
        val ebr = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
        ebr.position(446)
        ebr.put(0x00.toByte())
        ebr.put(0); ebr.put(0); ebr.put(0)
        ebr.put(0x0C.toByte()) // FAT32 LBA logical partition
        ebr.put(0); ebr.put(0); ebr.put(0)
        ebr.putInt(2048) // relative start from EBR (2048 + 2048 = 4096)
        ebr.putInt(40000)
        ebr.position(510)
        ebr.putShort(0xAA55.toShort())
        ebr.rewind()
        virtualDisk.writeSectors(2048L, 1, ebr)

        // FAT32 VBR at LBA 4096
        val vbr = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
        vbr.putShort(11, 512)
        vbr.put(13, 8)
        vbr.putShort(14, 32)
        vbr.put(16, 2)
        vbr.position(71)
        vbr.put("LOGICAL_VOL".toByteArray(Charsets.US_ASCII))
        vbr.position(82)
        vbr.put("FAT32   ".toByteArray(Charsets.US_ASCII))
        vbr.putShort(510, 0xAA55.toShort())
        vbr.rewind()
        virtualDisk.writeSectors(4096L, 1, vbr)

        val detected = PartitionScanner().scanPartitions(virtualDisk)
        assertEquals(1, detected.size)
        assertEquals(4096L, detected[0].startLba)
        assertEquals(40000L, detected[0].sectorCount)
        assertEquals(FilesystemType.FAT32, detected[0].filesystem)
        assertEquals("LOGICAL_VOL", detected[0].label)
    }

    @Test
    fun testScanGptDiskWithExFat() = runBlocking {
        val totalSectors = 100000L
        val virtualDisk = VirtualBlockDevice(sectorSize = 512, totalSectors = totalSectors)
        val gptEngine = GptEngine()

        gptEngine.writeSinglePartitionGpt(
            blockDevice = virtualDisk,
            fsType = FilesystemType.EXFAT,
            partitionName = "EXFAT_OPL"
        )

        val buf = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(3)
        buf.put("EXFAT   ".toByteArray(Charsets.US_ASCII))
        buf.position(72)
        buf.putLong(totalSectors - 2048L)
        buf.position(108)
        buf.put(9.toByte())
        buf.put(6.toByte())
        buf.position(510)
        buf.putShort(0xAA55.toShort())
        buf.flip()
        virtualDisk.writeSectors(2048L, 1, buf)

        val scanner = PartitionScanner()
        val detected = scanner.scanPartitions(virtualDisk)

        assertEquals(1, detected.size)
        val part = detected[0]
        assertEquals(2048L, part.startLba)
        assertEquals(PartitionTableType.GPT, part.partitionTableType)
        assertEquals(FilesystemType.EXFAT, part.filesystem)
    }

    @Test
    fun testScanSuperfloppyDisk() = runBlocking {
        val totalSectors = 50000L
        val virtualDisk = VirtualBlockDevice(sectorSize = 512, totalSectors = totalSectors)

        val buf = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(3)
        buf.put("EXFAT   ".toByteArray(Charsets.US_ASCII))
        buf.position(108)
        buf.put(9.toByte())
        buf.put(3.toByte())
        buf.position(510)
        buf.putShort(0xAA55.toShort())
        buf.flip()
        virtualDisk.writeSectors(0L, 1, buf)

        val scanner = PartitionScanner()
        val detected = scanner.scanPartitions(virtualDisk)

        assertEquals(1, detected.size)
        val part = detected[0]
        assertEquals(0L, part.startLba)
        assertEquals(PartitionTableType.RAW_SUPERFLOPPY, part.partitionTableType)
        assertEquals(FilesystemType.EXFAT, part.filesystem)
    }

    @Test
    fun testMbrProtectivePartitionNotReportedAsData() = runBlocking {
        val totalSectors = 100000L
        val virtualDisk = VirtualBlockDevice(sectorSize = 512, totalSectors = totalSectors)

        val buf = ByteBuffer.allocateDirect(512).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(446)
        buf.put(0x00.toByte())
        buf.put(0.toByte()); buf.put(0.toByte()); buf.put(0.toByte())
        buf.put(0xEE.toByte())
        buf.put(0.toByte()); buf.put(0.toByte()); buf.put(0.toByte())
        buf.putInt(1)
        buf.putInt(99999)
        buf.position(510)
        buf.putShort(0xAA55.toShort())
        buf.flip()
        virtualDisk.writeSectors(0L, 1, buf)

        val scanner = PartitionScanner()
        val detected = scanner.scanPartitions(virtualDisk)

        assertTrue(detected.none { it.mbrType == 0xEE.toByte() })
    }
}
