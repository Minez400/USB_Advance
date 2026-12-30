#include "ExFatVfsEngine.hpp"
#include "CommonBinaryIo.hpp"
#include "NativeLog.hpp"
#include "UnicodeTables.hpp"
#include <algorithm>
#include <cctype>
#include <cstring>
#include <sstream>

namespace usbadvance {

namespace {
constexpr const char* LOG_TAG = "ExFatVfsEngine";
constexpr uint32_t MAX_BULK_IO_BYTES = 1024u * 1024u; // 1 MiB cap per native read chunk
} // namespace

ExFatVfsEngine::~ExFatVfsEngine() {
    unmount();
}

bool ExFatVfsEngine::mount(
    ReadSectorsFn read_fn,
    uint64_t partition_start_lba,
    uint64_t total_sectors,
    uint32_t expected_sector_size
) {
    if (!read_fn || !isPowerOfTwo(expected_sector_size) ||
        expected_sector_size < 512 || expected_sector_size > 4096 || total_sectors < 24) {
        USB_LOGE(LOG_TAG, "mount: invalid parameters");
        return false;
    }

    unmount();
    read_fn_ = std::move(read_fn);
    partition_start_lba_ = partition_start_lba;
    total_sectors_ = total_sectors;

    std::vector<uint8_t> boot_buf(expected_sector_size, 0);
    if (!read_fn_(partition_start_lba_, 1, boot_buf.data())) {
        USB_LOGE(LOG_TAG, "mount: failed to read boot sector at LBA %llu", (unsigned long long)partition_start_lba_);
        return false;
    }

    if (std::memcmp(&boot_buf[3], "EXFAT   ", 8) != 0 || readLe16(&boot_buf[510]) != 0xAA55u) {
        USB_LOGE(LOG_TAG, "mount: invalid exFAT magic or boot signature");
        return false;
    }

    // Verify exFAT MustBeZero region (bytes 11..63)
    for (size_t i = 11; i < 64; ++i) {
        if (boot_buf[i] != 0) {
            USB_LOGE(LOG_TAG, "mount: non-zero byte in MustBeZero region");
            return false;
        }
    }

    uint8_t bps_shift = boot_buf[108];
    uint8_t spc_shift = boot_buf[109];
    if (bps_shift < 9 || bps_shift > 12 || static_cast<uint32_t>(bps_shift) + spc_shift > 25u) {
        USB_LOGE(LOG_TAG, "mount: unsupported shift values (%u, %u)", bps_shift, spc_shift);
        return false;
    }

    uint32_t vbr_sector_size = 1u << bps_shift;
    if (vbr_sector_size != expected_sector_size) {
        USB_LOGE(LOG_TAG, "mount: VBR sector size (%u) != block device sector size (%u)",
                 vbr_sector_size, expected_sector_size);
        return false;
    }

    uint32_t fat_offset = readLe32(&boot_buf[80]);
    uint32_t fat_length = readLe32(&boot_buf[84]);
    uint32_t cluster_heap_offset = readLe32(&boot_buf[88]);
    uint32_t cluster_count = readLe32(&boot_buf[92]);
    uint32_t root_dir_cluster = readLe32(&boot_buf[96]);
    uint64_t volume_length = readLe64(&boot_buf[72]);

    if (fat_offset < 24 || fat_length == 0 || cluster_count == 0 ||
        static_cast<uint64_t>(fat_offset) + fat_length > cluster_heap_offset ||
        root_dir_cluster < 2 || root_dir_cluster >= static_cast<uint64_t>(cluster_count) + 2) {
        USB_LOGE(LOG_TAG, "mount: invalid exFAT geometry");
        return false;
    }

    uint32_t sectors_per_cluster = 1u << spc_shift;
    uint64_t effective_total_sectors = (volume_length > 0 && volume_length < total_sectors)
        ? volume_length
        : total_sectors;
    if (cluster_heap_offset >= effective_total_sectors) {
        USB_LOGE(LOG_TAG, "mount: cluster heap starts past volume end");
        return false;
    }

    uint64_t max_clusters_in_vol = (effective_total_sectors - cluster_heap_offset) / sectors_per_cluster;
    if (max_clusters_in_vol == 0) {
        return false;
    }

    sector_size_ = vbr_sector_size;
    sectors_per_cluster_ = sectors_per_cluster;
    cluster_size_bytes_ = sector_size_ * sectors_per_cluster_;
    fat_offset_lba_ = fat_offset;
    fat_length_sectors_ = fat_length;
    cluster_heap_offset_lba_ = cluster_heap_offset;
    cluster_count_ = static_cast<uint32_t>(std::min<uint64_t>(cluster_count, max_clusters_in_vol));
    root_dir_cluster_ = root_dir_cluster;
    total_sectors_ = effective_total_sectors;

    {
        std::lock_guard<std::mutex> lock(fat_cache_mutex_);
        fat_sector_cache_.resize(sector_size_);
        cached_fat_lba_ = UINT64_MAX;
    }

    mounted_ = true;

    // Capture volume label ONCE during exclusive mount (never mutated during concurrent reads)
    std::vector<ExFatNode> root_entries;
    std::string detected_label;
    parseDirectoryEntries(root_dir_cluster_, false, root_entries, 0, &detected_label);
    if (!detected_label.empty()) {
        volume_label_ = std::move(detected_label);
    }

    USB_LOGI(LOG_TAG, "exFAT mounted: Sector=%u, Cluster=%u, Clusters=%u, Root=%u",
             sector_size_, cluster_size_bytes_, cluster_count_, root_dir_cluster_);
    return true;
}

void ExFatVfsEngine::unmount() {
    std::lock_guard<std::mutex> lock(fat_cache_mutex_);
    mounted_ = false;
    read_fn_ = nullptr;
    partition_start_lba_ = 0;
    total_sectors_ = 0;
    fat_sector_cache_.clear();
    cached_fat_lba_ = UINT64_MAX;
    volume_label_ = "USB ADVANCE";
}

uint64_t ExFatVfsEngine::clusterToLba(uint32_t cluster) const {
    if (cluster < 2) return partition_start_lba_;
    return partition_start_lba_ + cluster_heap_offset_lba_ +
           static_cast<uint64_t>(cluster - 2) * sectors_per_cluster_;
}

uint32_t ExFatVfsEngine::getNextCluster(uint32_t current_cluster) {
    uint64_t max_cluster_id = static_cast<uint64_t>(cluster_count_) + 2ULL;
    if (current_cluster < 2 || static_cast<uint64_t>(current_cluster) >= max_cluster_id) {
        return 0;
    }

    uint64_t fat_byte_offset = static_cast<uint64_t>(current_cluster) * 4ULL;
    uint64_t fat_sector_index = fat_byte_offset / sector_size_;
    if (fat_sector_index >= fat_length_sectors_) {
        return 0;
    }
    uint32_t offset_in_sector = static_cast<uint32_t>(fat_byte_offset % sector_size_);
    uint64_t target_lba = partition_start_lba_ + fat_offset_lba_ + fat_sector_index;

    std::lock_guard<std::mutex> lock(fat_cache_mutex_);
    if (!mounted_ || !read_fn_) {
        return 0;
    }
    if (cached_fat_lba_ != target_lba) {
        if (!read_fn_(target_lba, 1, fat_sector_cache_.data())) {
            USB_LOGE(LOG_TAG, "getNextCluster: read failed at FAT LBA %llu", (unsigned long long)target_lba);
            return 0;
        }
        cached_fat_lba_ = target_lba;
    }

    uint32_t next_cluster = readLe32(&fat_sector_cache_[offset_in_sector]);
    if (next_cluster < 2 || next_cluster >= 0xFFFFFFF7u || static_cast<uint64_t>(next_cluster) >= max_cluster_id) {
        return 0;
    }
    return next_cluster;
}

bool ExFatVfsEngine::readCluster(uint32_t cluster, uint8_t* destination) {
    return read_fn_(clusterToLba(cluster), sectors_per_cluster_, destination);
}

uint64_t ExFatVfsEngine::exfatTimestampToEpochMs(uint32_t timestamp, uint8_t increment_10ms) {
    if (timestamp == 0) return 0;
    int64_t year = static_cast<int64_t>((timestamp >> 25) & 0x7Fu) + 1980;
    uint32_t month = (timestamp >> 21) & 0x0Fu;
    uint32_t day = (timestamp >> 16) & 0x1Fu;
    uint32_t hour = (timestamp >> 11) & 0x1Fu;
    uint32_t min = (timestamp >> 5) & 0x3Fu;
    uint32_t sec = (timestamp & 0x1Fu) * 2u + (increment_10ms / 100u);

    if (month < 1 || month > 12 || day < 1 || day > 31) {
        return 0;
    }

    // Exact Gregorian day count since 1970-01-01 (handles century non-leap years)
    auto leapYearsBefore = [](int64_t y) -> int64_t {
        int64_t ym1 = y - 1;
        return (ym1 / 4) - (ym1 / 100) + (ym1 / 400);
    };
    int64_t days = (year - 1970) * 365 + (leapYearsBefore(year) - leapYearsBefore(1970));
    static const int days_before_month[13] = {0, 0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334};
    days += days_before_month[month];
    bool is_leap = (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0));
    if (month > 2 && is_leap) {
        days++;
    }
    days += static_cast<int64_t>(day - 1);
    int64_t seconds = days * 86400LL + static_cast<int64_t>(hour) * 3600LL +
                      static_cast<int64_t>(min) * 60LL + static_cast<int64_t>(sec);
    if (seconds < 0) return 0;
    return static_cast<uint64_t>(seconds) * 1000ULL + static_cast<uint64_t>(increment_10ms % 100u) * 10ULL;
}

bool ExFatVfsEngine::parseDirectoryEntries(
    uint32_t start_cluster,
    bool no_fat_chain,
    std::vector<ExFatNode>& out_entries,
    uint64_t expected_size_bytes,
    std::string* out_volume_label
) {
    if (!mounted_) return false;
    if (start_cluster == 0) return true; // Empty subdirectory
    if (start_cluster < 2) return false;

    uint64_t max_cluster_id = static_cast<uint64_t>(cluster_count_) + 2ULL;
    uint32_t max_clusters = cluster_count_;
    if (no_fat_chain && expected_size_bytes > 0) {
        uint64_t needed = (expected_size_bytes + cluster_size_bytes_ - 1) / cluster_size_bytes_;
        max_clusters = static_cast<uint32_t>(std::min<uint64_t>(max_clusters, std::max<uint64_t>(1, needed)));
    } else if (no_fat_chain) {
        max_clusters = std::min(max_clusters, 1024u); // Safety cap if expected size missing
    }

    std::vector<uint8_t> entry_stream;
    std::vector<uint8_t> cluster_buffer(cluster_size_bytes_);
    uint32_t current_cluster = start_cluster;
    uint32_t visited_clusters = 0;
    bool stop_parsing = false;

    while (current_cluster >= 2 &&
           static_cast<uint64_t>(current_cluster) < max_cluster_id &&
           !stop_parsing &&
           visited_clusters < max_clusters) {
        if (!readCluster(current_cluster, cluster_buffer.data())) {
            USB_LOGE(LOG_TAG, "parseDirectoryEntries: failed reading cluster %u", current_cluster);
            return false;
        }
        visited_clusters++;
        entry_stream.insert(entry_stream.end(), cluster_buffer.begin(), cluster_buffer.end());

        size_t total_entries = entry_stream.size() / 32;
        size_t i = 0;

        while (i < total_entries) {
            const uint8_t* raw = &entry_stream[i * 32];
            uint8_t entry_type = raw[0];

            if (entry_type == 0x00) {
                stop_parsing = true;
                break;
            }
            if ((entry_type & 0x80u) == 0) {
                i++;
                continue;
            }

            if (entry_type == 0x83) {
                if (out_volume_label != nullptr) {
                    uint8_t char_count = raw[1];
                    if (char_count <= 11) {
                        uint16_t u16[11];
                        for (uint8_t c = 0; c < char_count; ++c) {
                            u16[c] = readLe16(&raw[2 + c * 2]);
                        }
                        *out_volume_label = utf16ToUtf8(u16, char_count);
                    }
                }
                i++;
                continue;
            }

            if (entry_type == 0x85) {
                uint16_t secondary_count = raw[1];
                // exFAT spec: 1 Stream Extension + 1..17 File Name entries => secondary_count in [2, 18]
                if (secondary_count < 2 || secondary_count > 18) {
                    i++;
                    continue;
                }
                if ((i + secondary_count) >= total_entries) {
                    break; // Straddles cluster boundary; carry tail into next cluster
                }

                const uint8_t* stream_raw = &entry_stream[(i + 1) * 32];
                if (stream_raw[0] == 0xC0) {
                    uint16_t file_attrs = readLe16(&raw[4]);
                    uint32_t create_ts = readLe32(&raw[8]);
                    uint32_t mod_ts = readLe32(&raw[12]);
                    uint8_t create_10ms = raw[20];
                    uint8_t mod_10ms = raw[21];

                    uint8_t sec_flags = stream_raw[1];
                    uint8_t name_length = stream_raw[3];
                    uint64_t valid_data_len = readLe64(&stream_raw[8]);
                    uint32_t first_cluster = readLe32(&stream_raw[20]);
                    uint64_t data_len = readLe64(&stream_raw[24]);

                    ExFatNode node;
                    node.first_cluster = first_cluster;
                    node.size_bytes = data_len;
                    node.valid_data_length = std::min(valid_data_len, data_len);
                    node.no_fat_chain = (sec_flags & 0x02u) != 0;
                    node.is_directory = (file_attrs & 0x10u) != 0;
                    node.is_read_only = (file_attrs & 0x01u) != 0;
                    node.is_hidden = (file_attrs & 0x02u) != 0;
                    node.is_system = (file_attrs & 0x04u) != 0;
                    node.created_epoch_ms = exfatTimestampToEpochMs(create_ts, create_10ms);
                    node.modified_epoch_ms = exfatTimestampToEpochMs(mod_ts, mod_10ms);

                    std::vector<uint16_t> name_utf16;
                    name_utf16.reserve(name_length);
                    for (uint16_t sec = 2; sec <= secondary_count; ++sec) {
                        const uint8_t* name_raw = &entry_stream[(i + sec) * 32];
                        if (name_raw[0] == 0xC1) {
                            for (int c = 0; c < 15 && name_utf16.size() < name_length; ++c) {
                                name_utf16.push_back(readLe16(&name_raw[2 + c * 2]));
                            }
                        }
                    }

                    node.name = utf16ToUtf8(name_utf16.data(), name_utf16.size());
                    if (!node.name.empty()) {
                        out_entries.push_back(std::move(node));
                    }
                    i += (1u + secondary_count);
                    continue;
                }
            }

            i++;
        }

        if (stop_parsing) break;
        if (i > 0) {
            entry_stream.erase(entry_stream.begin(), entry_stream.begin() + static_cast<ptrdiff_t>(i * 32));
        }

        if (no_fat_chain) {
            if (static_cast<uint64_t>(current_cluster) + 1ULL >= max_cluster_id) break;
            current_cluster++;
        } else {
            current_cluster = getNextCluster(current_cluster);
        }
    }

    return true;
}

bool ExFatVfsEngine::resolvePath(const std::string& path, ExFatNode& out_node) {
    if (!mounted_) return false;

    std::stringstream ss(path);
    std::string segment;
    std::vector<std::string> segments;
    while (std::getline(ss, segment, '/')) {
        if (segment.empty() || segment == ".") {
            continue;
        }
        if (segment == "..") {
            if (!segments.empty()) segments.pop_back();
            continue;
        }
        segments.push_back(segment);
    }

    if (segments.empty()) {
        out_node = ExFatNode{};
        out_node.name = "/";
        out_node.is_directory = true;
        out_node.first_cluster = root_dir_cluster_;
        return true;
    }

    uint32_t current_dir_cluster = root_dir_cluster_;
    bool current_no_fat = false;
    uint64_t current_dir_size = 0;
    ExFatNode current_node;

    for (size_t s = 0; s < segments.size(); ++s) {
        const std::string& target_name = segments[s];
        std::vector<ExFatNode> entries;
        if (!parseDirectoryEntries(current_dir_cluster, current_no_fat, entries, current_dir_size)) {
            return false;
        }

        bool found = false;
        for (const auto& entry : entries) {
            if (entry.name.size() == target_name.size() &&
                std::equal(entry.name.begin(), entry.name.end(), target_name.begin(),
                           [](char a, char b) {
                               return std::tolower(static_cast<unsigned char>(a)) ==
                                      std::tolower(static_cast<unsigned char>(b));
                           })) {
                current_node = entry;
                found = true;
                break;
            }
        }
        if (!found) return false;
        if (s == segments.size() - 1) {
            out_node = current_node;
            return true;
        }
        if (!current_node.is_directory) return false;

        current_dir_cluster = current_node.first_cluster;
        current_no_fat = current_node.no_fat_chain;
        current_dir_size = current_node.size_bytes;
    }
    return false;
}

bool ExFatVfsEngine::listDirectory(const std::string& path, std::vector<ExFatNode>& out_entries) {
    out_entries.clear();
    ExFatNode dir_node;
    if (!resolvePath(path, dir_node) || !dir_node.is_directory) {
        return false;
    }
    return parseDirectoryEntries(dir_node.first_cluster, dir_node.no_fat_chain, out_entries, dir_node.size_bytes);
}

int64_t ExFatVfsEngine::readFile(
    const ExFatNode& node,
    uint64_t file_offset,
    uint8_t* out_buffer,
    size_t buffer_length
) {
    if (!mounted_ || out_buffer == nullptr || buffer_length == 0) {
        return -1;
    }
    if (file_offset >= node.size_bytes) {
        return 0;
    }

    const size_t total_to_read = static_cast<size_t>(
        std::min<uint64_t>(buffer_length, node.size_bytes - file_offset)
    );

    // Per exFAT spec §7.6.4: bytes in [valid_data_length, data_length) MUST read back as 0x00
    const uint64_t vdl = (node.valid_data_length <= node.size_bytes) ? node.valid_data_length : node.size_bytes;
    if (file_offset >= vdl) {
        std::memset(out_buffer, 0, total_to_read);
        return static_cast<int64_t>(total_to_read);
    }

    const size_t bytes_from_disk = static_cast<size_t>(
        std::min<uint64_t>(total_to_read, vdl - file_offset)
    );
    const size_t trailing_zero_bytes = total_to_read - bytes_from_disk;

    if (node.first_cluster < 2) {
        std::memset(out_buffer, 0, total_to_read);
        return static_cast<int64_t>(total_to_read);
    }

    const uint64_t max_cluster_id = static_cast<uint64_t>(cluster_count_) + 2ULL;
    size_t bytes_transferred = 0;

    // Fast O(1) contiguous path (NoFatChain) with multi-cluster coalescing + aligned bulk prefix
    if (node.no_fat_chain) {
        uint64_t current_offset = file_offset;
        std::vector<uint8_t> sector_buf;

        while (bytes_transferred < bytes_from_disk) {
            uint64_t cluster_idx = current_offset / cluster_size_bytes_;
            uint64_t cluster_num_64 = static_cast<uint64_t>(node.first_cluster) + cluster_idx;
            if (cluster_num_64 < 2 || cluster_num_64 >= max_cluster_id) {
                return bytes_transferred > 0 ? static_cast<int64_t>(bytes_transferred) : -1;
            }

            uint64_t internal_offset = current_offset % cluster_size_bytes_;
            uint64_t start_lba = clusterToLba(static_cast<uint32_t>(cluster_num_64)) +
                                 (internal_offset / sector_size_);
            uint32_t offset_in_sector = static_cast<uint32_t>(internal_offset % sector_size_);
            size_t remaining = bytes_from_disk - bytes_transferred;

            // Maximum contiguous bytes left before hitting volume end
            uint64_t remaining_clusters_in_vol = max_cluster_id - cluster_num_64;
            uint64_t max_vol_bytes = remaining_clusters_in_vol * cluster_size_bytes_ - internal_offset;
            size_t bounded_rem = static_cast<size_t>(std::min<uint64_t>(remaining, max_vol_bytes));

            if (offset_in_sector == 0 && bounded_rem >= sector_size_) {
                // Bulk zero-copy read for all complete aligned sectors (spans multiple clusters cleanly!)
                size_t max_aligned = std::min<size_t>(bounded_rem, MAX_BULK_IO_BYTES);
                uint32_t full_sectors = static_cast<uint32_t>(max_aligned / sector_size_);
                size_t chunk_bytes = static_cast<size_t>(full_sectors) * sector_size_;

                if (!read_fn_(start_lba, full_sectors, out_buffer + bytes_transferred)) {
                    USB_LOGE(LOG_TAG, "readFile (bulk): read failed at LBA %llu", (unsigned long long)start_lba);
                    return bytes_transferred > 0 ? static_cast<int64_t>(bytes_transferred) : -1;
                }
                bytes_transferred += chunk_bytes;
                current_offset += chunk_bytes;
            } else {
                // Unaligned head or tail partial sector (at most 2 per readFile call!)
                if (sector_buf.empty()) sector_buf.resize(sector_size_);
                if (!read_fn_(start_lba, 1, sector_buf.data())) {
                    USB_LOGE(LOG_TAG, "readFile (edge): read failed at LBA %llu", (unsigned long long)start_lba);
                    return bytes_transferred > 0 ? static_cast<int64_t>(bytes_transferred) : -1;
                }
                size_t copy_len = std::min<size_t>(bounded_rem, sector_size_ - offset_in_sector);
                std::memcpy(out_buffer + bytes_transferred, sector_buf.data() + offset_in_sector, copy_len);
                bytes_transferred += copy_len;
                current_offset += copy_len;
            }
        }
    } else {
        // Non-contiguous FAT-chain path with strict cycle detection and contiguous-run coalescing
        uint64_t target_cluster_idx = file_offset / cluster_size_bytes_;
        uint64_t internal_cluster_offset = file_offset % cluster_size_bytes_;
        if (target_cluster_idx >= cluster_count_) {
            return -1;
        }

        uint32_t current_cluster = node.first_cluster;
        uint64_t advanced = 0;
        while (advanced < target_cluster_idx && current_cluster >= 2) {
            current_cluster = getNextCluster(current_cluster);
            advanced++;
        }
        if (advanced < target_cluster_idx || current_cluster < 2 ||
            static_cast<uint64_t>(current_cluster) >= max_cluster_id) {
            return -1;
        }

        std::vector<uint8_t> cluster_buf;
        uint32_t read_clusters = 0;

        while (bytes_transferred < bytes_from_disk &&
               current_cluster >= 2 &&
               static_cast<uint64_t>(current_cluster) < max_cluster_id &&
               read_clusters < cluster_count_) {
            size_t remaining = bytes_from_disk - bytes_transferred;
            // Fast path: aligned full-cluster run coalescing directly into out_buffer
            if (internal_cluster_offset == 0 && remaining >= cluster_size_bytes_) {
                uint32_t max_run_clusters = static_cast<uint32_t>(
                    std::min<uint64_t>(
                        remaining / cluster_size_bytes_,
                        std::max<uint32_t>(1u, MAX_BULK_IO_BYTES / cluster_size_bytes_)
                    )
                );
                uint32_t run_start = current_cluster;
                uint32_t run_len = 1;
                uint32_t next_cl = getNextCluster(current_cluster);
                while (run_len < max_run_clusters &&
                       (read_clusters + run_len) < cluster_count_ &&
                       next_cl == run_start + run_len) {
                    run_len++;
                    next_cl = getNextCluster(run_start + run_len - 1);
                }

                uint32_t total_sectors = run_len * sectors_per_cluster_;
                if (!read_fn_(clusterToLba(run_start), total_sectors, out_buffer + bytes_transferred)) {
                    return bytes_transferred > 0 ? static_cast<int64_t>(bytes_transferred) : -1;
                }
                size_t chunk_bytes = static_cast<size_t>(run_len) * cluster_size_bytes_;
                bytes_transferred += chunk_bytes;
                read_clusters += run_len;
                current_cluster = next_cl;
            } else {
                if (cluster_buf.empty()) cluster_buf.resize(cluster_size_bytes_);
                if (!readCluster(current_cluster, cluster_buf.data())) {
                    return bytes_transferred > 0 ? static_cast<int64_t>(bytes_transferred) : -1;
                }
                read_clusters++;

                size_t avail = cluster_size_bytes_ - static_cast<size_t>(internal_cluster_offset);
                size_t chunk_size = std::min(remaining, avail);
                std::memcpy(out_buffer + bytes_transferred, cluster_buf.data() + internal_cluster_offset, chunk_size);
                bytes_transferred += chunk_size;
                internal_cluster_offset = 0;
                current_cluster = getNextCluster(current_cluster);
            }
        }
    }

    if (bytes_transferred == bytes_from_disk && trailing_zero_bytes > 0) {
        std::memset(out_buffer + bytes_transferred, 0, trailing_zero_bytes);
        bytes_transferred += trailing_zero_bytes;
    }

    return static_cast<int64_t>(bytes_transferred);
}

bool ExFatVfsEngine::analyzeContiguity(
    const ExFatNode& node,
    std::vector<ClusterExtent>& out_extents,
    bool& out_is_contiguous
) {
    out_extents.clear();
    out_is_contiguous = false;

    if (!mounted_) return false;
    if (node.size_bytes == 0) {
        out_is_contiguous = true;
        return true;
    }
    if (node.first_cluster < 2 || static_cast<uint64_t>(node.first_cluster) >= static_cast<uint64_t>(cluster_count_) + 2ULL) {
        return false;
    }

    // Overflow-safe ceiling division capped to cluster_count_
    uint64_t total_clusters_64 = ((node.size_bytes - 1) / cluster_size_bytes_) + 1;
    uint32_t total_clusters = static_cast<uint32_t>(std::min<uint64_t>(total_clusters_64, cluster_count_));

    if (node.no_fat_chain) {
        out_extents.push_back({node.first_cluster, total_clusters});
        out_is_contiguous = true;
        return true;
    }

    uint32_t current_cluster = node.first_cluster;
    uint32_t extent_start = current_cluster;
    uint32_t extent_count = 1;
    uint32_t visited_clusters = 1;

    while (visited_clusters < total_clusters) {
        uint32_t next_cluster = getNextCluster(current_cluster);
        if (next_cluster < 2) break;

        if (next_cluster == current_cluster + 1) {
            extent_count++;
        } else {
            out_extents.push_back({extent_start, extent_count});
            extent_start = next_cluster;
            extent_count = 1;
        }
        current_cluster = next_cluster;
        visited_clusters++;
    }

    out_extents.push_back({extent_start, extent_count});
    out_is_contiguous = (out_extents.size() <= 1);
    return true;
}

} // namespace usbadvance
