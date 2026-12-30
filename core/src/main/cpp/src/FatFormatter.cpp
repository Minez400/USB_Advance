#include "FatFormatter.hpp"
#include "CommonBinaryIo.hpp"
#include <algorithm>
#include <cctype>
#include <cstring>
#include <vector>

namespace usbadvance {

namespace {

bool isIllegalFatLabelChar(unsigned char c) {
    if (c < 0x20 || c >= 0x7F) return true;
    switch (c) {
        case '"': case '*': case '+': case ',': case '.': case '/':
        case ':': case ';': case '<': case '=': case '>': case '?':
        case '[': case '\\': case ']': case '|':
            return true;
        default:
            return false;
    }
}

void formatDosLabel(const std::string& raw, char out[11]) {
    std::string cleaned;
    cleaned.reserve(11);
    for (unsigned char c : raw) {
        if (cleaned.size() >= 11) break;
        if (!isIllegalFatLabelChar(c)) {
            cleaned.push_back(static_cast<char>(std::toupper(c)));
        }
    }
    while (!cleaned.empty() && cleaned.back() == ' ') {
        cleaned.pop_back();
    }
    if (cleaned.empty()) {
        cleaned = "NO NAME";
    }
    cleaned.resize(11, ' ');
    std::memcpy(out, cleaned.data(), 11);
}

uint32_t chooseOptimalFat16ClusterSize(
    uint64_t total_sectors,
    uint32_t sector_size,
    uint16_t reserved_sectors,
    uint16_t root_dir_sectors
) {
    for (uint32_t cs = std::max(sector_size, 2048u); cs <= 65536u; cs <<= 1) {
        uint32_t spc = cs / sector_size;
        if (spc == 0 || spc > 128u) continue;
        uint64_t dmp = total_sectors - (reserved_sectors + root_dir_sectors);
        uint64_t fat_secs = (((dmp / spc) + 2) * 2 + sector_size - 1) / sector_size;
        if (fat_secs == 0 || fat_secs > 65535ULL) continue;
        uint64_t sys = reserved_sectors + (2ULL * fat_secs) + root_dir_sectors;
        if (total_sectors <= sys) continue;
        uint64_t clusters = (total_sectors - sys) / spc;
        if (clusters >= 4085 && clusters <= 65524) {
            return cs;
        }
    }
    return 0;
}

} // namespace

uint32_t FatFormatter::calculateOptimalFat32ClusterSize(uint64_t capacity_bytes) {
    if (capacity_bytes < 256ULL * 1024 * 1024) {
        return 512;
    } else if (capacity_bytes < 8ULL * 1024 * 1024 * 1024) {
        return 4096;
    } else if (capacity_bytes < 16ULL * 1024 * 1024 * 1024) {
        return 8192;
    } else if (capacity_bytes < 32ULL * 1024 * 1024 * 1024) {
        return 16384;
    } else {
        return 32768;
    }
}

uint32_t FatFormatter::generateVolumeSerial() {
    return generateRandomU32();
}

bool FatFormatter::formatFat32(
    const NativeFormatParams& params,
    WriteSectorsFn write_fn,
    ProgressFn progress_fn
) {
    progress_fn(5.0f, "Calculating BIOS Parameter Block (FAT32) parameters...");

    const uint32_t sector_size = params.sector_size;
    const uint64_t total_sectors = params.sector_count;
    if (!isPowerOfTwo(sector_size) || sector_size < 512 || sector_size > 4096) {
        return false;
    }

    const uint16_t reserved_sectors = 32;
    const uint8_t num_fats = 2;
    uint64_t end_lba = 0;
    uint64_t capacity_bytes = 0;
    if (total_sectors <= reserved_sectors ||
        total_sectors >= 0x100000000ULL ||
        !safeAddU64(params.start_lba, total_sectors, end_lba) ||
        !safeMulU64(total_sectors, sector_size, capacity_bytes)) {
        return false;
    }

    uint32_t cluster_size = params.cluster_size_bytes;
    if (cluster_size == 0) {
        cluster_size = std::max(sector_size, calculateOptimalFat32ClusterSize(capacity_bytes));
    }
    if (!isPowerOfTwo(cluster_size) || cluster_size < sector_size || (cluster_size / sector_size) > 128u) {
        return false;
    }
    const uint8_t sectors_per_cluster = static_cast<uint8_t>(cluster_size / sector_size);

    uint64_t dmp = total_sectors - reserved_sectors;
    uint64_t fat_bytes = ((dmp / sectors_per_cluster) + 2) * 4;
    uint64_t sectors_per_fat_64 = (fat_bytes + sector_size - 1) / sector_size;
    if (sectors_per_fat_64 == 0 || sectors_per_fat_64 > 0xFFFFFFFFULL) {
        return false;
    }
    uint32_t sectors_per_fat = static_cast<uint32_t>(sectors_per_fat_64);

    uint64_t system_sectors = reserved_sectors + (static_cast<uint64_t>(num_fats) * sectors_per_fat);
    if (total_sectors <= system_sectors) {
        return false;
    }

    uint64_t total_data_sectors = total_sectors - system_sectors;
    uint64_t total_data_clusters_64 = total_data_sectors / sectors_per_cluster;
    if (total_data_clusters_64 < 65525 || total_data_clusters_64 > 0x0FFFFFF5ULL) {
        return false;
    }
    uint32_t total_data_clusters = static_cast<uint32_t>(total_data_clusters_64);
    uint32_t volume_serial = generateVolumeSerial();
    uint32_t hidden_sectors = (params.start_lba > 0xFFFFFFFFULL) ? 0u : static_cast<uint32_t>(params.start_lba);

    // 1. Assemble Volume Boot Record (VBR) at relative LBA 0
    std::vector<uint8_t> vbr(sector_size, 0);
    vbr[0] = 0xEB; vbr[1] = 0x58; vbr[2] = 0x90;
    std::memcpy(&vbr[3], "MSDOS5.0", 8);
    writeLe16(&vbr[11], static_cast<uint16_t>(sector_size));
    vbr[13] = sectors_per_cluster;
    writeLe16(&vbr[14], reserved_sectors);
    vbr[16] = num_fats;
    writeLe16(&vbr[17], 0);
    writeLe16(&vbr[19], 0);
    vbr[21] = 0xF8;
    writeLe16(&vbr[22], 0);
    writeLe16(&vbr[24], 63);
    writeLe16(&vbr[26], 255);
    writeLe32(&vbr[28], hidden_sectors);
    writeLe32(&vbr[32], static_cast<uint32_t>(total_sectors));

    writeLe32(&vbr[36], sectors_per_fat);
    writeLe16(&vbr[40], 0);
    writeLe16(&vbr[42], 0);
    writeLe32(&vbr[44], 2);
    writeLe16(&vbr[48], 1);
    writeLe16(&vbr[50], 6);
    vbr[64] = 0x80;
    vbr[66] = 0x29;
    writeLe32(&vbr[67], volume_serial);

    char dos_label[11];
    formatDosLabel(params.volume_label, dos_label);
    std::memcpy(&vbr[71], dos_label, 11);
    std::memcpy(&vbr[82], "FAT32   ", 8);

    vbr[510] = 0x55;
    vbr[511] = 0xAA;

    progress_fn(15.0f, "Writing Boot Sector, FSInfo, and zeroing reserved area...");

    // Zero all 32 reserved sectors first so stale ext4 superblocks at sector 2 never survive
    if (!writeChunkedZeroes(write_fn, params.start_lba, reserved_sectors, sector_size)) return false;
    if (!write_fn(params.start_lba, 1, vbr.data())) return false;
    if (!write_fn(params.start_lba + 6, 1, vbr.data())) return false;

    // 2. Assemble FSInfo Sector at relative LBA 1 and backup at LBA 7
    std::vector<uint8_t> fsinfo(sector_size, 0);
    writeLe32(&fsinfo[0], 0x41615252u);
    writeLe32(&fsinfo[484], 0x61417272u);
    writeLe32(&fsinfo[488], total_data_clusters - 1);
    writeLe32(&fsinfo[492], 3);
    writeLe32(&fsinfo[508], 0xAA550000u);

    if (!write_fn(params.start_lba + 1, 1, fsinfo.data())) return false;
    if (!write_fn(params.start_lba + 7, 1, fsinfo.data())) return false;

    progress_fn(30.0f, "Zeroing primary and backup FAT32 tables...");

    // 3. Initialize headers and fully zero ALL trailing sectors of FAT1 and FAT2
    std::vector<uint8_t> fat_first_sector(sector_size, 0);
    writeLe32(&fat_first_sector[0], 0x0FFFFFF8u);
    writeLe32(&fat_first_sector[4], 0xFFFFFFFFu);
    writeLe32(&fat_first_sector[8], 0x0FFFFFFFu);

    uint64_t fat1_start = params.start_lba + reserved_sectors;
    uint64_t fat2_start = fat1_start + sectors_per_fat;

    if (!write_fn(fat1_start, 1, fat_first_sector.data())) return false;
    if (!writeChunkedZeroes(write_fn, fat1_start + 1, sectors_per_fat - 1, sector_size)) return false;

    progress_fn(55.0f, "Zeroing backup FAT32 table (FAT2)...");
    if (!write_fn(fat2_start, 1, fat_first_sector.data())) return false;
    if (!writeChunkedZeroes(write_fn, fat2_start + 1, sectors_per_fat - 1, sector_size)) return false;

    progress_fn(80.0f, "Creating root directory and volume label entry...");

    // 4. Initialize Root Directory (Cluster 2)
    uint64_t root_dir_lba = fat2_start + sectors_per_fat;
    std::vector<uint8_t> root_dir(cluster_size, 0);
    if (!params.volume_label.empty()) {
        std::memcpy(&root_dir[0], dos_label, 11);
        root_dir[11] = 0x08;
    }
    if (!writeChunkedBuffer(write_fn, root_dir_lba, root_dir.data(), sectors_per_cluster, sector_size)) {
        return false;
    }

    if (!params.quick_format && total_data_sectors > sectors_per_cluster) {
        progress_fn(85.0f, "Performing full zero wipe of data sectors...");
        if (!writeChunkedZeroes(
                write_fn,
                root_dir_lba + sectors_per_cluster,
                total_data_sectors - sectors_per_cluster,
                sector_size
            )) {
            return false;
        }
    }

    progress_fn(100.0f, "FAT32 formatting completed successfully!");
    return true;
}

bool FatFormatter::formatFat16(
    const NativeFormatParams& params,
    WriteSectorsFn write_fn,
    ProgressFn progress_fn
) {
    progress_fn(10.0f, "Calculating FAT16 parameters...");
    const uint32_t sector_size = params.sector_size;
    const uint64_t total_sectors = params.sector_count;
    if (!isPowerOfTwo(sector_size) || sector_size < 512 || sector_size > 4096) {
        return false;
    }

    const uint16_t root_entries = 512;
    const uint16_t reserved_sectors = 1;
    const uint8_t num_fats = 2;
    const uint16_t root_dir_sectors = static_cast<uint16_t>(((root_entries * 32u) + (sector_size - 1)) / sector_size);
    uint64_t end_lba = 0;
    if (total_sectors <= static_cast<uint64_t>(reserved_sectors) + root_dir_sectors ||
        total_sectors >= 0x100000000ULL ||
        !safeAddU64(params.start_lba, total_sectors, end_lba)) {
        return false;
    }

    uint32_t cluster_size = params.cluster_size_bytes;
    if (cluster_size == 0) {
        cluster_size = chooseOptimalFat16ClusterSize(total_sectors, sector_size, reserved_sectors, root_dir_sectors);
    }
    if (!isPowerOfTwo(cluster_size) || cluster_size < sector_size || (cluster_size / sector_size) > 128u) {
        return false;
    }
    const uint8_t sectors_per_cluster = static_cast<uint8_t>(cluster_size / sector_size);

    uint64_t dmp = total_sectors - (reserved_sectors + root_dir_sectors);
    uint64_t fat_bytes = ((dmp / sectors_per_cluster) + 2) * 2;
    uint64_t sectors_per_fat_64 = (fat_bytes + sector_size - 1) / sector_size;
    if (sectors_per_fat_64 == 0 || sectors_per_fat_64 > 65535ULL) {
        return false;
    }
    uint32_t sectors_per_fat = static_cast<uint32_t>(sectors_per_fat_64);

    uint64_t system_sectors = reserved_sectors + (static_cast<uint64_t>(num_fats) * sectors_per_fat) + root_dir_sectors;
    if (total_sectors <= system_sectors) {
        return false;
    }
    uint64_t total_data_sectors = total_sectors - system_sectors;
    uint64_t total_data_clusters = total_data_sectors / sectors_per_cluster;
    if (total_data_clusters < 4085 || total_data_clusters > 65524) {
        return false;
    }

    uint32_t hidden_sectors = (params.start_lba > 0xFFFFFFFFULL) ? 0u : static_cast<uint32_t>(params.start_lba);

    std::vector<uint8_t> vbr(sector_size, 0);
    vbr[0] = 0xEB; vbr[1] = 0x3C; vbr[2] = 0x90;
    std::memcpy(&vbr[3], "MSDOS5.0", 8);
    writeLe16(&vbr[11], static_cast<uint16_t>(sector_size));
    vbr[13] = sectors_per_cluster;
    writeLe16(&vbr[14], reserved_sectors);
    vbr[16] = num_fats;
    writeLe16(&vbr[17], root_entries);
    if (total_sectors < 65536) {
        writeLe16(&vbr[19], static_cast<uint16_t>(total_sectors));
    } else {
        writeLe16(&vbr[19], 0);
        writeLe32(&vbr[32], static_cast<uint32_t>(total_sectors));
    }
    vbr[21] = 0xF8;
    writeLe16(&vbr[22], static_cast<uint16_t>(sectors_per_fat));
    writeLe16(&vbr[24], 63);
    writeLe16(&vbr[26], 255);
    writeLe32(&vbr[28], hidden_sectors);

    vbr[36] = 0x80;
    vbr[38] = 0x29;
    writeLe32(&vbr[39], generateVolumeSerial());

    char dos_label[11];
    formatDosLabel(params.volume_label, dos_label);
    std::memcpy(&vbr[43], dos_label, 11);
    std::memcpy(&vbr[54], "FAT16   ", 8);

    vbr[510] = 0x55;
    vbr[511] = 0xAA;

    progress_fn(30.0f, "Writing FAT16 Boot Sector...");
    if (!write_fn(params.start_lba, 1, vbr.data())) return false;

    // Initialize and fully zero FAT1 and FAT2
    progress_fn(50.0f, "Zeroing FAT16 allocation tables...");
    std::vector<uint8_t> fat_sector(sector_size, 0);
    writeLe16(&fat_sector[0], 0xFFF8u);
    writeLe16(&fat_sector[2], 0xFFFFu);

    uint64_t fat1_start = params.start_lba + reserved_sectors;
    uint64_t fat2_start = fat1_start + sectors_per_fat;
    if (!write_fn(fat1_start, 1, fat_sector.data())) return false;
    if (!writeChunkedZeroes(write_fn, fat1_start + 1, sectors_per_fat - 1, sector_size)) return false;

    if (!write_fn(fat2_start, 1, fat_sector.data())) return false;
    if (!writeChunkedZeroes(write_fn, fat2_start + 1, sectors_per_fat - 1, sector_size)) return false;

    // Root Directory
    progress_fn(80.0f, "Creating FAT16 root directory...");
    uint64_t root_lba = fat2_start + sectors_per_fat;
    std::vector<uint8_t> root_data(static_cast<size_t>(root_dir_sectors) * sector_size, 0);
    if (!params.volume_label.empty()) {
        std::memcpy(&root_data[0], dos_label, 11);
        root_data[11] = 0x08;
    }
    if (!writeChunkedBuffer(write_fn, root_lba, root_data.data(), root_dir_sectors, sector_size)) {
        return false;
    }

    if (!params.quick_format && total_data_sectors > 0) {
        progress_fn(88.0f, "Performing full zero wipe of data sectors...");
        if (!writeChunkedZeroes(write_fn, root_lba + root_dir_sectors, total_data_sectors, sector_size)) {
            return false;
        }
    }

    progress_fn(100.0f, "FAT16 formatting completed successfully!");
    return true;
}

} // namespace usbadvance
