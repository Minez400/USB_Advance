package org.usbadvance.core.vfs.ntfs

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.usbadvance.core.partition.test.VirtualBlockDevice
import java.nio.ByteBuffer
import java.nio.ByteOrder

class NtfsFileSystemTest {

    private fun applyUsaFixupForWrite(buf: ByteBuffer, signature: Short = 0x0001) {
        val sectorCount = buf.capacity() / 512
        val usaOffset = 48
        buf.putShort(4, usaOffset.toShort())
        buf.putShort(6, (sectorCount + 1).toShort())
        buf.putShort(usaOffset, signature)
        for (i in 1..sectorCount) {
            val endPos = i * 512 - 2
            buf.putShort(usaOffset + i * 2, buf.getShort(endPos))
            buf.putShort(endPos, signature)
        }
    }

    private fun buildFileNameBody(parentRecord: Long, name: String, realSize: Long, flags: Int): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_16LE)
        val body = ByteBuffer.allocate(66 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        body.putLong(parentRecord) // parent ref
        body.putLong(NtfsLowLevel.WINDOWS_EPOCH_OFFSET_100NS) // ctime
        body.putLong(NtfsLowLevel.WINDOWS_EPOCH_OFFSET_100NS) // mtime
        body.putLong(NtfsLowLevel.WINDOWS_EPOCH_OFFSET_100NS) // mft mtime
        body.putLong(NtfsLowLevel.WINDOWS_EPOCH_OFFSET_100NS) // atime
        body.putLong(realSize) // alloc size
        body.putLong(realSize) // real size
        body.putInt(flags) // flags
        body.putInt(0) // reparse
        body.put(name.length.toByte())
        body.put(3.toByte()) // Win32 & DOS namespace
        body.put(nameBytes)
        return body.array()
    }

    private fun putResidentAttr(
        buf: ByteBuffer,
        offset: Int,
        attrType: Int,
        name: String,
        body: ByteArray
    ): Int {
        val nameOffset = 24
        val nameBytesLen = name.length * 2
        val valOffset = (nameOffset + nameBytesLen + 7) and 7.inv()
        val totalLen = (valOffset + body.size + 7) and 7.inv()
        buf.putInt(offset, attrType)
        buf.putInt(offset + 4, totalLen)
        buf.put(offset + 8, 0.toByte()) // resident
        buf.put(offset + 9, name.length.toByte())
        buf.putShort(offset + 10, nameOffset.toShort())
        buf.putShort(offset + 12, 0) // flags
        buf.putShort(offset + 14, 0) // instance
        buf.putInt(offset + 16, body.size)
        buf.putShort(offset + 20, valOffset.toShort())
        for (i in name.indices) {
            buf.putChar(offset + nameOffset + i * 2, name[i])
        }
        buf.position(offset + valOffset)
        buf.put(body)
        return offset + totalLen
    }

    private fun putNonResidentAttr(
        buf: ByteBuffer,
        offset: Int,
        attrType: Int,
        name: String,
        realSize: Long,
        initializedSize: Long,
        dataRuns: ByteArray
    ): Int {
        val nameOffset = 64
        val nameBytesLen = name.length * 2
        val runsOffset = (nameOffset + nameBytesLen + 7) and 7.inv()
        val totalLen = (runsOffset + dataRuns.size + 7) and 7.inv()
        buf.putInt(offset, attrType)
        buf.putInt(offset + 4, totalLen)
        buf.put(offset + 8, 1.toByte()) // non-resident
        buf.put(offset + 9, name.length.toByte())
        buf.putShort(offset + 10, nameOffset.toShort())
        buf.putShort(offset + 12, 0) // flags
        buf.putShort(offset + 14, 0) // instance
        buf.putLong(offset + 16, 0L) // lowest VCN
        buf.putLong(offset + 24, 0L) // highest VCN
        buf.putShort(offset + 32, runsOffset.toShort())
        buf.putLong(offset + 40, ((realSize + 4095) / 4096) * 4096) // allocated
        buf.putLong(offset + 48, realSize)
        buf.putLong(offset + 56, initializedSize)
        for (i in name.indices) {
            buf.putChar(offset + nameOffset + i * 2, name[i])
        }
        buf.position(offset + runsOffset)
        buf.put(dataRuns)
        return offset + totalLen
    }

    private fun writeIndexEntry(buf: ByteBuffer, offset: Int, mftRecord: Long, fnBody: ByteArray): Int {
        val entryLen = (16 + fnBody.size + 7) and 7.inv()
        buf.putLong(offset, mftRecord)
        buf.putShort(offset + 8, entryLen.toShort())
        buf.putShort(offset + 10, fnBody.size.toShort())
        buf.putInt(offset + 12, 0) // flags
        buf.position(offset + 16)
        buf.put(fnBody)
        return offset + entryLen
    }

    @Test
    fun testBootSectorAccepts64KbClustersUnsigned0x80AndNegativeShift() {
        val vbr64k = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        vbr64k.position(3)
        vbr64k.put("NTFS    ".toByteArray(Charsets.US_ASCII))
        vbr64k.putShort(11, 512)
        vbr64k.put(13, 0x80.toByte()) // 128 sectors = 64 KB
        vbr64k.putLong(40, 200_000L)
        vbr64k.putLong(48, 4L)
        vbr64k.put(64, (-10).toByte()) // 1024-byte MFT record
        vbr64k.putShort(510, 0xAA55.toShort())

        val geom64k = NtfsLowLevel.parseBootSector(vbr64k, 512, 200_000L)
        assertNotNull(geom64k)
        assertEquals(128, geom64k?.sectorsPerCluster)
        assertEquals(65536, geom64k?.clusterSizeBytes)

        // Signed negative shift -8 => 256 sectors = 128 KB clusters
        vbr64k.put(13, (-8).toByte())
        val geom128k = NtfsLowLevel.parseBootSector(vbr64k, 512, 200_000L)
        assertNotNull(geom128k)
        assertEquals(256, geom128k?.sectorsPerCluster)
        assertEquals(131072, geom128k?.clusterSizeBytes)
    }

    @Test
    fun testParseDataRunsSupports8ByteNegativeDeltaAndSparseRun() {
        val buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        // Run 1: len=4 (1B), off=100 (1B) => LCN 100
        buf.put(0x11.toByte())
        buf.put(4.toByte())
        buf.put(100.toByte())
        // Run 2: sparse run len=2 (1B), offBytes=0
        buf.put(0x01.toByte())
        buf.put(2.toByte())
        // Run 3: len=3 (1B), off=-20 encoded as 8-byte signed little-endian => LCN 80
        buf.put(0x81.toByte())
        buf.put(3.toByte())
        buf.putLong(-20L)
        // End marker
        buf.put(0x00.toByte())

        val runs = NtfsLowLevel.parseDataRuns(buf, 0, 64, partitionStartLba = 2048L, sectorsPerCluster = 8)
        assertEquals(3, runs.size)
        assertEquals(100L, runs[0].startCluster)
        assertEquals(4L, runs[0].clusterCount)
        assertEquals(-1L, runs[1].startCluster)
        assertEquals(2L, runs[1].clusterCount)
        assertEquals(80L, runs[2].startCluster)
        assertEquals(3L, runs[2].clusterCount)
    }

    @Test
    fun testApplyFixupRejectsTruncatedUsaCount() {
        val rec = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
        rec.putInt(0, NtfsLowLevel.MFT_MAGIC_FILE)
        rec.putShort(4, 48)
        rec.putShort(6, 2) // Too small for 1024-byte record (needs 3)
        assertFalse(NtfsLowLevel.applyNtfsFixup(rec))
    }

    @Test
    fun testMountListNamedI30BitmapFilterAndInitializedSizeZeroFill() = runBlocking {
        // 4096-byte clusters (8 sectors of 512B), 1024-byte MFT records starting at cluster 4 (LBA 32)
        val dev = VirtualBlockDevice(sectorSize = 512, totalSectors = 2048)

        // 1. VBR at LBA 0
        val vbr = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN)
        vbr.position(3)
        vbr.put("NTFS    ".toByteArray(Charsets.US_ASCII))
        vbr.putShort(11, 512)
        vbr.put(13, 8.toByte()) // 4096B clusters
        vbr.putLong(40, 2048L)
        vbr.putLong(48, 4L) // $MFT at cluster 4
        vbr.put(64, (-10).toByte()) // 1024B MFT records
        vbr.putShort(510, 0xAA55.toShort())
        vbr.rewind()
        dev.writeSectors(0L, 1, vbr)

        // Helper to write a 1024B MFT record at index `recIndex` (4 records per cluster starting at cluster 4)
        suspend fun writeMftRecord(recIndex: Int, block: (ByteBuffer) -> Unit) {
            val rec = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
            rec.putInt(0, NtfsLowLevel.MFT_MAGIC_FILE)
            rec.putShort(20, 56) // first attr offset
            rec.putShort(22, 0x0001) // IN_USE
            block(rec)
            applyUsaFixupForWrite(rec)
            rec.rewind()
            val lba = 4L * 8L + (recIndex * 2L)
            dev.writeSectors(lba, 2, rec)
        }

        // Record 0 ($MFT): non-resident $DATA covering clusters 4..7 (16 records)
        writeMftRecord(0) { rec ->
            val runs = byteArrayOf(0x11, 4, 4, 0x00) // len=4 clusters, start LCN=4
            val end = putNonResidentAttr(rec, 56, 0x80, "", 16L * 1024L, 16L * 1024L, runs)
            rec.putInt(end, -1)
        }

        // Record 3 ($Volume): $VOLUME_NAME "NTFS_TEST"
        writeMftRecord(3) { rec ->
            val labelBytes = "NTFS_TEST".toByteArray(Charsets.UTF_16LE)
            val end = putResidentAttr(rec, 56, 0x60, "", labelBytes)
            rec.putInt(end, -1)
        }

        // Record 5 (Root directory): named "$I30" $INDEX_ROOT (empty leaf) + $INDEX_ALLOCATION (clusters 10..11) + $BITMAP (0x01 => only block 0 live, block 1 deleted!)
        writeMftRecord(5) { rec ->
            rec.putShort(22, 0x0003) // IN_USE | DIRECTORY
            // $INDEX_ROOT body: 16B root header + 16B node header + 16B end entry
            val irBody = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN)
            irBody.putInt(0, 0x30) // indexed attr type = FILE_NAME
            irBody.putInt(8, 4096) // index block size
            irBody.putInt(16, 16) // first entry offset relative to node header
            irBody.putInt(20, 32) // used size
            irBody.putInt(24, 32) // alloc size
            irBody.putInt(28, 1)  // large index flag (has $INDEX_ALLOCATION)
            irBody.putShort(40, 16) // end entry len
            irBody.putInt(44, 0x02) // LAST_ENTRY
            var off = putResidentAttr(rec, 56, 0x90, "\$I30", irBody.array())

            // $INDEX_ALLOCATION: 2 blocks (clusters 10 and 11)
            val iaRuns = byteArrayOf(0x11, 2, 10, 0x00)
            off = putNonResidentAttr(rec, off, 0xA0, "\$I30", 8192L, 8192L, iaRuns)

            // $BITMAP: bit 0 = 1 (cluster 10 live), bit 1 = 0 (cluster 11 deleted ghost!)
            off = putResidentAttr(rec, off, 0xB0, "\$I30", byteArrayOf(0x01))
            rec.putInt(off, -1)
        }

        // Record 6 ("hello.bin"): non-resident $DATA at cluster 12, realSize=500, initializedSize=100
        writeMftRecord(6) { rec ->
            val fnBody = buildFileNameBody(5L, "hello.bin", 500L, 0x20)
            var off = putResidentAttr(rec, 56, 0x30, "", fnBody)
            val dataRuns = byteArrayOf(0x11, 1, 12, 0x00) // cluster 12
            off = putNonResidentAttr(rec, off, 0x80, "", 500L, 100L, dataRuns)
            rec.putInt(off, -1)
        }

        // Record 7 (deleted ghost referenced only by unused INDX block 1)
        writeMftRecord(7) { rec ->
            rec.putShort(22, 0x0000) // NOT IN_USE
            rec.putInt(56, -1)
        }

        // INDX Block 0 at cluster 10 (LBA 80): contains live "hello.bin"
        // USA for 4096B block = 9 shorts (18B) at 48..65 -> entries start aligned at byte 72 (24 + 48)
        val indx0 = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        indx0.putInt(0, NtfsLowLevel.INDX_MAGIC)
        indx0.putInt(24, 48) // first entry offset relative to byte 24 => byte 72
        indx0.putInt(28, 4096 - 24)
        val pos0 = writeIndexEntry(indx0, 72, 6L, buildFileNameBody(5L, "hello.bin", 500L, 0x20))
        indx0.putShort(pos0 + 8, 16)
        indx0.putInt(pos0 + 12, 0x02) // LAST_ENTRY
        applyUsaFixupForWrite(indx0)
        indx0.rewind()
        dev.writeSectors(10L * 8L, 8, indx0)

        // INDX Block 1 at cluster 11 (LBA 88): stale deleted ghost "ghost.bin" (must be skipped via $BITMAP!)
        val indx1 = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
        indx1.putInt(0, NtfsLowLevel.INDX_MAGIC)
        indx1.putInt(24, 48)
        indx1.putInt(28, 4096 - 24)
        val pos1 = writeIndexEntry(indx1, 72, 7L, buildFileNameBody(5L, "ghost.bin", 123L, 0x20))
        indx1.putShort(pos1 + 8, 16)
        indx1.putInt(pos1 + 12, 0x02)
        applyUsaFixupForWrite(indx1)
        indx1.rewind()
        dev.writeSectors(11L * 8L, 8, indx1)

        // Data cluster 12 (LBA 96): fill all 500 bytes with 0xAB on disk; NTFS InitializedSize=100 must zero-fill bytes 100..499!
        val dataCluster = ByteBuffer.allocate(4096)
        for (i in 0 until 500) dataCluster.put(0xAB.toByte())
        dataCluster.rewind()
        dev.writeSectors(12L * 8L, 8, dataCluster)

        val fs = NtfsFileSystem()
        assertTrue(fs.mount(dev, 0L, 2048L))
        assertEquals("NTFS_TEST", fs.volumeLabel)
        assertEquals(4096, fs.clusterSizeBytes)

        val entries = fs.listEntries("/")
        assertEquals(1, entries.size)
        assertEquals("hello.bin", entries[0].name)
        assertEquals(500L, entries[0].sizeBytes)
        assertNull(fs.getEntry("/ghost.bin"))

        val readBuf = ByteBuffer.allocate(500)
        fs.openFile("/hello.bin").use { handle ->
            assertEquals(500, handle.read(0L, readBuf))
        }
        val expected = ByteArray(500) { idx -> if (idx < 100) 0xAB.toByte() else 0x00 }
        assertArrayEquals(expected, readBuf.array())

        fs.close()
    }
}
