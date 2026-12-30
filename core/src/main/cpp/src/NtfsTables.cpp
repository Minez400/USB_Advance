#include "NtfsTables.hpp"
#include "CommonBinaryIo.hpp"
#include <cstring>

namespace usbadvance {

namespace {

uint64_t clustersForBytes(uint64_t byte_count, uint32_t cluster_size) {
    return (byte_count + cluster_size - 1) / cluster_size;
}

struct AttrDefSpec {
    const char* name;
    uint32_t type;
    uint32_t flags;
    uint64_t min_size;
    uint64_t max_size;
};

} // namespace

NtfsClusterLayout computeNtfsLayout(uint64_t total_clusters, uint32_t cluster_size) {
    NtfsClusterLayout layout;
    uint64_t next_lcn = 0;

    layout.boot_lcn = next_lcn;
    layout.boot_clusters = clustersForBytes(8192, cluster_size);
    next_lcn += layout.boot_clusters;

    layout.mft_lcn = next_lcn;
    layout.mft_clusters = clustersForBytes(32768, cluster_size);
    next_lcn += layout.mft_clusters;

    layout.mftmirr_lcn = next_lcn;
    layout.mftmirr_clusters = clustersForBytes(4096, cluster_size);
    next_lcn += layout.mftmirr_clusters;

    layout.attrdef_lcn = next_lcn;
    layout.attrdef_clusters = clustersForBytes(2560, cluster_size);
    next_lcn += layout.attrdef_clusters;

    layout.logfile_lcn = next_lcn;
    layout.logfile_clusters = clustersForBytes(2097152, cluster_size);
    next_lcn += layout.logfile_clusters;

    layout.upcase_lcn = next_lcn;
    layout.upcase_clusters = clustersForBytes(131072, cluster_size);
    next_lcn += layout.upcase_clusters;

    layout.bitmap_bytes = (total_clusters + 7) / 8;
    layout.bitmap_lcn = next_lcn;
    layout.bitmap_clusters = clustersForBytes(layout.bitmap_bytes, cluster_size);
    next_lcn += layout.bitmap_clusters;

    layout.total_system_clusters = next_lcn;
    return layout;
}

void buildNtfs31AttrDef(std::vector<uint8_t>& out_attrdef) {
    constexpr uint64_t UNBOUNDED = 0xFFFFFFFFFFFFFFFFULL;
    // Complete NTFS 3.1 attribute definitions (15 entries + 1 zero terminator = 16 * 160 = 2560 bytes)
    static const AttrDefSpec SPECS[] = {
        {"$STANDARD_INFORMATION", 0x010u, 0x40u, 0x30u, 0x48u},
        {"$ATTRIBUTE_LIST",       0x020u, 0x80u, 0x00u, UNBOUNDED},
        {"$FILE_NAME",            0x030u, 0x42u, 0x44u, 0x242u},
        {"$OBJECT_ID",            0x040u, 0x40u, 0x00u, 0x100u},
        {"$SECURITY_DESCRIPTOR",  0x050u, 0x80u, 0x00u, UNBOUNDED},
        {"$VOLUME_NAME",          0x060u, 0x40u, 0x02u, 0x100u},
        {"$VOLUME_INFORMATION",   0x070u, 0x40u, 0x0Cu, 0x0Cu},
        {"$DATA",                 0x080u, 0x00u, 0x00u, UNBOUNDED},
        {"$INDEX_ROOT",           0x090u, 0x40u, 0x00u, UNBOUNDED},
        {"$INDEX_ALLOCATION",     0x0A0u, 0x80u, 0x00u, UNBOUNDED},
        {"$BITMAP",               0x0B0u, 0x80u, 0x00u, UNBOUNDED},
        {"$REPARSE_POINT",        0x0C0u, 0x80u, 0x00u, 0x4000u},
        {"$EA_INFORMATION",       0x0D0u, 0x40u, 0x08u, 0x08u},
        {"$EA",                   0x0E0u, 0x00u, 0x00u, 0x10000u},
        {"$LOGGED_UTILITY_STREAM",0x100u, 0x80u, 0x00u, 0x10000u}
    };

    out_attrdef.assign(16 * 160, 0);
    for (size_t idx = 0; idx < 15; ++idx) {
        uint8_t* entry = &out_attrdef[idx * 160];
        const char* name = SPECS[idx].name;
        size_t len = std::strlen(name);
        for (size_t c = 0; c < len && c < 64; ++c) {
            writeLe16(&entry[c * 2], static_cast<uint16_t>(static_cast<unsigned char>(name[c])));
        }
        writeLe32(&entry[128], SPECS[idx].type);
        writeLe32(&entry[132], 0u); // display_rule
        writeLe32(&entry[136], 0u); // collation_rule
        writeLe32(&entry[140], SPECS[idx].flags);
        writeLe64(&entry[144], SPECS[idx].min_size);
        writeLe64(&entry[152], SPECS[idx].max_size);
    }
}

} // namespace usbadvance
