package org.usbadvance.core.storage.model

import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow

/**
 * Formats [bytes] into human-readable units (B, KB, MB, GB, TB, PB, EB).
 */
fun formatByteSize(bytes: Long, decimals: Int = 1, zeroLabel: String = "0 B"): String {
    if (bytes <= 0L) return zeroLabel
    if (bytes < 1024L) return "$bytes B"
    val units = "KMGTPE"
    var exp = (ln(bytes.toDouble()) / ln(1024.0)).toInt().coerceIn(1, units.length)
    var value = bytes / 1024.0.pow(exp.toDouble())
    if (value >= 1023.95 && exp < units.length) {
        exp++
        value = bytes / 1024.0.pow(exp.toDouble())
    }
    return String.format(Locale.US, "%.${decimals}f %sB", value, units[exp - 1])
}

/**
 * Geometric and dimensional representation of a physical block storage unit.
 */
data class DiskGeometry(
    val sectorSize: Int,
    val totalSectors: Long,
    val capacityBytes: Long = computeCapacityBytes(totalSectors, sectorSize)
) {
    init {
        require(sectorSize > 0 && (sectorSize and (sectorSize - 1)) == 0) {
            "Sector size must be a power of 2 (e.g. 512, 4096). Found: $sectorSize"
        }
        require(totalSectors >= 0) {
            "Total sectors cannot be negative. Found: $totalSectors"
        }
    }

    fun getFormattedCapacity(): String = formatByteSize(capacityBytes, decimals = 2, zeroLabel = "--")

    companion object {
        fun computeCapacityBytes(totalSectors: Long, sectorSize: Int): Long {
            if (totalSectors <= 0L || sectorSize <= 0) return 0L
            return if (totalSectors <= Long.MAX_VALUE / sectorSize.toLong()) {
                totalSectors * sectorSize.toLong()
            } else {
                Long.MAX_VALUE
            }
        }
    }
}
