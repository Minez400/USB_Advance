package org.usbadvance.core.vfs.ntfs

import org.usbadvance.core.vfs.model.ClusterExtent
import java.nio.ByteBuffer

/**
 * Low-level NTFS 3.1 binary parsers: VBR geometry, strict USA fixup, named/unnamed
 * attribute scanning, and bounded signed data-run decoding.
 */
internal object NtfsLowLevel {

    const val MFT_MAGIC_FILE = 0x454C4946 // "FILE"
    const val INDX_MAGIC = 0x58444E49     // "INDX"
    const val USA_SECTOR_STRIDE = 512
    const val WINDOWS_EPOCH_OFFSET_100NS = 116444736000000000L

    data class NtfsGeometry(
        val sectorSize: Int,
        val sectorsPerCluster: Int,
        val clusterSizeBytes: Int,
        val mftStartCluster: Long,
        val mftRecordSizeBytes: Int,
        val totalSpaceBytes: Long
    )

    data class AttrHeader(
        val type: Int,
        val offset: Int,
        val length: Int,
        val nonResident: Byte,
        val flags: Int,
        val name: String,
        val valueLength: Int,
        val valueOffset: Int,
        val dataRunsOffset: Int,
        val realSizeBytes: Long,
        val initializedSizeBytes: Long
    ) {
        val isCompressedOrEncrypted: Boolean
            get() = (flags and 0x4001) != 0
    }

    fun parseBootSector(vbrBuf: ByteBuffer, devSectorSize: Int, partitionSectorCount: Long): NtfsGeometry? {
        if (vbrBuf.capacity() < 512) return null
        if ((vbrBuf.getShort(510).toInt() and 0xFFFF) != 0xAA55) return null

        val oem = ByteArray(8)
        vbrBuf.position(3)
        vbrBuf.get(oem)
        if (!String(oem, Charsets.US_ASCII).startsWith("NTFS")) return null

        val bps = vbrBuf.getShort(11).toInt() and 0xFFFF
        if (bps != devSectorSize) return null

        // NTFS BPB_SecPerClus: 0x01..0x80 (unsigned 1..128 sectors, incl. 64 KB clusters);
        // 0xF4..0xFF (signed -12..-1 => 2^(-n) sectors per cluster).
        val spcSigned = vbrBuf.get(13).toInt()
        val spcUnsigned = spcSigned and 0xFF
        val computedSpc = when {
            spcUnsigned in 1..128 && (spcUnsigned and (spcUnsigned - 1)) == 0 -> spcUnsigned
            spcSigned in -12..-1 -> 1 shl (-spcSigned)
            else -> return null
        }

        val clusterBytesLong = bps.toLong() * computedSpc.toLong()
        if (clusterBytesLong !in 512L..(2L * 1024 * 1024)) return null
        val computedClusterBytes = clusterBytesLong.toInt()

        val startMftCluster = vbrBuf.getLong(48)
        if (startMftCluster < 0L) return null

        val mftClustersRaw = vbrBuf.get(64).toInt()
        val computedMftRecordSize = when {
            mftClustersRaw < 0 && -mftClustersRaw in 9..16 -> 1 shl (-mftClustersRaw)
            mftClustersRaw in 1..64 -> {
                val prod = mftClustersRaw.toLong() * computedClusterBytes.toLong()
                if (prod !in 512L..65536L) return null
                prod.toInt()
            }
            else -> return null
        }

        val totalSec = vbrBuf.getLong(40)
        val effectiveSec = if (totalSec in 1L..partitionSectorCount) totalSec else partitionSectorCount
        val totalSpace = if (effectiveSec <= Long.MAX_VALUE / bps.toLong()) effectiveSec * bps.toLong() else Long.MAX_VALUE

        return NtfsGeometry(
            sectorSize = bps,
            sectorsPerCluster = computedSpc,
            clusterSizeBytes = computedClusterBytes,
            mftStartCluster = startMftCluster,
            mftRecordSizeBytes = computedMftRecordSize,
            totalSpaceBytes = totalSpace
        )
    }

    /**
     * Strictly validates and applies the NTFS Update Sequence Array (USA) fixup across all 512-byte sectors.
     */
    fun applyNtfsFixup(buf: ByteBuffer): Boolean {
        val origPos = buf.position()
        return try {
            val expectedCount = (buf.capacity() / USA_SECTOR_STRIDE) + 1
            val fixupOffset = buf.getShort(4).toInt() and 0xFFFF
            val fixupCount = buf.getShort(6).toInt() and 0xFFFF
            if (fixupCount < expectedCount || fixupOffset < 24 || fixupOffset + (fixupCount * 2) > buf.capacity()) {
                return false
            }

            val signature = buf.getShort(fixupOffset)
            for (i in 1 until expectedCount) {
                val sectorEndPos = (i * USA_SECTOR_STRIDE) - 2
                if (sectorEndPos + 2 > buf.capacity()) return false
                if (buf.getShort(sectorEndPos) != signature) return false
                buf.putShort(sectorEndPos, buf.getShort(fixupOffset + (i * 2)))
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            buf.position(origPos)
        }
    }

    /**
     * Returns all matching attributes in an MFT record, filtering by [requiredName] when non-null
     * (e.g. `""` for unnamed `$DATA`, or `"$I30"` for directory `$INDEX_ROOT`/`$INDEX_ALLOCATION`/`$BITMAP`).
     */
    fun findAttributes(
        buf: ByteBuffer,
        targetType: Int,
        requiredName: String? = null
    ): List<AttrHeader> {
        if (buf.capacity() < 24) return emptyList()
        val firstAttrOffset = buf.getShort(20).toInt() and 0xFFFF
        var offset = firstAttrOffset
        val results = mutableListOf<AttrHeader>()

        while (offset >= firstAttrOffset && offset + 16 <= buf.capacity()) {
            val attrType = buf.getInt(offset)
            if (attrType == -1) break
            val attrLength = buf.getInt(offset + 4)
            if (attrLength < 16 || offset + attrLength > buf.capacity()) break

            val nonResident = buf.get(offset + 8)
            val nameLen = buf.get(offset + 9).toInt() and 0xFF
            val nameOff = buf.getShort(offset + 10).toInt() and 0xFFFF
            val flags = buf.getShort(offset + 12).toInt() and 0xFFFF

            if (attrType == targetType) {
                val attrName = if (nameLen > 0 && offset + nameOff + (nameLen * 2) <= offset + attrLength) {
                    val chars = CharArray(nameLen)
                    for (c in 0 until nameLen) {
                        chars[c] = buf.getChar(offset + nameOff + (c * 2))
                    }
                    String(chars)
                } else {
                    ""
                }

                if (requiredName == null || attrName == requiredName) {
                    if (nonResident == 0.toByte() && attrLength >= 24) {
                        val valLen = buf.getInt(offset + 16)
                        val valRelOff = buf.getShort(offset + 20).toInt() and 0xFFFF
                        if (valLen >= 0 && valRelOff + valLen <= attrLength) {
                            results.add(
                                AttrHeader(
                                    type = attrType,
                                    offset = offset,
                                    length = attrLength,
                                    nonResident = nonResident,
                                    flags = flags,
                                    name = attrName,
                                    valueLength = valLen,
                                    valueOffset = offset + valRelOff,
                                    dataRunsOffset = 0,
                                    realSizeBytes = valLen.toLong(),
                                    initializedSizeBytes = valLen.toLong()
                                )
                            )
                        }
                    } else if (nonResident == 1.toByte() && attrLength >= 64) {
                        val runsRelOff = buf.getShort(offset + 32).toInt() and 0xFFFF
                        val realSize = buf.getLong(offset + 48)
                        val initSize = buf.getLong(offset + 56)
                        if (runsRelOff in 64 until attrLength) {
                            results.add(
                                AttrHeader(
                                    type = attrType,
                                    offset = offset,
                                    length = attrLength,
                                    nonResident = nonResident,
                                    flags = flags,
                                    name = attrName,
                                    valueLength = 0,
                                    valueOffset = 0,
                                    dataRunsOffset = offset + runsRelOff,
                                    realSizeBytes = maxOf(0L, realSize),
                                    initializedSizeBytes = initSize.coerceIn(0L, maxOf(0L, realSize))
                                )
                            )
                        }
                    }
                }
            }
            offset += attrLength
        }
        return results
    }

    fun findAttribute(
        buf: ByteBuffer,
        targetType: Int,
        requiredName: String? = null
    ): AttrHeader? = findAttributes(buf, targetType, requiredName).firstOrNull()

    fun parseDataRuns(
        buf: ByteBuffer,
        startOffset: Int,
        endOffset: Int,
        partitionStartLba: Long,
        sectorsPerCluster: Int
    ): List<ClusterExtent> {
        val bound = minOf(endOffset, buf.capacity())
        if (startOffset < 0 || startOffset >= bound) return emptyList()
        val extents = mutableListOf<ClusterExtent>()
        var offset = startOffset
        var previousLcn = 0L

        while (offset < bound) {
            val header = buf.get(offset).toInt() and 0xFF
            if (header == 0) break
            offset++

            val lenBytes = header and 0x0F
            val offBytes = (header ushr 4) and 0x0F
            if (lenBytes !in 1..8 || offBytes > 8 || offset + lenBytes + offBytes > bound) break

            var runLength = 0L
            for (i in 0 until lenBytes) {
                runLength = runLength or ((buf.get(offset + i).toLong() and 0xFFL) shl (i * 8))
            }
            offset += lenBytes
            if (runLength <= 0L) break

            if (offBytes == 0) {
                extents.add(ClusterExtent(-1L, runLength, -1L))
                continue
            }

            var runOffsetDelta = 0L
            for (i in 0 until offBytes) {
                runOffsetDelta = runOffsetDelta or ((buf.get(offset + i).toLong() and 0xFFL) shl (i * 8))
            }
            // Note: on JVM, Long.shl masks shift count by 63; skip mask when offBytes == 8 (already signed 64-bit)
            if (offBytes < 8) {
                val signBit = 1L shl (offBytes * 8 - 1)
                if ((runOffsetDelta and signBit) != 0L) {
                    runOffsetDelta = runOffsetDelta or ((-1L) shl (offBytes * 8))
                }
            }
            offset += offBytes

            val currentLcn = previousLcn + runOffsetDelta
            if (currentLcn < 0L) break
            previousLcn = currentLcn

            val extentLba = partitionStartLba + (currentLcn * sectorsPerCluster)
            extents.add(ClusterExtent(currentLcn, runLength, extentLba))
        }
        return extents
    }
}
