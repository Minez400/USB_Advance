#pragma once

#include "NativeBlockIo.hpp"
#include <cstdint>
#include <vector>

namespace usbadvance {

class ExFatFormatter {
public:
    static bool format(
        const NativeFormatParams& params,
        WriteSectorsFn write_fn,
        ProgressFn progress_fn
    );

private:
    static uint32_t calculateBootChecksum(const uint8_t* sectors_data, size_t length);
    static uint32_t calculateOptimalClusterSize(uint64_t capacity_bytes);
};

} // namespace usbadvance
