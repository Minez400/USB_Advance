#include "NtfsFormatter.hpp"
#include "CommonBinaryIo.hpp"
#include "NtfsTables.hpp"
#include "UnicodeTables.hpp"
#include <algorithm>
#include <chrono>
#include <cstring>
#include <string>
#include <vector>

namespace usbadvance {

namespace {

uint64_t getNtfsTimestamp() {
    auto now_epoch = std::chrono::system_clock::now().time_since_epoch();
    int64_t unix_ns = std::chrono::duration_cast<std::chrono::nanoseconds>(now_epoch).count();
    int64_t ntfs_ticks = (unix_ns / 100) + 116444736000000000LL;
    return static_cast<uint64_t>(ntfs_ticks);
}

size_t writeResidentAttrHeader(
    uint8_t* dst,
    uint32_t type,
    uint32_t content_size,
    uint16_t attr_id,
    const std::string& attr_name = ""
) {
    auto u16_name = utf8ToUtf16LeBytes(attr_name, 255);
    uint8_t name_len = static_cast<uint8_t>(u16_name.size() / 2);
    uint16_t name_offset = (name_len > 0) ? 24 : 0;
    uint16_t value_offset = (name_len > 0) ? static_cast<uint16_t>((24 + name_len * 2 + 7) & ~7) : 24;
    uint32_t total_attr_len = (value_offset + content_size + 7) & ~7;

    std::memset(dst, 0, total_attr_len);
    writeLe32(dst + 0, type);
    writeLe32(dst + 4, total_attr_len);
    dst[8] = 0; // Resident
    dst[9] = name_len;
    writeLe16(dst + 10, name_offset);
    writeLe16(dst + 12, 0);
    writeLe16(dst + 14, attr_id);
    writeLe32(dst + 16, content_size);
    writeLe16(dst + 20, value_offset);

    if (name_len > 0) {
        std::memcpy(dst + name_offset, u16_name.data(), u16_name.size());
    }
    return value_offset;
}

// Encodes a single NTFS mapping-pair run with positive signed length & signed LCN offset.
size_t encodeSingleRunlist(uint8_t* dst, uint64_t length, int64_t lcn) {
    uint8_t len_bytes[9];
    uint8_t len_size = 0;
    uint64_t temp_len = length;
    while (temp_len > 0) {
        len_bytes[len_size++] = static_cast<uint8_t>(temp_len & 0xFF);
        temp_len >>= 8;
    }
    if (len_size == 0) {
        len_bytes[len_size++] = 0;
    } else if ((len_bytes[len_size - 1] & 0x80u) != 0 && len_size < 8) {
        // NTFS decoders sign-extend mapping-pair lengths; append 0x00 so MSB bit 7 is never treated as negative
        len_bytes[len_size++] = 0x00;
    }

    uint8_t lcn_bytes[8];
    uint8_t lcn_size = 0;
    int64_t temp_lcn = lcn;
    while (true) {
        uint8_t b = static_cast<uint8_t>(temp_lcn & 0xFF);
        lcn_bytes[lcn_size++] = b;
        temp_lcn >>= 8;
        if ((temp_lcn == 0 && (b & 0x80u) == 0) || (temp_lcn == -1 && (b & 0x80u) != 0)) break;
        if (lcn_size >= 8) break;
    }

    dst[0] = static_cast<uint8_t>((lcn_size << 4) | (len_size & 0x0Fu));
    std::memcpy(dst + 1, len_bytes, len_size);
    std::memcpy(dst + 1 + len_size, lcn_bytes, lcn_size);
    dst[1 + len_size + lcn_size] = 0x00;
    return 1 + len_size + lcn_size + 1;
}

size_t writeNonResidentAttr(
    uint8_t* dst,
    uint32_t type,
    uint64_t num_clusters,
    uint64_t data_size,
    uint32_t cluster_size,
    int64_t start_lcn,
    uint16_t attr_id,
    const std::string& attr_name = ""
) {
    auto u16_name = utf8ToUtf16LeBytes(attr_name, 255);
    uint8_t name_len = static_cast<uint8_t>(u16_name.size() / 2);
    uint16_t hdr_size = 64;
    uint16_t mp_offset = static_cast<uint16_t>(hdr_size + ((name_len * 2 + 7) & ~7));

    uint8_t runlist_buf[24] = {0};
    size_t rl_size = encodeSingleRunlist(runlist_buf, num_clusters, start_lcn);
    uint32_t total_attr_len = static_cast<uint32_t>((mp_offset + rl_size + 7) & ~7);

    std::memset(dst, 0, total_attr_len);
    writeLe32(dst + 0, type);
    writeLe32(dst + 4, total_attr_len);
    dst[8] = 1; // Non-resident
    dst[9] = name_len;
    uint16_t name_offset = (name_len > 0) ? hdr_size : 0;
    writeLe16(dst + 10, name_offset);
    writeLe16(dst + 12, 0);
    writeLe16(dst + 14, attr_id);

    uint64_t lowest_vcn = 0;
    uint64_t highest_vcn = num_clusters > 0 ? num_clusters - 1 : 0;
    writeLe64(dst + 16, lowest_vcn);
    writeLe64(dst + 24, highest_vcn);
    writeLe16(dst + 32, mp_offset);

    uint64_t allocated_size = num_clusters * cluster_size;
    writeLe64(dst + 40, allocated_size);
    writeLe64(dst + 48, data_size);
    writeLe64(dst + 56, data_size);

    if (name_len > 0) {
        std::memcpy(dst + name_offset, u16_name.data(), u16_name.size());
    }
    std::memcpy(dst + mp_offset, runlist_buf, rl_size);
    return total_attr_len;
}

size_t writeEmptyIndexRootAttr(uint8_t* dst, uint32_t cluster_size, uint16_t attr_id) {
    uint8_t idx_root[48] = {0};
    writeLe32(&idx_root[0], 0x30u); // Indexed attr = $FILE_NAME
    writeLe32(&idx_root[4], 1u);    // Collation = FILENAME
    writeLe32(&idx_root[8], 4096u); // Index Allocation Entry Size
    idx_root[12] = (cluster_size >= 4096) ? 1u : static_cast<uint8_t>(4096u / cluster_size);

    writeLe32(&idx_root[16], 16u); // First entry offset
    writeLe32(&idx_root[20], 32u); // Total size of entries
    writeLe32(&idx_root[24], 32u); // Allocated size of entries

    writeLe16(&idx_root[40], 16u);   // Entry length
    writeLe16(&idx_root[44], 0x02u); // INDEX_ENTRY_END

    size_t val_off = writeResidentAttrHeader(dst, 0x90, 48, attr_id, "$I30");
    std::memcpy(dst + val_off, idx_root, 48);
    return (val_off + 48 + 7) & ~7;
}

void buildUnusedMftRecord(uint8_t* record, uint32_t record_number, void (*fixup)(uint8_t*, uint16_t, uint16_t, uint16_t)) {
    std::memset(record, 0, 1024);
    std::memcpy(record, "FILE", 4);
    const uint16_t usa_offset = 48;
    const uint16_t usa_count = 3;
    const uint16_t seq_num = 1;
    writeLe16(record + 4, usa_offset);
    writeLe16(record + 6, usa_count);
    writeLe16(record + 16, seq_num);
    writeLe16(record + 18, 0); // link_count = 0 (unused)
    writeLe16(record + 20, 56);
    writeLe16(record + 22, 0); // flags = 0 (free)
    writeLe32(record + 24, 64); // real_size
    writeLe32(record + 28, 1024);
    writeLe16(record + 40, 0); // next_attr_instance
    writeLe32(record + 44, record_number); // NTFS 3.1 mft_record_number
    writeLe32(record + 56, 0xFFFFFFFFu);
    fixup(record, usa_offset, usa_count, seq_num);
}

void buildActiveMftRecord(
    uint8_t* record,
    uint32_t record_number,
    const std::string& name,
    uint16_t flags,
    uint32_t cluster_size,
    const NtfsClusterLayout& layout,
    const std::string& volume_label,
    void (*fixup)(uint8_t*, uint16_t, uint16_t, uint16_t)
) {
    std::memset(record, 0, 1024);
    std::memcpy(record, "FILE", 4);

    const uint16_t usa_offset = 48;
    const uint16_t usa_count = 3;
    const uint16_t seq_num = 1;
    const uint16_t first_attr_offset = 56;
    const bool is_dir = (flags & 0x0002u) != 0;

    writeLe16(record + 4, usa_offset);
    writeLe16(record + 6, usa_count);
    writeLe16(record + 16, seq_num);
    writeLe16(record + 18, 1); // link_count
    writeLe16(record + 20, first_attr_offset);
    writeLe16(record + 22, flags);
    writeLe32(record + 28, 1024);
    writeLe32(record + 44, record_number); // NTFS 3.1 mft_record_number

    size_t offset = first_attr_offset;
    uint16_t attr_id = 0;
    uint64_t now_ts = getNtfsTimestamp();

    // System metafiles (0..11) are Hidden + System (0x06)
    uint32_t std_dos_flags = 0x06u;

    // 1. $STANDARD_INFORMATION (0x10)
    {
        uint8_t std_info[48] = {0};
        writeLe64(&std_info[0], now_ts);
        writeLe64(&std_info[8], now_ts);
        writeLe64(&std_info[16], now_ts);
        writeLe64(&std_info[24], now_ts);
        writeLe32(&std_info[32], std_dos_flags);

        size_t val_off = writeResidentAttrHeader(record + offset, 0x10, 48, attr_id++);
        std::memcpy(record + offset + val_off, std_info, 48);
        offset = (offset + val_off + 48 + 7) & ~7;
    }

    // 2. $FILE_NAME (0x30)
    if (!name.empty()) {
        auto u16_name = utf8ToUtf16LeBytes(name, 255);
        uint8_t name_len = static_cast<uint8_t>(u16_name.size() / 2);
        uint32_t fn_size = 66 + static_cast<uint32_t>(u16_name.size());
        std::vector<uint8_t> fn_content(fn_size, 0);

        // Parent ref: MFT record 5 with matching sequence number 1 in top 16 bits
        uint64_t parent_ref = (static_cast<uint64_t>(seq_num) << 48) | 5ULL;
        writeLe64(&fn_content[0], parent_ref);
        writeLe64(&fn_content[8], now_ts);
        writeLe64(&fn_content[16], now_ts);
        writeLe64(&fn_content[24], now_ts);
        writeLe64(&fn_content[32], now_ts);

        uint32_t fn_flags = is_dir ? (0x10000000u | 0x06u) : 0x06u;
        writeLe32(&fn_content[56], fn_flags);
        fn_content[64] = name_len;
        // Win32 & DOS (3) only valid for <=8.3 names; longer names like "$BadClust" use Win32 (1)
        fn_content[65] = (name_len <= 8) ? 3u : 1u;
        std::memcpy(&fn_content[66], u16_name.data(), u16_name.size());

        size_t val_off = writeResidentAttrHeader(record + offset, 0x30, fn_size, attr_id++);
        std::memcpy(record + offset + val_off, fn_content.data(), fn_size);
        offset = (offset + val_off + fn_size + 7) & ~7;
    }

    switch (record_number) {
        case 0: { // $MFT
            offset += writeNonResidentAttr(
                record + offset, 0x80, layout.mft_clusters, 32768,
                cluster_size, static_cast<int64_t>(layout.mft_lcn), attr_id++
            );
            // Resident $BITMAP (0xB0): only records 0..11 are allocated (0xFF, 0x0F)
            uint8_t mft_bitmap[8] = {0xFF, 0x0F, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
            size_t val_off = writeResidentAttrHeader(record + offset, 0xB0, 8, attr_id++);
            std::memcpy(record + offset + val_off, mft_bitmap, 8);
            offset = (offset + val_off + 8 + 7) & ~7;
            break;
        }
        case 1: // $MFTMirr
            offset += writeNonResidentAttr(
                record + offset, 0x80, layout.mftmirr_clusters, 4096,
                cluster_size, static_cast<int64_t>(layout.mftmirr_lcn), attr_id++
            );
            break;
        case 2: // $LogFile
            offset += writeNonResidentAttr(
                record + offset, 0x80, layout.logfile_clusters, 2097152,
                cluster_size, static_cast<int64_t>(layout.logfile_lcn), attr_id++
            );
            break;
        case 3: { // $Volume
            std::string label = volume_label.empty() ? "USB ADVANCE" : volume_label;
            auto u16_label = utf8ToUtf16LeBytes(label, 32);
            uint32_t label_bytes = static_cast<uint32_t>(u16_label.size());
            size_t val_off = writeResidentAttrHeader(record + offset, 0x60, label_bytes, attr_id++);
            std::memcpy(record + offset + val_off, u16_label.data(), label_bytes);
            offset = (offset + val_off + label_bytes + 7) & ~7;

            uint8_t vol_info[12] = {0};
            vol_info[8] = 3; // NTFS 3.1
            vol_info[9] = 1;
            val_off = writeResidentAttrHeader(record + offset, 0x70, 12, attr_id++);
            std::memcpy(record + offset + val_off, vol_info, 12);
            offset = (offset + val_off + 12 + 7) & ~7;
            break;
        }
        case 4: // $AttrDef
            offset += writeNonResidentAttr(
                record + offset, 0x80, layout.attrdef_clusters, 2560,
                cluster_size, static_cast<int64_t>(layout.attrdef_lcn), attr_id++
            );
            break;
        case 5:  // Root directory "."
        case 11: // $Extend
            offset += writeEmptyIndexRootAttr(record + offset, cluster_size, attr_id++);
            break;
        case 6: // $Bitmap
            offset += writeNonResidentAttr(
                record + offset, 0x80, layout.bitmap_clusters, layout.bitmap_bytes,
                cluster_size, static_cast<int64_t>(layout.bitmap_lcn), attr_id++
            );
            break;
        case 7: // $Boot
            offset += writeNonResidentAttr(
                record + offset, 0x80, layout.boot_clusters, 8192,
                cluster_size, static_cast<int64_t>(layout.boot_lcn), attr_id++
            );
            break;
        case 8: { // $BadClust
            size_t val_off = writeResidentAttrHeader(record + offset, 0x80, 0, attr_id++, "$Bad");
            offset = (offset + val_off + 7) & ~7;
            break;
        }
        case 9: { // $Secure
            size_t val_off = writeResidentAttrHeader(record + offset, 0x80, 0, attr_id++, "$SDS");
            offset = (offset + val_off + 7) & ~7;
            break;
        }
        case 10: // $UpCase
            offset += writeNonResidentAttr(
                record + offset, 0x80, layout.upcase_clusters, 131072,
                cluster_size, static_cast<int64_t>(layout.upcase_lcn), attr_id++
            );
            break;
        default:
            break;
    }

    writeLe16(record + 40, attr_id); // next_attr_instance
    writeLe32(record + offset, 0xFFFFFFFFu);
    offset += 8;
    writeLe32(record + 24, static_cast<uint32_t>(offset)); // real_size

    fixup(record, usa_offset, usa_count, seq_num);
}

} // namespace

uint32_t NtfsFormatter::calculateOptimalClusterSize(uint64_t capacity_bytes, uint32_t sector_size) {
    // Scale cluster size on >16 TB drives to stay within Windows NTFS 32-bit cluster limit
    uint32_t cs = std::max(4096u, sector_size);
    while (cs < 65536u && (capacity_bytes / cs) >= 0xFFFFFFFFULL) {
        cs <<= 1;
    }
    return cs;
}

void NtfsFormatter::applyUsaFixup(uint8_t* record, uint16_t usa_offset, uint16_t usa_count, uint16_t seq_num) {
    writeLe16(record + usa_offset, seq_num);
    std::memcpy(record + usa_offset + 2, record + 510, 2);
    writeLe16(record + 510, seq_num);
    if (usa_count >= 3) {
        std::memcpy(record + usa_offset + 4, record + 1022, 2);
        writeLe16(record + 1022, seq_num);
    }
}

void NtfsFormatter::buildBootSector(
    const NativeFormatParams& params,
    uint32_t cluster_size,
    uint64_t mft_cluster,
    uint64_t mftmirr_cluster,
    uint64_t serial,
    std::vector<uint8_t>& out_boot_sector
) {
    out_boot_sector.assign(params.sector_size, 0);
    uint8_t* b = out_boot_sector.data();

    b[0] = 0xEB; b[1] = 0x52; b[2] = 0x90;
    std::memcpy(&b[3], "NTFS    ", 8);

    writeLe16(&b[0x0B], static_cast<uint16_t>(params.sector_size));
    b[0x0D] = static_cast<uint8_t>(cluster_size / params.sector_size);
    writeLe16(&b[0x0E], 0);
    b[0x15] = 0xF8;
    writeLe16(&b[0x18], 63);
    writeLe16(&b[0x1A], 255);
    uint32_t hidden = (params.start_lba > 0xFFFFFFFFULL) ? 0xFFFFFFFFu : static_cast<uint32_t>(params.start_lba);
    writeLe32(&b[0x1C], hidden);

    b[0x24] = 0x80;
    b[0x26] = 0x80;

    uint64_t total_sec = params.sector_count - 1;
    writeLe64(&b[0x28], total_sec);
    writeLe64(&b[0x30], mft_cluster);
    writeLe64(&b[0x38], mftmirr_cluster);

    b[0x40] = 0xF6; // -10 => 2^10 = 1024-byte MFT records
    // Index buffer size is always 4096 bytes: 1 cluster when cluster_size == 4096, else 0xF4 (-12 => 2^12 = 4096)
    b[0x44] = (cluster_size <= 4096) ? static_cast<uint8_t>(4096u / cluster_size) : 0xF4u;

    writeLe64(&b[0x48], serial);

    static const uint8_t BOOT_CODE[] = {
        0x0e, 0x1f, 0xbe, 0x71, 0x7c, 0xac, 0x22, 0xc0, 0x74, 0x0b, 0x56, 0xb4, 0x0e, 0xbb, 0x07, 0x00,
        0xcd, 0x10, 0x5e, 0xeb, 0xf0, 0x32, 0xe4, 0xcd, 0x16, 0xcd, 0x19, 0xeb, 0xfe,
        'A', ' ', 'd', 'i', 's', 'k', ' ', 'r', 'e', 'a', 'd', ' ', 'e', 'r', 'r', 'o', 'r', ' ',
        'o', 'c', 'c', 'u', 'r', 'r', 'e', 'd', '.', 0x0d, 0x0a, 0x00
    };
    std::memcpy(b + 0x54, BOOT_CODE, sizeof(BOOT_CODE));

    // Boot signature is ALWAYS at byte offset 510..511 (0x1FE), including on 4Kn disks
    b[510] = 0x55;
    b[511] = 0xAA;
}

bool NtfsFormatter::format(
    const NativeFormatParams& params,
    WriteSectorsFn write_fn,
    ProgressFn progress_fn
) {
    uint64_t capacity_bytes = 0;
    uint64_t end_lba = 0;
    if (!isPowerOfTwo(params.sector_size) || params.sector_size < 512 || params.sector_size > 4096 ||
        params.sector_count < 4096 ||
        !safeMulU64(params.sector_count, params.sector_size, capacity_bytes) ||
        !safeAddU64(params.start_lba, params.sector_count, end_lba)) {
        return false;
    }

    uint32_t cluster_size = params.cluster_size_bytes > 0
        ? params.cluster_size_bytes
        : calculateOptimalClusterSize(capacity_bytes, params.sector_size);

    if (!isPowerOfTwo(cluster_size) || cluster_size < 4096 || cluster_size > 65536 ||
        cluster_size < params.sector_size || (cluster_size / params.sector_size) > 128) {
        return false;
    }

    uint64_t total_sec = params.sector_count - 1;
    uint32_t sectors_per_cluster = cluster_size / params.sector_size;
    uint64_t total_clusters = total_sec / sectors_per_cluster;

    NtfsClusterLayout layout = computeNtfsLayout(total_clusters, cluster_size);
    if (total_clusters <= layout.total_system_clusters) {
        return false;
    }

    progress_fn(5.0f, "Calculating canonical NTFS 3.1 geometry and structures...");

    uint64_t serial = generateRandomU64();

    // 1. Volume Boot Record & $Boot area + Backup Boot Record
    progress_fn(12.0f, "Writing NTFS Volume Boot Record (LBA 0)...");
    std::vector<uint8_t> boot_sector;
    buildBootSector(params, cluster_size, layout.mft_lcn, layout.mftmirr_lcn, serial, boot_sector);

    std::vector<uint8_t> boot_area(static_cast<size_t>(layout.boot_clusters * cluster_size), 0);
    std::memcpy(boot_area.data(), boot_sector.data(), params.sector_size);
    if (!writeChunkedBuffer(
            write_fn, params.start_lba, boot_area.data(),
            layout.boot_clusters * sectors_per_cluster, params.sector_size
        )) {
        return false;
    }

    progress_fn(20.0f, "Writing NTFS Backup Boot Record...");
    if (!write_fn(params.start_lba + params.sector_count - 1, 1, boot_sector.data())) {
        return false;
    }

    // 2. Master File Table ($MFT) + $MFTMirr
    progress_fn(32.0f, "Generating Master File Table ($MFT)...");
    std::vector<uint8_t> mft_buffer(static_cast<size_t>(layout.mft_clusters * cluster_size), 0);

    static const struct { uint32_t id; const char* name; uint16_t flags; } META_RECORDS[] = {
        {0, "$MFT", 1}, {1, "$MFTMirr", 1}, {2, "$LogFile", 1}, {3, "$Volume", 1},
        {4, "$AttrDef", 1}, {5, ".", 3}, {6, "$Bitmap", 1}, {7, "$Boot", 1},
        {8, "$BadClust", 1}, {9, "$Secure", 1}, {10, "$UpCase", 1}, {11, "$Extend", 3}
    };
    for (const auto& rec : META_RECORDS) {
        buildActiveMftRecord(
            &mft_buffer[rec.id * 1024], rec.id, rec.name, rec.flags,
            cluster_size, layout, params.volume_label, &NtfsFormatter::applyUsaFixup
        );
    }
    for (uint32_t r = 12; r < 32; ++r) {
        buildUnusedMftRecord(&mft_buffer[r * 1024], r, &NtfsFormatter::applyUsaFixup);
    }

    uint64_t mft_lba = params.start_lba + (layout.mft_lcn * sectors_per_cluster);
    if (!writeChunkedBuffer(write_fn, mft_lba, mft_buffer.data(), mft_buffer.size() / params.sector_size, params.sector_size)) {
        return false;
    }

    progress_fn(48.0f, "Writing $MFTMirr mirror records...");
    std::vector<uint8_t> mftmirr_buffer(static_cast<size_t>(layout.mftmirr_clusters * cluster_size), 0);
    std::memcpy(mftmirr_buffer.data(), mft_buffer.data(), 4096);
    uint64_t mftmirr_lba = params.start_lba + (layout.mftmirr_lcn * sectors_per_cluster);
    if (!writeChunkedBuffer(
            write_fn, mftmirr_lba, mftmirr_buffer.data(),
            mftmirr_buffer.size() / params.sector_size, params.sector_size
        )) {
        return false;
    }

    // 3. $AttrDef
    progress_fn(55.0f, "Writing $AttrDef schema definitions...");
    std::vector<uint8_t> attrdef_raw;
    buildNtfs31AttrDef(attrdef_raw);
    std::vector<uint8_t> attrdef_area(static_cast<size_t>(layout.attrdef_clusters * cluster_size), 0);
    std::memcpy(attrdef_area.data(), attrdef_raw.data(), attrdef_raw.size());
    uint64_t attrdef_lba = params.start_lba + (layout.attrdef_lcn * sectors_per_cluster);
    if (!writeChunkedBuffer(
            write_fn, attrdef_lba, attrdef_area.data(),
            attrdef_area.size() / params.sector_size, params.sector_size
        )) {
        return false;
    }

    // 4. $LogFile (2 MB prefilled with 0xFF in 64 KB chunks)
    progress_fn(65.0f, "Pre-allocating $LogFile transaction journal (2 MB)...");
    std::vector<uint8_t> logfile_chunk(64 * 1024, 0xFF);
    uint32_t logfile_chunk_sectors = static_cast<uint32_t>(logfile_chunk.size() / params.sector_size);
    uint64_t logfile_start_lba = params.start_lba + (layout.logfile_lcn * sectors_per_cluster);
    uint64_t logfile_total_sectors = layout.logfile_clusters * sectors_per_cluster;
    uint64_t written_sectors = 0;
    while (written_sectors < logfile_total_sectors) {
        uint32_t to_write = static_cast<uint32_t>(
            std::min<uint64_t>(logfile_chunk_sectors, logfile_total_sectors - written_sectors)
        );
        if (!write_fn(logfile_start_lba + written_sectors, to_write, logfile_chunk.data())) {
            return false;
        }
        written_sectors += to_write;
    }

    // 5. Canonical $UpCase table (128 KB)
    progress_fn(80.0f, "Generating Unicode $UpCase table (128 KB)...");
    std::vector<uint8_t> upcase_raw;
    buildCanonicalUpcaseTable(upcase_raw);
    std::vector<uint8_t> upcase_area(static_cast<size_t>(layout.upcase_clusters * cluster_size), 0);
    std::memcpy(upcase_area.data(), upcase_raw.data(), upcase_raw.size());
    uint64_t upcase_lba = params.start_lba + (layout.upcase_lcn * sectors_per_cluster);
    if (!writeChunkedBuffer(
            write_fn, upcase_lba, upcase_area.data(),
            upcase_area.size() / params.sector_size, params.sector_size
        )) {
        return false;
    }

    // 6. Stream $Bitmap (marks clusters 0..total_system_clusters-1 AND trailing padding bits beyond total_clusters as 1)
    progress_fn(90.0f, "Generating volume cluster bitmap ($Bitmap)...");
    uint64_t bitmap_alloc_bytes = layout.bitmap_clusters * cluster_size;
    const uint64_t chunk_capacity = 64ULL * 1024ULL;
    std::vector<uint8_t> bitmap_chunk(static_cast<size_t>(std::min(chunk_capacity, bitmap_alloc_bytes)), 0);
    uint64_t bitmap_lba = params.start_lba + (layout.bitmap_lcn * sectors_per_cluster);
    uint64_t written_bytes = 0;

    while (written_bytes < bitmap_alloc_bytes) {
        uint64_t this_bytes = std::min<uint64_t>(bitmap_chunk.size(), bitmap_alloc_bytes - written_bytes);
        for (uint64_t b = 0; b < this_bytes; ++b) {
            uint64_t bit_start = (written_bytes + b) * 8;
            uint8_t val = 0;
            for (uint8_t bit = 0; bit < 8; ++bit) {
                uint64_t cluster_idx = bit_start + bit;
                if (cluster_idx < layout.total_system_clusters || cluster_idx >= total_clusters) {
                    val |= static_cast<uint8_t>(1u << bit);
                }
            }
            bitmap_chunk[b] = val;
        }
        uint32_t chunk_sectors = static_cast<uint32_t>(this_bytes / params.sector_size);
        if (!write_fn(bitmap_lba + (written_bytes / params.sector_size), chunk_sectors, bitmap_chunk.data())) {
            return false;
        }
        written_bytes += this_bytes;
    }

    if (!params.quick_format && total_clusters > layout.total_system_clusters) {
        progress_fn(94.0f, "Performing full zero wipe of data clusters...");
        uint64_t wipe_lba = params.start_lba + (layout.total_system_clusters * sectors_per_cluster);
        uint64_t wipe_sectors = (total_clusters - layout.total_system_clusters) * sectors_per_cluster;
        if (!writeChunkedZeroes(write_fn, wipe_lba, wipe_sectors, params.sector_size)) {
            return false;
        }
    }

    progress_fn(98.0f, "Finalizing NTFS structures and flushing buffers...");
    return true;
}

} // namespace usbadvance
