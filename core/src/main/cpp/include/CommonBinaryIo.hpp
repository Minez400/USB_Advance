#pragma once

#include <algorithm>
#include <cstdint>
#include <cstring>
#include <limits>
#include <random>
#include <vector>
#include "NativeBlockIo.hpp"

namespace usbadvance {

inline bool isPowerOfTwo(uint32_t value) {
    return value != 0 && (value & (value - 1)) == 0;
}

inline bool safeMulU64(uint64_t a, uint64_t b, uint64_t& out) {
    if (a != 0 && b > std::numeric_limits<uint64_t>::max() / a) {
        return false;
    }
    out = a * b;
    return true;
}

inline bool safeAddU64(uint64_t a, uint64_t b, uint64_t& out) {
    if (b > std::numeric_limits<uint64_t>::max() - a) {
        return false;
    }
    out = a + b;
    return true;
}

inline uint16_t readLe16(const uint8_t* src) {
    return static_cast<uint16_t>(src[0]) |
           (static_cast<uint16_t>(src[1]) << 8);
}

inline uint32_t readLe32(const uint8_t* src) {
    return static_cast<uint32_t>(src[0]) |
           (static_cast<uint32_t>(src[1]) << 8) |
           (static_cast<uint32_t>(src[2]) << 16) |
           (static_cast<uint32_t>(src[3]) << 24);
}

inline uint64_t readLe64(const uint8_t* src) {
    return static_cast<uint64_t>(readLe32(src)) |
           (static_cast<uint64_t>(readLe32(src + 4)) << 32);
}

inline void writeLe16(uint8_t* dst, uint16_t val) {
    dst[0] = static_cast<uint8_t>(val & 0xFFu);
    dst[1] = static_cast<uint8_t>((val >> 8) & 0xFFu);
}

inline void writeLe32(uint8_t* dst, uint32_t val) {
    dst[0] = static_cast<uint8_t>(val & 0xFFu);
    dst[1] = static_cast<uint8_t>((val >> 8) & 0xFFu);
    dst[2] = static_cast<uint8_t>((val >> 16) & 0xFFu);
    dst[3] = static_cast<uint8_t>((val >> 24) & 0xFFu);
}

inline void writeLe64(uint8_t* dst, uint64_t val) {
    writeLe32(dst, static_cast<uint32_t>(val & 0xFFFFFFFFULL));
    writeLe32(dst + 4, static_cast<uint32_t>(val >> 32));
}

inline uint32_t generateRandomU32() {
    std::random_device rd;
    uint32_t val = rd();
    return val == 0 ? 0x55534241u : val;
}

inline uint64_t generateRandomU64() {
    std::random_device rd;
    uint64_t hi = static_cast<uint64_t>(rd());
    uint64_t lo = static_cast<uint64_t>(rd());
    uint64_t val = (hi << 32) | lo;
    return val == 0 ? 0x5553424144564E43ULL : val;
}

inline void generateUuidV4(uint8_t out[16]) {
    uint64_t p1 = generateRandomU64();
    uint64_t p2 = generateRandomU64();
    std::memcpy(out, &p1, 8);
    std::memcpy(out + 8, &p2, 8);
    // RFC 4122 version 4 and variant 10xx
    out[6] = static_cast<uint8_t>((out[6] & 0x0Fu) | 0x40u);
    out[8] = static_cast<uint8_t>((out[8] & 0x3Fu) | 0x80u);
}

inline bool writeChunkedZeroes(
    const WriteSectorsFn& write_fn,
    uint64_t start_lba,
    uint64_t total_sectors,
    uint32_t sector_size,
    uint32_t max_chunk_bytes = 64u * 1024u
) {
    if (total_sectors == 0) return true;
    const uint32_t max_chunk_sectors = std::max(1u, max_chunk_bytes / sector_size);
    const uint32_t alloc_sectors = static_cast<uint32_t>(
        std::min<uint64_t>(total_sectors, max_chunk_sectors)
    );
    std::vector<uint8_t> zeros(static_cast<size_t>(alloc_sectors) * sector_size, 0);

    uint64_t written = 0;
    while (written < total_sectors) {
        uint32_t batch = static_cast<uint32_t>(
            std::min<uint64_t>(alloc_sectors, total_sectors - written)
        );
        if (!write_fn(start_lba + written, batch, zeros.data())) {
            return false;
        }
        written += batch;
    }
    return true;
}

inline bool writeChunkedBuffer(
    const WriteSectorsFn& write_fn,
    uint64_t start_lba,
    const uint8_t* data,
    uint64_t total_sectors,
    uint32_t sector_size,
    uint32_t max_chunk_bytes = 64u * 1024u
) {
    if (total_sectors == 0) return true;
    const uint32_t max_chunk_sectors = std::max(1u, max_chunk_bytes / sector_size);
    uint64_t written = 0;
    while (written < total_sectors) {
        uint32_t batch = static_cast<uint32_t>(
            std::min<uint64_t>(max_chunk_sectors, total_sectors - written)
        );
        if (!write_fn(start_lba + written, batch, data + (written * sector_size))) {
            return false;
        }
        written += batch;
    }
    return true;
}

} // namespace usbadvance
