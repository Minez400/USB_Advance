#pragma once

#include <cstdint>
#include <vector>

namespace usbadvance {

struct NtfsClusterLayout {
    uint64_t boot_lcn = 0;
    uint64_t boot_clusters = 0;

    uint64_t mft_lcn = 0;
    uint64_t mft_clusters = 0;

    uint64_t mftmirr_lcn = 0;
    uint64_t mftmirr_clusters = 0;

    uint64_t attrdef_lcn = 0;
    uint64_t attrdef_clusters = 0;

    uint64_t logfile_lcn = 0;
    uint64_t logfile_clusters = 0;

    uint64_t upcase_lcn = 0;
    uint64_t upcase_clusters = 0;

    uint64_t bitmap_lcn = 0;
    uint64_t bitmap_clusters = 0;
    uint64_t bitmap_bytes = 0;

    uint64_t total_system_clusters = 0;
};

/**
 * Computes a contiguous, zero-hole cluster allocation plan for all NTFS 3.1 system metafiles.
 */
NtfsClusterLayout computeNtfsLayout(uint64_t total_clusters, uint32_t cluster_size);

/**
 * Generates the complete 2,560-byte canonical NTFS 3.1 $AttrDef table
 * (all 15 standard attribute definitions + 160-byte zero terminator).
 */
void buildNtfs31AttrDef(std::vector<uint8_t>& out_attrdef);

} // namespace usbadvance
