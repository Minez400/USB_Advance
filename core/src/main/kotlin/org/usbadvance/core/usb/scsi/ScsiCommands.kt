package org.usbadvance.core.usb.scsi

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Builder and parser for SCSI Command Descriptor Blocks (CDBs)
 * conforming to SCSI Block Commands (SBC-3) and SCSI Primary Commands (SPC-4).
 */
object ScsiCommands {

    fun testUnitReady(): ByteArray = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x00, 0x00)

    fun requestSense(allocationLength: Int = 18): ByteArray {
        require(allocationLength in 0..255) { "REQUEST SENSE allocationLength must be in 0..255: $allocationLength" }
        return byteArrayOf(
            0x03, 0x00, 0x00, 0x00,
            allocationLength.toByte(),
            0x00
        )
    }

    fun readCapacity10(): ByteArray {
        return byteArrayOf(
            0x25, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
        )
    }

    fun readCapacity16(allocationLength: Int = 32): ByteArray {
        require(allocationLength >= 0) { "allocationLength must be non-negative: $allocationLength" }
        val cdb = ByteArray(16)
        cdb[0] = 0x9E.toByte()
        cdb[1] = 0x10.toByte()
        cdb[10] = ((allocationLength ushr 24) and 0xFF).toByte()
        cdb[11] = ((allocationLength ushr 16) and 0xFF).toByte()
        cdb[12] = ((allocationLength ushr 8) and 0xFF).toByte()
        cdb[13] = (allocationLength and 0xFF).toByte()
        return cdb
    }

    fun read10(lba: Long, sectorCount: Int): ByteArray = buildRw10Cdb(0x28, lba, sectorCount)

    fun write10(lba: Long, sectorCount: Int): ByteArray = buildRw10Cdb(0x2A, lba, sectorCount)

    fun read16(lba: Long, sectorCount: Int): ByteArray = buildRw16Cdb(0x88, lba, sectorCount)

    fun write16(lba: Long, sectorCount: Int): ByteArray = buildRw16Cdb(0x8A, lba, sectorCount)

    fun readForLba(lba: Long, sectorCount: Int): ByteArray {
        require(lba >= 0L) { "LBA cannot be negative: $lba" }
        require(sectorCount >= 0) { "sectorCount cannot be negative: $sectorCount" }
        val lastLba = if (sectorCount == 0) lba else lba + sectorCount.toLong() - 1L
        return if (lastLba in 0L..0xFFFFFFFFL && sectorCount <= 0xFFFF) {
            read10(lba, sectorCount)
        } else {
            read16(lba, sectorCount)
        }
    }

    fun writeForLba(lba: Long, sectorCount: Int): ByteArray {
        require(lba >= 0L) { "LBA cannot be negative: $lba" }
        require(sectorCount >= 0) { "sectorCount cannot be negative: $sectorCount" }
        val lastLba = if (sectorCount == 0) lba else lba + sectorCount.toLong() - 1L
        return if (lastLba in 0L..0xFFFFFFFFL && sectorCount <= 0xFFFF) {
            write10(lba, sectorCount)
        } else {
            write16(lba, sectorCount)
        }
    }

    private fun buildRw10Cdb(opcode: Int, lba: Long, sectorCount: Int): ByteArray {
        require(lba in 0L..0xFFFFFFFFL) { "LBA out of 32-bit range for CDB(10): $lba" }
        require(sectorCount in 0..0xFFFF) { "sectorCount out of 16-bit range for CDB(10): $sectorCount" }
        val cdb = ByteArray(10)
        cdb[0] = opcode.toByte()
        cdb[2] = ((lba ushr 24) and 0xFF).toByte()
        cdb[3] = ((lba ushr 16) and 0xFF).toByte()
        cdb[4] = ((lba ushr 8) and 0xFF).toByte()
        cdb[5] = (lba and 0xFF).toByte()
        cdb[7] = ((sectorCount ushr 8) and 0xFF).toByte()
        cdb[8] = (sectorCount and 0xFF).toByte()
        return cdb
    }

    private fun buildRw16Cdb(opcode: Int, lba: Long, sectorCount: Int): ByteArray {
        require(lba >= 0L) { "LBA cannot be negative: $lba" }
        require(sectorCount >= 0) { "sectorCount cannot be negative: $sectorCount" }
        val cdb = ByteArray(16)
        cdb[0] = opcode.toByte()
        for (i in 0 until 8) {
            cdb[2 + i] = ((lba ushr ((7 - i) * 8)) and 0xFF).toByte()
        }
        cdb[10] = ((sectorCount ushr 24) and 0xFF).toByte()
        cdb[11] = ((sectorCount ushr 16) and 0xFF).toByte()
        cdb[12] = ((sectorCount ushr 8) and 0xFF).toByte()
        cdb[13] = (sectorCount and 0xFF).toByte()
        return cdb
    }

    fun synchronizeCache10(): ByteArray {
        return byteArrayOf(
            0x35, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
        )
    }

    fun startStopUnit(start: Boolean = false, loadEject: Boolean = true): ByteArray {
        val cdb = ByteArray(6)
        cdb[0] = 0x1B.toByte()
        var param = 0
        if (loadEject) param = param or 0x02
        if (start) param = param or 0x01
        cdb[4] = param.toByte()
        return cdb
    }

    data class CapacityInfo(
        val totalSectors: Long,
        val sectorSize: Int
    )

    fun parseReadCapacity10Response(data: ByteArray): CapacityInfo {
        require(data.size >= 8) { "Insufficient payload length for ReadCapacity10" }
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val lastLba = buffer.int.toLong() and 0xFFFFFFFFL
        val sectorSize = buffer.int
        require(sectorSize > 0) { "Invalid SCSI sector size: $sectorSize" }
        return CapacityInfo(lastLba + 1L, sectorSize)
    }

    fun parseReadCapacity16Response(data: ByteArray): CapacityInfo {
        require(data.size >= 12) { "Insufficient payload length for ReadCapacity16" }
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val lastLba = buffer.long
        val sectorSize = buffer.int
        require(lastLba in 0L until Long.MAX_VALUE) { "Unsupported SCSI READ CAPACITY(16) lastLba: $lastLba" }
        require(sectorSize > 0) { "Invalid SCSI sector size: $sectorSize" }
        return CapacityInfo(lastLba + 1L, sectorSize)
    }
}
