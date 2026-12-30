#pragma once

#include <cstdint>
#include <mutex>
#include <string>
#include <vector>
#include "ExFatTypes.hpp"
#include "NativeBlockIo.hpp"

namespace usbadvance {

/**
 * High-performance userspace exFAT VFS Engine written in C++20.
 * Supports direct sector I/O via USB OTG Host callbacks,
 * O(1) contiguous file streaming (NoFatChain optimization),
 * directory parsing, and cluster extent fragmentation analysis for PS2 OPL.
 */
class ExFatVfsEngine {
public:
    ExFatVfsEngine() = default;
    ~ExFatVfsEngine();

    ExFatVfsEngine(const ExFatVfsEngine&) = delete;
    ExFatVfsEngine& operator=(const ExFatVfsEngine&) = delete;
    ExFatVfsEngine(ExFatVfsEngine&&) = delete;
    ExFatVfsEngine& operator=(ExFatVfsEngine&&) = delete;

    /**
     * Mounts an exFAT filesystem starting at [partition_start_lba], verifying
     * that the VBR sector size matches [expected_sector_size].
     */
    bool mount(
        ReadSectorsFn read_fn,
        uint64_t partition_start_lba,
        uint64_t total_sectors,
        uint32_t expected_sector_size
    );

    void unmount();

    bool listDirectory(const std::string& path, std::vector<ExFatNode>& out_entries);
    bool resolvePath(const std::string& path, ExFatNode& out_node);

    int64_t readFile(
        const ExFatNode& node,
        uint64_t file_offset,
        uint8_t* out_buffer,
        size_t buffer_length
    );

    bool analyzeContiguity(
        const ExFatNode& node,
        std::vector<ClusterExtent>& out_extents,
        bool& out_is_contiguous
    );

    uint32_t getSectorSize() const { return sector_size_; }
    uint32_t getClusterSize() const { return cluster_size_bytes_; }
    const std::string& getVolumeLabel() const { return volume_label_; }
    uint64_t clusterToLba(uint32_t cluster) const;

private:
    ReadSectorsFn read_fn_;
    uint64_t partition_start_lba_ = 0;
    uint64_t total_sectors_ = 0;
    bool mounted_ = false;

    uint32_t sector_size_ = 512;
    uint32_t sectors_per_cluster_ = 1;
    uint32_t cluster_size_bytes_ = 512;
    uint32_t fat_offset_lba_ = 0;
    uint32_t fat_length_sectors_ = 0;
    uint32_t cluster_heap_offset_lba_ = 0;
    uint32_t cluster_count_ = 0;
    uint32_t root_dir_cluster_ = 0;
    std::string volume_label_ = "USB ADVANCE";

    mutable std::mutex fat_cache_mutex_;
    std::vector<uint8_t> fat_sector_cache_;
    uint64_t cached_fat_lba_ = UINT64_MAX;

    uint32_t getNextCluster(uint32_t current_cluster);
    bool readCluster(uint32_t cluster, uint8_t* destination);
    bool parseDirectoryEntries(
        uint32_t start_cluster,
        bool no_fat_chain,
        std::vector<ExFatNode>& out_entries,
        uint64_t expected_size_bytes = 0,
        std::string* out_volume_label = nullptr
    );
    static uint64_t exfatTimestampToEpochMs(uint32_t timestamp, uint8_t increment_10ms);
};

} // namespace usbadvance
