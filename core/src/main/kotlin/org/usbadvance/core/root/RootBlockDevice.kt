package org.usbadvance.core.root

import com.topjohnwu.superuser.io.SuFile
import com.topjohnwu.superuser.io.SuRandomAccessFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.usbadvance.core.storage.api.IBlockDevice
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Root-backed [IBlockDevice] hardened with strict canonical path validation to prevent
 * touching internal UFS, eMMC, NVMe, or dm-verity Android system partitions.
 */
class RootBlockDevice(
    private val blockDevicePath: String,
    override val sectorSize: Int = 512,
    override val totalSectors: Long
) : IBlockDevice {

    companion object {
        private val FORBIDDEN_SUBSTRINGS = listOf(
            "bootdevice", "userdata", "system", "vendor", "super",
            "metadata", "persist", "mmcblk0", "zram", "loop", "by-name", "nvme", "dm-"
        )
        // Modern Android internal UFS LUNs occupy /dev/block/sda..sdf; only explicitly removable sd[g-z] or mmcblk1+ are safe
        private val INTERNAL_UFS_REGEX = Regex("^/dev/block/sd[a-f][0-9]*$")
        private val ALLOWED_EXTERNAL_REGEX = Regex("^/dev/block/(sd[g-z][0-9]*|mmcblk[1-9][0-9]*(p[0-9]+)?)$")

        internal fun validateSafeBlockPath(
            rawPath: String,
            canonicalResolver: (String) -> String = { File(it).canonicalPath }
        ): String {
            require('\u0000' !in rawPath) { "Path contains NUL byte" }
            val canonical = try {
                canonicalResolver(rawPath)
            } catch (_: Exception) {
                rawPath
            }
            val normalized = canonical.lowercase()
            if (FORBIDDEN_SUBSTRINGS.any { normalized.contains(it) } ||
                INTERNAL_UFS_REGEX.matches(normalized) ||
                !ALLOWED_EXTERNAL_REGEX.matches(normalized)
            ) {
                throw SecurityException(
                    "ACCESS BLOCKED: Refusing to open non-removable or system block node: $rawPath (resolved: $canonical)"
                )
            }
            return canonical
        }
    }

    private val ioLock = Any()
    private val validatedPath: String = validateSafeBlockPath(blockDevicePath)
    private var suRaf: SuRandomAccessFile? = null
    @Volatile
    private var closed = false

    init {
        require(sectorSize > 0 && (sectorSize and (sectorSize - 1)) == 0) {
            "Invalid sectorSize: $sectorSize"
        }
        require(totalSectors > 0L) { "Invalid totalSectors: $totalSectors" }
    }

    private fun requireOpenRafLocked(): SuRandomAccessFile {
        if (closed) throw IOException("RootBlockDevice is closed")
        return suRaf ?: SuRandomAccessFile.open(SuFile(validatedPath), "rws").also { suRaf = it }
    }

    override suspend fun readSectors(lba: Long, count: Int, destination: ByteBuffer): Unit = withContext(Dispatchers.IO) {
        if (count <= 0) return@withContext
        require(lba >= 0L && lba <= totalSectors - count.toLong()) { "LBA range out of bounds: $lba + $count" }
        val totalBytesLong = count.toLong() * sectorSize.toLong()
        require(totalBytesLong <= Int.MAX_VALUE && destination.remaining().toLong() >= totalBytesLong) {
            "Destination buffer too small for $totalBytesLong bytes"
        }

        val tempArray = ByteArray(totalBytesLong.toInt())
        synchronized(ioLock) {
            val raf = requireOpenRafLocked()
            raf.seek(lba * sectorSize.toLong())
            raf.readFully(tempArray)
        }
        destination.put(tempArray)
    }

    override suspend fun writeSectors(lba: Long, count: Int, source: ByteBuffer): Unit = withContext(Dispatchers.IO) {
        if (count <= 0) return@withContext
        require(lba >= 0L && lba <= totalSectors - count.toLong()) { "LBA range out of bounds: $lba + $count" }
        val totalBytesLong = count.toLong() * sectorSize.toLong()
        require(totalBytesLong <= Int.MAX_VALUE && source.remaining().toLong() >= totalBytesLong) {
            "Source buffer too small for $totalBytesLong bytes"
        }

        val tempArray = ByteArray(totalBytesLong.toInt())
        source.get(tempArray)
        synchronized(ioLock) {
            val raf = requireOpenRafLocked()
            raf.seek(lba * sectorSize.toLong())
            raf.write(tempArray)
        }
    }

    override suspend fun eraseSectors(lba: Long, count: Int): Unit = withContext(Dispatchers.IO) {
        if (count <= 0) return@withContext
        require(lba >= 0L && lba <= totalSectors - count.toLong()) { "LBA range out of bounds: $lba + $count" }

        val maxChunkSectors = minOf(count, maxOf(1, (1024 * 1024) / sectorSize))
        val zeroBuffer = ByteArray(maxChunkSectors * sectorSize)
        var currentLba = lba
        var remainingSectors = count

        while (remainingSectors > 0) {
            ensureActive()
            val chunk = minOf(remainingSectors, maxChunkSectors)
            synchronized(ioLock) {
                val raf = requireOpenRafLocked()
                raf.seek(currentLba * sectorSize.toLong())
                raf.write(zeroBuffer, 0, chunk * sectorSize)
            }
            currentLba += chunk
            remainingSectors -= chunk
        }
    }

    override suspend fun sync(): Unit = withContext(Dispatchers.IO) {
        com.topjohnwu.superuser.Shell.cmd("sync").exec()
    }

    override suspend fun isWriteProtected(): Boolean = withContext(Dispatchers.IO) {
        false
    }

    override fun close() {
        synchronized(ioLock) {
            closed = true
            try {
                suRaf?.close()
            } catch (_: Exception) {
            } finally {
                suRaf = null
            }
        }
    }
}
