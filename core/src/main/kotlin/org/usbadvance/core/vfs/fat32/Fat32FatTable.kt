package org.usbadvance.core.vfs.fat32

import org.usbadvance.core.storage.api.IBlockDevice
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Validated FAT32 BPB geometry, FSInfo persistence, and cached FAT1/FAT2 cluster table engine.
 */
internal class Fat32FatTable(
    val dev: IBlockDevice,
    val partitionStartLba: Long,
    val sectorSize: Int,
    val sectorsPerCluster: Int,
    val reservedSectors: Int,
    val numFats: Int,
    val activeFatIndex: Int,
    val fatMirroringEnabled: Boolean,
    val fatSizeSectors: Long,
    val rootCluster: Long,
    val fsInfoSectorOffset: Int,
    val fatStartLba: Long,
    val dataStartLba: Long,
    val dataClusters: Long,
    val maxValidCluster: Long,
    val initialVolumeLabel: String
) {
    companion object {
        const val EOC_THRESHOLD = 0x0FFFFFF8L
        const val EOC_MARKER = 0x0FFFFFFFL
        private const val FAT32_MAX_CLUSTERS = 0x0FFFFFF6L
        private const val FSINFO_LEAD_SIG = 0x41615252
        private const val FSINFO_STRUC_SIG = 0x61417272
        private const val FSINFO_TRAIL_SIG = 0xAA550000.toInt()

        suspend fun parseAndCreate(
            dev: IBlockDevice,
            startLba: Long,
            partitionSectorCount: Long
        ): Fat32FatTable? {
            val devSectorSize = dev.sectorSize
            if (startLba < 0L || startLba >= dev.totalSectors || partitionSectorCount <= 0L ||
                devSectorSize < 512 || (devSectorSize and (devSectorSize - 1)) != 0
            ) {
                return null
            }

            val bootBuf = ByteBuffer.allocate(devSectorSize).order(ByteOrder.LITTLE_ENDIAN)
            dev.readSectors(startLba, 1, bootBuf)
            val bootBytes = bootBuf.array()

            if (bootBytes[510] != 0x55.toByte() || bootBytes[511] != 0xAA.toByte()) return null

            val bpbBytesPerSec = bootBuf.getShort(11).toInt() and 0xFFFF
            if (bpbBytesPerSec != devSectorSize) return null

            val spc = bootBytes[13].toInt() and 0xFF
            if (spc == 0 || (spc and (spc - 1)) != 0) return null

            val rsvd = bootBuf.getShort(14).toInt() and 0xFFFF
            val fats = bootBytes[16].toInt() and 0xFF
            val rootEntryCount = bootBuf.getShort(17).toInt() and 0xFFFF
            val totSec16 = bootBuf.getShort(19).toInt() and 0xFFFF
            val fatSize16 = bootBuf.getShort(22).toInt() and 0xFFFF
            val totSec32 = bootBuf.getInt(32).toLong() and 0xFFFFFFFFL
            val fatSize32 = bootBuf.getInt(36).toLong() and 0xFFFFFFFFL
            val extFlags = bootBuf.getShort(40).toInt() and 0xFFFF
            val rootClus = bootBuf.getInt(44).toLong() and 0x0FFFFFFFL
            val fsInfoOffset = bootBuf.getShort(48).toInt() and 0xFFFF

            if (rsvd == 0 || fats !in 1..2 || rootEntryCount != 0 || fatSize16 != 0 ||
                fatSize32 == 0L || rootClus < 2L
            ) {
                return null
            }

            val bpbTotSec = if (totSec32 > 0L) totSec32 else totSec16.toLong()
            val effectiveSectors = if (bpbTotSec in 1L..partitionSectorCount) bpbTotSec else partitionSectorCount
            val totalDataOffset = rsvd.toLong() + fats.toLong() * fatSize32
            if (totalDataOffset >= effectiveSectors) return null

            val dataSectors = effectiveSectors - totalDataOffset
            val dataClusters = dataSectors / spc.toLong()
            val fatMaxEntries = (fatSize32 * bpbBytesPerSec.toLong()) / 4L
            val clusterLimit = minOf(2L + dataClusters, fatMaxEntries, FAT32_MAX_CLUSTERS)
            if (rootClus >= clusterLimit) return null

            val mirroringDisabled = (extFlags and 0x0080) != 0
            val activeFat = if (mirroringDisabled) (extFlags and 0x000F).coerceIn(0, fats - 1) else 0

            val labelBytes = ByteArray(11)
            System.arraycopy(bootBytes, 71, labelBytes, 0, 11)
            val bpbLabel = String(labelBytes, Charsets.US_ASCII).trim()
            val label = if (bpbLabel.isNotBlank() && !bpbLabel.equals("NO NAME", ignoreCase = true)) {
                bpbLabel
            } else {
                "FAT32 DRIVE"
            }

            val table = Fat32FatTable(
                dev = dev,
                partitionStartLba = startLba,
                sectorSize = bpbBytesPerSec,
                sectorsPerCluster = spc,
                reservedSectors = rsvd,
                numFats = fats,
                activeFatIndex = activeFat,
                fatMirroringEnabled = !mirroringDisabled,
                fatSizeSectors = fatSize32,
                rootCluster = rootClus,
                fsInfoSectorOffset = if (fsInfoOffset in 1 until rsvd) fsInfoOffset else -1,
                fatStartLba = startLba + rsvd,
                dataStartLba = startLba + totalDataOffset,
                dataClusters = dataClusters,
                maxValidCluster = clusterLimit,
                initialVolumeLabel = label
            )
            table.loadFsInfo()
            return table
        }
    }

    val clusterSizeBytes: Int = sectorSize * sectorsPerCluster
    val totalSpaceBytes: Long = dataClusters * clusterSizeBytes.toLong()

    private var cachedFatSectorIndex: Long = -1L
    private val cachedFatSector = ByteArray(sectorSize)
    private var cachedFatDirty: Boolean = false

    var lastAllocatedCluster: Long = 2L
        private set
    var freeClusterCount: Long = -1L // -1 = unknown (0xFFFFFFFF in FSInfo)
        private set
    private var fsInfoDirty: Boolean = false

    val estimatedFreeSpaceBytes: Long
        get() = if (freeClusterCount >= 0L) freeClusterCount * clusterSizeBytes.toLong() else totalSpaceBytes

    fun clusterToLba(cluster: Long): Long {
        if (cluster < 2L) return dataStartLba
        return dataStartLba + (cluster - 2L) * sectorsPerCluster.toLong()
    }

    private suspend fun loadFsInfo() {
        if (fsInfoSectorOffset <= 0) return
        try {
            val buf = ByteBuffer.allocate(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
            dev.readSectors(partitionStartLba + fsInfoSectorOffset, 1, buf)
            if (buf.getInt(0) == FSINFO_LEAD_SIG &&
                buf.getInt(484) == FSINFO_STRUC_SIG &&
                buf.getInt(508) == FSINFO_TRAIL_SIG
            ) {
                val freeCnt = buf.getInt(488).toLong() and 0xFFFFFFFFL
                val nxtFree = buf.getInt(492).toLong() and 0xFFFFFFFFL
                if (freeCnt <= dataClusters) {
                    freeClusterCount = freeCnt
                }
                if (nxtFree in 2L until maxValidCluster) {
                    lastAllocatedCluster = nxtFree
                }
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun loadFatSector(fatSectorIndex: Long) {
        if (cachedFatSectorIndex == fatSectorIndex) return
        flushDirtyFatSector()
        val activeFatLba = fatStartLba + (activeFatIndex.toLong() * fatSizeSectors) + fatSectorIndex
        val buf = ByteBuffer.wrap(cachedFatSector, 0, sectorSize)
        dev.readSectors(activeFatLba, 1, buf)
        cachedFatSectorIndex = fatSectorIndex
        cachedFatDirty = false
    }

    suspend fun flushDirtyFatSector() {
        if (!cachedFatDirty || cachedFatSectorIndex < 0L) return
        val buf = ByteBuffer.wrap(cachedFatSector, 0, sectorSize)
        if (fatMirroringEnabled) {
            for (f in 0 until numFats) {
                buf.position(0)
                dev.writeSectors(fatStartLba + (f.toLong() * fatSizeSectors) + cachedFatSectorIndex, 1, buf)
            }
        } else {
            buf.position(0)
            dev.writeSectors(fatStartLba + (activeFatIndex.toLong() * fatSizeSectors) + cachedFatSectorIndex, 1, buf)
        }
        cachedFatDirty = false
    }

    suspend fun flushAllMetadata() {
        flushDirtyFatSector()
        if (fsInfoDirty && fsInfoSectorOffset > 0) {
            val lba = partitionStartLba + fsInfoSectorOffset
            val buf = ByteBuffer.allocate(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
            dev.readSectors(lba, 1, buf)
            if (buf.getInt(0) == FSINFO_LEAD_SIG &&
                buf.getInt(484) == FSINFO_STRUC_SIG &&
                buf.getInt(508) == FSINFO_TRAIL_SIG
            ) {
                val persistedFree = if (freeClusterCount in 0L..dataClusters) freeClusterCount.toInt() else -1
                buf.putInt(488, persistedFree)
                buf.putInt(492, lastAllocatedCluster.toInt())
                buf.position(0)
                dev.writeSectors(lba, 1, buf)
            }
            fsInfoDirty = false
        }
    }

    suspend fun getNextCluster(cluster: Long): Long {
        if (cluster < 2L || cluster >= maxValidCluster) return EOC_THRESHOLD
        val fatByteOffset = cluster * 4L
        val fatSectorIdx = fatByteOffset / sectorSize
        if (fatSectorIdx !in 0L until fatSizeSectors) return EOC_THRESHOLD
        loadFatSector(fatSectorIdx)
        val off = (fatByteOffset % sectorSize).toInt()
        val entry = (cachedFatSector[off].toInt() and 0xFF) or
            ((cachedFatSector[off + 1].toInt() and 0xFF) shl 8) or
            ((cachedFatSector[off + 2].toInt() and 0xFF) shl 16) or
            ((cachedFatSector[off + 3].toInt() and 0xFF) shl 24)
        return entry.toLong() and 0x0FFFFFFFL
    }

    suspend fun setNextCluster(cluster: Long, next: Long) {
        if (cluster < 2L || cluster >= maxValidCluster) return
        val fatByteOffset = cluster * 4L
        val fatSectorIdx = fatByteOffset / sectorSize
        if (fatSectorIdx !in 0L until fatSizeSectors) return
        loadFatSector(fatSectorIdx)

        val off = (fatByteOffset % sectorSize).toInt()
        val oldVal = (cachedFatSector[off].toInt() and 0xFF) or
            ((cachedFatSector[off + 1].toInt() and 0xFF) shl 8) or
            ((cachedFatSector[off + 2].toInt() and 0xFF) shl 16) or
            ((cachedFatSector[off + 3].toInt() and 0xFF) shl 24)
        val wasFree = (oldVal and 0x0FFFFFFF) == 0
        val nowFree = (next.toInt() and 0x0FFFFFFF) == 0

        val newVal = (oldVal and 0xF0000000.toInt()) or (next.toInt() and 0x0FFFFFFF)
        cachedFatSector[off] = (newVal and 0xFF).toByte()
        cachedFatSector[off + 1] = ((newVal ushr 8) and 0xFF).toByte()
        cachedFatSector[off + 2] = ((newVal ushr 16) and 0xFF).toByte()
        cachedFatSector[off + 3] = ((newVal ushr 24) and 0xFF).toByte()
        cachedFatDirty = true

        if (freeClusterCount >= 0L) {
            if (wasFree && !nowFree) {
                freeClusterCount = maxOf(0L, freeClusterCount - 1L)
                fsInfoDirty = true
            } else if (!wasFree && nowFree) {
                freeClusterCount = minOf(dataClusters, freeClusterCount + 1L)
                fsInfoDirty = true
            }
        }
    }

    /**
     * Scans FAT sectors directly in memory (128 entries per 512B sector) to find the next free cluster.
     * Zeroes the cluster on disk ONLY when [zeroDataOnDisk] is true (directories or sparse gaps),
     * eliminating 2x write amplification on sequential file writes.
     */
    suspend fun allocateCluster(zeroDataOnDisk: Boolean, initialValue: Long = EOC_MARKER): Long {
        val start = lastAllocatedCluster.coerceIn(2L, maxValidCluster - 1L)
        val found = scanFreeRange(start, maxValidCluster) ?: scanFreeRange(2L, start)
            ?: throw IOException("Insufficient free space on FAT32 volume")

        if (zeroDataOnDisk) {
            val zeroBuf = ByteBuffer.allocateDirect(clusterSizeBytes)
            dev.writeSectors(clusterToLba(found), sectorsPerCluster, zeroBuf)
        }
        setNextCluster(found, initialValue)
        lastAllocatedCluster = if (found + 1L < maxValidCluster) found + 1L else 2L
        fsInfoDirty = true
        return found
    }

    private suspend fun scanFreeRange(fromCluster: Long, toExclusive: Long): Long? {
        val entriesPerSector = sectorSize / 4
        var c = fromCluster
        while (c < toExclusive) {
            val fatSectorIdx = (c * 4L) / sectorSize
            if (fatSectorIdx >= fatSizeSectors) break
            loadFatSector(fatSectorIdx)

            val startEntry = (c % entriesPerSector).toInt()
            val endClusterInSector = minOf(toExclusive, (fatSectorIdx + 1L) * entriesPerSector)
            val endEntry = (startEntry + (endClusterInSector - c)).toInt()

            for (idx in startEntry until endEntry) {
                val off = idx * 4
                val val28 = ((cachedFatSector[off].toInt() and 0xFF) or
                    ((cachedFatSector[off + 1].toInt() and 0xFF) shl 8) or
                    ((cachedFatSector[off + 2].toInt() and 0xFF) shl 16) or
                    ((cachedFatSector[off + 3].toInt() and 0x0F) shl 24))
                if (val28 == 0) {
                    return fatSectorIdx * entriesPerSector + idx
                }
            }
            c = endClusterInSector
        }
        return null
    }
}
