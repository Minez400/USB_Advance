package org.usbadvance.core.usb.bot

/**
 * Command Block Wrapper (CBW) per USB Mass Storage Class Bulk-Only Transport (BOT) specification.
 * Exactly 31 bytes in length.
 */
data class CommandBlockWrapper(
    val tag: Int,
    val dataTransferLength: Int,
    val directionIn: Boolean,
    val lun: Byte = 0,
    val cdb: ByteArray
) {
    init {
        require(cdb.size in 1..16) {
            "SCSI Command Descriptor Block (CDB) must be between 1 and 16 bytes. Current size: ${cdb.size}"
        }
    }

    fun serializeTo(target: ByteArray) {
        require(target.size >= CBW_LENGTH) { "Target array too small for CBW: ${target.size}" }
        // CBW_SIGNATURE = 0x43425355 ("USBC") in Little Endian
        target[0] = 0x55.toByte()
        target[1] = 0x53.toByte()
        target[2] = 0x42.toByte()
        target[3] = 0x43.toByte()
        // Tag (32-bit Little Endian)
        target[4] = (tag and 0xFF).toByte()
        target[5] = ((tag ushr 8) and 0xFF).toByte()
        target[6] = ((tag ushr 16) and 0xFF).toByte()
        target[7] = ((tag ushr 24) and 0xFF).toByte()
        // Data transfer length (32-bit Little Endian)
        target[8] = (dataTransferLength and 0xFF).toByte()
        target[9] = ((dataTransferLength ushr 8) and 0xFF).toByte()
        target[10] = ((dataTransferLength ushr 16) and 0xFF).toByte()
        target[11] = ((dataTransferLength ushr 24) and 0xFF).toByte()
        // Flags, LUN, CDB length
        target[12] = if (directionIn) 0x80.toByte() else 0x00.toByte()
        target[13] = lun
        target[14] = cdb.size.toByte()
        System.arraycopy(cdb, 0, target, 15, cdb.size)
        for (i in (15 + cdb.size) until CBW_LENGTH) {
            target[i] = 0.toByte()
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CommandBlockWrapper) return false
        return tag == other.tag &&
            dataTransferLength == other.dataTransferLength &&
            directionIn == other.directionIn &&
            lun == other.lun &&
            cdb.contentEquals(other.cdb)
    }

    override fun hashCode(): Int {
        var result = tag
        result = 31 * result + dataTransferLength
        result = 31 * result + directionIn.hashCode()
        result = 31 * result + lun.hashCode()
        result = 31 * result + cdb.contentHashCode()
        return result
    }

    companion object {
        const val CBW_SIGNATURE = 0x43425355 // "USBC" in ASCII Little Endian
        const val CBW_LENGTH = 31
    }
}
