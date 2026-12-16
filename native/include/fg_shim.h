#pragma once

// C ABI over NGX Vulkan DLSS Frame Generation and the mod's own swapchain, called from Java through FFM.
// It lives in the shim (rr_shim.dll, librr_shim.so) next to the RR functions and uses the NGX instance rr_init created.
// fg_start, fg_resize, fg_begin_slot, fg_submit, fg_flush and fg_stop are called from the render thread;
// the present thread is internal. Functions that can fail return 1 on success and 0 on failure;
// fg_last_error() then holds the reason.

#include <stdint.h>

#include "rr_shim.h"

// Frame generation ABI history (the jar checks fg_abi_version()):
// 2 (0.9.0): fg_start_info carries the window system, the wl_display and the logical window size.
// 3: never released; two test branches each used it for a different change, so the jar refuses it.
// 4: fg_start_info.reserved became flags (FG_START_NATIVE_IMAGES, for Minecraft's Vulkan backend; same
//    layout as 2, a caller that passes flags 0 gets the ABI 2 behaviour), and DLSS-G is created with the
//    size of its depth and motion (DLSSG.InternalWidth/Height, which the SDK's Vulkan create helper drops).
// 5: low latency (NVIDIA Reflex through VK_NV_low_latency2): fg_start_flags gains FG_START_LOW_LATENCY, and
//    fg_latency_mode, fg_latency_sleep, fg_latency_marker and fg_latency_stats are new; fg_stats fills a 14th
//    value. No struct changed; a caller that neither sets the flag nor calls the new functions gets ABI 4's
//    behaviour.
#define FG_SHIM_ABI_VERSION 5

// Which window the swapchain is created on.
enum fg_window_mode {
    FG_WINDOW_AUTO = 0,   // the game window, else a child window (Wayland: subsurface) over it
    FG_WINDOW_CHILD = 1,
    FG_WINDOW_GAME = 2,
};

// What fg_start_info.window and .display are.
enum fg_window_system {
    FG_WINDOW_SYSTEM_WIN32 = 0,    // window: HWND
    FG_WINDOW_SYSTEM_X11 = 1,      // window: X11 window id (the shim opens its own xcb connection)
    FG_WINDOW_SYSTEM_WAYLAND = 2,  // window: wl_surface*, display: wl_display*
};

// fg_start_info.flags.
enum fg_start_flags {
    // The frame's images belong to the device's own queue family (queue_family), not to an external API:
    // they are not acquired from or released to VK_QUEUE_FAMILY_EXTERNAL. Minecraft's Vulkan backend, where
    // the mod's images live on Minecraft's device and gl_done is signalled by Minecraft's own submission.
    FG_START_NATIVE_IMAGES = 1,
    // ABI 5: the device was created with VK_NV_low_latency2 and VK_KHR_present_id (and timeline semaphores,
    // Vulkan 1.2). The swapchain is created for low latency, the present queue is marked out of band, and
    // fg_latency_* drive NVIDIA Reflex on that swapchain.
    FG_START_LOW_LATENCY = 2,
    // ABI 5, second test build (the first ignores it): with FG_START_LOW_LATENCY, the device also has the
    // presentId feature. The real frame's present then carries VkPresentIdKHR = the frame id its
    // PRESENT_START marker gave (generated frames carry none).
    FG_START_PRESENT_ID = 4,
};

// fg_latency_marker's markers: the values of VkLatencyMarkerNV.
enum fg_latency_marker_kind {
    FG_LATENCY_SIMULATION_START = 0,
    FG_LATENCY_SIMULATION_END = 1,
    FG_LATENCY_RENDERSUBMIT_START = 2,
    FG_LATENCY_RENDERSUBMIT_END = 3,
    FG_LATENCY_PRESENT_START = 4,
    FG_LATENCY_PRESENT_END = 5,
    FG_LATENCY_INPUT_SAMPLE = 6,
};

typedef struct fg_start_info {
    uint64_t instance;            // VkInstance
    uint64_t physical_device;     // VkPhysicalDevice
    uint64_t device;              // VkDevice
    uint64_t gipa;                // PFN_vkGetInstanceProcAddr
    uint64_t gdpa;                // PFN_vkGetDeviceProcAddr
    uint64_t window;              // the game window, see fg_window_system
    uint32_t queue_family;
    uint32_t queue_index;         // a queue the render thread never uses
    uint32_t width;               // swapchain size
    uint32_t height;
    int32_t vsync;
    int32_t window_mode;          // fg_window_mode
    float timestamp_period_ns;
    uint32_t timestamp_valid_bits;
    uint64_t display;             // wl_display* on Wayland, else 0
    int32_t window_system;        // fg_window_system
    uint32_t logical_width;       // window size in logical units (differs from width with HiDPI scaling)
    uint32_t logical_height;
    uint32_t flags;               // fg_start_flags (ABI 4; was reserved, 0)
} fg_start_info;

// One real frame. Images are in SHADER_READ_ONLY_OPTIMAL, owned by the external queue family (GL) until
// gl_done signals; the present thread hands them back with vk_done. With FG_START_NATIVE_IMAGES they belong
// to fg_start_info.queue_family throughout, and gl_done is signalled by the caller's own Vulkan submission.
typedef struct fg_frame {
    rr_image color;               // final frame with the GUI, swapchain size, R8G8B8A8_UNORM
    rr_image hudless;             // view 0: none
    rr_image ui;                  // view 0: none
    rr_image depth;               // view 0: no guides, the frame is presented without generation
    rr_image motion;
    uint64_t gl_done;             // VkSemaphore GL signals after writing the images
    uint64_t vk_done;             // VkSemaphore signalled when the images are free for GL again
    uint32_t slot;
    uint32_t multi_frame_count;   // generated frames between real frames, 0 to present only
    int32_t reset;
    int32_t depth_inverted;
    float jitter_x;               // render pixels
    float jitter_y;
    float mvec_scale_x;
    float mvec_scale_y;
    float camera_near;
    float camera_far;
    float camera_fov;             // vertical, radians
    float camera_aspect;
    float camera_pos[3];
    float camera_up[3];
    float camera_right[3];
    float camera_fwd[3];
    // Row-major matrices for row vectors (v' = v * M), as NGX expects them.
    float view_to_clip[16];
    float clip_to_view[16];
    float clip_to_prev_clip[16];
    float prev_clip_to_clip[16];
} fg_frame;

RR_API int fg_abi_version(void);

// Newline-separated extension names frame generation needs: NGX's for DLSS-G plus the WSI ones.
RR_API int fg_instance_extensions(char* out, int capacity);
RR_API int fg_device_extensions(uint64_t instance, uint64_t physical_device, char* out, int capacity);

// DLSS-G capability after rr_init.
RR_API int fg_query(int* available, int* multi_frame_count_max, int* needs_updated_driver,
                    int* feature_init_result);

// Creates the swapchain and starts the present thread. Call on the thread that owns the window.
RR_API int fg_start(const fg_start_info* info);

// New swapchain size (pixels), window size in window coordinates (as fg_start_info's logical size; 0 when
// unknown) or vsync; the present thread recreates the swapchain before its next present.
RR_API int fg_resize(uint32_t width, uint32_t height, uint32_t logical_width, uint32_t logical_height, int vsync);

// Waits until the slot's images are free for GL (the present thread has generated from them). Returns 1
// when GL must wait on the slot's vk_done semaphore first, 2 when it must not, 0 on failure or timeout.
RR_API int fg_begin_slot(uint32_t slot, uint32_t timeout_ms);

// Queues one frame for the present thread and returns.
RR_API int fg_submit(const fg_frame* frame);

// Waits until every queued frame is presented and the queue is idle.
RR_API int fg_flush(uint32_t timeout_ms);

// Stops the thread and frees the swapchain, the child window (or subsurface) and the DLSS-G feature.
RR_API void fg_stop(void);

// Fills out[0..n): presented fps, real fps, generated fps, mean present interval ms, interval standard
// deviation ms, DLSS-G GPU ms, generated frames dropped because the next frame was late, swapchain on the
// child window (0/1), generated frames of the last real frame, swapchain present mode, generated frames
// DLSS-G asked not to show, ms from a frame's submit to its generated frames being ready, ms a frame waited
// in the queue before the present thread took it, and (ABI 5) ms from a frame's submit to the present of its
// real frame. Returns the count.
RR_API int fg_stats(double* out, int n);

// Low latency (ABI 5): NVIDIA Reflex on the shim's swapchain through VK_NV_low_latency2. Needs
// FG_START_LOW_LATENCY at fg_start; without it, or when the driver lacks the entry points, the functions
// return 0 and fg_last_error() says why. Render thread, except fg_latency_stats (any thread). DLSS-G itself
// takes no Reflex input through NGX: the markers and the sleep are the driver's.

// mode: 0 off, 1 on, 2 on with boost (the GPU keeps its clocks up). min_interval_us: the shortest time
// between two sleeps (a frame cap), 0 for none. Kept for the swapchains the present thread creates later.
RR_API int fg_latency_mode(int mode, uint32_t min_interval_us);

// The Reflex sleep, at the start of a frame before input is read: the driver holds the caller until
// starting the frame will not queue it behind the GPU (and the frame cap is met). Waits at most about a
// frame (and never longer than timeout_ms); a sleep that overruns finishes on the shim's own thread.
// Returns 1 when the mode is on and the sleep ran or timed out, 0 otherwise.
RR_API int fg_latency_sleep(uint32_t timeout_ms);

// One marker (fg_latency_marker_kind) of frame frame_id (counts up from 1, one per frame, the same id for
// all markers of a frame). Skipped while a sleep is in progress: the driver would hold the caller for it.
RR_API int fg_latency_marker(int marker, uint64_t frame_id);

// Fills out[0..n): low latency set up (0/1), mode in effect (0 off, 1 on, 2 boost), mean ms the caller
// waited in fg_latency_sleep, then the driver's report (vkGetLatencyTimingsNV, the mean over the frames it
// reports, 0 when there are none): frames reported, simulation start to GPU render end ms, simulation ms,
// render submit ms, present call ms, GPU render ms, input sample to GPU render end ms, newest frame id;
// then the frame cap in microseconds. Returns the count.
RR_API int fg_latency_stats(double* out, int n);

RR_API const char* fg_last_error(void);
