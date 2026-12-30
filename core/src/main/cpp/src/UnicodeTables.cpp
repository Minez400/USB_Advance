#include "UnicodeTables.hpp"
#include "CommonBinaryIo.hpp"
#include <algorithm>

namespace usbadvance {

namespace {

void appendCodePointUtf8(std::string& utf8, uint32_t cp) {
    if (cp < 0x80) {
        utf8.push_back(static_cast<char>(cp));
    } else if (cp < 0x800) {
        utf8.push_back(static_cast<char>(0xC0 | (cp >> 6)));
        utf8.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp < 0x10000) {
        utf8.push_back(static_cast<char>(0xE0 | (cp >> 12)));
        utf8.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        utf8.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else {
        utf8.push_back(static_cast<char>(0xF0 | (cp >> 18)));
        utf8.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
        utf8.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        utf8.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
}

} // namespace

void buildCanonicalUpcaseTable(std::vector<uint8_t>& out_table) {
    std::vector<uint16_t> uc(65536);
    for (uint32_t i = 0; i < 65536; ++i) {
        uc[i] = static_cast<uint16_t>(i);
    }

    static const struct { uint16_t start; uint16_t end; int16_t add; } UC_RUNS[] = {
        {0x0061, 0x007B,  -32}, {0x0451, 0x045D, -80}, {0x1F70, 0x1F72,  74},
        {0x00E0, 0x00F7,  -32}, {0x045E, 0x0460, -80}, {0x1F72, 0x1F76,  86},
        {0x00F8, 0x00FF,  -32}, {0x0561, 0x0587, -48}, {0x1F76, 0x1F78, 100},
        {0x0256, 0x0258, -205}, {0x1F00, 0x1F08,   8}, {0x1F78, 0x1F7A, 128},
        {0x028A, 0x028C, -217}, {0x1F10, 0x1F16,   8}, {0x1F7A, 0x1F7C, 112},
        {0x03AC, 0x03AD,  -38}, {0x1F20, 0x1F28,   8}, {0x1F7C, 0x1F7E, 126},
        {0x03AD, 0x03B0,  -37}, {0x1F30, 0x1F38,   8}, {0x1FB0, 0x1FB2,   8},
        {0x03B1, 0x03C2,  -32}, {0x1F40, 0x1F46,   8}, {0x1FD0, 0x1FD2,   8},
        {0x03C2, 0x03C3,  -31}, {0x1F51, 0x1F52,   8}, {0x1FE0, 0x1FE2,   8},
        {0x03C3, 0x03CC,  -32}, {0x1F53, 0x1F54,   8}, {0x1FE5, 0x1FE6,   7},
        {0x03CC, 0x03CD,  -64}, {0x1F55, 0x1F56,   8}, {0x2170, 0x2180, -16},
        {0x03CD, 0x03CF,  -63}, {0x1F57, 0x1F58,   8}, {0x24D0, 0x24EA, -26},
        {0x0430, 0x0450,  -32}, {0x1F60, 0x1F68,   8}, {0xFF41, 0xFF5B, -32}
    };
    for (const auto& r : UC_RUNS) {
        for (uint16_t i = r.start; i < r.end; ++i) {
            uc[i] = static_cast<uint16_t>(i + r.add);
        }
    }

    static const struct { uint16_t start; uint16_t end; } UC_DUPS[] = {
        {0x0100, 0x012F}, {0x01A0, 0x01A6}, {0x03E2, 0x03EF}, {0x04CB, 0x04CC},
        {0x0132, 0x0137}, {0x01B3, 0x01B7}, {0x0460, 0x0481}, {0x04D0, 0x04EB},
        {0x0139, 0x0149}, {0x01CD, 0x01DD}, {0x0490, 0x04BF}, {0x04EE, 0x04F5},
        {0x014A, 0x0178}, {0x01DE, 0x01EF}, {0x04F8, 0x04F9},
        {0x0179, 0x017E}, {0x01F4, 0x01F5}, {0x04C1, 0x04C4}, {0x1E00, 0x1E95},
        {0x01FA, 0x0218}, {0x04C7, 0x04C8}, {0x1EA0, 0x1EF9}
    };
    for (const auto& d : UC_DUPS) {
        for (uint16_t i = d.start; i < d.end; i += 2) {
            uc[i + 1] = i;
        }
    }

    static const struct { uint16_t off; uint16_t val; } UC_BYTES[] = {
        {0x00FF, 0x0178}, {0x01AD, 0x01AC}, {0x01F3, 0x01F1}, {0x0269, 0x0196},
        {0x0183, 0x0182}, {0x01B0, 0x01AF}, {0x0253, 0x0181}, {0x026F, 0x019C},
        {0x0185, 0x0184}, {0x01B9, 0x01B8}, {0x0254, 0x0186}, {0x0272, 0x019D},
        {0x0188, 0x0187}, {0x01BD, 0x01BC}, {0x0259, 0x018F}, {0x0275, 0x019F},
        {0x018C, 0x018B}, {0x01C6, 0x01C4}, {0x025B, 0x0190}, {0x0283, 0x01A9},
        {0x0192, 0x0191}, {0x01C9, 0x01C7}, {0x0260, 0x0193}, {0x0288, 0x01AE},
        {0x0199, 0x0198}, {0x01CC, 0x01CA}, {0x0263, 0x0194}, {0x0292, 0x01B7},
        {0x01A8, 0x01A7}, {0x01DD, 0x018E}, {0x0268, 0x0197}
    };
    for (const auto& b : UC_BYTES) {
        uc[b.off] = b.val;
    }

    static const struct { uint16_t first; uint16_t last; int16_t diff; uint8_t step; } NEW_UPPER[] = {
        { 0x37b, 0x37d, 0x82, 1 }, { 0x1f80, 0x1f87, 0x8, 1 }, { 0x1f90, 0x1f97, 0x8, 1 },
        { 0x1fa0, 0x1fa7, 0x8, 1 }, { 0x2c30, 0x2c5e, -0x30, 1 }, { 0x2d00, 0x2d25, -0x1c60, 1 },
        { 0x2c68, 0x2c6c, -0x1, 2 }, { 0x219, 0x21f, -0x1, 2 }, { 0x223, 0x233, -0x1, 2 },
        { 0x247, 0x24f, -0x1, 2 }, { 0x3d9, 0x3e1, -0x1, 2 }, { 0x48b, 0x48f, -0x1, 2 },
        { 0x4fb, 0x513, -0x1, 2 }, { 0x2c81, 0x2ce3, -0x1, 2 }, { 0x3f8, 0x3fb, -0x1, 3 },
        { 0x4c6, 0x4ce, -0x1, 4 }, { 0x23c, 0x242, -0x1, 6 }, { 0x4ed, 0x4f7, -0x1, 10 },
        { 0x450, 0x45d, -0x50, 13 }, { 0x2c61, 0x2c76, -0x1, 21 }, { 0x1fcc, 0x1ffc, -0x9, 48 },
        { 0x180, 0x180, 0xc3, 1 }, { 0x195, 0x195, 0x61, 1 }, { 0x19a, 0x19a, 0xa3, 1 },
        { 0x19e, 0x19e, 0x82, 1 }, { 0x1bf, 0x1bf, 0x38, 1 }, { 0x1f9, 0x1f9, -0x1, 1 },
        { 0x23a, 0x23a, 0x2a2b, 1 }, { 0x23e, 0x23e, 0x2a28, 1 }, { 0x26b, 0x26b, 0x29f7, 1 },
        { 0x27d, 0x27d, 0x29e7, 1 }, { 0x280, 0x280, -0xda, 1 }, { 0x289, 0x289, -0x45, 1 },
        { 0x28c, 0x28c, -0x47, 1 }, { 0x3f2, 0x3f2, 0x7, 1 }, { 0x4cf, 0x4cf, -0xf, 1 },
        { 0x1d7d, 0x1d7d, 0xee6, 1 }, { 0x1fb3, 0x1fb3, 0x9, 1 }, { 0x214e, 0x214e, -0x1c, 1 },
        { 0x2184, 0x2184, -0x1, 1 }, { 0x23a, 0x23e,  0x0, 4 }, { 0x250, 0x250,  0x2a1f, 2 },
        { 0x251, 0x251,  0x2a1c, 2 }, { 0x271, 0x271,  0x29fd, 2 }, { 0x371, 0x373, -0x1, 2 },
        { 0x377, 0x377, -0x1, 2 }, { 0x3c2, 0x3c2,  0x0, 2 }, { 0x3d7, 0x3d7, -0x8, 2 },
        { 0x515, 0x523, -0x1, 2 }, { 0x1efb, 0x1eff, -0x1, 2 }, { 0x1fc3, 0x1ff3,  0x9, 48 },
        { 0x1fcc, 0x1ffc,  0x0, 48 }, { 0xa641, 0xa65f, -0x1, 2 }, { 0xa663, 0xa66d, -0x1, 2 },
        { 0xa681, 0xa697, -0x1, 2 }, { 0xa723, 0xa72f, -0x1, 2 }, { 0xa733, 0xa76f, -0x1, 2 },
        { 0xa77a, 0xa77c, -0x1, 2 }, { 0xa77f, 0xa787, -0x1, 2 }, { 0xa78c, 0xa78c, -0x1, 2 }
    };
    for (const auto& u : NEW_UPPER) {
        for (uint32_t i = u.first; i <= u.last; i += u.step) {
            uc[i] = static_cast<uint16_t>(i + u.diff);
        }
    }

    out_table.resize(65536 * 2);
    for (size_t i = 0; i < 65536; ++i) {
        writeLe16(&out_table[i * 2], uc[i]);
    }
}

std::vector<uint16_t> utf8ToUtf16Units(const std::string& str, size_t max_units) {
    std::vector<uint16_t> out;
    out.reserve(std::min(str.size(), max_units));
    size_t i = 0;
    while (i < str.size() && out.size() < max_units) {
        uint8_t b0 = static_cast<uint8_t>(str[i]);
        uint32_t cp = 0xFFFD;
        if (b0 < 0x80) {
            cp = b0;
            ++i;
        } else if ((b0 & 0xE0) == 0xC0 && i + 1 < str.size() &&
                   (static_cast<uint8_t>(str[i + 1]) & 0xC0) == 0x80) {
            cp = ((b0 & 0x1F) << 6) | (static_cast<uint8_t>(str[i + 1]) & 0x3F);
            if (cp < 0x80) cp = 0xFFFD;
            i += 2;
        } else if ((b0 & 0xF0) == 0xE0 && i + 2 < str.size() &&
                   (static_cast<uint8_t>(str[i + 1]) & 0xC0) == 0x80 &&
                   (static_cast<uint8_t>(str[i + 2]) & 0xC0) == 0x80) {
            cp = ((b0 & 0x0F) << 12) |
                 ((static_cast<uint8_t>(str[i + 1]) & 0x3F) << 6) |
                 (static_cast<uint8_t>(str[i + 2]) & 0x3F);
            if (cp < 0x800 || (cp >= 0xD800 && cp <= 0xDFFF)) cp = 0xFFFD;
            i += 3;
        } else if ((b0 & 0xF8) == 0xF0 && i + 3 < str.size() &&
                   (static_cast<uint8_t>(str[i + 1]) & 0xC0) == 0x80 &&
                   (static_cast<uint8_t>(str[i + 2]) & 0xC0) == 0x80 &&
                   (static_cast<uint8_t>(str[i + 3]) & 0xC0) == 0x80) {
            cp = ((b0 & 0x07) << 18) |
                 ((static_cast<uint8_t>(str[i + 1]) & 0x3F) << 12) |
                 ((static_cast<uint8_t>(str[i + 2]) & 0x3F) << 6) |
                 (static_cast<uint8_t>(str[i + 3]) & 0x3F);
            if (cp < 0x10000 || cp > 0x10FFFF) cp = 0xFFFD;
            i += 4;
        } else {
            ++i;
        }

        if (cp <= 0xFFFF) {
            out.push_back(static_cast<uint16_t>(cp));
        } else if (out.size() + 2 <= max_units) {
            cp -= 0x10000;
            out.push_back(static_cast<uint16_t>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<uint16_t>(0xDC00 + (cp & 0x3FF)));
        } else {
            break;
        }
    }
    return out;
}

std::vector<uint8_t> utf8ToUtf16LeBytes(const std::string& str, size_t max_units) {
    auto units = utf8ToUtf16Units(str, max_units);
    std::vector<uint8_t> out(units.size() * 2);
    for (size_t i = 0; i < units.size(); ++i) {
        writeLe16(&out[i * 2], units[i]);
    }
    return out;
}

std::string utf16ToUtf8(const uint16_t* utf16, size_t length) {
    std::string utf8;
    utf8.reserve(length * 2);
    for (size_t i = 0; i < length && utf16[i] != 0; ++i) {
        uint32_t cp = utf16[i];
        if (cp >= 0xD800 && cp <= 0xDBFF) {
            if (i + 1 < length && utf16[i + 1] >= 0xDC00 && utf16[i + 1] <= 0xDFFF) {
                uint32_t low = utf16[++i];
                cp = 0x10000 + (((cp - 0xD800) << 10) | (low - 0xDC00));
            } else {
                cp = 0xFFFD;
            }
        } else if (cp >= 0xDC00 && cp <= 0xDFFF) {
            cp = 0xFFFD;
        }
        appendCodePointUtf8(utf8, cp);
    }
    return utf8;
}

} // namespace usbadvance
