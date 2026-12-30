package org.usbadvance.core.storage.cache

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.usbadvance.core.partition.test.VirtualBlockDevice
import java.nio.ByteBuffer

class CachedBlockDeviceTest {

    @Test
    fun testCacheHitInvalidationSequentialBypassAndEject() = runBlocking {
        val virtualDev = VirtualBlockDevice(sectorSize = 512, totalSectors = 200)
        val cachedDev = CachedBlockDevice(virtualDev, maxCachedSectors = 16)

        val writeBuf = ByteBuffer.allocate(512)
        for (i in 0 until 512) {
            writeBuf.put((i % 100).toByte())
        }
        writeBuf.flip()
        virtualDev.writeSectors(5L, 1, writeBuf)

        // Read 1: Cache Miss
        val readBuf1 = ByteBuffer.allocate(512)
        cachedDev.readSectors(5L, 1, readBuf1)
        assertEquals(1L, cachedDev.cacheMisses)
        assertEquals(0L, cachedDev.cacheHits)
        assertArrayEquals(writeBuf.array(), readBuf1.array())

        // Read 2: Cache Hit
        val readBuf2 = ByteBuffer.allocate(512)
        cachedDev.readSectors(5L, 1, readBuf2)
        assertEquals(1L, cachedDev.cacheMisses)
        assertEquals(1L, cachedDev.cacheHits)
        assertArrayEquals(writeBuf.array(), readBuf2.array())

        // Large sequential read (> 16 sectors) must bypass cache without evicting hot LBA 5!
        val bigRead = ByteBuffer.allocate(32 * 512)
        cachedDev.readSectors(50L, 32, bigRead)

        val readBufHot = ByteBuffer.allocate(512)
        cachedDev.readSectors(5L, 1, readBufHot)
        assertEquals(2L, cachedDev.cacheHits)

        // Overwrite LBA 5 with new pattern -> invalidates cached sector
        val newPattern = ByteBuffer.allocate(512)
        for (i in 0 until 512) {
            newPattern.put(0x7F.toByte())
        }
        newPattern.flip()
        cachedDev.writeSectors(5L, 1, newPattern)

        val readBuf3 = ByteBuffer.allocate(512)
        cachedDev.readSectors(5L, 1, readBuf3)
        assertArrayEquals(newPattern.array(), readBuf3.array())

        // eject() must clear cache
        cachedDev.eject()
        val hitsBefore = cachedDev.cacheHits
        val readBuf4 = ByteBuffer.allocate(512)
        cachedDev.readSectors(5L, 1, readBuf4)
        assertEquals(hitsBefore, cachedDev.cacheHits)
    }
}
