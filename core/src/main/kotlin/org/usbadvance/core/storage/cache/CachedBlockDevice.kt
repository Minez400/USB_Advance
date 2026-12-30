package org.usbadvance.core.storage.cache

import org.usbadvance.core.storage.api.IBlockDevice
import java.nio.ByteBuffer
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe LRU Block Sector Cache wrapping an [IBlockDevice].
 * - Uses write-generation fencing to prevent concurrent read/write stale-data poisoning.
 * - Bypasses cache insertion on large sequential bulk reads (> 16 sectors) to avoid GC churn and LRU thrashing.
 * - Caps cache footprint by byte budget (safe on both 512B and 4Kn media).
 */
class CachedBlockDevice(
    private val delegate: IBlockDevice,
    maxCachedSectors: Int = 4096
) : IBlockDevice by delegate {

    companion object {
        private const val MAX_CACHE_BYTES = 2 * 1024 * 1024 // 2 MiB hard ceiling
        private const val MAX_CACHEABLE_READ_SECTORS = 16 // Cache metadata reads; bypass large sequential streaming
    }

    private val effectiveMaxSectors: Int = minOf(
        maxOf(1, maxCachedSectors),
        maxOf(1, MAX_CACHE_BYTES / maxOf(512, delegate.sectorSize))
    )

    private val cacheLock = Any()
    private val writeGeneration = AtomicLong(0L)

    private val sectorCache = object : LinkedHashMap<Long, ByteArray>(
        ((effectiveMaxSectors / 0.75f).toInt() + 1),
        0.75f,
        true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean {
            return size > effectiveMaxSectors
        }
    }

    private val cacheHitsCounter = AtomicLong(0L)
    private val cacheMissesCounter = AtomicLong(0L)

    val cacheHits: Long get() = cacheHitsCounter.get()
    val cacheMisses: Long get() = cacheMissesCounter.get()

    override suspend fun readSectors(lba: Long, count: Int, destination: ByteBuffer) {
        if (count <= 0) return
        require(lba >= 0L) { "LBA cannot be negative: $lba" }

        val sectorSize = delegate.sectorSize
        val totalBytesLong = count.toLong() * sectorSize.toLong()
        require(totalBytesLong <= Int.MAX_VALUE && destination.remaining().toLong() >= totalBytesLong) {
            "Insufficient destination buffer remaining (${destination.remaining()}) for $count sectors ($totalBytesLong bytes)"
        }
        val totalBytes = totalBytesLong.toInt()

        // Fast path: check if entire requested range is cached
        val cachedSlices: Array<ByteArray?>? = if (count <= MAX_CACHEABLE_READ_SECTORS) {
            synchronized(cacheLock) {
                val slices = arrayOfNulls<ByteArray>(count)
                for (i in 0 until count) {
                    val entry = sectorCache[lba + i] ?: return@synchronized null
                    slices[i] = entry
                }
                cacheHitsCounter.addAndGet(count.toLong())
                slices
            }
        } else {
            null
        }

        if (cachedSlices != null) {
            for (slice in cachedSlices) {
                destination.put(slice!!)
            }
            return
        }

        // Snapshot write generation BEFORE physical read to detect concurrent write/erase races
        val genBefore = writeGeneration.get()
        val startPos = destination.position()
        delegate.readSectors(lba, count, destination)
        val endPos = destination.position()

        cacheMissesCounter.addAndGet(count.toLong())

        // Populate cache ONLY for small metadata reads AND only if no concurrent write invalidated the window
        if (count <= MAX_CACHEABLE_READ_SECTORS && endPos - startPos >= totalBytes) {
            val duplicate = destination.duplicate()
            duplicate.position(startPos)
            duplicate.limit(startPos + totalBytes)

            val rawData = ByteArray(totalBytes)
            duplicate.get(rawData)

            synchronized(cacheLock) {
                if (writeGeneration.get() == genBefore) {
                    for (i in 0 until count) {
                        sectorCache[lba + i] = rawData.copyOfRange(i * sectorSize, (i + 1) * sectorSize)
                    }
                }
            }
        }
    }

    override suspend fun writeSectors(lba: Long, count: Int, source: ByteBuffer) {
        if (count > 0) {
            invalidateRange(lba, count)
        }
        try {
            delegate.writeSectors(lba, count, source)
        } finally {
            if (count > 0) {
                invalidateRange(lba, count)
            }
        }
    }

    override suspend fun eraseSectors(lba: Long, count: Int) {
        if (count > 0) {
            invalidateRange(lba, count)
        }
        try {
            delegate.eraseSectors(lba, count)
        } finally {
            if (count > 0) {
                invalidateRange(lba, count)
            }
        }
    }

    private fun invalidateRange(lba: Long, count: Int) {
        synchronized(cacheLock) {
            writeGeneration.incrementAndGet()
            if (count >= sectorCache.size) {
                sectorCache.clear()
            } else {
                for (i in 0 until count) {
                    sectorCache.remove(lba + i)
                }
            }
        }
    }

    override suspend fun sync() {
        delegate.sync()
    }

    override suspend fun eject(): Boolean {
        clearCache()
        return delegate.eject()
    }

    fun clearCache() {
        synchronized(cacheLock) {
            writeGeneration.incrementAndGet()
            sectorCache.clear()
        }
    }

    override fun close() {
        clearCache()
        delegate.close()
    }
}
