#pragma once

// C ABI over NGX Vulkan DLSS Ray Reconstruction, called from Java through FFM.
// Every handle is passed as a 64-bit integer. Functions that can fail return 1 on success and 0 on
// failure; rr_last_error() then holds the reason. All calls are made from one thread.

#include <stdint.h>

#if defined(_WIN32)
#ifdef RR_SHIM_BUILD
#define RR_API extern "C" __declspec(dllexport)
#else
#define RR_API extern "C" __declspec(dllimport)
#endif
#else
#define RR_API extern "C" __attribute__((visibility("default")))
#endif

#include <wchar.h>

// 4: rr_inputs ends with the bias-current-colour mask. The jar still loads ABI 3 shims (it then writes
// the 448-byte rr_inputs and leaves the mask unbound).
#define RR_SHIM_ABI_VERSION 4

// Scale modes, in the order the mod's config uses.
enum rr_mode {
    RR_MODE_DLAA = 0,
    RR_MODE_QUALITY = 1,
    RR_MODE_BALANCED = 2,
    RR_MODE_PERFORMANCE = 3,
    RR_MODE_ULTRA_PERFORMANCE = 4,
};

// One image as NGX sees it. 32 bytes.
typedef struct rr_image {
    uint64_t image;     // VkImage
    uint64_t view;      // VkImageView; 0 leaves the input unbound
    uint32_t format;    // VkFormat
    uint32_t width;
    uint32_t height;
    uint32_t reserved;
} rr_image;

// Per-frame inputs. 480 bytes.
typedef struct rr_inputs {
    rr_image color;
    rr_image diffuse_albedo;
    rr_image specular_albedo;
    rr_image normals;       // roughness in .a when the feature was created with roughness_packed
    rr_image roughness;     // unused when roughness_packed
    rr_image depth;
    rr_image motion;
    rr_image output;
    float jitter_x;         // render pixels, [-0.5, 0.5]
    float jitter_y;
    float mv_scale_x;       // 0 means 1
    float mv_scale_y;
    uint32_t render_width;
    uint32_t render_height;
    int32_t reset;
    float frame_time_ms;
    // Specular hit distance in world units, 65504 for sky; its view 0 leaves it and both matrices unbound.
    rr_image specular_hit_distance;
    // Row-major matrices for left multiplication (row vector times matrix), as NGX expects them.
    float world_to_view[16];
    float view_to_clip[16];
    // ABI 4: one channel, 0 to 1, at the render size; 1 makes RR take the current colour at that pixel
    // and keep no history (a surface new this frame). Its view 0 leaves it unbound.
    rr_image bias_current_color_mask;
} rr_inputs;

RR_API int rr_abi_version(void);

// Newline-separated extension names NGX needs for DLSS-RR. Returns the number of names, or -1.
RR_API int rr_instance_extensions(char* out, int capacity);
RR_API int rr_device_extensions(uint64_t instance, uint64_t physical_device, char* out, int capacity);

// Feature support for RR on this adapter before Init. *supported_bits is
// NVSDK_NGX_Feature_Support_Result (0 = supported).
RR_API int rr_feature_requirements(uint64_t instance, uint64_t physical_device, int* supported_bits,
                                   int* min_hw_arch);

// Initialises NGX on the caller's Vulkan objects. dll_dir is searched for nvngx_dlssd.dll (Windows) or
// libnvidia-ngx-dlssd.so.* (Linux); log_dir receives NGX's own log files. Both are wchar_t strings: UTF-16
// on Windows, UTF-32 on Linux.
RR_API int rr_init(uint64_t instance, uint64_t physical_device, uint64_t device, uint64_t gipa,
                   uint64_t gdpa, const wchar_t* dll_dir, const wchar_t* log_dir, int verbose_log);

// RR capability after Init.
RR_API int rr_query(int* available, int* needs_updated_driver, int* min_driver_major,
                    int* min_driver_minor, int* feature_init_result);

RR_API int rr_optimal(int mode, uint32_t out_width, uint32_t out_height, uint32_t* render_width,
                      uint32_t* render_height);

// Optimal, smallest and largest render size NGX accepts for a mode and output size.
RR_API int rr_optimal_range(int mode, uint32_t out_width, uint32_t out_height, uint32_t* optimal_width,
                            uint32_t* optimal_height, uint32_t* min_width, uint32_t* min_height,
                            uint32_t* max_width, uint32_t* max_height);

// Records feature creation into an open command buffer. Submit and wait before the first evaluate.
RR_API int rr_create(uint64_t command_buffer, uint32_t render_width, uint32_t render_height,
                     uint32_t out_width, uint32_t out_height, int mode, int preset,
                     int roughness_packed, int depth_hw);

// Records one evaluation. Inputs must be in SHADER_READ_ONLY_OPTIMAL, the output in GENERAL.
RR_API int rr_evaluate(uint64_t command_buffer, const rr_inputs* inputs);

// VRAM NGX allocated for the feature, in bytes, or 0 when unknown.
RR_API uint64_t rr_vram_bytes(void);

// Waits for nothing: the caller makes sure no command buffer using the feature is in flight.
RR_API void rr_release(void);
RR_API void rr_shutdown(void);

RR_API const char* rr_last_error(void);

// Pops one queued NGX log line into out. Returns its length, or 0 when the queue is empty.
RR_API int rr_poll_log(char* out, int capacity);
