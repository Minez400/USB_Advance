package org.usbadvance.core.partition.gpt

import kotlinx.coroutines.CancellationException
import org.usbadvance.core.partition.align.PartitionAligner
import org.usbadvance.core.partition.mbr.MbrEngine
import org.usbadvance.core.partition.mbr.MbrPartitionRecord
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.model.FilesystemType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32

/**
 * Engine for reading, validating, and writing GUID Partition Tables (GPT)
 * compliant with UEFI Specification 2.10 (including Backup GPT fallback and 4Kn support).
 */
class GptEngine {

    companion object {
        const val GPT_SIGNATURE = 0x5452415020494645L // "EFI PART" in Little Endian
        const val GPT_REVISION = 0x00010000 // 1.0
        const val HEADER_SIZE = 92
        const val PARTITION_ENTRY_SIZE = 128
        const val PARTITION_ENTRY_COUNT = 128
    }

    suspend fun readPartitions(blockDevice: IBlockDevice): List<GptPartitionEntry> {
        val sectorSize = blockDevice.sectorSize
        val totalSectors = blockDevice.totalSectors
        if (sectorSize < 512) return emptyList()
        val minEntriesSectors = ((PARTITION_ENTRY_COUNT * PARTITION_ENTRY_SIZE) + sectorSize - 1) / sectorSize
        if (totalSectors < (minEntriesSectors * 2 + 3)) return emptyList()

        // Try Primary GPT Header + Entry Array first; fall back to Backup GPT Header + Entry Array (UEFI 2.10 §5.3.2)
        val primary = tryReadFromHeaderLba(blockDevice, expectedMyLba = 1L)
        if (primary != null) return primary

        val backup = tryReadFromHeaderLba(blockDevice, expectedMyLba = totalSectors - 1L)
        return backup ?: emptyList()
    }

    private suspend fun tryReadFromHeaderLba(
        blockDevice: IBlockDevice,
        expectedMyLba: Long
    ): List<GptPartitionEntry>? {
        val sectorSize = blockDevice.sectorSize
        val totalSectors = blockDevice.totalSectors

        return try {
            val headerBuf = ByteBuffer.allocateDirect(sectorSize).order(ByteOrder.LITTLE_ENDIAN)
            blockDevice.readSectors(expectedMyLba, 1, headerBuf)
            headerBuf.flip()

            if (!isValidHeader(headerBuf, expectedMyLba)) {
                return null
            }

            val firstUsableLba = headerBuf.getLong(40)
            val lastUsableLba = headerBuf.getLong(48)
            val entriesLba = headerBuf.getLong(72)
            val numEntries = headerBuf.getInt(80)
            val entrySize = headerBuf.getInt(84)
            val expectedEntriesCrc32 = headerBuf.getInt(88)

            if (firstUsableLba <= 0L || lastUsableLba < firstUsableLba || lastUsableLba >= totalSectors) {
                return null
            }
            if (numEntries <= 0 || numEntries > 1024 || entrySize < PARTITION_ENTRY_SIZE || entrySize > 4096 ||
                entriesLba <= 0L || entriesLba >= totalSectors
            ) {
                return null
            }

            val totalEntriesBytes = numEntries.toLong() * entrySize
            val entriesSectorsLong = (totalEntriesBytes + sectorSize - 1) / sectorSize
            if (entriesSectorsLong <= 0 || entriesSectorsLong > Int.MAX_VALUE || entriesLba + entriesSectorsLong > totalSectors) {
                return null
            }
            val entriesSectors = entriesSectorsLong.toInt()

            val entriesBuf = ByteBuffer.allocateDirect(entriesSectors * sectorSize).order(ByteOrder.LITTLE_ENDIAN)
            blockDevice.readSectors(entriesLba, entriesSectors, entriesBuf)
            entriesBuf.flip()

            val arrayBytes = ByteArray(totalEntriesBytes.toInt())
            entriesBuf.duplicate().apply {
                position(0)
                get(arrayBytes)
            }
            val crc = CRC32()
            crc.update(arrayBytes)
            if (crc.value.toInt() != expectedEntriesCrc32) {
                return null
            }

            val partitions = mutableListOf<GptPartitionEntry>()
            for (i in 0 until numEntries) {
                entriesBuf.position(i * entrySize)
                val entry = GptPartitionEntry.parseFrom(entriesBuf)
                if (entry != null &&
                    entry.startingLba in firstUsableLba..lastUsableLba &&
                    entry.endingLba in entry.startingLba..lastUsableLba
                ) {
                    partitions.add(entry)
                }
            }
            partitions
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun isValidHeader(headerBuf: ByteBuffer, expectedMyLba: Long): Boolean {
        if (headerBuf.limit() < HEADER_SIZE) return false
        if (headerBuf.getLong(0) != GPT_SIGNATURE) return false
        if (headerBuf.getInt(8) != GPT_REVISION) return false

        val headerSize = headerBuf.getInt(12)
        if (headerSize < HEADER_SIZE || headerSize > headerBuf.limit()) return false
        if (headerBuf.getInt(20) != 0) return false // Reserved field must be 0
        if (headerBuf.getLong(24) != expectedMyLba) return false // MyLBA self-check

        val storedCrc32 = headerBuf.getInt(16)
        val headerBytes = ByteArray(headerSize)
        headerBuf.duplicate().apply {
            position(0)
            get(headerBytes)
        }
        headerBytes[16] = 0
        headerBytes[17] = 0
        headerBytes[18] = 0
        headerBytes[19] = 0

        val crc = CRC32()
        crc.update(headerBytes)
        return crc.value.toInt() == storedCrc32
    }

    suspend fun writeSinglePartitionGpt(
        blockDevice: IBlockDevice,
        fsType: FilesystemType,
        partitionName: String = "USB_DATA"
    ): GptPartitionEntry {
        val sectorSize = blockDevice.sectorSize
        require(sectorSize == 512 || sectorSize == 4096) { "Supported sector sizes: 512 or 4096 bytes" }
        val totalSectors = blockDevice.totalSectors

        val firstUsableLba = PartitionAligner.getFirstAlignedLba(sectorSize)
        val entriesSectors = (PARTITION_ENTRY_COUNT * PARTITION_ENTRY_SIZE) / sectorSize
        val lastUsableLba = totalSectors - entriesSectors - 2

        require(lastUsableLba > firstUsableLba) {
            "Insufficient drive capacity for GPT partition table layout. Total sectors: $totalSectors"
        }

        val diskGuid = UUID.randomUUID()
        val partitionGuid = UUID.randomUUID()
        val typeGuid = when (fsType) {
            FilesystemType.EXT4 -> GptPartitionEntry.LINUX_DATA_GUID
            else -> GptPartitionEntry.BASIC_DATA_GUID
        }

        val safeName = partitionName.take(35)
        val entry = GptPartitionEntry(
            typeGuid = typeGuid,
            uniqueGuid = partitionGuid,
            startingLba = firstUsableLba,
            endingLba = lastUsableLba,
            attributes = 0L,
            name = safeName
        )

        writeProtectiveMbr(blockDevice, totalSectors)

        val entriesSize = PARTITION_ENTRY_COUNT * PARTITION_ENTRY_SIZE
        val entriesBuffer = ByteBuffer.allocateDirect(entriesSize).order(ByteOrder.LITTLE_ENDIAN)
        entry.writeTo(entriesBuffer)
        entriesBuffer.clear()

        val crcCalculator = CRC32()
        val entriesBytes = ByteArray(entriesSize)
        entriesBuffer.get(entriesBytes)
        crcCalculator.update(entriesBytes)
        val entriesCrc32 = crcCalculator.value.toInt()
        entriesBuffer.clear()

        val primaryHeaderBuffer = createGptHeader(
            currentLba = 1L,
            backupLba = totalSectors - 1L,
            firstUsableLba = firstUsableLba,
            lastUsableLba = lastUsableLba,
            diskGuid = diskGuid,
            entriesLba = 2L,
            entriesCrc32 = entriesCrc32,
            sectorSize = sectorSize
        )
        blockDevice.writeSectors(1L, 1, primaryHeaderBuffer)
        blockDevice.writeSectors(2L, entriesSectors, entriesBuffer)

        val backupEntriesLba = totalSectors - entriesSectors - 1L
        entriesBuffer.clear()
        blockDevice.writeSectors(backupEntriesLba, entriesSectors, entriesBuffer)

        val backupHeaderBuffer = createGptHeader(
            currentLba = totalSectors - 1L,
            backupLba = 1L,
            firstUsableLba = firstUsableLba,
            lastUsableLba = lastUsableLba,
            diskGuid = diskGuid,
            entriesLba = backupEntriesLba,
            entriesCrc32 = entriesCrc32,
            sectorSize = sectorSize
        )
        blockDevice.writeSectors(totalSectors - 1L, 1, backupHeaderBuffer)

        blockDevice.sync()
        return entry
    }

    private suspend fun writeProtectiveMbr(blockDevice: IBlockDevice, totalSectors: Long) {
        val sectorSize = blockDevice.sectorSize
        val buffer = ByteBuffer.allocateDirect(sectorSize).order(ByteOrder.LITTLE_ENDIAN)

        buffer.position(MbrEngine.PARTITION_TABLE_OFFSET)
        val protectiveSize = if (totalSectors - 1 > 0xFFFFFFFFL) 0xFFFFFFFFL else (totalSectors - 1)
        val record = MbrPartitionRecord(
            bootable = false,
            typeByte = 0xEE.toByte(),
            startLba = 1L,
            sectorCount = protectiveSize
        )
        record.writeTo(buffer)

        buffer.position(MbrEngine.SIGNATURE_OFFSET)
        buffer.putShort(MbrEngine.MBR_SIGNATURE)

        // Reset position=0, limit=sectorSize (NOT flip(), which breaks 4Kn!)
        buffer.clear()
        blockDevice.writeSectors(0L, 1, buffer)
    }

    private fun createGptHeader(
        currentLba: Long,
        backupLba: Long,
        firstUsableLba: Long,
        lastUsableLba: Long,
        diskGuid: UUID,
        entriesLba: Long,
        entriesCrc32: Int,
        sectorSize: Int
    ): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(sectorSize).order(ByteOrder.LITTLE_ENDIAN)

        buffer.putLong(GPT_SIGNATURE)
        buffer.putInt(GPT_REVISION)
        buffer.putInt(HEADER_SIZE)
        buffer.putInt(0)
        buffer.putInt(0)
        buffer.putLong(currentLba)
        buffer.putLong(backupLba)
        buffer.putLong(firstUsableLba)
        buffer.putLong(lastUsableLba)

        GptPartitionEntry.writeUuid(buffer, diskGuid)

        buffer.putLong(entriesLba)
        buffer.putInt(PARTITION_ENTRY_COUNT)
        buffer.putInt(PARTITION_ENTRY_SIZE)
        buffer.putInt(entriesCrc32)

        val headerBytes = ByteArray(HEADER_SIZE)
        buffer.position(0)
        buffer.get(headerBytes)
        val crc = CRC32()
        crc.update(headerBytes)
        val headerCrc32 = crc.value.toInt()

        buffer.position(16)
        buffer.putInt(headerCrc32)

        buffer.clear()
        return buffer
    }
}
