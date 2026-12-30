#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace usbadvance {

/**
 * Generates the canonical 128 KB (65,536 UTF-16LE entries) Unicode UpCase table
 * shared by NTFS 3.1 ($UpCase) and exFAT (Up-case Table).
 */
void buildCanonicalUpcaseTable(std::vector<uint8_t>& out_table);

/**
 * Decodes standard UTF-8 into UTF-16 code units, clamped to [max_units].
 */
std::vector<uint16_t> utf8ToUtf16Units(const std::string& str, size_t max_units = SIZE_MAX);

/**
 * Decodes standard UTF-8 into a UTF-16LE byte array.
 */
std::vector<uint8_t> utf8ToUtf16LeBytes(const std::string& str, size_t max_units = SIZE_MAX);

/**
 * Encodes UTF-16 code units (handling surrogate pairs) into standard UTF-8.
 */
std::string utf16ToUtf8(const uint16_t* utf16, size_t length);

} // namespace usbadvance
