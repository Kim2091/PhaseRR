// Frame generation on platforms where fg_shim.cpp is not built (Linux). fg_shim.cpp presents through its
// own Win32 child window, so it is Windows-only for now. These stubs keep the C ABI of fg_shim.h, so the
// Java side binds the same symbols everywhere, and report frame generation as unavailable.

#include "fg_shim.h"

#include <cstring>

namespace {
    constexpr const char* kNotPorted = "DLSS Frame Generation is not ported to this platform yet";

    int writeEmpty(char* out, int capacity) {
        if (out == nullptr || capacity < 1) {
            return -1;
        }
        out[0] = '\0';
        return 0;
    }
} // namespace

RR_API int fg_abi_version(void) { return FG_SHIM_ABI_VERSION; }

RR_API int fg_instance_extensions(char* out, int capacity) { return writeEmpty(out, capacity); }

RR_API int fg_device_extensions(uint64_t, uint64_t, char* out, int capacity) { return writeEmpty(out, capacity); }

RR_API int fg_query(int* available, int* multiFrameCountMax, int* needsUpdatedDriver, int* featureInitResult) {
    if (available) *available = 0;
    if (multiFrameCountMax) *multiFrameCountMax = 0;
    if (needsUpdatedDriver) *needsUpdatedDriver = 0;
    if (featureInitResult) *featureInitResult = 0;
    return 1;
}

RR_API int fg_start(const fg_start_info*) { return 0; }
RR_API int fg_resize(uint32_t, uint32_t, int) { return 0; }
RR_API int fg_begin_slot(uint32_t, uint32_t) { return 0; }
RR_API int fg_submit(const fg_frame*) { return 0; }
RR_API int fg_flush(uint32_t) { return 1; }
RR_API void fg_stop(void) {}

RR_API int fg_stats(double* out, int n) {
    if (out != nullptr && n > 0) {
        std::memset(out, 0, sizeof(double) * static_cast<size_t>(n));
    }
    return 0;
}

RR_API const char* fg_last_error(void) { return kNotPorted; }
