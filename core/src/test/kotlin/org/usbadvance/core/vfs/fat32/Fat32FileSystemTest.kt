package org.usbadvance.core.vfs.fat32

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.usbadvance.core.partition.test.VirtualBlockDevice
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Fat32FileSystemTest {

    private suspend fun createSyntheticFat32Disk(
        sectorsPerCluster: Int = 8,
        totalSectors: Long = 20000L
    ): VirtualBlockDevice {
        val dev = VirtualBlockDevice(sectorSize = 512, totalSectors = totalSectors)

        val bpb = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        bpb.put(0xEB.toByte())
        bpb.put(0x58.toByte())
        bpb.put(0x90.toByte())
        bpb.position(11)
        bpb.putShort(512.toShort())
        bpb.put(sectorsPerCluster.toByte())
        bpb.putShort(32.toShort()) // reserved sectors
        bpb.put(2.toByte()) // 2 FATs
        bpb.position(32)
        bpb.putInt(totalSectors.toInt())
        bpb.position(36)
        bpb.putInt(100) // fat size 32
        bpb.position(44)
        bpb.putInt(2) // root cluster = 2
        bpb.position(48)
        bpb.putShort(1.toShort()) // FSInfo at sector 1
        bpb.position(71)
        bpb.put("TESTFAT32  ".toByteArray(Charsets.US_ASCII))
        bpb.position(82)
        bpb.put("FAT32   ".toByteArray(Charsets.US_ASCII))
        bpb.position(510)
        bpb.put(0x55.toByte())
        bpb.put(0xAA.toByte())
        bpb.flip()
        dev.writeSectors(0L, 1, bpb)

        // FSInfo sector at LBA 1
        val fsInfo = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        fsInfo.putInt(0, 0x41615252)
        fsInfo.putInt(484, 0x61417272)
        fsInfo.putInt(488, -1) // unknown free count -> scanner computes
        fsInfo.putInt(492, 5)
        fsInfo.putInt(508, 0xAA550000.toInt())
        dev.writeSectors(1L, 1, fsInfo)

        // FAT table at LBA 32
        val fatSector = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        fatSector.putInt(0x0FFFFFF8) // cluster 0
        fatSector.putInt(0x0FFFFFFF) // cluster 1
        fatSector.putInt(0x0FFFFFFF) // cluster 2 (root dir EOF)
        fatSector.putInt(4)          // cluster 3 -> 4
        fatSector.putInt(0x0FFFFFFF) // cluster 4 EOF
        fatSector.flip()
        dev.writeSectors(32L, 1, fatSector)

        // Root directory at LBA 232 (32 + 2 * 100)
        val rootDirSector = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        rootDirSector.put("GAME    ISO".toByteArray(Charsets.US_ASCII))
        rootDirSector.put(0x20.toByte())
        rootDirSector.position(20)
        rootDirSector.putShort(0.toShort())
        rootDirSector.position(26)
        rootDirSector.putShort(3.toShort())
        rootDirSector.putInt(5000)
        rootDirSector.flip()
        dev.writeSectors(232L, 1, rootDirSector)

        val testFileContent = ByteArray(5000) { (it % 100).toByte() }
        val clusterSize = sectorsPerCluster * 512
        val c3 = ByteBuffer.allocate(clusterSize)
        c3.put(testFileContent, 0, minOf(clusterSize, testFileContent.size))
        c3.rewind()
        dev.writeSectors(232L + sectorsPerCluster.toLong(), sectorsPerCluster, c3)

        if (testFileContent.size > clusterSize) {
            val c4 = ByteBuffer.allocate(clusterSize)
            c4.put(testFileContent, clusterSize, minOf(clusterSize, testFileContent.size - clusterSize))
            c4.rewind()
            dev.writeSectors(232L + 2L * sectorsPerCluster, sectorsPerCluster, c4)
        }

        return dev
    }

    @Test
    fun testFat32MountReadWriteAndDelete() = runBlocking {
        val dev = createSyntheticFat32Disk()
        val testFileContent = ByteArray(5000) { (it % 100).toByte() }

        val fs = Fat32FileSystem()
        assertTrue(fs.mount(dev, 0L, 20000L))
        assertEquals("TESTFAT32", fs.volumeLabel)
        assertEquals(4096, fs.clusterSizeBytes)

        val entries = fs.listEntries("/")
        assertEquals(1, entries.size)
        assertEquals("GAME.ISO", entries[0].name)
        assertEquals(5000L, entries[0].sizeBytes)
        assertTrue(entries[0].isDiscImage)

        val contiguity = fs.checkContiguity("/GAME.ISO")
        assertTrue(contiguity.isContiguous)
        assertEquals(1, contiguity.fragmentCount)

        fs.openFile("/GAME.ISO").use { handle ->
            val readDestination = ByteBuffer.allocate(5000)
            assertEquals(5000, handle.read(0L, readDestination))
            assertArrayEquals(testFileContent, readDestination.array())
        }

        assertTrue(fs.createDirectory("/NEWDIR"))
        assertEquals(2, fs.listEntries("/").size)

        // Write without explicit sync() — close() must auto-flush dirty metadata!
        val testWriteBytes = "Hello FAT32 Virtual Userspace World!".toByteArray(Charsets.UTF_8)
        fs.openFile("/NEWDIR/TEST.TXT", writeMode = true).use { handle ->
            assertEquals(testWriteBytes.size, handle.write(0L, ByteBuffer.wrap(testWriteBytes)))
        }

        val dirEntries = fs.listEntries("/NEWDIR")
        assertEquals(1, dirEntries.size)
        assertEquals("TEST.TXT", dirEntries[0].name)
        assertEquals(testWriteBytes.size.toLong(), dirEntries[0].sizeBytes)

        fs.openFile("/NEWDIR/TEST.TXT").use { handle ->
            val readBuf = ByteBuffer.allocate(testWriteBytes.size)
            assertEquals(testWriteBytes.size, handle.read(0L, readBuf))
            assertArrayEquals(testWriteBytes, readBuf.array())
        }

        assertTrue(fs.deleteEntry("/NEWDIR/TEST.TXT"))
        assertEquals(0, fs.listEntries("/NEWDIR").size)
        assertTrue(fs.deleteEntry("/NEWDIR"))
        assertEquals(1, fs.listEntries("/").size)

        fs.close()
    }

    @Test
    fun testDirectoryClusterExpansionPastEndOfDirectoryMarkerAndMultiDotLfn() = runBlocking {
        // Use 512-byte clusters (1 sector = 16 directory slots) to force cluster chain expansion quickly
        val dev = createSyntheticFat32Disk(sectorsPerCluster = 1, totalSectors = 2000L)
        val fs = Fat32FileSystem()
        assertTrue(fs.mount(dev, 0L, 2000L))
        assertTrue(fs.createDirectory("/MANY"))

        // Create 10 long multi-dot filenames in /MANY (each needs 3 slots => 30 slots > 16 slots/cluster)
        val names = (1..10).map { idx -> "archive.part.$idx.tar.gz" }
        for (name in names) {
            val payload = "data-$name".toByteArray(Charsets.UTF_8)
            fs.openFile("/MANY/$name", writeMode = true).use { h ->
                h.write(0L, ByteBuffer.wrap(payload))
            }
        }

        val listed = fs.listEntries("/MANY").map { it.name }.toSet()
        assertEquals(names.toSet(), listed)

        // Verify renameEntry works across same directory and preserves contents
        assertTrue(fs.renameEntry("/MANY/archive.part.1.tar.gz", "/MANY/renamed.final.bin"))
        assertNull(fs.getEntry("/MANY/archive.part.1.tar.gz"))
        val renamed = fs.getEntry("/MANY/renamed.final.bin")
        assertNotNull(renamed)

        fs.openFile("/MANY/renamed.final.bin").use { h ->
            val buf = ByteBuffer.allocate(renamed!!.sizeBytes.toInt())
            assertEquals(buf.capacity(), h.read(0L, buf))
            assertEquals("data-archive.part.1.tar.gz", String(buf.array(), Charsets.UTF_8))
        }

        fs.close()
    }
}
