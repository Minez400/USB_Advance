package org.usbadvance.core.vfs.fat32

import java.io.IOException
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * FAT32 / VFAT Short File Name (8.3), Long File Name (UCS-2/UTF-16LE),
 * checksum, filename validation, and DOS timestamp codec.
 */
internal object Fat32NameCodec {

    private val NON_SFN_CHARS = Regex("[^A-Z0-9_\\-]")
    private val ILLEGAL_FAT_CHARS = setOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')

    fun validateFileName(name: String) {
        if (name.isEmpty() || name.length > 255) {
            throw IllegalArgumentException("Invalid FAT32 name length (${name.length}): '$name'")
        }
        if (name == "." || name == "..") {
            throw IllegalArgumentException("Reserved directory name not allowed: '$name'")
        }
        if (name.endsWith(' ') || name.endsWith('.')) {
            // Trailing dots/spaces are stripped by Windows/DOS; reject to avoid silent mismatch
            throw IllegalArgumentException("FAT32 name cannot end with space or dot: '$name'")
        }
        for (ch in name) {
            if (ch.code < 0x20 || ch in ILLEGAL_FAT_CHARS) {
                throw IllegalArgumentException("Illegal character '$ch' in FAT32 name: '$name'")
            }
        }
    }

    /**
     * Generates a collision-free 11-byte 8.3 SFN and corresponding LFN entries (in on-disk reverse order).
     * Guarantees that LFN entries are ALWAYS generated whenever the SFN does not losslessly match [fullName]
     * (including multi-dot names, dotfiles, lowercase characters, spaces, or ~N collision suffixes).
     */
    fun encodeSfnAndLfn(fullName: String, existingSfnKeys: Set<String>): Pair<ByteArray, List<ByteArray>> {
        validateFileName(fullName)

        val dotIndex = fullName.lastIndexOf('.')
        val hasExtension = dotIndex > 0 && dotIndex < fullName.lastIndex
        val baseRaw = if (hasExtension) fullName.substring(0, dotIndex) else fullName
        val extRaw = if (hasExtension) fullName.substring(dotIndex + 1) else ""

        val cleanBase = NON_SFN_CHARS.replace(baseRaw.uppercase(Locale.ROOT), "")
        val cleanExt = NON_SFN_CHARS.replace(extRaw.uppercase(Locale.ROOT), "")
        val sfnExt = cleanExt.take(3).padEnd(3, ' ')
        val keyExt = cleanExt.take(3)

        val exact83Fit = baseRaw.length in 1..8 &&
            extRaw.length <= 3 &&
            baseRaw.none { it == '.' || it == ' ' } &&
            extRaw.none { it == '.' || it == ' ' } &&
            cleanBase == baseRaw &&
            cleanExt == extRaw

        var sfnBytes: ByteArray? = null
        var needsLfn = !exact83Fit

        if (exact83Fit) {
            val key = if (keyExt.isNotEmpty()) "$cleanBase.$keyExt" else cleanBase
            if (key !in existingSfnKeys) {
                sfnBytes = (cleanBase.padEnd(8, ' ') + sfnExt).toByteArray(Charsets.US_ASCII)
                needsLfn = false
            } else {
                needsLfn = true
            }
        }

        if (sfnBytes == null) {
            val prefixRoot = cleanBase.ifEmpty { "FILE" }
            for (idx in 1..999_999) {
                val suffix = "~$idx"
                val maxPrefixLen = maxOf(1, 8 - suffix.length)
                val baseCandidate = prefixRoot.take(maxPrefixLen) + suffix
                val key = if (keyExt.isNotEmpty()) "$baseCandidate.$keyExt" else baseCandidate
                if (key !in existingSfnKeys) {
                    sfnBytes = (baseCandidate.padEnd(8, ' ') + sfnExt).toByteArray(Charsets.US_ASCII)
                    break
                }
            }
            if (sfnBytes == null) {
                throw IOException("Exhausted unique 8.3 short names for '$fullName'")
            }
            needsLfn = true
        }

        val lfnEntries = if (needsLfn) buildLfnEntries(fullName, sfnBytes) else emptyList()
        return sfnBytes to lfnEntries
    }

    fun calculateSfnChecksum(sfn: ByteArray): Int {
        var sum = 0
        for (i in 0 until 11) {
            sum = (((sum and 1) shl 7) + (sum ushr 1) + (sfn[i].toInt() and 0xFF)) and 0xFF
        }
        return sum
    }

    private fun buildLfnEntries(fullName: String, sfn: ByteArray): List<ByteArray> {
        val checksum = calculateSfnChecksum(sfn)
        val chars = fullName.toCharArray()
        val totalChars = chars.size
        val totalSlots = (totalChars + 12) / 13
        val entries = ArrayList<ByteArray>(totalSlots)

        for (seq in 1..totalSlots) {
            val entry = ByteArray(32)
            val isLast = (seq == totalSlots)
            entry[0] = (seq or (if (isLast) 0x40 else 0x00)).toByte()
            val startCharIdx = (seq - 1) * 13

            fun putChar(offset: Int, idx: Int) {
                val code = when {
                    idx < totalChars -> chars[idx].code
                    idx == totalChars -> 0x0000
                    else -> 0xFFFF
                }
                entry[offset] = (code and 0xFF).toByte()
                entry[offset + 1] = ((code ushr 8) and 0xFF).toByte()
            }

            for (i in 0 until 5) putChar(1 + i * 2, startCharIdx + i)
            entry[11] = 0x0F.toByte()
            entry[12] = 0x00.toByte()
            entry[13] = checksum.toByte()
            for (i in 0 until 6) putChar(14 + i * 2, startCharIdx + 5 + i)
            entry[26] = 0x00.toByte()
            entry[27] = 0x00.toByte()
            for (i in 0 until 2) putChar(28 + i * 2, startCharIdx + 11 + i)

            entries.add(entry)
        }
        return entries.reversed()
    }

    fun parseLfnSlice(bytes: ByteArray, offset: Int): String {
        val lfnChars = StringBuilder(13)
        for (c in 0 until 5) {
            val ch = (bytes[offset + 1 + c * 2].toInt() and 0xFF) or
                ((bytes[offset + 2 + c * 2].toInt() and 0xFF) shl 8)
            if (ch == 0 || ch == 0xFFFF) return lfnChars.toString()
            lfnChars.append(ch.toChar())
        }
        for (c in 0 until 6) {
            val ch = (bytes[offset + 14 + c * 2].toInt() and 0xFF) or
                ((bytes[offset + 15 + c * 2].toInt() and 0xFF) shl 8)
            if (ch == 0 || ch == 0xFFFF) return lfnChars.toString()
            lfnChars.append(ch.toChar())
        }
        for (c in 0 until 2) {
            val ch = (bytes[offset + 28 + c * 2].toInt() and 0xFF) or
                ((bytes[offset + 29 + c * 2].toInt() and 0xFF) shl 8)
            if (ch == 0 || ch == 0xFFFF) return lfnChars.toString()
            lfnChars.append(ch.toChar())
        }
        return lfnChars.toString()
    }

    fun encodeDosDateTime(epochMs: Long = System.currentTimeMillis()): Pair<Int, Int> {
        val cal = Calendar.getInstance(TimeZone.getDefault()).apply { timeInMillis = epochMs }
        val year = (cal.get(Calendar.YEAR) - 1980).coerceIn(0, 127)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val sec2 = cal.get(Calendar.SECOND) / 2

        val dosDate = (year shl 9) or (month shl 5) or day
        val dosTime = (hour shl 11) or (minute shl 5) or sec2
        return dosTime to dosDate
    }

    fun decodeDosDateTime(dosTime: Int, dosDate: Int): Long {
        if (dosDate == 0) return 0L
        val year = ((dosDate ushr 9) and 0x7F) + 1980
        val month = ((dosDate ushr 5) and 0x0F)
        val day = dosDate and 0x1F
        if (month !in 1..12 || day !in 1..31) return 0L

        val hour = ((dosTime ushr 11) and 0x1F).coerceIn(0, 23)
        val minute = ((dosTime ushr 5) and 0x3F).coerceIn(0, 59)
        val second = ((dosTime and 0x1F) * 2).coerceIn(0, 59)

        val cal = Calendar.getInstance(TimeZone.getDefault()).apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
        }
        return maxOf(0L, cal.timeInMillis)
    }
}
