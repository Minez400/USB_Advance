package org.usbadvance.core.retro.ps2

import java.nio.ByteBuffer
import java.util.Locale

/**
 * Single 64-byte game entry in the PS2 Open PS2 Loader (OPL) / USBUtil `ul.cfg` database file.
 *
 * Binary layout (64 bytes):
 * - `0x00..0x1F` (32 B): ASCII game title, NUL-padded (max 31 chars + NUL)
 * - `0x20..0x2E` (15 B): `"ul." + gameId` identifier, NUL-padded (max 14 chars + NUL)
 * - `0x2F`        (1 B): Number of 1 GiB split parts (`1..255`)
 * - `0x30`        (1 B): Media type (`0x12` = CD, `0x14` = DVD)
 * - `0x31..0x34`  (4 B): Reserved (`0`)
 * - `0x35`        (1 B): USBExtreme signature byte (`0x08`)
 * - `0x36..0x3F` (10 B): Reserved padding (`0`)
 *
 * On FAT32 storage, OPL locates each 1 GiB part as `ul.<USBA_CRC32(title)>.<GAME_ID>.<XX>`.
 */
data class UlGameEntry(
    val title: String,
    val imagePrefix: String,
    val chunkCount: Int,
    val mediaType: MediaType = MediaType.DVD
) {
    val sizeBytes: Long get() = chunkCount.toLong() * 1073741824L
    val partsCount: Int get() = chunkCount

    enum class MediaType(val byteValue: Byte) {
        CD(0x12.toByte()),
        DVD(0x14.toByte());

        companion object {
            fun fromByte(b: Byte): MediaType = if (b == 0x12.toByte()) CD else DVD
        }
    }

    /**
     * Secondary constructor allowing initialization via gameId.
     */
    constructor(
        title: String,
        gameId: String,
        chunkCount: Int,
        mediaType: MediaType = MediaType.DVD,
        crc32: String = ""
    ) : this(
        title = title,
        imagePrefix = buildPrefix(gameId, crc32),
        chunkCount = chunkCount,
        mediaType = mediaType
    )

    /**
     * Clean Game ID without the `"ul."` prefix stored in `ul.cfg`.
     */
    val gameId: String
        get() = imagePrefix.removePrefix("ul.").trim()

    /**
     * Authentic OPL / USBExtreme CRC-32 of the stored title (`USBA_crc32`).
     */
    val titleCrc32: Int
        get() = usbaCrc32(title.take(MAX_TITLE_LENGTH))

    /**
     * Uppercase 8-character hex representation of [titleCrc32].
     */
    val titleCrc32Hex: String
        get() = String.format(Locale.US, "%08X", titleCrc32)

    /**
     * Generates the authentic OPL / USBUtil split filename for chunk part [index] (0-indexed).
     * Example: `ul.1A2B3C4D.SLUS_200.62.00`
     */
    fun getChunkFileName(index: Int): String {
        require(index in 0..254) { "Chunk index out of range: $index" }
        return String.format(Locale.US, "ul.%08X.%s.%02d", titleCrc32, gameId, index)
    }

    companion object {
        const val RECORD_SIZE = 64
        const val MAX_TITLE_LENGTH = 31 // Max 31 ASCII chars + 1 NUL terminator in 32 bytes
        const val MAX_IMAGE_PREFIX_LENGTH = 14 // Max 14 ASCII chars + 1 NUL terminator in 15 bytes
        const val MAGIC_BYTE: Byte = 0x08.toByte()

        private val USBA_CRC_TABLE: IntArray = IntArray(256).apply {
            for (table in 0 until 256) {
                var crc = table shl 24
                for (bit in 0 until 8) {
                    crc = if (crc < 0) {
                        crc shl 1
                    } else {
                        (crc shl 1) xor 0x04C11DB7
                    }
                }
                this[255 - table] = crc
            }
        }

        /**
         * Computes the authentic Open PS2 Loader / USBAdvance `USBA_crc32` hash
         * over ASCII [text] including its trailing NUL terminator.
         */
        fun usbaCrc32(text: String): Int {
            val bytes = text.toByteArray(Charsets.US_ASCII)
            var crc = 0
            for (b in bytes) {
                val idx = (b.toInt() and 0xFF) xor ((crc ushr 24) and 0xFF)
                crc = USBA_CRC_TABLE[idx] xor (crc shl 8)
            }
            // Include the NUL terminator to match OPL's do-while loop.
            val nulIdx = (crc ushr 24) and 0xFF
            crc = USBA_CRC_TABLE[nulIdx] xor (crc shl 8)
            return crc
        }

        /**
         * Safely builds an `ul.cfg` image prefix (`"ul.<GAME_ID>"`) that strictly fits
         * within the 15-byte NUL-terminated field (max 14 visible characters).
         */
        fun buildPrefix(gameId: String, crc32: String = ""): String {
            val cleanId = gameId.replace(";", "").replace(" ", "").trim().uppercase(Locale.US)
            val cleanCrc = crc32.trim().uppercase(Locale.US)

            if (cleanId.isNotEmpty()) {
                val serialPref = "ul.$cleanId"
                return if (serialPref.length <= MAX_IMAGE_PREFIX_LENGTH) {
                    serialPref
                } else {
                    serialPref.take(MAX_IMAGE_PREFIX_LENGTH)
                }
            }

            if (cleanCrc.isNotEmpty()) {
                return "ul.$cleanCrc".take(MAX_IMAGE_PREFIX_LENGTH)
            }

            return "ul.GAME_000.00"
        }

        /**
         * Parses a 64-byte record from [buffer]. Always advances [buffer] by [RECORD_SIZE] bytes.
         * Returns `null` if the record is blank, corrupted, or missing [MAGIC_BYTE].
         */
        fun parseFrom(buffer: ByteBuffer): UlGameEntry? {
            if (buffer.remaining() < RECORD_SIZE) return null
            val startPos = buffer.position()

            try {
                // 0x00..0x1F (32 bytes): Game Title
                val titleBytes = ByteArray(32)
                buffer.get(titleBytes)
                val title = String(titleBytes, Charsets.US_ASCII).substringBefore('\u0000').trim()
                if (title.isEmpty()) return null

                // 0x20..0x2E (15 bytes): Base image identifier "ul." + GameId
                val imageBytes = ByteArray(15)
                buffer.get(imageBytes)
                val imageIdent = String(imageBytes, Charsets.US_ASCII).substringBefore('\u0000').trim()
                if (!imageIdent.startsWith("ul.") || imageIdent.length <= 3) return null

                // 0x2F (1 byte): Number of chunks (1..255)
                val chunkCount = buffer.get().toInt() and 0xFF
                if (chunkCount <= 0) return null

                // 0x30 (1 byte): Media type (0x12 = CD, 0x14 = DVD)
                val mediaByte = buffer.get()
                val mediaType = MediaType.fromByte(mediaByte)

                // 0x31..0x34 (4 bytes): Reserved
                buffer.position(startPos + 0x35)

                // 0x35 (1 byte): USBExtreme magic signature (0x08)
                val magic = buffer.get()
                if (magic != MAGIC_BYTE) return null

                return UlGameEntry(
                    title = title,
                    imagePrefix = imageIdent,
                    chunkCount = chunkCount,
                    mediaType = mediaType
                )
            } finally {
                buffer.position(startPos + RECORD_SIZE)
            }
        }

        /**
         * Serializes [entry] into a 64-byte binary record in [buffer].
         */
        fun writeTo(buffer: ByteBuffer, entry: UlGameEntry) {
            require(buffer.remaining() >= RECORD_SIZE) {
                "Buffer needs at least $RECORD_SIZE bytes remaining"
            }
            require(entry.title.isNotBlank()) { "UlGameEntry title cannot be blank" }
            require(entry.chunkCount in 1..255) {
                "UlGameEntry chunkCount must be in 1..255, got ${entry.chunkCount}"
            }

            val startPos = buffer.position()

            // 0x00..0x1F: Title (31 ASCII chars max + guaranteed NUL terminator)
            val safeTitle = entry.title.take(MAX_TITLE_LENGTH)
                .toByteArray(Charsets.US_ASCII)
                .copyOf(32)
            safeTitle[31] = 0
            buffer.put(safeTitle)

            // 0x20..0x2E: Image identifier ("ul.<GAME_ID>", 14 ASCII chars max + guaranteed NUL terminator)
            val normalizedPrefix = if (entry.imagePrefix.startsWith("ul.", ignoreCase = true)) {
                entry.imagePrefix
            } else {
                buildPrefix(entry.imagePrefix)
            }
            val prefix = normalizedPrefix.take(MAX_IMAGE_PREFIX_LENGTH)
            val identBytes = prefix.toByteArray(Charsets.US_ASCII).copyOf(15)
            identBytes[14] = 0
            buffer.put(identBytes)

            // 0x2F: Chunk count (1 byte)
            buffer.put(entry.chunkCount.toByte())

            // 0x30: Media type (1 byte)
            buffer.put(entry.mediaType.byteValue)

            // 0x31..0x34: Reserved (4 bytes)
            buffer.putInt(0)

            // 0x35: USBExtreme magic byte (0x08)
            buffer.put(MAGIC_BYTE)

            // 0x36..0x3F: Padding (10 bytes)
            for (i in 0 until 10) {
                buffer.put(0.toByte())
            }

            buffer.position(startPos + RECORD_SIZE)
        }
    }
}

typealias UlMediaType = UlGameEntry.MediaType
