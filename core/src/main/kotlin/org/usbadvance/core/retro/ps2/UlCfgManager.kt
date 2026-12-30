package org.usbadvance.core.retro.ps2

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.usbadvance.core.vfs.api.IVirtualFileSystem
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.regex.Pattern

/**
 * Manager for PS2 Open PS2 Loader (OPL) and USBUtil `ul.cfg` files.
 * Handles game cataloging, ISO 9660 `SYSTEM.CNF` parsing, and chunking
 * ISOs > 4 GB into 1 GiB segments for FAT32 media.
 */
class UlCfgManager {

    companion object {
        const val UL_CFG_NAME = "ul.cfg"
        const val CHUNK_SIZE_BYTES = 1073741824L // 1 GiB per split segment
        private const val ISO_SECTOR_SIZE = 2048
        private const val MAX_UL_CFG_BYTES = 1024 * 1024
        private const val PROGRESS_THROTTLE_MS = 100L
        private val SYSTEM_CNF_PATTERN = Pattern.compile(
            "BOOT2\\s*=\\s*cdrom0:[\\\\/](?:[^;\\r\\n\\\\/\\s]+[\\\\/])*([A-Z]{4}_[0-9]{3}\\.[0-9]{2})",
            Pattern.CASE_INSENSITIVE
        )
    }

    /**
     * Reads all valid game entries from [ulCfgFile], capped at [MAX_UL_CFG_BYTES].
     */
    suspend fun readCatalog(ulCfgFile: File): List<UlGameEntry> = withContext(Dispatchers.IO) {
        if (!ulCfgFile.exists() || ulCfgFile.length() < UlGameEntry.RECORD_SIZE) {
            return@withContext emptyList()
        }

        val toRead = minOf(ulCfgFile.length(), MAX_UL_CFG_BYTES.toLong()).toInt()
        val bytes = ByteArray(toRead)
        var offset = 0
        ulCfgFile.inputStream().use { input ->
            while (offset < toRead) {
                val read = input.read(bytes, offset, toRead - offset)
                if (read <= 0) break
                offset += read
            }
        }
        if (offset < UlGameEntry.RECORD_SIZE) return@withContext emptyList()

        val entries = mutableListOf<UlGameEntry>()
        val buffer = ByteBuffer.wrap(bytes, 0, offset).order(ByteOrder.LITTLE_ENDIAN)

        while (buffer.remaining() >= UlGameEntry.RECORD_SIZE) {
            val entry = UlGameEntry.parseFrom(buffer)
            if (entry != null && entry.title.isNotBlank()) {
                entries.add(entry)
            }
        }
        entries
    }

    /**
     * Reads all valid game entries from `ul.cfg` on a mounted virtual filesystem.
     */
    suspend fun readCatalogFromVfs(vfs: IVirtualFileSystem): List<UlGameEntry> = withContext(Dispatchers.IO) {
        val entry = try {
            vfs.getEntry("/$UL_CFG_NAME")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return@withContext emptyList()

        if (entry.sizeBytes < UlGameEntry.RECORD_SIZE) return@withContext emptyList()

        val handle = try {
            vfs.openFile("/$UL_CFG_NAME", writeMode = false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext emptyList()
        }

        handle.use { h ->
            val totalBytes = minOf(entry.sizeBytes, MAX_UL_CFG_BYTES.toLong()).toInt()
            val buffer = ByteBuffer.allocateDirect(totalBytes).order(ByteOrder.LITTLE_ENDIAN)
            var totalRead = 0
            while (totalRead < totalBytes) {
                ensureActive()
                val read = h.read(totalRead.toLong(), buffer)
                if (read <= 0) break
                totalRead += read
            }
            if (totalRead < UlGameEntry.RECORD_SIZE) return@withContext emptyList()

            buffer.flip()

            val games = mutableListOf<UlGameEntry>()
            while (buffer.remaining() >= UlGameEntry.RECORD_SIZE) {
                val game = UlGameEntry.parseFrom(buffer)
                if (game != null && game.title.isNotBlank()) {
                    games.add(game)
                }
            }
            games
        }
    }

    /**
     * Atomically writes [entries] to [ulCfgFile] via a synced temporary file and rename.
     */
    suspend fun writeCatalog(ulCfgFile: File, entries: List<UlGameEntry>) = withContext(Dispatchers.IO) {
        val totalBytes = entries.size * UlGameEntry.RECORD_SIZE
        val buffer = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN)

        for (entry in entries) {
            UlGameEntry.writeTo(buffer, entry)
        }

        val parentDir = ulCfgFile.parentFile
        if (parentDir != null && !parentDir.exists()) {
            parentDir.mkdirs()
        }

        val tempFile = File(parentDir ?: File("."), "${ulCfgFile.name}.tmp")
        try {
            FileOutputStream(tempFile).use { fos ->
                fos.write(buffer.array())
                fos.flush()
                fos.fd.sync()
            }

            if (!tempFile.renameTo(ulCfgFile)) {
                // On Windows, File.renameTo fails if the destination file already exists.
                if (ulCfgFile.exists() && !ulCfgFile.delete()) {
                    throw IOException("Failed to replace existing catalog: ${ulCfgFile.absolutePath}")
                }
                if (!tempFile.renameTo(ulCfgFile)) {
                    throw IOException("Failed to move temporary catalog into place: ${ulCfgFile.absolutePath}")
                }
            }
        } catch (t: Throwable) {
            tempFile.delete()
            throw t
        }
    }

    /**
     * Locates and parses `SYSTEM.CNF` inside a PS2 ISO file to extract the boot ELF ID
     * (e.g. `"SLUS_200.62"`). First attempts ISO 9660 filesystem parsing; falls back to
     * a cancellable streaming search over the first 4 MiB.
     */
    suspend fun extractGameIdFromIso(isoFile: File): String? = withContext(Dispatchers.IO) {
        if (!isoFile.exists() || isoFile.length() == 0L) return@withContext null

        return@withContext try {
            RandomAccessFile(isoFile, "r").use { raf ->
                val fileLength = raf.length()

                // 1. Try ISO 9660 Primary Volume Descriptor extraction (Sector 16 at offset 32768)
                val pvdOffset = 16L * ISO_SECTOR_SIZE
                if (fileLength >= pvdOffset + ISO_SECTOR_SIZE) {
                    raf.seek(pvdOffset)
                    val pvd = ByteArray(ISO_SECTOR_SIZE)
                    raf.readFully(pvd)

                    val pvdBuf = ByteBuffer.wrap(pvd).order(ByteOrder.LITTLE_ENDIAN)
                    val magic = String(pvd, 1, 5, Charsets.US_ASCII)
                    if (magic == "CD001") {
                        val rootDirLba = pvdBuf.getInt(156 + 2).toLong() and 0xFFFFFFFFL
                        val rootDirLen = pvdBuf.getInt(156 + 10).toLong() and 0xFFFFFFFFL

                        if (rootDirLba > 0L &&
                            rootDirLba <= Long.MAX_VALUE / ISO_SECTOR_SIZE &&
                            rootDirLen in 1L..262144L &&
                            rootDirLba * ISO_SECTOR_SIZE + rootDirLen <= fileLength
                        ) {
                            raf.seek(rootDirLba * ISO_SECTOR_SIZE)
                            val rootDirBytes = ByteArray(rootDirLen.toInt())
                            raf.readFully(rootDirBytes)
                            val rootBuf = ByteBuffer.wrap(rootDirBytes).order(ByteOrder.LITTLE_ENDIAN)

                            while (rootBuf.hasRemaining()) {
                                ensureActive()
                                val recordStart = rootBuf.position()
                                val recordLen = rootBuf.get().toInt() and 0xFF
                                if (recordLen == 0) {
                                    // ISO 9660 records do not cross 2048-byte sector boundaries.
                                    val nextSector = ((recordStart / ISO_SECTOR_SIZE) + 1) * ISO_SECTOR_SIZE
                                    if (nextSector >= rootDirBytes.size) break
                                    rootBuf.position(nextSector)
                                    continue
                                }

                                if (recordLen < 33 || recordStart + recordLen > rootDirBytes.size) break

                                val fileFlags = rootBuf.get(recordStart + 25).toInt() and 0xFF
                                val isDirectory = (fileFlags and 0x02) != 0
                                val fileLba = rootBuf.getInt(recordStart + 2).toLong() and 0xFFFFFFFFL
                                val fileLen = rootBuf.getInt(recordStart + 10).toLong() and 0xFFFFFFFFL
                                val nameLen = rootBuf.get(recordStart + 32).toInt() and 0xFF

                                if (!isDirectory && recordStart + 33 + nameLen <= recordStart + recordLen) {
                                    val nameStr = String(rootDirBytes, recordStart + 33, nameLen, Charsets.US_ASCII)
                                    val normalizedName = nameStr.substringBefore(';')
                                    if (normalizedName.equals("SYSTEM.CNF", ignoreCase = true) &&
                                        fileLba <= Long.MAX_VALUE / ISO_SECTOR_SIZE &&
                                        fileLen in 1L..8192L &&
                                        fileLba * ISO_SECTOR_SIZE + fileLen <= fileLength
                                    ) {
                                        raf.seek(fileLba * ISO_SECTOR_SIZE)
                                        val cnfBytes = ByteArray(fileLen.toInt())
                                        raf.readFully(cnfBytes)
                                        val cnfContent = String(cnfBytes, Charsets.US_ASCII)
                                        val matcher = SYSTEM_CNF_PATTERN.matcher(cnfContent)
                                        if (matcher.find()) {
                                            matcher.group(1)?.uppercase(Locale.US)?.let { return@use it }
                                        }
                                    }
                                }
                                rootBuf.position(recordStart + recordLen)
                            }
                        }
                    }
                }

                // 2. Fallback: Streaming scan in 64 KiB blocks with overlap over the first 4 MiB
                val maxScan = minOf(fileLength, 4L * 1024 * 1024)
                val overlapSize = 128
                val chunk = ByteArray(65536 + overlapSize)
                var validOverlap = 0
                var scanned = 0L
                raf.seek(0)

                while (scanned < maxScan) {
                    ensureActive()
                    val toRead = minOf(65536L, maxScan - scanned).toInt()
                    val read = raf.read(chunk, validOverlap, toRead)
                    if (read <= 0) break

                    val totalWindow = validOverlap + read
                    val text = String(chunk, 0, totalWindow, Charsets.US_ASCII)
                    val matcher = SYSTEM_CNF_PATTERN.matcher(text)
                    if (matcher.find()) {
                        matcher.group(1)?.uppercase(Locale.US)?.let { return@use it }
                    }

                    validOverlap = minOf(overlapSize, totalWindow)
                    System.arraycopy(chunk, totalWindow - validOverlap, chunk, 0, validOverlap)
                    scanned += read
                }
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Generates a unique deterministic fallback PS2-style serial when `SYSTEM.CNF`
     * cannot be extracted, avoiding collisions on `"SLUS_000.00"`.
     */
    private fun generateFallbackGameId(sourceIso: File): String {
        val hash = UlGameEntry.usbaCrc32("${sourceIso.name}:${sourceIso.length()}").toLong() and 0xFFFFFFFFL
        val major = (hash / 100L) % 1000L
        val minor = hash % 100L
        return String.format(Locale.US, "SLUS_%03d.%02d", major, minor)
    }

    /**
     * Splits a PS2 ISO image into 1 GiB chunks formatted for USBUtil / OPL on FAT32 media
     * (`ul.<USBA_CRC32>.<GAME_ID>.<XX>`) and atomically updates `ul.cfg` in [targetDirectory].
     *
     * If cancelled or an I/O failure occurs, all newly created partial chunk files are deleted.
     */
    suspend fun splitIso(
        sourceIso: File,
        targetDirectory: File,
        customTitle: String? = null,
        progressCallback: suspend (progressPct: Float, stageMessage: String) -> Unit
    ): UlGameEntry = withContext(Dispatchers.IO) {
        require(sourceIso.exists()) { "Source ISO does not exist: ${sourceIso.absolutePath}" }
        val totalLength = sourceIso.length()
        require(totalLength > 0L) { "Source ISO is empty: ${sourceIso.absolutePath}" }
        if (!targetDirectory.exists() && !targetDirectory.mkdirs()) {
            throw IOException("Unable to create target directory: ${targetDirectory.absolutePath}")
        }

        val detectedId = extractGameIdFromIso(sourceIso) ?: generateFallbackGameId(sourceIso)
        val rawTitle = (customTitle?.trim().takeUnless { it.isNullOrEmpty() } ?: sourceIso.nameWithoutExtension).trim()
        val gameTitle = rawTitle.ifEmpty { detectedId }.take(UlGameEntry.MAX_TITLE_LENGTH)

        val totalChunksLong = (totalLength + CHUNK_SIZE_BYTES - 1L) / CHUNK_SIZE_BYTES
        require(totalChunksLong in 1L..255L) {
            "ISO size requires $totalChunksLong chunks, exceeding OPL limit of 255"
        }
        val totalChunks = totalChunksLong.toInt()
        val mediaType = if (totalLength > 700L * 1024 * 1024) UlGameEntry.MediaType.DVD else UlGameEntry.MediaType.CD

        val imagePrefix = UlGameEntry.buildPrefix(detectedId)
        val gameEntry = UlGameEntry(
            title = gameTitle,
            imagePrefix = imagePrefix,
            chunkCount = totalChunks,
            mediaType = mediaType
        )

        val bufferSize = 256 * 1024
        val buffer = ByteArray(bufferSize)
        var totalBytesRead = 0L
        var lastReportTimeMs = 0L
        val createdChunks = mutableListOf<File>()

        try {
            RandomAccessFile(sourceIso, "r").use { reader ->
                for (chunkIdx in 0 until totalChunks) {
                    val chunkFile = File(targetDirectory, gameEntry.getChunkFileName(chunkIdx))
                    createdChunks.add(chunkFile)
                    var chunkBytesWritten = 0L
                    val maxChunkBytes = minOf(CHUNK_SIZE_BYTES, totalLength - totalBytesRead)

                    chunkFile.outputStream().buffered(bufferSize).use { writer ->
                        while (chunkBytesWritten < maxChunkBytes) {
                            ensureActive()
                            val toRead = minOf(buffer.size.toLong(), maxChunkBytes - chunkBytesWritten).toInt()
                            val read = reader.read(buffer, 0, toRead)
                            if (read <= 0) {
                                throw IOException(
                                    "Unexpected EOF while reading source ISO at byte $totalBytesRead of $totalLength"
                                )
                            }

                            writer.write(buffer, 0, read)
                            chunkBytesWritten += read
                            totalBytesRead += read

                            val now = System.currentTimeMillis()
                            if (now - lastReportTimeMs >= PROGRESS_THROTTLE_MS || chunkBytesWritten == maxChunkBytes) {
                                lastReportTimeMs = now
                                val pct = (totalBytesRead.toFloat() / totalLength.toFloat()) * 100f
                                progressCallback(
                                    pct,
                                    "Writing part ${chunkIdx + 1}/$totalChunks " +
                                        "(${totalBytesRead / (1024 * 1024)} MB / ${totalLength / (1024 * 1024)} MB)"
                                )
                            }
                        }
                        writer.flush()
                    }

                    if (chunkBytesWritten != maxChunkBytes) {
                        throw IOException(
                            "Incomplete chunk ${chunkFile.name}: wrote $chunkBytesWritten of $maxChunkBytes bytes"
                        )
                    }
                }
            }

            if (totalBytesRead != totalLength) {
                throw IOException("Incomplete ISO split: wrote $totalBytesRead of $totalLength bytes")
            }

            val ulCfgFile = File(targetDirectory, UL_CFG_NAME)
            val catalog = readCatalog(ulCfgFile).toMutableList()
            catalog.removeAll {
                it.imagePrefix.equals(imagePrefix, ignoreCase = true) &&
                    it.title.equals(gameTitle, ignoreCase = true)
            }
            catalog.add(gameEntry)
            writeCatalog(ulCfgFile, catalog)
        } catch (t: Throwable) {
            createdChunks.forEach { it.delete() }
            throw t
        }

        progressCallback(100f, "Completed")
        gameEntry
    }
}
