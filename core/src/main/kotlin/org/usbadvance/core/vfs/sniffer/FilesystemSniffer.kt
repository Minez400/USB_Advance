package org.usbadvance.core.vfs.sniffer

import kotlinx.coroutines.CancellationException
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.model.FilesystemType
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Non-destructive sniffer that detects filesystem formats by inspecting magic bytes,
 * Boot Records, and Superblocks at the partition level.
 */
class FilesystemSniffer {

    companion object {
        private val VALID_SECTOR_SIZES = setOf(512, 1024, 2048, 4096)
    }

    data class SniffResult(
        val type: FilesystemType,
        val volumeLabel: String? = null,
        val clusterSizeBytes: Int = 4096,
        val totalSectors: Long = 0L
    )

    suspend fun detectFilesystem(
        blockDevice: IBlockDevice,
        startLba: Long,
        sectorCount: Long
    ): SniffResult? {
        if (sectorCount <= 0L || startLba < 0L || startLba >= blockDevice.totalSectors) return null
        val sectorSize = blockDevice.sectorSize
        if (sectorSize < 512 || (sectorSize and (sectorSize - 1)) != 0) return null

        return try {
            val buffer = ByteBuffer.allocateDirect(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
            blockDevice.readSectors(startLba, 1, buffer)
            buffer.flip()
            if (buffer.limit() < 512) return null

            val hasBootSig = (buffer.getShort(510).toInt() and 0xFFFF) == 0xAA55

            // 1. exFAT ("EXFAT   " at offset 3 + 0xAA55 + MustBeZero bytes 11..63)
            if (hasBootSig && readAscii(buffer, 3, 8) == "EXFAT") {
                val mustBeZeroOk = (11 until 64).all { buffer.get(it) == 0.toByte() }
                if (mustBeZeroOk) {
                    val sectorShift = buffer.get(108).toInt() and 0xFF
                    val clusterShift = buffer.get(109).toInt() and 0xFF
                    val validGeometry = sectorShift in 9..12 && (sectorShift + clusterShift) <= 25
                    val vbrSectorSize = if (validGeometry) 1 shl sectorShift else sectorSize
                    val clusterSize = if (validGeometry) 1 shl (sectorShift + clusterShift) else 32768
                    val volumeLengthSectors = buffer.getLong(72)

                    var volumeLabel: String? = null
                    if (validGeometry && vbrSectorSize == sectorSize) {
                        volumeLabel = readExFatVolumeLabel(blockDevice, buffer, startLba, sectorCount, clusterShift, sectorSize)
                    }

                    return SniffResult(
                        type = FilesystemType.EXFAT,
                        volumeLabel = volumeLabel,
                        clusterSizeBytes = clusterSize,
                        totalSectors = if (volumeLengthSectors in 1..sectorCount) volumeLengthSectors else sectorCount
                    )
                }
            }

            // 2. NTFS ("NTFS    " at offset 3 + 0xAA55)
            if (hasBootSig && readAscii(buffer, 3, 8) == "NTFS") {
                val bps = buffer.getShort(11).toInt() and 0xFFFF
                val spcSigned = buffer.get(13).toInt()
                val spcUnsigned = spcSigned and 0xFF
                val spc = when {
                    spcUnsigned in 1..128 && (spcUnsigned and (spcUnsigned - 1)) == 0 -> spcUnsigned
                    spcSigned in -12..-1 -> 1 shl (-spcSigned)
                    else -> -1
                }
                val clusterSize = if (bps in VALID_SECTOR_SIZES && spc > 0 && bps.toLong() * spc <= 2L * 1024 * 1024) {
                    bps * spc
                } else {
                    4096
                }
                val totalNtfsSectors = buffer.getLong(40)
                return SniffResult(
                    type = FilesystemType.NTFS,
                    volumeLabel = null,
                    clusterSizeBytes = clusterSize,
                    totalSectors = if (totalNtfsSectors in 1..sectorCount) totalNtfsSectors else sectorCount
                )
            }

            // 3. FAT32 ("FAT32   " at offset 82 + 0xAA55)
            if (hasBootSig && readAscii(buffer, 82, 8).startsWith("FAT32")) {
                val bps = buffer.getShort(11).toInt() and 0xFFFF
                val spc = buffer.get(13).toInt() and 0xFF
                val clusterSize = if (bps in VALID_SECTOR_SIZES && spc > 0 && (spc and (spc - 1)) == 0) bps * spc else 4096
                val label = readAscii(buffer, 71, 11)
                val totalSec = buffer.getInt(32).toLong() and 0xFFFFFFFFL
                return SniffResult(
                    type = FilesystemType.FAT32,
                    volumeLabel = label.ifEmpty { null },
                    clusterSizeBytes = clusterSize,
                    totalSectors = if (totalSec in 1..sectorCount) totalSec else sectorCount
                )
            }

            // 4. FAT16/FAT12 ("FAT16   " or "FAT12   " at offset 54 + 0xAA55)
            if (hasBootSig) {
                val fat16Sig = readAscii(buffer, 54, 8)
                if (fat16Sig.startsWith("FAT16") || fat16Sig.startsWith("FAT12")) {
                    val bps = buffer.getShort(11).toInt() and 0xFFFF
                    val spc = buffer.get(13).toInt() and 0xFF
                    val clusterSize = if (bps in VALID_SECTOR_SIZES && spc > 0 && (spc and (spc - 1)) == 0) bps * spc else 2048
                    val label = readAscii(buffer, 43, 11)
                    val totalSec16 = buffer.getShort(19).toInt() and 0xFFFF
                    val totalSec = if (totalSec16 > 0) totalSec16.toLong() else buffer.getInt(32).toLong() and 0xFFFFFFFFL
                    return SniffResult(
                        type = FilesystemType.FAT16,
                        volumeLabel = label.ifEmpty { null },
                        clusterSizeBytes = clusterSize,
                        totalSectors = if (totalSec in 1..sectorCount) totalSec else sectorCount
                    )
                }
            }

            // 5. ext2/3/4 (Superblock at byte offset 1024 from partition start)
            val extLbaOffset = 1024L / sectorSize
            if (sectorCount > extLbaOffset && (startLba + extLbaOffset) < blockDevice.totalSectors) {
                val extBuffer = ByteBuffer.allocateDirect(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
                blockDevice.readSectors(startLba + extLbaOffset, 1, extBuffer)
                extBuffer.flip()

                val offsetInSector = 1024 % sectorSize
                if (extBuffer.limit() >= offsetInSector + 136) {
                    val extMagic = extBuffer.getShort(offsetInSector + 56).toInt() and 0xFFFF
                    if (extMagic == 0xEF53) {
                        val logBlockSize = extBuffer.getInt(offsetInSector + 24)
                        if (logBlockSize in 0..6) {
                            val blockSize = 1024 shl logBlockSize
                            val volumeName = readAscii(extBuffer, offsetInSector + 120, 16)
                            val blocksLo = extBuffer.getInt(offsetInSector + 4).toLong() and 0xFFFFFFFFL
                            val blocksHi = if (extBuffer.limit() >= offsetInSector + 340) {
                                extBuffer.getInt(offsetInSector + 336).toLong() and 0xFFFFFFFFL
                            } else 0L
                            val blocksCount = (blocksHi shl 32) or blocksLo
                            val totalSec = if (blocksCount > 0 && blocksCount <= Long.MAX_VALUE / blockSize) {
                                (blocksCount * blockSize) / sectorSize
                            } else sectorCount
                            return SniffResult(
                                type = FilesystemType.EXT4,
                                volumeLabel = volumeName.ifEmpty { null },
                                clusterSizeBytes = blockSize,
                                totalSectors = if (totalSec in 1..sectorCount) totalSec else sectorCount
                            )
                        }
                    }
                }
            }

            // 6. Strict generic FAT fallback (requires valid jumpBoot, media descriptor, and non-zero FAT size)
            if (hasBootSig) {
                val jmp = buffer.get(0).toInt() and 0xFF
                val media = buffer.get(21).toInt() and 0xFF
                val bps = buffer.getShort(11).toInt() and 0xFFFF
                val spc = buffer.get(13).toInt() and 0xFF
                val reserved = buffer.getShort(14).toInt() and 0xFFFF
                val fats = buffer.get(16).toInt() and 0xFF
                val fatSize16 = buffer.getShort(22).toInt() and 0xFFFF
                val fatSize32 = buffer.getInt(36).toLong() and 0xFFFFFFFFL
                val validJump = jmp == 0xEB || jmp == 0xE9
                val validMedia = media == 0xF0 || media >= 0xF8
                if (validJump && validMedia && bps in VALID_SECTOR_SIZES &&
                    spc > 0 && (spc and (spc - 1)) == 0 && reserved > 0 && fats in 1..2
                ) {
                    val rootEntries = buffer.getShort(17).toInt() and 0xFFFF
                    val totalSec16 = buffer.getShort(19).toInt() and 0xFFFF
                    val totalSec32 = buffer.getInt(32).toLong() and 0xFFFFFFFFL
                    if (rootEntries == 0 && totalSec16 == 0 && totalSec32 > 0 && fatSize16 == 0 && fatSize32 > 0) {
                        return SniffResult(
                            type = FilesystemType.FAT32,
                            volumeLabel = null,
                            clusterSizeBytes = bps * spc,
                            totalSectors = if (totalSec32 in 1..sectorCount) totalSec32 else sectorCount
                        )
                    } else if (rootEntries > 0 && fatSize16 > 0 && (totalSec16 > 0 || totalSec32 > 0)) {
                        return SniffResult(
                            type = FilesystemType.FAT16,
                            volumeLabel = null,
                            clusterSizeBytes = bps * spc,
                            totalSectors = sectorCount
                        )
                    }
                }
            }

            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun readExFatVolumeLabel(
        blockDevice: IBlockDevice,
        vbrBuffer: ByteBuffer,
        startLba: Long,
        sectorCount: Long,
        clusterShift: Int,
        sectorSize: Int
    ): String? {
        return try {
            val clusterHeapOffset = vbrBuffer.getInt(88).toLong() and 0xFFFFFFFFL
            val firstClusterOfRoot = vbrBuffer.getInt(96).toLong() and 0xFFFFFFFFL
            val sectorsPerCluster = 1L shl clusterShift
            if (clusterHeapOffset <= 0L || firstClusterOfRoot < 2L || sectorCount <= clusterHeapOffset) return null

            val clusterDelta = firstClusterOfRoot - 2L
            if (clusterDelta > (Long.MAX_VALUE - startLba - clusterHeapOffset) / sectorsPerCluster) return null
            val rootLba = startLba + clusterHeapOffset + (clusterDelta * sectorsPerCluster)
            if (rootLba !in 0L until blockDevice.totalSectors) return null

            val rootBuf = ByteBuffer.allocateDirect(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
            blockDevice.readSectors(rootLba, 1, rootBuf)
            rootBuf.flip()

            for (entryOffset in 0..(minOf(rootBuf.limit(), sectorSize) - 32) step 32) {
                val entryType = rootBuf.get(entryOffset).toInt() and 0xFF
                if (entryType == 0x00) break
                if (entryType == 0x83) {
                    val charCount = rootBuf.get(entryOffset + 1).toInt() and 0xFF
                    if (charCount in 1..11) {
                        val labelChars = CharArray(charCount)
                        for (c in 0 until charCount) {
                            labelChars[c] = rootBuf.getChar(entryOffset + 2 + (c * 2))
                        }
                        return String(labelChars).trim().ifEmpty { null }
                    }
                    break
                }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun readAscii(buffer: ByteBuffer, offset: Int, length: Int): String {
        if (buffer.limit() < offset + length) return ""
        val bytes = ByteArray(length)
        val originalPos = buffer.position()
        buffer.position(offset)
        buffer.get(bytes)
        buffer.position(originalPos)
        return String(bytes, Charsets.US_ASCII).substringBefore('\u0000').trim()
    }
}
