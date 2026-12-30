package org.usbadvance.core.vfs.ntfs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.vfs.api.IVfsFileHandle
import org.usbadvance.core.vfs.api.IVirtualFileSystem
import org.usbadvance.core.vfs.common.VfsPathUtils
import org.usbadvance.core.vfs.model.ClusterExtent
import org.usbadvance.core.vfs.model.ContiguityInfo
import org.usbadvance.core.vfs.model.FsEntry
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Thread-safe, pure Kotlin userspace NTFS 3.1 Virtual File System driver.
 * Supports named `$I30` directory indexes (`$INDEX_ROOT`, `$INDEX_ALLOCATION`, `$BITMAP`),
 * `$ATTRIBUTE_LIST` extension records, resident/non-resident streams, sparse runs, and `InitializedSize`.
 */
class NtfsFileSystem : IVirtualFileSystem {

    companion object {
        private const val INDEX_NAME_I30 = "\$I30"
        private const val MAX_EXTENT_IO_CHUNK_BYTES = 256 * 1024
        private const val SPARSE_ZERO_CHUNK_BYTES = 64 * 1024
    }

    override val filesystemType: FilesystemType = FilesystemType.NTFS
    @Volatile
    override var volumeLabel: String = "NTFS DRIVE"
        private set
    @Volatile
    override var totalSpaceBytes: Long = 0L
        private set
    @Volatile
    override var freeSpaceBytes: Long = 0L
        private set
    @Volatile
    override var clusterSizeBytes: Int = 4096
        private set
    override val isReadOnly: Boolean = true

    private val fsMutex = Mutex()
    @Volatile
    private var blockDevice: IBlockDevice? = null
    private var partitionStartLba: Long = 0L
    private var sectorsPerCluster: Int = 8
    private var sectorSize: Int = 512
    private var mftRecordSizeBytes: Int = 1024
    private val mftExtents = mutableListOf<ClusterExtent>()

    override suspend fun mount(
        blockDevice: IBlockDevice,
        startLba: Long,
        sectorCount: Long
    ): Boolean = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            resetStateLocked()

            val devSectorSize = blockDevice.sectorSize
            if (startLba < 0L || startLba >= blockDevice.totalSectors || sectorCount <= 0L ||
                devSectorSize < 512 || (devSectorSize and (devSectorSize - 1)) != 0
            ) {
                return@withLock false
            }

            val vbrBuf = ByteBuffer.allocate(devSectorSize).order(ByteOrder.LITTLE_ENDIAN)
            blockDevice.readSectors(startLba, 1, vbrBuf)
            vbrBuf.position(0)

            val geom = NtfsLowLevel.parseBootSector(vbrBuf, devSectorSize, sectorCount)
                ?: return@withLock false

            this@NtfsFileSystem.blockDevice = blockDevice
            this@NtfsFileSystem.partitionStartLba = startLba
            this@NtfsFileSystem.sectorSize = geom.sectorSize
            this@NtfsFileSystem.sectorsPerCluster = geom.sectorsPerCluster
            this@NtfsFileSystem.clusterSizeBytes = geom.clusterSizeBytes
            this@NtfsFileSystem.mftRecordSizeBytes = geom.mftRecordSizeBytes
            this@NtfsFileSystem.totalSpaceBytes = geom.totalSpaceBytes
            this@NtfsFileSystem.freeSpaceBytes = geom.totalSpaceBytes

            // Bootstrap $MFT extent so Record 0 can be read and its complete runlist decoded
            val mftInitialLba = partitionStartLba + (geom.mftStartCluster * sectorsPerCluster)
            val bootstrapClusters = maxOf(4L, ((16L * mftRecordSizeBytes) + clusterSizeBytes - 1) / clusterSizeBytes)
            mftExtents.add(ClusterExtent(geom.mftStartCluster, bootstrapClusters, mftInitialLba))

            val mft0Buf = try {
                readMftRecordLocked(0L)
            } catch (e: CancellationException) {
                resetStateLocked()
                throw e
            } catch (_: Exception) {
                null
            }
            if (mft0Buf == null) {
                resetStateLocked()
                return@withLock false
            }

            val mftDataRuns = collectNonResidentDataRunsLocked(mft0Buf, 0x80, "")
            if (mftDataRuns.isNotEmpty()) {
                mftExtents.clear()
                mftExtents.addAll(mftDataRuns)
            }

            // Read Record 3 ($Volume) to extract Volume Label if present
            try {
                readMftRecordLocked(3L)?.let { volBuf ->
                    extractVolumeLabel(volBuf)?.takeIf { it.isNotBlank() }?.let { volumeLabel = it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }

            true
        }
    }

    override suspend fun unmount() = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            resetStateLocked()
        }
    }

    override fun close() {
        blockDevice = null
    }

    private fun resetStateLocked() {
        blockDevice = null
        partitionStartLba = 0L
        mftExtents.clear()
        volumeLabel = "NTFS DRIVE"
    }

    override suspend fun listEntries(directoryPath: String): List<FsEntry> = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val normalizedDir = VfsPathUtils.normalize(directoryPath)
            val targetNode = resolveDirectoryNodeLocked(normalizedDir)
                ?: throw FileNotFoundException("Directory not found: $directoryPath")

            val internalNodes = listInternalEntriesLocked(targetNode.mftIndex)
            val isRoot = targetNode.mftIndex == 5L

            internalNodes
                .filter { node ->
                    node.name != "." && node.name != ".." && (!isRoot || !node.name.startsWith("$"))
                }
                .map { node ->
                    FsEntry(
                        name = node.name,
                        fullPath = VfsPathUtils.join(normalizedDir, node.name),
                        sizeBytes = if (node.isDirectory) 0L else node.sizeBytes,
                        isDirectory = node.isDirectory,
                        modifiedTimestamp = node.modifiedTimestamp,
                        isReadOnly = (node.fileFlags and 0x0001) != 0,
                        isHidden = (node.fileFlags and 0x0002) != 0,
                        isSystem = (node.fileFlags and 0x0004) != 0
                    )
                }
        }
    }

    override suspend fun getEntry(path: String): FsEntry? = withContext(Dispatchers.IO) {
        val normalized = VfsPathUtils.normalize(path)
        if (normalized == "/") {
            return@withContext FsEntry("/", "/", 0L, true)
        }
        val (parentDir, name) = VfsPathUtils.splitParentAndName(normalized)
        val list = try {
            listEntries(parentDir)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext null
        }
        list.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    override suspend fun openFile(path: String, writeMode: Boolean): IVfsFileHandle = withContext(Dispatchers.IO) {
        if (writeMode) {
            throw UnsupportedOperationException("NTFS write operations are not supported in read-only VFS")
        }

        fsMutex.withLock {
            val normalized = VfsPathUtils.normalize(path)
            val node = resolveFileNodeLocked(normalized)
                ?: throw FileNotFoundException("File not found: $path")

            val recordBuf = readMftRecordLocked(node.mftIndex)
                ?: throw IOException("Failed to read MFT record for file $path")

            val dataAttrs = collectAllAttributesLocked(recordBuf, 0x80, "")
            if (dataAttrs.isEmpty()) {
                throw IOException("No unnamed \$DATA stream found for file $path")
            }

            val firstAttr = dataAttrs.first()
            if (dataAttrs.any { it.second.isCompressedOrEncrypted }) {
                throw UnsupportedOperationException("Compressed or EFS-encrypted NTFS files are not supported: $path")
            }

            val authoritativeSize = firstAttr.second.realSizeBytes
            val initializedSize = firstAttr.second.initializedSizeBytes
            val entry = FsEntry(
                name = node.name,
                fullPath = normalized,
                sizeBytes = maxOf(0L, authoritativeSize),
                isDirectory = false,
                modifiedTimestamp = node.modifiedTimestamp,
                isReadOnly = (node.fileFlags and 0x0001) != 0,
                isHidden = (node.fileFlags and 0x0002) != 0,
                isSystem = (node.fileFlags and 0x0004) != 0
            )

            if (firstAttr.second.nonResident == 0.toByte()) {
                val srcBuf = firstAttr.first
                val attr = firstAttr.second
                val dataBytes = ByteArray(attr.valueLength)
                srcBuf.position(attr.valueOffset)
                srcBuf.get(dataBytes)
                NtfsFileHandle(entry, emptyList(), dataBytes, dataBytes.size.toLong(), this@NtfsFileSystem)
            } else {
                val allExtents = mutableListOf<ClusterExtent>()
                for ((srcBuf, attr) in dataAttrs) {
                    if (attr.nonResident == 1.toByte()) {
                        allExtents.addAll(
                            NtfsLowLevel.parseDataRuns(
                                srcBuf,
                                attr.dataRunsOffset,
                                attr.offset + attr.length,
                                partitionStartLba,
                                sectorsPerCluster
                            )
                        )
                    }
                }
                NtfsFileHandle(entry, allExtents, null, initializedSize, this@NtfsFileSystem)
            }
        }
    }

    override suspend fun createDirectory(path: String): Boolean {
        throw UnsupportedOperationException("NTFS filesystem is mounted read-only")
    }

    override suspend fun deleteEntry(path: String): Boolean {
        throw UnsupportedOperationException("NTFS filesystem is mounted read-only")
    }

    override suspend fun renameEntry(oldPath: String, newPath: String): Boolean {
        throw UnsupportedOperationException("NTFS filesystem is mounted read-only")
    }

    override suspend fun checkContiguity(path: String): ContiguityInfo = withContext(Dispatchers.IO) {
        val handle = openFile(path) as? NtfsFileHandle
            ?: return@withContext ContiguityInfo(path.substringAfterLast('/'), 0L, 0, emptyList())
        handle.use { it.getContiguityInfo() }
    }

    internal suspend fun readFromExtents(
        extents: List<ClusterExtent>,
        fileOffset: Long,
        length: Int,
        initializedSizeBytes: Long,
        destination: ByteBuffer
    ): Int = withContext(Dispatchers.IO) {
        fsMutex.withLock {
            val dev = blockDevice ?: throw IOException("NTFS filesystem is not mounted")
            val clusterBytes = clusterSizeBytes.toLong()
            if (clusterBytes <= 0L) return@withLock -1

            // Never leak uninitialized disk bytes past InitializedSize
            if (fileOffset >= initializedSizeBytes) {
                putZeros(destination, length)
                return@withLock length
            }

            val diskBytesToRead = minOf(length.toLong(), initializedSizeBytes - fileOffset).toInt()
            val tailZeroBytes = length - diskBytesToRead

            var remainingOffset = fileOffset
            var remainingLength = diskBytesToRead
            var totalRead = 0
            var ioBuf: ByteBuffer? = null

            for (extent in extents) {
                if (extent.clusterCount <= 0L) continue
                val extentBytes = extent.clusterCount * clusterBytes
                if (remainingOffset >= extentBytes) {
                    remainingOffset -= extentBytes
                    continue
                }

                if (extent.physicalStartLba < 0L) {
                    val sparseLen = minOf(remainingLength.toLong(), extentBytes - remainingOffset).toInt()
                    putZeros(destination, sparseLen)
                    totalRead += sparseLen
                    remainingLength -= sparseLen
                    remainingOffset = 0L
                    if (remainingLength <= 0) break
                    continue
                }

                var inExtentRemaining = minOf(remainingLength.toLong(), extentBytes - remainingOffset).toInt()
                while (inExtentRemaining > 0) {
                    val chunkBytes = minOf(inExtentRemaining, MAX_EXTENT_IO_CHUNK_BYTES)
                    val startSector = extent.physicalStartLba + (remainingOffset / sectorSize)
                    val offsetInFirstSector = (remainingOffset % sectorSize).toInt()
                    val sectorsToRead = (offsetInFirstSector + chunkBytes + sectorSize - 1) / sectorSize
                    val neededBufBytes = sectorsToRead * sectorSize

                    val tempBuf = if (ioBuf != null && ioBuf.capacity() >= neededBufBytes) {
                        ioBuf.clear()
                        ioBuf.limit(neededBufBytes)
                        ioBuf
                    } else {
                        ByteBuffer.allocateDirect(neededBufBytes).order(ByteOrder.LITTLE_ENDIAN).also { ioBuf = it }
                    }

                    dev.readSectors(startSector, sectorsToRead, tempBuf)
                    tempBuf.position(offsetInFirstSector)
                    tempBuf.limit(offsetInFirstSector + chunkBytes)
                    destination.put(tempBuf)

                    totalRead += chunkBytes
                    remainingOffset += chunkBytes
                    remainingLength -= chunkBytes
                    inExtentRemaining -= chunkBytes
                }
                remainingOffset = 0L
                if (remainingLength <= 0) break
            }

            // Fill remaining bytes past extent list (sparse tail) or past initializedSizeBytes with zeros
            val leftoverZeroes = remainingLength + tailZeroBytes
            if (leftoverZeroes > 0) {
                putZeros(destination, leftoverZeroes)
                totalRead += leftoverZeroes
            }

            if (totalRead > 0) totalRead else -1
        }
    }

    private fun putZeros(destination: ByteBuffer, count: Int) {
        var remaining = count
        val zeroBlock = ByteArray(minOf(remaining, SPARSE_ZERO_CHUNK_BYTES))
        while (remaining > 0) {
            val step = minOf(remaining, zeroBlock.size)
            destination.put(zeroBlock, 0, step)
            remaining -= step
        }
    }

    private data class InternalNode(
        val name: String,
        val mftIndex: Long,
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val modifiedTimestamp: Long,
        val fileFlags: Int,
        val namespace: Int
    )

    private suspend fun resolveDirectoryNodeLocked(normalizedPath: String): InternalNode? {
        if (normalizedPath == "/") {
            return InternalNode("/", 5L, true, 0L, 0L, 0x10, 1)
        }
        var currentNode = InternalNode("/", 5L, true, 0L, 0L, 0x10, 1)
        for (seg in normalizedPath.trim('/').split('/')) {
            if (seg.isEmpty()) continue
            val entries = listInternalEntriesLocked(currentNode.mftIndex)
            val match = entries.firstOrNull { it.name.equals(seg, ignoreCase = true) } ?: return null
            currentNode = match
        }
        return if (currentNode.isDirectory) currentNode else null
    }

    private suspend fun resolveFileNodeLocked(normalizedPath: String): InternalNode? {
        if (normalizedPath == "/") return null
        val (dirPath, fileName) = VfsPathUtils.splitParentAndName(normalizedPath)
        val dirNode = resolveDirectoryNodeLocked(dirPath) ?: return null
        val entries = listInternalEntriesLocked(dirNode.mftIndex)
        return entries.firstOrNull { it.name.equals(fileName, ignoreCase = true) && !it.isDirectory }
    }

    private suspend fun listInternalEntriesLocked(dirMftIndex: Long): List<InternalNode> {
        val recordBuf = readMftRecordLocked(dirMftIndex) ?: return emptyList()
        val rawNodes = mutableListOf<InternalNode>()
        var indexBlockSize = 4096

        // NTFS directory indexes ($INDEX_ROOT 0x90, $INDEX_ALLOCATION 0xA0, $BITMAP 0xB0) are ALWAYS named "$I30"
        val indexRootAttrs = collectAllAttributesLocked(recordBuf, 0x90, INDEX_NAME_I30)
        for ((srcBuf, indexRoot) in indexRootAttrs) {
            if (indexRoot.nonResident == 0.toByte() && indexRoot.valueLength >= 32) {
                val rootBlockSize = srcBuf.getInt(indexRoot.valueOffset + 8)
                if (rootBlockSize in 512..65536 && (rootBlockSize and (rootBlockSize - 1)) == 0) {
                    indexBlockSize = rootBlockSize
                }
                parseIndexNodeHeader(srcBuf, indexRoot.valueOffset + 16, indexRoot.valueOffset + indexRoot.valueLength, rawNodes)
            }
        }

        // Read directory $BITMAP ("$I30") to skip freed/deleted INDX blocks
        val indexBitmap = readAttributeBytesLocked(recordBuf, 0xB0, INDEX_NAME_I30)
        val indexAllocRuns = collectNonResidentDataRunsLocked(recordBuf, 0xA0, INDEX_NAME_I30)
        val dev = blockDevice

        if (indexAllocRuns.isNotEmpty() && dev != null) {
            val allocSize = maxOf(sectorSize, indexBlockSize)
            val sectorsPerIo = allocSize / sectorSize
            val ioBuf = ByteBuffer.allocate(allocSize).order(ByteOrder.LITTLE_ENDIAN)
            var indxBlockNumber = 0L

            for (extent in indexAllocRuns) {
                if (extent.clusterCount <= 0L) continue
                val extentBytes = extent.clusterCount * clusterSizeBytes.toLong()
                if (extent.physicalStartLba < 0L) {
                    indxBlockNumber += extentBytes / indexBlockSize
                    continue
                }
                val extentSectors = extent.clusterCount * sectorsPerCluster
                var secOffset = 0L
                while (secOffset + sectorsPerIo <= extentSectors) {
                    ioBuf.clear()
                    dev.readSectors(extent.physicalStartLba + secOffset, sectorsPerIo, ioBuf)

                    // Handle multiple INDX blocks per 4Kn sector if indexBlockSize < sectorSize
                    var subOffset = 0
                    while (subOffset + indexBlockSize <= allocSize) {
                        val isAllocated = isBitmapBitSet(indexBitmap, indxBlockNumber)
                        indxBlockNumber++
                        if (isAllocated) {
                            val sliceBytes = ioBuf.array().copyOfRange(subOffset, subOffset + indexBlockSize)
                            val sliceBuf = ByteBuffer.wrap(sliceBytes).order(ByteOrder.LITTLE_ENDIAN)
                            if (sliceBuf.capacity() >= 40 &&
                                sliceBuf.getInt(0) == NtfsLowLevel.INDX_MAGIC &&
                                NtfsLowLevel.applyNtfsFixup(sliceBuf)
                            ) {
                                parseIndexNodeHeader(sliceBuf, 24, sliceBuf.capacity(), rawNodes)
                            }
                        }
                        subOffset += indexBlockSize
                    }
                    secOffset += sectorsPerIo
                }
            }
        }

        // Collapse Win32 + DOS (8.3) duplicate entries for the same MFT record while preserving hard links
        val byMftNonDos = HashMap<Long, InternalNode>()
        val result = mutableListOf<InternalNode>()
        for (node in rawNodes) {
            if (node.namespace != 2) {
                byMftNonDos[node.mftIndex] = node
            }
        }
        val seenKeys = HashSet<String>()
        for (node in rawNodes) {
            if (node.namespace == 2 && node.mftIndex in byMftNonDos) continue
            val dedupKey = "${node.mftIndex}:${node.name.lowercase(Locale.ROOT)}"
            if (seenKeys.add(dedupKey)) {
                result.add(node)
            }
        }
        return result
    }

    private fun isBitmapBitSet(bitmap: ByteArray?, bitIndex: Long): Boolean {
        if (bitmap == null) return true // No $BITMAP present: treat allocated
        val byteIdx = (bitIndex / 8L).toInt()
        if (byteIdx < 0 || byteIdx >= bitmap.size) return false
        val bitMask = 1 shl (bitIndex % 8L).toInt()
        return (bitmap[byteIdx].toInt() and bitMask) != 0
    }

    private fun parseIndexNodeHeader(
        buf: ByteBuffer,
        nodeHeaderOffset: Int,
        maxBound: Int,
        outNodes: MutableList<InternalNode>
    ) {
        if (nodeHeaderOffset + 16 > maxBound) return
        val entriesOffset = buf.getInt(nodeHeaderOffset)
        val totalEntriesSize = buf.getInt(nodeHeaderOffset + 4)
        if (entriesOffset < 16 || totalEntriesSize < entriesOffset) return

        val startPos = nodeHeaderOffset + entriesOffset
        val endPos = minOf(maxBound, nodeHeaderOffset + totalEntriesSize)
        if (startPos < 0 || startPos >= endPos) return

        var pos = startPos
        while (pos + 16 <= endPos) {
            val mftRef = buf.getLong(pos) and 0x0000FFFFFFFFFFFFL
            val entryLength = buf.getShort(pos + 8).toInt() and 0xFFFF
            val contentLength = buf.getShort(pos + 10).toInt() and 0xFFFF
            val flags = buf.getShort(pos + 12).toInt() and 0xFFFF

            if (entryLength < 16 || pos + entryLength > endPos) break
            if ((flags and 0x02) != 0) break

            if (contentLength >= 66 && pos + 16 + contentLength <= endPos) {
                val fnOffset = pos + 16
                val modTime = buf.getLong(fnOffset + 16)
                val realSize = buf.getLong(fnOffset + 48)
                val fileFlags = buf.getInt(fnOffset + 56)
                val isDir = (fileFlags and 0x10000000) != 0 || (fileFlags and 0x10) != 0
                val fnLen = buf.get(fnOffset + 64).toInt() and 0xFF
                val namespace = buf.get(fnOffset + 65).toInt() and 0xFF

                if (fnLen in 1..255 && fnOffset + 66 + (fnLen * 2) <= pos + 16 + contentLength) {
                    val nameChars = CharArray(fnLen)
                    for (c in 0 until fnLen) {
                        nameChars[c] = buf.getChar(fnOffset + 66 + (c * 2))
                    }
                    val epochMs = (modTime - NtfsLowLevel.WINDOWS_EPOCH_OFFSET_100NS) / 10000L
                    outNodes.add(
                        InternalNode(
                            name = String(nameChars),
                            mftIndex = mftRef,
                            isDirectory = isDir,
                            sizeBytes = maxOf(0L, realSize),
                            modifiedTimestamp = maxOf(0L, epochMs),
                            fileFlags = fileFlags,
                            namespace = namespace
                        )
                    )
                }
            }
            pos += entryLength
        }
    }

    private suspend fun readMftRecordLocked(recordIndex: Long): ByteBuffer? {
        val dev = blockDevice ?: return null
        if (recordIndex < 0L) return null
        val recordByteOffset = recordIndex * mftRecordSizeBytes.toLong()

        val recordBytes = ByteArray(mftRecordSizeBytes)
        var bytesFilled = 0
        var targetOffset = recordByteOffset

        // Read across $MFT extents (safely handles records straddling two extents on small-cluster volumes)
        var cursorOffset = 0L
        for (ext in mftExtents) {
            if (ext.clusterCount <= 0L) continue
            val extBytes = ext.clusterCount * clusterSizeBytes.toLong()
            if (targetOffset >= cursorOffset + extBytes) {
                cursorOffset += extBytes
                continue
            }
            if (ext.physicalStartLba < 0L) return null

            val offsetInExt = targetOffset - cursorOffset
            val toRead = minOf((mftRecordSizeBytes - bytesFilled).toLong(), extBytes - offsetInExt).toInt()
            val lba = ext.physicalStartLba + (offsetInExt / sectorSize)
            val offsetInSector = (offsetInExt % sectorSize).toInt()
            val sectorsToRead = maxOf(1, (offsetInSector + toRead + sectorSize - 1) / sectorSize)

            val ioBuf = ByteBuffer.allocate(sectorsToRead * sectorSize).order(ByteOrder.LITTLE_ENDIAN)
            dev.readSectors(lba, sectorsToRead, ioBuf)
            System.arraycopy(ioBuf.array(), offsetInSector, recordBytes, bytesFilled, toRead)

            bytesFilled += toRead
            targetOffset += toRead
            cursorOffset += extBytes
            if (bytesFilled >= mftRecordSizeBytes) break
        }

        if (bytesFilled < mftRecordSizeBytes) return null
        val buf = ByteBuffer.wrap(recordBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (buf.capacity() < 42 || buf.getInt(0) != NtfsLowLevel.MFT_MAGIC_FILE) return null
        if (!NtfsLowLevel.applyNtfsFixup(buf)) return null
        // Verify MFT record is IN_USE (flag bit 0)
        if ((buf.getShort(22).toInt() and 0x0001) == 0) return null
        return buf
    }

    /**
     * Collects all matching attributes from the base record AND any extension MFT records referenced by `$ATTRIBUTE_LIST` (`0x20`).
     */
    private suspend fun collectAllAttributesLocked(
        baseRecord: ByteBuffer,
        targetType: Int,
        requiredName: String
    ): List<Pair<ByteBuffer, NtfsLowLevel.AttrHeader>> {
        val direct = NtfsLowLevel.findAttributes(baseRecord, targetType, requiredName).map { baseRecord to it }
        val attrListBytes = readAttributeBytesLocked(baseRecord, 0x20, "") ?: return direct

        val visitedRecords = LinkedHashSet<Long>()
        val results = mutableListOf<Pair<ByteBuffer, NtfsLowLevel.AttrHeader>>()
        val listBuf = ByteBuffer.wrap(attrListBytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 0
        while (pos + 26 <= listBuf.capacity()) {
            val type = listBuf.getInt(pos)
            val entryLen = listBuf.getShort(pos + 4).toInt() and 0xFFFF
            if (entryLen < 26 || pos + entryLen > listBuf.capacity()) break
            if (type == targetType) {
                val mftRef = listBuf.getLong(pos + 16) and 0x0000FFFFFFFFFFFFL
                if (visitedRecords.add(mftRef)) {
                    val rec = readMftRecordLocked(mftRef)
                    if (rec != null) {
                        results.addAll(NtfsLowLevel.findAttributes(rec, targetType, requiredName).map { rec to it })
                    }
                }
            }
            pos += entryLen
        }
        return if (results.isNotEmpty()) results else direct
    }

    private suspend fun collectNonResidentDataRunsLocked(
        baseRecord: ByteBuffer,
        targetType: Int,
        requiredName: String
    ): List<ClusterExtent> {
        val extents = mutableListOf<ClusterExtent>()
        for ((srcBuf, attr) in collectAllAttributesLocked(baseRecord, targetType, requiredName)) {
            if (attr.nonResident == 1.toByte()) {
                extents.addAll(
                    NtfsLowLevel.parseDataRuns(
                        srcBuf,
                        attr.dataRunsOffset,
                        attr.offset + attr.length,
                        partitionStartLba,
                        sectorsPerCluster
                    )
                )
            }
        }
        return extents
    }

    private suspend fun readAttributeBytesLocked(
        recordBuf: ByteBuffer,
        targetType: Int,
        requiredName: String
    ): ByteArray? {
        val attr = NtfsLowLevel.findAttribute(recordBuf, targetType, requiredName) ?: return null
        if (attr.nonResident == 0.toByte()) {
            val out = ByteArray(attr.valueLength)
            recordBuf.position(attr.valueOffset)
            recordBuf.get(out)
            return out
        }
        val size = attr.realSizeBytes
        if (size <= 0L || size > 4L * 1024 * 1024) return null
        val runs = NtfsLowLevel.parseDataRuns(
            recordBuf, attr.dataRunsOffset, attr.offset + attr.length, partitionStartLba, sectorsPerCluster
        )
        val dev = blockDevice ?: return null
        val out = ByteBuffer.allocate(size.toInt())
        var remaining = size.toInt()
        for (ext in runs) {
            if (remaining <= 0) break
            val extBytes = (ext.clusterCount * clusterSizeBytes.toLong()).coerceAtMost(remaining.toLong()).toInt()
            if (ext.physicalStartLba < 0L) {
                putZeros(out, extBytes)
            } else {
                val sectors = (extBytes + sectorSize - 1) / sectorSize
                val tmp = ByteBuffer.allocate(sectors * sectorSize)
                dev.readSectors(ext.physicalStartLba, sectors, tmp)
                out.put(tmp.array(), 0, extBytes)
            }
            remaining -= extBytes
        }
        return out.array()
    }

    private fun extractVolumeLabel(buf: ByteBuffer): String? {
        val attr = NtfsLowLevel.findAttribute(buf, 0x60) ?: return null
        if (attr.nonResident == 0.toByte() && attr.valueLength > 0) {
            val charCount = attr.valueLength / 2
            val chars = CharArray(charCount)
            for (i in 0 until charCount) {
                chars[i] = buf.getChar(attr.valueOffset + (i * 2))
            }
            return String(chars).trim()
        }
        return null
    }
}
