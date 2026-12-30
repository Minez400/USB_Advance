package org.usbadvance.core.partition

import kotlinx.coroutines.CancellationException
import org.usbadvance.core.partition.gpt.GptEngine
import org.usbadvance.core.partition.mbr.MbrEngine
import org.usbadvance.core.partition.mbr.MbrPartitionRecord
import org.usbadvance.core.storage.api.GenericPartition
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.api.IPartition
import org.usbadvance.core.storage.model.DiskGeometry
import org.usbadvance.core.storage.model.PartitionTableType
import org.usbadvance.core.vfs.sniffer.FilesystemSniffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * High-level partition scanner that checks GPT and MBR (including EBR logical chains)
 * BEFORE falling back to RAW superfloppy detection so stale LBA 2 ext4 superblocks never mask real partition tables.
 */
class PartitionScanner(
    private val mbrEngine: MbrEngine = MbrEngine(),
    private val gptEngine: GptEngine = GptEngine(),
    private val fsSniffer: FilesystemSniffer = FilesystemSniffer()
) {
    companion object {
        private val EXTENDED_MBR_TYPES = setOf(0x05, 0x0F, 0x85)
        private const val MAX_EBR_CHAIN_DEPTH = 64
    }

    suspend fun scanPartitions(blockDevice: IBlockDevice): List<IPartition> {
        val totalSectors = blockDevice.totalSectors
        if (totalSectors <= 0L) return emptyList()

        return try {
            // 1. Inspect MBR at LBA 0 first (MbrEngine already rejects exFAT/NTFS/FAT VBRs at LBA 0)
            val mbrRecords = mbrEngine.readPartitions(blockDevice)
            val isGptProtective = mbrRecords.any { (it.typeByte.toInt() and 0xFF) == 0xEE }

            if (isGptProtective) {
                val gptPartitions = scanGptPartitions(blockDevice, totalSectors)
                if (gptPartitions.isNotEmpty()) return gptPartitions
                // Protective MBR present with no valid GPT entries: do NOT report 0xEE or fall through to fake superfloppy
                return emptyList()
            }

            // 2. Scan primary MBR partitions + any Extended Boot Record (EBR) logical partitions
            val mbrPartitions = scanMbrPartitions(blockDevice, mbrRecords, totalSectors)
            if (mbrPartitions.isNotEmpty()) return mbrPartitions

            // 3. Fallback: RAW superfloppy (unpartitioned volume starting directly at LBA 0)
            val superfloppySniff = fsSniffer.detectFilesystem(blockDevice, 0L, totalSectors)
            if (superfloppySniff != null) {
                return listOf(
                    GenericPartition(
                        index = 0,
                        startLba = 0L,
                        sectorCount = totalSectors,
                        sizeBytes = blockDevice.capacityBytes,
                        partitionTableType = PartitionTableType.RAW_SUPERFLOPPY,
                        filesystem = superfloppySniff.type,
                        label = superfloppySniff.volumeLabel
                    )
                )
            }

            emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun scanGptPartitions(
        blockDevice: IBlockDevice,
        totalSectors: Long
    ): List<IPartition> {
        val detected = mutableListOf<IPartition>()
        val gptEntries = gptEngine.readPartitions(blockDevice)
        for ((index, entry) in gptEntries.withIndex()) {
            val startLba = entry.startingLba
            if (startLba <= 0L || startLba >= totalSectors || entry.endingLba < startLba) continue

            val rawCount = (entry.endingLba - startLba) + 1L
            val sectorCount = minOf(rawCount, totalSectors - startLba)
            val sniffResult = fsSniffer.detectFilesystem(blockDevice, startLba, sectorCount)

            detected.add(
                GenericPartition(
                    index = index + 1,
                    startLba = startLba,
                    sectorCount = sectorCount,
                    sizeBytes = DiskGeometry.computeCapacityBytes(sectorCount, blockDevice.sectorSize),
                    partitionTableType = PartitionTableType.GPT,
                    typeGuid = entry.typeGuid.toString(),
                    uuid = entry.uniqueGuid.toString(),
                    filesystem = sniffResult?.type ?: entry.toFilesystemType(),
                    label = sniffResult?.volumeLabel ?: entry.name.ifEmpty { null },
                    isBootable = false
                )
            )
        }
        return detected
    }

    private suspend fun scanMbrPartitions(
        blockDevice: IBlockDevice,
        mbrRecords: List<MbrPartitionRecord>,
        totalSectors: Long
    ): List<IPartition> {
        val detected = mutableListOf<IPartition>()
        var nextIndex = 1

        for (record in mbrRecords) {
            val type = record.typeByte.toInt() and 0xFF
            if (type == 0x00 || type == 0xEE) continue
            if (record.startLba !in 1L until totalSectors || record.sectorCount <= 0L) continue

            if (type in EXTENDED_MBR_TYPES) {
                nextIndex = scanEbrLogicalChain(blockDevice, record.startLba, totalSectors, detected, nextIndex)
                continue
            }

            val startLba = record.startLba
            val sectorCount = minOf(record.sectorCount, totalSectors - startLba)
            val sniffResult = fsSniffer.detectFilesystem(blockDevice, startLba, sectorCount)

            detected.add(
                GenericPartition(
                    index = nextIndex++,
                    startLba = startLba,
                    sectorCount = sectorCount,
                    sizeBytes = DiskGeometry.computeCapacityBytes(sectorCount, blockDevice.sectorSize),
                    partitionTableType = PartitionTableType.MBR,
                    mbrType = record.typeByte,
                    filesystem = sniffResult?.type ?: record.toFilesystemType(),
                    label = sniffResult?.volumeLabel,
                    isBootable = record.bootable
                )
            )
        }

        return detected
    }

    private suspend fun scanEbrLogicalChain(
        blockDevice: IBlockDevice,
        extendedBaseLba: Long,
        totalSectors: Long,
        detected: MutableList<IPartition>,
        startIndex: Int
    ): Int {
        if (blockDevice.sectorSize < 512) return startIndex
        val buf = ByteBuffer.allocateDirect(blockDevice.sectorSize).order(ByteOrder.LITTLE_ENDIAN)
        val visited = HashSet<Long>()
        var currentEbrLba = extendedBaseLba
        var nextIndex = startIndex

        while (visited.size < MAX_EBR_CHAIN_DEPTH && currentEbrLba in 1L until totalSectors && visited.add(currentEbrLba)) {
            buf.clear()
            blockDevice.readSectors(currentEbrLba, 1, buf)
            buf.flip()
            if (buf.limit() < 512 || buf.getShort(MbrEngine.SIGNATURE_OFFSET) != MbrEngine.MBR_SIGNATURE) break

            buf.position(MbrEngine.PARTITION_TABLE_OFFSET)
            val logicalRec = MbrPartitionRecord.parseFrom(buf)
            buf.position(MbrEngine.PARTITION_TABLE_OFFSET + 16)
            val nextLinkRec = MbrPartitionRecord.parseFrom(buf)

            if (logicalRec != null) {
                val logicalType = logicalRec.typeByte.toInt() and 0xFF
                val logicalStart = currentEbrLba + logicalRec.startLba
                if (logicalType !in EXTENDED_MBR_TYPES && logicalType != 0xEE &&
                    logicalStart in 1L until totalSectors && logicalRec.sectorCount > 0L
                ) {
                    val sectorCount = minOf(logicalRec.sectorCount, totalSectors - logicalStart)
                    val sniffResult = fsSniffer.detectFilesystem(blockDevice, logicalStart, sectorCount)
                    detected.add(
                        GenericPartition(
                            index = nextIndex++,
                            startLba = logicalStart,
                            sectorCount = sectorCount,
                            sizeBytes = DiskGeometry.computeCapacityBytes(sectorCount, blockDevice.sectorSize),
                            partitionTableType = PartitionTableType.MBR,
                            mbrType = logicalRec.typeByte,
                            filesystem = sniffResult?.type ?: logicalRec.toFilesystemType(),
                            label = sniffResult?.volumeLabel,
                            isBootable = logicalRec.bootable
                        )
                    )
                }
            }

            if (nextLinkRec == null || (nextLinkRec.typeByte.toInt() and 0xFF) !in EXTENDED_MBR_TYPES) {
                break
            }
            currentEbrLba = extendedBaseLba + nextLinkRec.startLba
        }
        return nextIndex
    }
}
