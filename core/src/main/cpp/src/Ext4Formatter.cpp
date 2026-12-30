#include "Ext4Formatter.hpp"
#include "CommonBinaryIo.hpp"
#include <algorithm>
#include <chrono>
#include <cstring>
#include <vector>

namespace usbadvance {

namespace {

bool isPowerOf(uint32_t value, uint32_t base) {
    if (value < base) return false;
    while (value % base == 0) {
        value /= base;
    }
    return value == 1;
}

bool groupHasSuperBackup(uint32_t group) {
    return group == 0 || group == 1 || isPowerOf(group, 3) || isPowerOf(group, 5) || isPowerOf(group, 7);
}

} // namespace

uint32_t Ext4Formatter::calculateOptimalBlockSize(uint64_t capacity_bytes, uint32_t sector_size) {
    uint32_t preferred = (capacity_bytes < 512ULL * 1024 * 1024) ? 1024u : 4096u;
    return std::max(preferred, sector_size);
}

bool Ext4Formatter::format(
    const NativeFormatParams& params,
    WriteSectorsFn write_fn,
    ProgressFn progress_fn
) {
    progress_fn(5.0f, "Calculating ext4 geometry and block groups...");

    const uint32_t sector_size = params.sector_size;
    const uint64_t total_sectors = params.sector_count;
    uint64_t capacity_bytes = 0;
    uint64_t end_lba = 0;
    if (!isPowerOfTwo(sector_size) || sector_size < 512 || sector_size > 4096 ||
        total_sectors < 1024 ||
        !safeMulU64(total_sectors, sector_size, capacity_bytes) ||
        !safeAddU64(params.start_lba, total_sectors, end_lba)) {
        return false;
    }

    uint32_t block_size = params.cluster_size_bytes;
    if (block_size == 0) {
        block_size = calculateOptimalBlockSize(capacity_bytes, sector_size);
    } else if (block_size > 4096) {
        block_size = 4096;
    }
    if (!isPowerOfTwo(block_size) || block_size < 1024 || block_size > 4096 || block_size < sector_size) {
        return false;
    }

    const uint32_t sectors_per_block = block_size / sector_size;
    uint64_t total_blocks = capacity_bytes / block_size;
    const uint32_t s_first_data_block = (block_size == 1024) ? 1u : 0u;
    const uint32_t s_log_block_size = (block_size == 1024) ? 0u : ((block_size == 2048) ? 1u : 2u);
    const uint32_t blocks_per_group = block_size * 8u;
    if (total_blocks <= s_first_data_block + 64) {
        return false;
    }

    const uint32_t inode_size = 256;
    const uint16_t desc_size = 64; // Required by INCOMPAT_64BIT

    uint64_t usable_blocks = total_blocks - s_first_data_block;
    uint64_t num_groups_64 = (usable_blocks + blocks_per_group - 1) / blocks_per_group;
    if (num_groups_64 == 0 || num_groups_64 > 0xFFFFFFFFULL) {
        return false;
    }
    uint32_t num_groups = static_cast<uint32_t>(num_groups_64);

    uint64_t grp0_max_blocks = std::min<uint64_t>(blocks_per_group, usable_blocks);
    uint32_t inodes_per_group = 8192u;
    uint64_t max_itbl_blocks = std::max<uint64_t>(4, grp0_max_blocks / 4);
    uint32_t max_inodes_fit = static_cast<uint32_t>((max_itbl_blocks * block_size) / inode_size);
    if (inodes_per_group > max_inodes_fit) {
        inodes_per_group = (max_inodes_fit / 8u) * 8u;
    }
    if (inodes_per_group < 16u) {
        return false;
    }

    uint32_t itbl_blocks = (inodes_per_group * inode_size) / block_size;
    uint64_t gdt_bytes_64 = static_cast<uint64_t>(num_groups) * desc_size;
    uint64_t gdt_blocks_64 = (gdt_bytes_64 + block_size - 1) / block_size;
    if (gdt_blocks_64 == 0 || gdt_blocks_64 > 0xFFFFFFFFULL) {
        return false;
    }
    uint32_t gdt_blocks = static_cast<uint32_t>(gdt_blocks_64);

    while (num_groups > 1) {
        uint32_t last = num_groups - 1;
        uint64_t last_start = s_first_data_block + static_cast<uint64_t>(last) * blocks_per_group;
        uint64_t last_blocks = total_blocks - last_start;
        uint32_t last_overhead = groupHasSuperBackup(last) ? (1u + gdt_blocks) : 0u;
        uint64_t last_needed = static_cast<uint64_t>(last_overhead) + 2u + itbl_blocks + 1u;
        if (last_blocks >= last_needed) {
            break;
        }
        total_blocks = last_start;
        num_groups--;
        gdt_blocks = static_cast<uint32_t>(
            (static_cast<uint64_t>(num_groups) * desc_size + block_size - 1) / block_size
        );
    }

    uint64_t grp0_blocks = std::min<uint64_t>(blocks_per_group, total_blocks - s_first_data_block);
    uint64_t grp0_used = static_cast<uint64_t>(1u + gdt_blocks + 2u + itbl_blocks + 1u);
    if (grp0_blocks <= grp0_used) {
        return false;
    }

    const uint64_t total_inodes = static_cast<uint64_t>(num_groups) * inodes_per_group;
    if (total_inodes <= 10 || total_inodes > 0xFFFFFFFFULL) {
        return false;
    }

    // Unix epoch seconds (NOT raw nanoseconds/microseconds!)
    auto now_sec = std::chrono::duration_cast<std::chrono::seconds>(
        std::chrono::system_clock::now().time_since_epoch()
    ).count();
    uint32_t format_time = static_cast<uint32_t>(now_sec > 0 ? now_sec : 0);

    progress_fn(20.0f, "Computing Block Group Descriptors and free counts...");

    std::vector<uint8_t> gdt_data(static_cast<size_t>(gdt_blocks) * block_size, 0);
    uint64_t total_free_blocks = 0;

    for (uint32_t g = 0; g < num_groups; ++g) {
        uint8_t* desc = &gdt_data[static_cast<size_t>(g) * desc_size];
        uint64_t grp_start_block = s_first_data_block + static_cast<uint64_t>(g) * blocks_per_group;
        uint64_t grp_blocks = (g == num_groups - 1) ? (total_blocks - grp_start_block) : blocks_per_group;

        uint32_t reserved_overhead = groupHasSuperBackup(g) ? (1u + gdt_blocks) : 0u;
        uint64_t block_bitmap = grp_start_block + reserved_overhead;
        uint64_t inode_bitmap = block_bitmap + 1u;
        uint64_t inode_table = inode_bitmap + 1u;

        uint64_t used_in_grp = static_cast<uint64_t>(reserved_overhead) + 2u + itbl_blocks + (g == 0 ? 1u : 0u);
        if (used_in_grp > grp_blocks) {
            return false;
        }
        uint32_t grp_free_blocks = static_cast<uint32_t>(grp_blocks - used_in_grp);
        total_free_blocks += grp_free_blocks;

        // Only reserved inodes 1..10 are allocated in Group 0 (no orphaned inode 11 lost+found)
        uint32_t grp_free_inodes = (g == 0) ? (inodes_per_group - 10u) : inodes_per_group;

        writeLe32(&desc[0], static_cast<uint32_t>(block_bitmap & 0xFFFFFFFFULL));
        writeLe32(&desc[4], static_cast<uint32_t>(inode_bitmap & 0xFFFFFFFFULL));
        writeLe32(&desc[8], static_cast<uint32_t>(inode_table & 0xFFFFFFFFULL));
        writeLe16(&desc[12], static_cast<uint16_t>(grp_free_blocks & 0xFFFFu));
        writeLe16(&desc[14], static_cast<uint16_t>(grp_free_inodes & 0xFFFFu));
        writeLe16(&desc[16], (g == 0) ? 1u : 0u); // Only root directory exists
        writeLe16(&desc[18], 0x0004u); // EXT4_BG_INODE_ZEROED (all inode tables are zeroed below)

        writeLe32(&desc[32], static_cast<uint32_t>(block_bitmap >> 32));
        writeLe32(&desc[36], static_cast<uint32_t>(inode_bitmap >> 32));
        writeLe32(&desc[40], static_cast<uint32_t>(inode_table >> 32));
        writeLe16(&desc[44], static_cast<uint16_t>((grp_free_blocks >> 16) & 0xFFFFu));
        writeLe16(&desc[46], static_cast<uint16_t>((grp_free_inodes >> 16) & 0xFFFFu));
    }

    progress_fn(35.0f, "Constructing ext4 Superblock...");

    std::vector<uint8_t> sb_data(1024, 0);
    uint64_t reserved_blocks = total_blocks / 20u;

    writeLe32(&sb_data[0], static_cast<uint32_t>(total_inodes));
    writeLe32(&sb_data[4], static_cast<uint32_t>(total_blocks & 0xFFFFFFFFULL));
    writeLe32(&sb_data[8], static_cast<uint32_t>(reserved_blocks & 0xFFFFFFFFULL));
    writeLe32(&sb_data[12], static_cast<uint32_t>(total_free_blocks & 0xFFFFFFFFULL));
    writeLe32(&sb_data[16], static_cast<uint32_t>(total_inodes - 10u));
    writeLe32(&sb_data[20], s_first_data_block);
    writeLe32(&sb_data[24], s_log_block_size);
    writeLe32(&sb_data[28], s_log_block_size);
    writeLe32(&sb_data[32], blocks_per_group);
    writeLe32(&sb_data[36], blocks_per_group);
    writeLe32(&sb_data[40], inodes_per_group);
    writeLe32(&sb_data[44], format_time);
    writeLe32(&sb_data[48], format_time);
    writeLe16(&sb_data[56], 0xEF53u);
    writeLe16(&sb_data[58], 1u); // EXT4_VALID_FS
    writeLe16(&sb_data[60], 1u); // EXT4_ERRORS_CONTINUE
    writeLe32(&sb_data[64], format_time);
    writeLe32(&sb_data[76], 0u); // EXT4_OS_LINUX
    writeLe32(&sb_data[80], 1u); // EXT4_DYNAMIC_REV
    writeLe16(&sb_data[84], 11u); // s_first_ino
    writeLe16(&sb_data[88], static_cast<uint16_t>(inode_size));

    // Correct ext4 superblock feature flags (no HAS_JOURNAL since no JBD2 journal inode is created):
    // COMPAT:    EXT_ATTR (0x08)
    // INCOMPAT:  FILETYPE (0x02) | EXTENTS (0x40) | 64BIT (0x80)
    // RO_COMPAT: SPARSE_SUPER (0x01) | LARGE_FILE (0x02) | HUGE_FILE (0x08)
    uint32_t feat_compat = 0x08u;
    uint32_t feat_incompat = 0x02u | 0x40u | 0x80u;
    uint32_t feat_ro_compat = 0x01u | 0x02u | 0x08u;

    writeLe32(&sb_data[92], feat_compat);
    writeLe32(&sb_data[96], feat_incompat);
    writeLe32(&sb_data[100], feat_ro_compat);

    generateUuidV4(&sb_data[104]);

    std::string label = params.volume_label.empty() ? "EXT4_USB" : params.volume_label;
    if (label.length() > 16) label.resize(16);
    std::memcpy(&sb_data[120], label.data(), label.length());

    writeLe16(&sb_data[254], desc_size);
    writeLe32(&sb_data[336], static_cast<uint32_t>(total_blocks >> 32));
    writeLe32(&sb_data[340], static_cast<uint32_t>(reserved_blocks >> 32));
    writeLe32(&sb_data[344], static_cast<uint32_t>(total_free_blocks >> 32));

    progress_fn(45.0f, "Writing ext4 Superblock and Group Descriptor Tables...");

    if (block_size == 1024) {
        std::vector<uint8_t> boot_pad(1024, 0);
        if (!write_fn(params.start_lba, sectors_per_block, boot_pad.data())) return false;
        if (!write_fn(params.start_lba + sectors_per_block, sectors_per_block, sb_data.data())) return false;
    } else {
        std::vector<uint8_t> block0(block_size, 0);
        std::memcpy(&block0[1024], sb_data.data(), 1024);
        if (!write_fn(params.start_lba, sectors_per_block, block0.data())) return false;
    }

    uint64_t gdt_lba = params.start_lba + (static_cast<uint64_t>(s_first_data_block + 1u) * sectors_per_block);
    uint64_t gdt_sectors = static_cast<uint64_t>(gdt_blocks) * sectors_per_block;
    if (!writeChunkedBuffer(write_fn, gdt_lba, gdt_data.data(), gdt_sectors, sector_size)) return false;

    progress_fn(55.0f, "Writing Block Group bitmaps and zeroing inode tables...");

    // Combined 2-block buffer for adjacent block_bitmap + inode_bitmap (cuts USB round-trips in half)
    std::vector<uint8_t> combined_bitmaps(static_cast<size_t>(block_size) * 2, 0);
    std::vector<uint8_t> backup_sb(block_size, 0);

    for (uint32_t g = 0; g < num_groups; ++g) {
        uint64_t grp_start_block = s_first_data_block + static_cast<uint64_t>(g) * blocks_per_group;
        uint64_t grp_blocks = (g == num_groups - 1) ? (total_blocks - grp_start_block) : blocks_per_group;
        bool has_backup = groupHasSuperBackup(g);
        uint32_t reserved_overhead = has_backup ? (1u + gdt_blocks) : 0u;

        if (g > 0 && has_backup) {
            std::memset(backup_sb.data(), 0, block_size);
            std::memcpy(backup_sb.data(), sb_data.data(), 1024);
            writeLe16(&backup_sb[90], static_cast<uint16_t>(g));
            uint64_t grp_sb_lba = params.start_lba + (grp_start_block * sectors_per_block);
            if (!write_fn(grp_sb_lba, sectors_per_block, backup_sb.data())) return false;
            if (!writeChunkedBuffer(write_fn, grp_sb_lba + sectors_per_block, gdt_data.data(), gdt_sectors, sector_size)) {
                return false;
            }
        }

        std::memset(combined_bitmaps.data(), 0, combined_bitmaps.size());
        uint8_t* block_bitmap_data = combined_bitmaps.data();
        uint8_t* inode_bitmap_data = combined_bitmaps.data() + block_size;

        uint64_t used_in_grp = static_cast<uint64_t>(reserved_overhead) + 2u + itbl_blocks + (g == 0 ? 1u : 0u);
        for (uint64_t b = 0; b < used_in_grp; ++b) {
            block_bitmap_data[b / 8] |= static_cast<uint8_t>(1u << (b % 8));
        }
        uint32_t total_bitmap_bits = block_size * 8u;
        for (uint32_t b = static_cast<uint32_t>(grp_blocks); b < total_bitmap_bits; ++b) {
            block_bitmap_data[b / 8] |= static_cast<uint8_t>(1u << (b % 8));
        }

        if (g == 0) {
            inode_bitmap_data[0] = 0xFF; // Inodes 1..8
            inode_bitmap_data[1] = 0x03; // Inodes 9..10
        }
        for (uint32_t i = inodes_per_group; i < total_bitmap_bits; ++i) {
            inode_bitmap_data[i / 8] |= static_cast<uint8_t>(1u << (i % 8));
        }

        uint64_t bbm_lba = params.start_lba + ((grp_start_block + reserved_overhead) * sectors_per_block);
        if (!write_fn(bbm_lba, sectors_per_block * 2u, combined_bitmaps.data())) return false;

        // Always zero every group's inode table so Linux never reads stale garbage as live inodes
        uint64_t itbl_start_block = grp_start_block + reserved_overhead + 2u;
        uint32_t start_blk = (g == 0) ? 1u : 0u;
        uint64_t zero_itbl_sectors = static_cast<uint64_t>(itbl_blocks - start_blk) * sectors_per_block;
        uint64_t itbl_lba = params.start_lba + ((itbl_start_block + start_blk) * sectors_per_block);
        if (!writeChunkedZeroes(write_fn, itbl_lba, zero_itbl_sectors, sector_size)) return false;

        if (!params.quick_format && grp_blocks > used_in_grp) {
            uint64_t data_start_lba = params.start_lba + ((grp_start_block + used_in_grp) * sectors_per_block);
            uint64_t data_sectors = (grp_blocks - used_in_grp) * sectors_per_block;
            if (!writeChunkedZeroes(write_fn, data_start_lba, data_sectors, sector_size)) return false;
        }
    }

    progress_fn(88.0f, "Creating Root Directory Inode (Inode 2)...");

    uint32_t grp0_reserved = 1u + gdt_blocks;
    uint32_t group0_itbl_block = s_first_data_block + grp0_reserved + 2u;
    uint32_t root_data_block = group0_itbl_block + itbl_blocks;

    std::vector<uint8_t> inode_table_block(block_size, 0);
    uint8_t* root_inode = &inode_table_block[1 * inode_size];

    writeLe16(&root_inode[0], 0x41EDu); // Directory 0755
    writeLe16(&root_inode[2], 0u);
    writeLe32(&root_inode[4], block_size);
    writeLe32(&root_inode[8], format_time);
    writeLe32(&root_inode[12], format_time);
    writeLe32(&root_inode[16], format_time);
    writeLe16(&root_inode[26], 2u);
    // i_blocks_lo is ALWAYS measured in 512-byte units when EXT4_HUGE_FILE_FL is clear (even on 4Kn media)
    writeLe32(&root_inode[28], block_size / 512u);
    writeLe32(&root_inode[32], 0x00080000u); // EXT4_EXTENTS_FL

    writeLe16(&root_inode[40], 0xF30Au);
    writeLe16(&root_inode[42], 1u);
    writeLe16(&root_inode[44], 4u);
    writeLe16(&root_inode[46], 0u);

    writeLe32(&root_inode[52], 0u);
    writeLe16(&root_inode[56], 1u);
    writeLe16(&root_inode[58], 0u);
    writeLe32(&root_inode[60], root_data_block);

    uint64_t inode_table_lba = params.start_lba + (static_cast<uint64_t>(group0_itbl_block) * sectors_per_block);
    if (!write_fn(inode_table_lba, sectors_per_block, inode_table_block.data())) return false;

    std::vector<uint8_t> dir_block(block_size, 0);
    writeLe32(&dir_block[0], 2u);
    writeLe16(&dir_block[4], 12u);
    dir_block[6] = 1;
    dir_block[7] = 2;
    dir_block[8] = '.';

    writeLe32(&dir_block[12], 2u);
    writeLe16(&dir_block[16], static_cast<uint16_t>(block_size - 12u));
    dir_block[18] = 2;
    dir_block[19] = 2;
    dir_block[20] = '.';
    dir_block[21] = '.';

    uint64_t root_data_lba = params.start_lba + (static_cast<uint64_t>(root_data_block) * sectors_per_block);
    if (!write_fn(root_data_lba, sectors_per_block, dir_block.data())) return false;

    progress_fn(100.0f, "ext4 formatting completed successfully!");
    return true;
}

} // namespace usbadvance
