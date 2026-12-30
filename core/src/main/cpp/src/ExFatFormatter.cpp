#include "ExFatFormatter.hpp"
#include "CommonBinaryIo.hpp"
#include "UnicodeTables.hpp"
#include <algorithm>
#include <cstring>
#include <vector>

namespace usbadvance {

namespace {

bool isIllegalExFatLabelChar(uint16_t ch) {
    if (ch < 0x20) return true;
    switch (ch) {
        case '<': case '>': case ':': case '"': case '/':
        case '\\': case '|': case '?': case '*':
            return true;
        default:
            return false;
    }
}

uint32_t fatEntryForCluster(
    uint64_t cluster,
    uint32_t bitmap_clusters,
    uint32_t upcase_cluster,
    uint32_t upcase_clusters,
    uint32_t root_dir_cluster
) {
    if (cluster == 0) return 0xFFFFFFF8u;
    if (cluster == 1) return 0xFFFFFFFFu;
    if (cluster >= 2 && cluster < 2ULL + bitmap_clusters) {
        return (cluster == 1ULL + bitmap_clusters) ? 0xFFFFFFFFu : static_cast<uint32_t>(cluster + 1);
    }
    if (cluster >= upcase_cluster && cluster < static_cast<uint64_t>(upcase_cluster) + upcase_clusters) {
        return (cluster == static_cast<uint64_t>(upcase_cluster) + upcase_clusters - 1)
            ? 0xFFFFFFFFu
            : static_cast<uint32_t>(cluster + 1);
    }
    if (cluster == root_dir_cluster) {
        return 0xFFFFFFFFu;
    }
    return 0;
}

} // namespace

uint32_t ExFatFormatter::calculateBootChecksum(const uint8_t* sectors_data, size_t length) {
    uint32_t checksum = 0;
    for (size_t i = 0; i < length; ++i) {
        if (i == 106 || i == 107 || i == 112) {
            continue;
        }
        checksum = ((checksum << 31) | (checksum >> 1)) + sectors_data[i];
    }
    return checksum;
}

uint32_t ExFatFormatter::calculateOptimalClusterSize(uint64_t capacity_bytes) {
    if (capacity_bytes <= 32ULL * 1024 * 1024) {
        return 4096;
    } else if (capacity_bytes <= 256ULL * 1024 * 1024) {
        return 8192;
    } else if (capacity_bytes <= 32ULL * 1024 * 1024 * 1024) {
        return 32768;
    } else {
        return 131072;
    }
}

bool ExFatFormatter::format(
    const NativeFormatParams& params,
    WriteSectorsFn write_fn,
    ProgressFn progress_fn
) {
    progress_fn(5.0f, "Calculating exFAT geometry...");

    const uint32_t sector_size = params.sector_size;
    const uint64_t total_sectors = params.sector_count;
    uint64_t capacity_bytes = 0;
    uint64_t end_lba = 0;
    if (!isPowerOfTwo(sector_size) || sector_size < 512 || sector_size > 4096 ||
        total_sectors < 256 ||
        !safeMulU64(total_sectors, sector_size, capacity_bytes) ||
        !safeAddU64(params.start_lba, total_sectors, end_lba)) {
        return false;
    }

    uint32_t cluster_size = params.cluster_size_bytes;
    if (cluster_size == 0) {
        cluster_size = std::max(sector_size, calculateOptimalClusterSize(capacity_bytes));
    }
    if (!isPowerOfTwo(cluster_size) || cluster_size < sector_size || cluster_size > 33554432u) {
        return false;
    }

    uint8_t sector_shift = 0;
    while ((1u << sector_shift) < sector_size) sector_shift++;

    uint8_t cluster_shift = 0;
    uint32_t temp_spc = cluster_size / sector_size;
    while ((1u << cluster_shift) < temp_spc) cluster_shift++;
    if (static_cast<uint32_t>(sector_shift) + cluster_shift > 25u) {
        return false;
    }

    const uint32_t fat_offset = 24;
    const uint32_t sectors_per_cluster = 1u << cluster_shift;

    uint64_t estimated_clusters = (total_sectors - fat_offset) / sectors_per_cluster;
    uint64_t fat_length_sectors_64 = ((estimated_clusters + 2) * 4 + sector_size - 1) / sector_size;
    if (fat_length_sectors_64 == 0 || fat_length_sectors_64 > 0xFFFFFFFFULL) {
        return false;
    }
    uint32_t fat_length_sectors = static_cast<uint32_t>(fat_length_sectors_64);

    uint64_t cluster_heap_offset_64 = static_cast<uint64_t>(fat_offset) + fat_length_sectors;
    uint64_t misalignment = cluster_heap_offset_64 % sectors_per_cluster;
    if (misalignment != 0) {
        cluster_heap_offset_64 += (sectors_per_cluster - misalignment);
    }
    if (cluster_heap_offset_64 >= total_sectors || cluster_heap_offset_64 > 0xFFFFFFFFULL) {
        return false;
    }
    uint32_t cluster_heap_offset = static_cast<uint32_t>(cluster_heap_offset_64);

    uint64_t cluster_count_64 = (total_sectors - cluster_heap_offset) / sectors_per_cluster;
    if (cluster_count_64 < 16 || cluster_count_64 > 0xFFFFFFF5ULL) {
        return false;
    }
    uint32_t cluster_count = static_cast<uint32_t>(cluster_count_64);

    uint64_t bitmap_bytes = (static_cast<uint64_t>(cluster_count) + 7) / 8;
    uint64_t bitmap_clusters_64 = (bitmap_bytes + cluster_size - 1) / cluster_size;
    uint32_t upcase_clusters = (131072u + cluster_size - 1) / cluster_size;
    uint64_t total_meta_clusters = bitmap_clusters_64 + upcase_clusters + 1;
    if (total_meta_clusters > cluster_count || bitmap_clusters_64 > 0xFFFFFFFFULL) {
        return false;
    }
    uint32_t bitmap_clusters = static_cast<uint32_t>(bitmap_clusters_64);
    uint32_t upcase_cluster = 2u + bitmap_clusters;
    uint32_t root_dir_cluster = upcase_cluster + upcase_clusters;
    uint32_t volume_serial = generateRandomU32();

    progress_fn(15.0f, "Constructing Main and Backup Boot Regions...");

    std::vector<uint8_t> boot_region(12 * sector_size, 0);
    uint8_t* vbr = &boot_region[0];
    vbr[0] = 0xEB; vbr[1] = 0x76; vbr[2] = 0x90;
    std::memcpy(&vbr[3], "EXFAT   ", 8);
    writeLe64(&vbr[64], params.start_lba);
    writeLe64(&vbr[72], total_sectors);
    writeLe32(&vbr[80], fat_offset);
    writeLe32(&vbr[84], fat_length_sectors);
    writeLe32(&vbr[88], cluster_heap_offset);
    writeLe32(&vbr[92], cluster_count);
    writeLe32(&vbr[96], root_dir_cluster);
    writeLe32(&vbr[100], volume_serial);
    writeLe16(&vbr[104], 0x0100);
    writeLe16(&vbr[106], 0);
    vbr[108] = sector_shift;
    vbr[109] = cluster_shift;
    vbr[110] = 1;
    vbr[111] = 0x80;
    vbr[112] = 0;
    // Per exFAT spec §3.1.20-3.1.21: BootSignature is strictly at offset 510; ExcessSpace stays zero on 4Kn.
    vbr[510] = 0x55;
    vbr[511] = 0xAA;

    for (int s = 1; s <= 8; ++s) {
        writeLe32(&boot_region[(s + 1) * sector_size - 4], 0xAA550000u);
    }

    uint32_t checksum = calculateBootChecksum(boot_region.data(), 11 * sector_size);
    uint8_t* chk_sec = &boot_region[11 * sector_size];
    for (size_t k = 0; k < sector_size; k += 4) {
        writeLe32(&chk_sec[k], checksum);
    }

    progress_fn(30.0f, "Writing primary and backup Boot Sectors...");
    if (!write_fn(params.start_lba, 12, boot_region.data())) return false;
    if (!write_fn(params.start_lba + 12, 12, boot_region.data())) return false;

    progress_fn(45.0f, "Initializing exFAT FAT table...");

    const uint32_t entries_per_sector = sector_size / 4;
    const uint32_t needed_fat_sectors =
        static_cast<uint32_t>((static_cast<uint64_t>(root_dir_cluster) + entries_per_sector) / entries_per_sector);
    const uint32_t fat_sectors_to_write =
        std::min(fat_length_sectors, std::max(needed_fat_sectors, 32u));
    const uint32_t max_chunk_sectors = std::max(1u, (64u * 1024u) / sector_size);
    std::vector<uint8_t> fat_chunk(std::min(fat_sectors_to_write, max_chunk_sectors) * sector_size, 0);

    uint64_t fat_lba = params.start_lba + fat_offset;
    uint32_t fat_written_sectors = 0;
    while (fat_written_sectors < fat_sectors_to_write) {
        uint32_t this_sectors = std::min(max_chunk_sectors, fat_sectors_to_write - fat_written_sectors);
        std::memset(fat_chunk.data(), 0, static_cast<size_t>(this_sectors) * sector_size);

        uint64_t first_cluster_in_chunk = static_cast<uint64_t>(fat_written_sectors) * entries_per_sector;
        if (first_cluster_in_chunk <= root_dir_cluster) {
            uint32_t total_entries_in_chunk = this_sectors * entries_per_sector;
            for (uint32_t i = 0; i < total_entries_in_chunk; ++i) {
                uint64_t cl = first_cluster_in_chunk + i;
                if (cl > root_dir_cluster) break;
                uint32_t entry = fatEntryForCluster(cl, bitmap_clusters, upcase_cluster, upcase_clusters, root_dir_cluster);
                if (entry != 0) {
                    writeLe32(&fat_chunk[static_cast<size_t>(i) * 4], entry);
                }
            }
        }

        if (!write_fn(fat_lba + fat_written_sectors, this_sectors, fat_chunk.data())) return false;
        fat_written_sectors += this_sectors;
    }

    progress_fn(60.0f, "Creating Allocation Bitmap...");

    uint64_t total_allocated_clusters = total_meta_clusters;
    uint64_t bitmap_sectors = (bitmap_bytes + sector_size - 1) / sector_size;
    std::vector<uint8_t> bitmap_chunk(
        static_cast<size_t>(std::min<uint64_t>(bitmap_sectors, max_chunk_sectors)) * sector_size, 0
    );
    uint64_t cluster2_lba = params.start_lba + cluster_heap_offset;
    uint64_t bitmap_written_sectors = 0;

    while (bitmap_written_sectors < bitmap_sectors) {
        uint32_t this_sectors = static_cast<uint32_t>(
            std::min<uint64_t>(max_chunk_sectors, bitmap_sectors - bitmap_written_sectors)
        );
        uint64_t byte_offset = bitmap_written_sectors * sector_size;
        uint64_t chunk_bytes = static_cast<uint64_t>(this_sectors) * sector_size;

        if (byte_offset * 8 >= total_allocated_clusters) {
            std::memset(bitmap_chunk.data(), 0, static_cast<size_t>(chunk_bytes));
        } else {
            for (uint64_t b = 0; b < chunk_bytes; ++b) {
                uint64_t bit_start = (byte_offset + b) * 8;
                if (bit_start >= total_allocated_clusters) {
                    bitmap_chunk[b] = 0;
                } else if (bit_start + 8 <= total_allocated_clusters) {
                    bitmap_chunk[b] = 0xFF;
                } else {
                    uint8_t rem = static_cast<uint8_t>(total_allocated_clusters - bit_start);
                    bitmap_chunk[b] = static_cast<uint8_t>((1u << rem) - 1u);
                }
            }
        }

        if (!write_fn(cluster2_lba + bitmap_written_sectors, this_sectors, bitmap_chunk.data())) return false;
        bitmap_written_sectors += this_sectors;
    }

    progress_fn(75.0f, "Generating canonical Upcase Table...");

    std::vector<uint8_t> upcase_table;
    buildCanonicalUpcaseTable(upcase_table);
    uint32_t upcase_checksum = 0;
    for (size_t b = 0; b < 131072; ++b) {
        upcase_checksum = ((upcase_checksum << 31) | (upcase_checksum >> 1)) + upcase_table[b];
    }

    uint32_t upcase_sectors = static_cast<uint32_t>((upcase_table.size() + sector_size - 1) / sector_size);
    upcase_table.resize(static_cast<size_t>(upcase_sectors) * sector_size, 0);

    uint64_t upcase_lba = params.start_lba + cluster_heap_offset +
                          (static_cast<uint64_t>(upcase_cluster - 2) * sectors_per_cluster);
    if (!writeChunkedBuffer(write_fn, upcase_lba, upcase_table.data(), upcase_sectors, sector_size)) {
        return false;
    }

    progress_fn(88.0f, "Configuring Root Directory and Volume Label...");

    uint64_t root_dir_lba = params.start_lba + cluster_heap_offset +
                            (static_cast<uint64_t>(root_dir_cluster - 2) * sectors_per_cluster);
    // Write first sector containing the 3 metadata entries, then stream-zero any remaining sectors of the cluster
    std::vector<uint8_t> root_first_sector(sector_size, 0);

    std::vector<uint16_t> u16_label;
    for (uint16_t ch : utf8ToUtf16Units(params.volume_label, 11)) {
        if (!isIllegalExFatLabelChar(ch)) {
            u16_label.push_back(ch);
        }
    }

    if (u16_label.empty()) {
        root_first_sector[0] = 0x03; // Empty Volume Label entry per exFAT spec
        root_first_sector[1] = 0;
    } else {
        root_first_sector[0] = 0x83;
        root_first_sector[1] = static_cast<uint8_t>(u16_label.size());
        for (size_t i = 0; i < u16_label.size(); ++i) {
            writeLe16(&root_first_sector[2 + (i * 2)], u16_label[i]);
        }
    }

    uint8_t* b_ent = &root_first_sector[32];
    b_ent[0] = 0x81;
    b_ent[1] = 0;
    writeLe32(&b_ent[20], 2);
    writeLe64(&b_ent[24], bitmap_bytes);

    uint8_t* u_ent = &root_first_sector[64];
    u_ent[0] = 0x82;
    writeLe32(&u_ent[4], upcase_checksum);
    writeLe32(&u_ent[20], upcase_cluster);
    writeLe64(&u_ent[24], 131072);

    if (!write_fn(root_dir_lba, 1, root_first_sector.data())) return false;
    if (sectors_per_cluster > 1) {
        if (!writeChunkedZeroes(write_fn, root_dir_lba + 1, sectors_per_cluster - 1, sector_size)) {
            return false;
        }
    }

    if (!params.quick_format && cluster_count > total_meta_clusters) {
        progress_fn(92.0f, "Performing full zero wipe of cluster heap...");
        uint64_t wipe_start = root_dir_lba + sectors_per_cluster;
        uint64_t wipe_sectors = (static_cast<uint64_t>(cluster_count) - total_meta_clusters) * sectors_per_cluster;
        if (!writeChunkedZeroes(write_fn, wipe_start, wipe_sectors, sector_size)) {
            return false;
        }
    }

    progress_fn(100.0f, "exFAT formatting completed successfully!");
    return true;
}

} // namespace usbadvance
