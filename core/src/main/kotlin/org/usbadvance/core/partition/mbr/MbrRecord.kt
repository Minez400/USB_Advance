package org.usbadvance.core.partition.mbr

import org.usbadvance.core.storage.model.FilesystemType
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 16-byte partition record entry in the Master Boot Record (MBR) partition table.
 */
data class MbrPartitionRecord(
    val bootable: Boolean,
    val typeByte: Byte,
    val startLba: Long,
    val sectorCount: Long
) {
    fun toFilesystemType(): FilesystemType? {
        return when (typeByte.toInt() and 0xFF) {
            0x04, 0x06, 0x0E -> FilesystemType.FAT16
            0x0B, 0x0C -> FilesystemType.FAT32
            0x07 -> FilesystemType.EXFAT // Disambiguated via VBR inspection (exFAT vs NTFS)
            0x83 -> FilesystemType.EXT4
            else -> null
        }
    }

    fun writeTo(buffer: ByteBuffer) {
        val originalOrder = buffer.order()
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        try {
            buffer.put(if (bootable) 0x80.toByte() else 0x00.toByte())

            // CHS Start (Head, Sector|CylHi, CylLo):
            // - UEFI 2.10 Table 5-4 mandates (0x00, 0x02, 0x00) for GPT Protective MBR (startLba == 1, type 0xEE)
            // - For LBA 2048 on 255H/63S geometry: Head=32 (0x20), Sector=33 (0x21), Cyl=0 (0x00)
            // - Otherwise standard saturated LBA CHS tuple (0xFE, 0xFF, 0xFF)
            val unsignedType = typeByte.toInt() and 0xFF
            when {
                unsignedType == 0xEE && startLba == 1L -> {
                    buffer.put(0x00.toByte())
                    buffer.put(0x02.toByte())
                    buffer.put(0x00.toByte())
                }
                startLba == 2048L -> {
                    buffer.put(0x20.toByte())
                    buffer.put(0x21.toByte())
                    buffer.put(0x00.toByte())
                }
                else -> {
                    buffer.put(0xFE.toByte())
                    buffer.put(0xFF.toByte())
                    buffer.put(0xFF.toByte())
                }
            }

            buffer.put(typeByte)

            // CHS End (saturated LBA tuple)
            buffer.put(0xFE.toByte())
            buffer.put(0xFF.toByte())
            buffer.put(0xFF.toByte())

            buffer.putInt(startLba.toInt())
            buffer.putInt(sectorCount.toInt())
        } finally {
            buffer.order(originalOrder)
        }
    }

    companion object {
        fun parseFrom(buffer: ByteBuffer): MbrPartitionRecord? {
            val originalOrder = buffer.order()
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            try {
                val status = buffer.get().toInt() and 0xFF
                buffer.get()
                buffer.get()
                buffer.get()

                val type = buffer.get()

                buffer.get()
                buffer.get()
                buffer.get()

                val startLba = buffer.getInt().toLong() and 0xFFFFFFFFL
                val sectorCount = buffer.getInt().toLong() and 0xFFFFFFFFL

                if (type.toInt() == 0x00 || sectorCount == 0L) {
                    return null
                }

                return MbrPartitionRecord(
                    bootable = (status == 0x80),
                    typeByte = type,
                    startLba = startLba,
                    sectorCount = sectorCount
                )
            } finally {
                buffer.order(originalOrder)
            }
        }

        fun getTypeByteFor(fsType: FilesystemType): Byte {
            return when (fsType) {
                FilesystemType.FAT16 -> 0x06.toByte()
                FilesystemType.FAT32 -> 0x0C.toByte()
                FilesystemType.EXFAT -> 0x07.toByte()
                FilesystemType.EXT4 -> 0x83.toByte()
                FilesystemType.NTFS -> 0x07.toByte()
            }
        }
    }
}
