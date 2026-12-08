#include "fg_shim.h"

#if defined(_WIN32)
#include <windows.h>

#include <d3d11.h>
#include <d3d12.h>
#else
#include <pthread.h>
#include <sched.h>
#include <time.h>
#endif
#include <vulkan/vulkan.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <functional>
#include <mutex>
#include <shared_mutex>
#include <sstream>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

#include "nvsdk_ngx_vk.h"
#include "nvsdk_ngx_helpers_vk.h"
#include "nvsdk_ngx_helpers_dlssg_vk.h"

#include "fg_window.h"
#include "ngx_shared.h"

static_assert(sizeof(fg_start_info) == 104, "fg_start_info must stay 104 bytes");
static_assert(sizeof(fg_frame) == 528, "fg_frame must stay 528 bytes");

namespace {

    constexpr int kRing = 8;
    constexpr int kSlots = 2;
    constexpr int kMaxGenerated = 3;
    constexpr int kStatsWindow = 240;
    constexpr double kDrainSpacing = 0.85;
    constexpr uint64_t kFenceTimeoutNs = 2000000000ull;
    // How long the sleeper thread waits for the driver's signal of one Reflex sleep.
    constexpr uint64_t kLatencySignalTimeoutNs = 100000000ull;

    std::mutex g_errorMutex;
    std::string g_error;

    void setError(const std::string& text) {
        std::lock_guard<std::mutex> guard(g_errorMutex);
        g_error = text;
    }

    std::string ngxText(NVSDK_NGX_Result result) {
        std::ostringstream os;
        os << "0x" << std::hex << static_cast<unsigned>(result);
        const std::string name = rr_ngx_narrow(GetNGXResultAsString(result));
        if (!name.empty()) {
            os << " (" << name << ")";
        }
        return os.str();
    }

    [[noreturn]] void fail(const std::string& what) { throw std::runtime_error(what); }

    void checkVk(VkResult r, const char* what) {
        if (r != VK_SUCCESS) {
            fail(std::string(what) + " failed: VkResult " + std::to_string(static_cast<int>(r)));
        }
    }

    void checkNgx(NVSDK_NGX_Result r, const char* what) {
        if (NVSDK_NGX_FAILED(r)) {
            fail(std::string(what) + " failed: " + ngxText(r));
        }
    }

    double nowSeconds() {
#if defined(_WIN32)
        static const double period = [] {
            LARGE_INTEGER f;
            QueryPerformanceFrequency(&f);
            return 1.0 / static_cast<double>(f.QuadPart);
        }();
        LARGE_INTEGER c;
        QueryPerformanceCounter(&c);
        return static_cast<double>(c.QuadPart) * period;
#else
        timespec ts;
        clock_gettime(CLOCK_MONOTONIC, &ts);
        return static_cast<double>(ts.tv_sec) + static_cast<double>(ts.tv_nsec) * 1.0e-9;
#endif
    }

    void cpuRelax() {
#if defined(_WIN32)
        YieldProcessor();
#elif defined(__x86_64__) || defined(__i386__)
        __builtin_ia32_pause();
#else
        sched_yield();
#endif
    }

    NVSDK_NGX_FeatureDiscoveryInfo discoveryInfo() {
        NVSDK_NGX_FeatureDiscoveryInfo info = {};
        info.SDKVersion = NVSDK_NGX_Version_API;
        info.FeatureID = NVSDK_NGX_Feature_FrameGeneration;
        info.Identifier.IdentifierType = NVSDK_NGX_Application_Identifier_Type_Project_Id;
        info.Identifier.v.ProjectDesc.ProjectId = rr_ngx_project_id();
        info.Identifier.v.ProjectDesc.EngineType = NVSDK_NGX_ENGINE_TYPE_CUSTOM;
        info.Identifier.v.ProjectDesc.EngineVersion = rr_ngx_engine_version();
        info.ApplicationDataPath = L".";
        info.FeatureInfo = rr_ngx_feature_info();
        return info;
    }

    int writeList(const std::vector<std::string>& names, char* out, int capacity) {
        std::string joined;
        for (const std::string& n : names) {
            if (!joined.empty()) {
                joined += '\n';
            }
            joined += n;
        }
        if (out == nullptr || capacity <= static_cast<int>(joined.size())) {
            setError("extension list buffer too small");
            return -1;
        }
        std::memcpy(out, joined.c_str(), joined.size() + 1);
        return static_cast<int>(names.size());
    }

    void addUnique(std::vector<std::string>& list, const std::string& name) {
        if (std::find(list.begin(), list.end(), name) == list.end()) {
            list.push_back(name);
        }
    }

    // Vulkan entry points the present thread uses, loaded through the caller's loader pointers.
    struct Vk {
#define FG_VK_FN(name) PFN_##name name = nullptr;
        FG_VK_FN(vkGetPhysicalDeviceMemoryProperties)
        FG_VK_FN(vkGetPhysicalDeviceSurfaceSupportKHR)
        FG_VK_FN(vkGetPhysicalDeviceSurfaceCapabilitiesKHR)
        FG_VK_FN(vkGetPhysicalDeviceSurfaceFormatsKHR)
        FG_VK_FN(vkGetPhysicalDeviceSurfacePresentModesKHR)
        FG_VK_FN(vkDestroySurfaceKHR)
        FG_VK_FN(vkGetDeviceQueue)
        FG_VK_FN(vkCreateSwapchainKHR)
        FG_VK_FN(vkDestroySwapchainKHR)
        FG_VK_FN(vkGetSwapchainImagesKHR)
        FG_VK_FN(vkAcquireNextImageKHR)
        FG_VK_FN(vkQueuePresentKHR)
        FG_VK_FN(vkCreateCommandPool)
        FG_VK_FN(vkDestroyCommandPool)
        FG_VK_FN(vkAllocateCommandBuffers)
        FG_VK_FN(vkBeginCommandBuffer)
        FG_VK_FN(vkEndCommandBuffer)
        FG_VK_FN(vkResetCommandBuffer)
        FG_VK_FN(vkQueueSubmit)
        FG_VK_FN(vkQueueWaitIdle)
        FG_VK_FN(vkCreateFence)
        FG_VK_FN(vkDestroyFence)
        FG_VK_FN(vkWaitForFences)
        FG_VK_FN(vkResetFences)
        FG_VK_FN(vkCreateSemaphore)
        FG_VK_FN(vkDestroySemaphore)
        FG_VK_FN(vkCmdPipelineBarrier)
        FG_VK_FN(vkCmdBlitImage)
        FG_VK_FN(vkCmdCopyImage)
        FG_VK_FN(vkCmdFillBuffer)
        FG_VK_FN(vkCmdResetQueryPool)
        FG_VK_FN(vkCmdWriteTimestamp)
        FG_VK_FN(vkCreateQueryPool)
        FG_VK_FN(vkDestroyQueryPool)
        FG_VK_FN(vkGetQueryPoolResults)
        FG_VK_FN(vkCreateImage)
        FG_VK_FN(vkDestroyImage)
        FG_VK_FN(vkCreateImageView)
        FG_VK_FN(vkDestroyImageView)
        FG_VK_FN(vkGetImageMemoryRequirements)
        FG_VK_FN(vkBindImageMemory)
        FG_VK_FN(vkCreateBuffer)
        FG_VK_FN(vkDestroyBuffer)
        FG_VK_FN(vkGetBufferMemoryRequirements)
        FG_VK_FN(vkBindBufferMemory)
        FG_VK_FN(vkAllocateMemory)
        FG_VK_FN(vkFreeMemory)
        FG_VK_FN(vkMapMemory)
        FG_VK_FN(vkUnmapMemory)
        // VK_NV_low_latency2 and the timeline wait; loaded only with FG_START_LOW_LATENCY.
        FG_VK_FN(vkSetLatencySleepModeNV)
        FG_VK_FN(vkLatencySleepNV)
        FG_VK_FN(vkSetLatencyMarkerNV)
        FG_VK_FN(vkGetLatencyTimingsNV)
        FG_VK_FN(vkQueueNotifyOutOfBandNV)
        FG_VK_FN(vkWaitSemaphores)
#undef FG_VK_FN
    };

    // Runs the driver's Reflex sleep on a thread of its own, so the render thread waits for it only as
    // long as a sleep is worth: vkLatencySleepNV (or its signal) now and then holds for several frames.
    struct LatencySleeper {
        std::thread thread;
        std::mutex mutex;
        std::condition_variable wake;
        std::condition_variable done;
        std::function<void()> job;
        bool busy = false;
        bool stop = false;
        // Set while the driver's sleep is in progress: a marker or a timing query would wait for it.
        std::atomic<bool> sleeping{false};

        // Runs work on the thread and waits for it at most ms; while an earlier sleep still runs, waits
        // for that one instead.
        void run(std::function<void()> work, double ms) {
            std::unique_lock<std::mutex> lock(mutex);
            if (!busy) {
                if (!thread.joinable()) {
                    thread = std::thread([this] {
                        std::unique_lock<std::mutex> l(mutex);
                        for (;;) {
                            wake.wait(l, [this] { return stop || static_cast<bool>(job); });
                            if (stop) {
                                return;
                            }
                            std::function<void()> current = std::move(job);
                            job = nullptr;
                            sleeping.store(true);
                            l.unlock();
                            current();
                            l.lock();
                            sleeping.store(false);
                            busy = false;
                            done.notify_all();
                        }
                    });
                }
                job = std::move(work);
                busy = true;
                wake.notify_one();
            }
            done.wait_for(lock, std::chrono::duration<double, std::milli>(ms), [this] { return !busy; });
        }

        void shutdown() {
            {
                std::unique_lock<std::mutex> lock(mutex);
                done.wait(lock, [this] { return !busy; });
                stop = true;
                wake.notify_one();
            }
            if (thread.joinable()) {
                thread.join();
            }
            stop = false;
        }
    };

    struct Image {
        VkImage image = VK_NULL_HANDLE;
        VkDeviceMemory memory = VK_NULL_HANDLE;
        VkImageView view = VK_NULL_HANDLE;
    };

    struct State {
        fg_start_info info = {};
        Vk vk;
        VkInstance instance = VK_NULL_HANDLE;
        VkPhysicalDevice physicalDevice = VK_NULL_HANDLE;
        VkDevice device = VK_NULL_HANDLE;
        VkQueue queue = VK_NULL_HANDLE;
        VkPhysicalDeviceMemoryProperties memory = {};

        std::unique_ptr<FgWindow> window;
        VkSurfaceKHR surface = VK_NULL_HANDLE;
        VkSwapchainKHR swapchain = VK_NULL_HANDLE;
        VkFormat swapFormat = VK_FORMAT_UNDEFINED;
        VkExtent2D extent = {0, 0};
        VkPresentModeKHR presentMode = VK_PRESENT_MODE_FIFO_KHR;
        std::vector<VkImage> swapImages;
        std::vector<VkSemaphore> renderDone;
        bool swapchainStale = false;
        // Guards the swapchain handle against the render thread's low latency calls: the present thread
        // (its only writer) takes it exclusively to replace or destroy the swapchain, the low latency
        // functions take it shared.
        std::shared_mutex swapchainLock;

        // Low latency (FG_START_LOW_LATENCY): set up when the flag was given and the driver has the entry
        // points; latencyProblem says why not otherwise.
        bool lowLatency = false;
        std::string latencyProblem;
        std::atomic<int> latencyMode{0};
        std::atomic<uint32_t> latencyIntervalUs{0};
        std::atomic<int> latencyApplied{0};
        VkSemaphore latencySemaphore = VK_NULL_HANDLE;
        uint64_t latencyValue = 0;
        LatencySleeper sleeper;
        double sleptAt = 0.0;
        double sleepIntervalMs = 0.0;
        double sleepMsEma = 0.0;
        std::mutex latencyStatsMutex;
        double latencyReport[8] = {};

        VkCommandPool pool = VK_NULL_HANDLE;
        VkCommandBuffer cmd[kRing] = {};
        VkFence fence[kRing] = {};
        VkSemaphore acquired[kRing] = {};
        bool inFlight[kRing] = {};
        int ring = 0;

        Image interp[kMaxGenerated];
        Image real;
        uint32_t imageWidth = 0;
        uint32_t imageHeight = 0;
        VkBuffer disableBuffer = VK_NULL_HANDLE;
        VkDeviceMemory disableMemory = VK_NULL_HANDLE;
        volatile uint8_t* disableMapped = nullptr;
        VkQueryPool queries = VK_NULL_HANDLE;

        NVSDK_NGX_Handle* feature = nullptr;
        NVSDK_NGX_Parameter* params = nullptr;
        uint32_t featureWidth = 0;
        uint32_t featureHeight = 0;
        uint32_t featureRenderWidth = 0;
        uint32_t featureRenderHeight = 0;
        bool featureUir = false;
        unsigned long long backbufferFrameId = 0;

#if defined(_WIN32)
        std::thread thread;
#else
        // NGX runs on this thread too; see startPresentThread.
        pthread_t thread{};
        bool threadStarted = false;
#endif
        std::mutex mutex;
        std::condition_variable cv;
        std::deque<fg_frame> pending;
        std::deque<double> arrivals;
        // FG_START_PRESENT_ID: the Reflex frame id of each queued frame (from its PRESENT_START marker, 0 when
        // unmarked); the real frame's present carries it as its VkPresentIdKHR.
        std::deque<uint64_t> presentIds;
        uint64_t currentPresentId = 0;
        uint64_t lastPresentId = 0;
        bool presentIdEnabled = false;
        std::atomic<uint64_t> handOffId{0};
        double currentArrival = 0.0;
        std::atomic<int> pendingCount{0};
        std::atomic<double> pendingSince{0.0};
        bool stopping = false;
        bool failed = false;
        bool working = false;
        bool slotBusy[kSlots] = {};
        bool slotSignalled[kSlots] = {};
#if defined(_WIN32)
        HANDLE timer = nullptr;
#endif
        bool loaded = false;

        std::atomic<uint32_t> wantWidth{0};
        std::atomic<uint32_t> wantHeight{0};
        std::atomic<int> wantVsync{0};
        std::atomic<bool> resizeRequested{false};
        int vsync = 0;

        double lastArrival = 0.0;
        double lastRealPresent = 0.0;
        double intervalEma = 0.0;

        std::mutex statsMutex;
        double presentTimes[kStatsWindow] = {};
        int presentCount = 0;
        double gpuMsEma = 0.0;
        double skipped = 0.0;
        double disabled = 0.0;
        double readyMsEma = 0.0;
        double queuedMsEma = 0.0;
        double presentDelayMsEma = 0.0;
        int lastGenerated = 0;
    };

    State* g = nullptr;

    uint32_t findMemoryType(uint32_t bits, VkMemoryPropertyFlags flags) {
        for (uint32_t i = 0; i < g->memory.memoryTypeCount; ++i) {
            if ((bits & (1u << i)) != 0 && (g->memory.memoryTypes[i].propertyFlags & flags) == flags) {
                return i;
            }
        }
        fail("no Vulkan memory type for the frame generation images");
    }

    void destroyImage(Image& img) {
        if (img.view) g->vk.vkDestroyImageView(g->device, img.view, nullptr);
        if (img.image) g->vk.vkDestroyImage(g->device, img.image, nullptr);
        if (img.memory) g->vk.vkFreeMemory(g->device, img.memory, nullptr);
        img = Image();
    }

    Image createImage(uint32_t width, uint32_t height) {
        Image img;
        VkImageCreateInfo ici = {VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
        ici.imageType = VK_IMAGE_TYPE_2D;
        ici.format = VK_FORMAT_R8G8B8A8_UNORM;
        ici.extent = {width, height, 1};
        ici.mipLevels = 1;
        ici.arrayLayers = 1;
        ici.samples = VK_SAMPLE_COUNT_1_BIT;
        ici.tiling = VK_IMAGE_TILING_OPTIMAL;
        ici.usage = VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
            | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        checkVk(g->vk.vkCreateImage(g->device, &ici, nullptr, &img.image), "vkCreateImage (frame generation)");
        VkMemoryRequirements req;
        g->vk.vkGetImageMemoryRequirements(g->device, img.image, &req);
        VkMemoryAllocateInfo mai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
        mai.allocationSize = req.size;
        mai.memoryTypeIndex = findMemoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        checkVk(g->vk.vkAllocateMemory(g->device, &mai, nullptr, &img.memory), "vkAllocateMemory (frame generation)");
        checkVk(g->vk.vkBindImageMemory(g->device, img.image, img.memory, 0), "vkBindImageMemory (frame generation)");
        VkImageViewCreateInfo vci = {VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
        vci.image = img.image;
        vci.viewType = VK_IMAGE_VIEW_TYPE_2D;
        vci.format = VK_FORMAT_R8G8B8A8_UNORM;
        vci.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        checkVk(g->vk.vkCreateImageView(g->device, &vci, nullptr, &img.view), "vkCreateImageView (frame generation)");
        return img;
    }

    void waitQueueIdle() {
        if (g->queue) {
            g->vk.vkQueueWaitIdle(g->queue);
        }
        for (int i = 0; i < kRing; ++i) {
            g->inFlight[i] = false;
        }
    }

    void ensureImages(uint32_t width, uint32_t height) {
        if (g->imageWidth == width && g->imageHeight == height && g->real.image) {
            return;
        }
        waitQueueIdle();
        for (Image& img : g->interp) {
            destroyImage(img);
        }
        destroyImage(g->real);
        for (Image& img : g->interp) {
            img = createImage(width, height);
        }
        g->real = createImage(width, height);
        g->imageWidth = width;
        g->imageHeight = height;
    }

    void destroySwapchain() {
        for (VkSemaphore s : g->renderDone) {
            g->vk.vkDestroySemaphore(g->device, s, nullptr);
        }
        g->renderDone.clear();
        g->swapImages.clear();
        if (g->swapchain) {
            std::unique_lock<std::shared_mutex> lock(g->swapchainLock);
            g->vk.vkDestroySwapchainKHR(g->device, g->swapchain, nullptr);
            g->swapchain = VK_NULL_HANDLE;
        }
    }

    // Hands the driver the low latency mode for the current swapchain. The caller holds swapchainLock.
    void applyLatencyMode() {
        if (!g->lowLatency || !g->swapchain) {
            return;
        }
        const int mode = g->latencyMode.load();
        VkLatencySleepModeInfoNV info = {VK_STRUCTURE_TYPE_LATENCY_SLEEP_MODE_INFO_NV};
        info.lowLatencyMode = mode != 0 ? VK_TRUE : VK_FALSE;
        info.lowLatencyBoost = mode == 2 ? VK_TRUE : VK_FALSE;
        info.minimumIntervalUs = mode != 0 ? g->latencyIntervalUs.load() : 0;
        if (g->vk.vkSetLatencySleepModeNV(g->device, g->swapchain, &info) == VK_SUCCESS) {
            g->latencyApplied = mode;
        } else {
            g->latencyApplied = 0;
        }
    }

    // Returns false while the window has no area (minimised).
    bool createSwapchain(uint32_t width, uint32_t height, int vsync) {
        VkSurfaceCapabilitiesKHR caps;
        checkVk(g->vk.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(g->physicalDevice, g->surface, &caps),
                "vkGetPhysicalDeviceSurfaceCapabilitiesKHR");
        VkExtent2D extent = caps.currentExtent;
        if (extent.width == 0xFFFFFFFFu) {
            extent.width = std::clamp(width, caps.minImageExtent.width, caps.maxImageExtent.width);
            extent.height = std::clamp(height, caps.minImageExtent.height, caps.maxImageExtent.height);
        }
        if (extent.width == 0 || extent.height == 0) {
            return false;
        }
        if ((caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_DST_BIT) == 0) {
            fail("the surface does not support transfer writes into swapchain images");
        }

        uint32_t count = 0;
        g->vk.vkGetPhysicalDeviceSurfaceFormatsKHR(g->physicalDevice, g->surface, &count, nullptr);
        std::vector<VkSurfaceFormatKHR> formats(count);
        g->vk.vkGetPhysicalDeviceSurfaceFormatsKHR(g->physicalDevice, g->surface, &count, formats.data());
        VkSurfaceFormatKHR chosen = {VK_FORMAT_UNDEFINED, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR};
        for (VkFormat want : {VK_FORMAT_B8G8R8A8_UNORM, VK_FORMAT_R8G8B8A8_UNORM}) {
            for (const VkSurfaceFormatKHR& f : formats) {
                if (f.format == want && f.colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
                    chosen = f;
                    break;
                }
            }
            if (chosen.format != VK_FORMAT_UNDEFINED) {
                break;
            }
        }
        if (chosen.format == VK_FORMAT_UNDEFINED) {
            fail("the surface offers neither B8G8R8A8_UNORM nor R8G8B8A8_UNORM in sRGB colour space");
        }

        g->vk.vkGetPhysicalDeviceSurfacePresentModesKHR(g->physicalDevice, g->surface, &count, nullptr);
        std::vector<VkPresentModeKHR> modes(count);
        g->vk.vkGetPhysicalDeviceSurfacePresentModesKHR(g->physicalDevice, g->surface, &count, modes.data());
        auto has = [&](VkPresentModeKHR m) { return std::find(modes.begin(), modes.end(), m) != modes.end(); };
        VkPresentModeKHR mode = VK_PRESENT_MODE_FIFO_KHR;
        if (!vsync) {
            if (has(VK_PRESENT_MODE_IMMEDIATE_KHR)) {
                mode = VK_PRESENT_MODE_IMMEDIATE_KHR;
            } else if (has(VK_PRESENT_MODE_MAILBOX_KHR)) {
                mode = VK_PRESENT_MODE_MAILBOX_KHR;
            }
        }

        uint32_t images = std::max(3u, caps.minImageCount);
        if (caps.maxImageCount != 0) {
            images = std::min(images, caps.maxImageCount);
        }

        VkSwapchainKHR old = g->swapchain;
        VkSwapchainCreateInfoKHR sci = {VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
        // Reflex: the swapchain is made for it; the mode itself is set by applyLatencyMode.
        VkSwapchainLatencyCreateInfoNV latency = {VK_STRUCTURE_TYPE_SWAPCHAIN_LATENCY_CREATE_INFO_NV};
        latency.latencyModeEnable = VK_TRUE;
        if (g->lowLatency) {
            sci.pNext = &latency;
        }
        sci.surface = g->surface;
        sci.minImageCount = images;
        sci.imageFormat = chosen.format;
        sci.imageColorSpace = chosen.colorSpace;
        sci.imageExtent = extent;
        sci.imageArrayLayers = 1;
        sci.imageUsage = VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        sci.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
        sci.preTransform = (caps.supportedTransforms & VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR)
            ? VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR : caps.currentTransform;
        sci.compositeAlpha = (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
            ? VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR : VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
        sci.presentMode = mode;
        sci.clipped = VK_TRUE;
        sci.oldSwapchain = old;
        VkSwapchainKHR created = VK_NULL_HANDLE;
        const VkResult r = g->vk.vkCreateSwapchainKHR(g->device, &sci, nullptr, &created);
        if (old) {
            waitQueueIdle();
            for (VkSemaphore s : g->renderDone) {
                g->vk.vkDestroySemaphore(g->device, s, nullptr);
            }
            g->renderDone.clear();
            g->swapImages.clear();
            std::unique_lock<std::shared_mutex> lock(g->swapchainLock);
            g->vk.vkDestroySwapchainKHR(g->device, old, nullptr);
            g->swapchain = VK_NULL_HANDLE;
        }
        checkVk(r, "vkCreateSwapchainKHR");
        {
            std::unique_lock<std::shared_mutex> lock(g->swapchainLock);
            g->swapchain = created;
            // A new swapchain starts with the driver's low latency mode off and counts present ids anew.
            g->latencyApplied = 0;
            g->lastPresentId = 0;
            applyLatencyMode();
        }
        g->swapFormat = chosen.format;
        g->extent = extent;
        g->presentMode = mode;
        g->vk.vkGetSwapchainImagesKHR(g->device, created, &count, nullptr);
        g->swapImages.resize(count);
        g->vk.vkGetSwapchainImagesKHR(g->device, created, &count, g->swapImages.data());
        g->renderDone.resize(count);
        for (VkSemaphore& s : g->renderDone) {
            VkSemaphoreCreateInfo semInfo = {VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
            checkVk(g->vk.vkCreateSemaphore(g->device, &semInfo, nullptr, &s), "vkCreateSemaphore (present)");
        }
        g->swapchainStale = false;
        return true;
    }

    // Puts the swapchain's surface on the game window, or on a child surface over it.
    void createSurface(bool child) {
        auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(g->info.gipa);
        g->surface = child ? g->window->createChildSurface(g->instance, gipa)
                           : g->window->createGameSurface(g->instance, gipa);
        VkBool32 supported = VK_FALSE;
        checkVk(g->vk.vkGetPhysicalDeviceSurfaceSupportKHR(g->physicalDevice, g->info.queue_family, g->surface,
                                                           &supported), "vkGetPhysicalDeviceSurfaceSupportKHR");
        if (!supported) {
            fail("queue family " + std::to_string(g->info.queue_family) + " cannot present to the window");
        }
    }

    void destroySurface() {
        if (g->surface) {
            g->vk.vkDestroySurfaceKHR(g->instance, g->surface, nullptr);
            g->surface = VK_NULL_HANDLE;
        }
    }

    // Waits for the ring entry's previous submit and returns its command buffer, begun.
    int beginRing(VkCommandBuffer* out) {
        const int c = g->ring;
        g->ring = (g->ring + 1) % kRing;
        if (g->inFlight[c]) {
            checkVk(g->vk.vkWaitForFences(g->device, 1, &g->fence[c], VK_TRUE, kFenceTimeoutNs), "vkWaitForFences");
            g->inFlight[c] = false;
        }
        checkVk(g->vk.vkResetFences(g->device, 1, &g->fence[c]), "vkResetFences");
        checkVk(g->vk.vkResetCommandBuffer(g->cmd[c], 0), "vkResetCommandBuffer");
        VkCommandBufferBeginInfo bi = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
        bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        checkVk(g->vk.vkBeginCommandBuffer(g->cmd[c], &bi), "vkBeginCommandBuffer");
        *out = g->cmd[c];
        return c;
    }

    void submitRing(int c, VkSemaphore wait, VkPipelineStageFlags waitStage, VkSemaphore signalA,
                    VkSemaphore signalB) {
        checkVk(g->vk.vkEndCommandBuffer(g->cmd[c]), "vkEndCommandBuffer");
        VkSemaphore signals[2];
        uint32_t signalCount = 0;
        if (signalA) signals[signalCount++] = signalA;
        if (signalB) signals[signalCount++] = signalB;
        VkSubmitInfo si = {VK_STRUCTURE_TYPE_SUBMIT_INFO};
        si.commandBufferCount = 1;
        si.pCommandBuffers = &g->cmd[c];
        if (wait) {
            si.waitSemaphoreCount = 1;
            si.pWaitSemaphores = &wait;
            si.pWaitDstStageMask = &waitStage;
        }
        si.signalSemaphoreCount = signalCount;
        si.pSignalSemaphores = signals;
        checkVk(g->vk.vkQueueSubmit(g->queue, 1, &si, g->fence[c]), "vkQueueSubmit (frame generation)");
        g->inFlight[c] = true;
    }

    void waitRing(int c) {
        if (g->inFlight[c]) {
            checkVk(g->vk.vkWaitForFences(g->device, 1, &g->fence[c], VK_TRUE, kFenceTimeoutNs), "vkWaitForFences");
            g->inFlight[c] = false;
        }
    }

    VkImageMemoryBarrier imageBarrier(VkImage image, VkImageLayout from, VkImageLayout to, VkAccessFlags src,
                                      VkAccessFlags dst, uint32_t srcFamily, uint32_t dstFamily) {
        VkImageMemoryBarrier b = {VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        b.srcAccessMask = src;
        b.dstAccessMask = dst;
        b.oldLayout = from;
        b.newLayout = to;
        b.srcQueueFamilyIndex = srcFamily;
        b.dstQueueFamilyIndex = dstFamily;
        b.image = image;
        b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        return b;
    }

    void barriers(VkCommandBuffer cmd, const std::vector<VkImageMemoryBarrier>& list, VkPipelineStageFlags dstStage) {
        VkMemoryBarrier global = {VK_STRUCTURE_TYPE_MEMORY_BARRIER};
        global.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
        global.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        g->vk.vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, dstStage, 0, 1, &global, 0, nullptr,
                                   static_cast<uint32_t>(list.size()), list.empty() ? nullptr : list.data());
    }

    NVSDK_NGX_Resource_VK resource(const rr_image& img, bool readWrite) {
        VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        return NVSDK_NGX_Create_ImageView_Resource_VK(reinterpret_cast<VkImageView>(img.view),
                                                      reinterpret_cast<VkImage>(img.image), range,
                                                      static_cast<VkFormat>(img.format), img.width, img.height,
                                                      readWrite);
    }

    NVSDK_NGX_Resource_VK resource(const Image& img, uint32_t width, uint32_t height) {
        VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        return NVSDK_NGX_Create_ImageView_Resource_VK(img.view, img.image, range, VK_FORMAT_R8G8B8A8_UNORM, width,
                                                      height, true);
    }

    void releaseFeature() {
        std::lock_guard<std::mutex> lock(rr_ngx_mutex());
        if (g->feature) {
            NVSDK_NGX_VULKAN_ReleaseFeature(g->feature);
            g->feature = nullptr;
        }
        if (g->params) {
            NVSDK_NGX_VULKAN_DestroyParameters(g->params);
            g->params = nullptr;
        }
    }

    void ensureFeature(uint32_t width, uint32_t height, uint32_t renderWidth, uint32_t renderHeight, bool uir) {
        if (g->feature && g->featureWidth == width && g->featureHeight == height
            && g->featureRenderWidth == renderWidth && g->featureRenderHeight == renderHeight
            && g->featureUir == uir) {
            return;
        }
        waitQueueIdle();
        std::lock_guard<std::mutex> lock(rr_ngx_mutex());
        if (g->feature) {
            NVSDK_NGX_VULKAN_ReleaseFeature(g->feature);
            g->feature = nullptr;
        }
        if (!g->params) {
            checkNgx(NVSDK_NGX_VULKAN_AllocateParameters(&g->params), "NVSDK_NGX_VULKAN_AllocateParameters");
        }
        g->params->Set(NVSDK_NGX_DLSSG_Parameter_Width, width);
        g->params->Set(NVSDK_NGX_DLSSG_Parameter_Height, height);
        // User interface recomposition: DLSS-G builds its output from the HUD-less colour and the UI image.
        g->params->Set(NVSDK_NGX_DLSSG_Parameter_UserInterfaceRecompositionEnabled, uir ? 1u : 0u);
        // The size of the depth and motion inputs. The SDK's Vulkan helper (NGX_VK_CREATE_DLSSG) does not pass
        // RenderWidth, RenderHeight and DynamicResolutionScaling on, unlike NGX_D3D12_CREATE_DLSSG, so without
        // these the feature is created as if depth and motion had the backbuffer's size.
        g->params->Set(NVSDK_NGX_DLSSG_Parameter_InternalWidth, renderWidth);
        g->params->Set(NVSDK_NGX_DLSSG_Parameter_InternalHeight, renderHeight);
        g->params->Set(NVSDK_NGX_DLSSG_Parameter_DynamicResolution, 0u);
        NVSDK_NGX_DLSSG_Create_Params create = {};
        create.Width = width;
        create.Height = height;
        create.NativeBackbufferFormat = VK_FORMAT_R8G8B8A8_UNORM;
        create.RenderWidth = renderWidth;
        create.RenderHeight = renderHeight;
        create.DynamicResolutionScaling = false;
        VkCommandBuffer cmd;
        const int c = beginRing(&cmd);
        const NVSDK_NGX_Result r = NGX_VK_CREATE_DLSSG(cmd, 1, 1, &g->feature, g->params, &create);
        checkVk(g->vk.vkEndCommandBuffer(cmd), "vkEndCommandBuffer");
        if (NVSDK_NGX_FAILED(r)) {
            g->feature = nullptr;
            checkNgx(r, "NGX_VK_CREATE_DLSSG");
        }
        VkSubmitInfo si = {VK_STRUCTURE_TYPE_SUBMIT_INFO};
        si.commandBufferCount = 1;
        si.pCommandBuffers = &g->cmd[c];
        checkVk(g->vk.vkQueueSubmit(g->queue, 1, &si, g->fence[c]), "vkQueueSubmit (DLSS-G create)");
        g->inFlight[c] = true;
        waitRing(c);
        g->featureWidth = width;
        g->featureHeight = height;
        g->featureRenderWidth = renderWidth;
        g->featureRenderHeight = renderHeight;
        g->featureUir = uir;
    }

    void recordPresent(double t) {
        std::lock_guard<std::mutex> guard(g->statsMutex);
        g->presentTimes[g->presentCount % kStatsWindow] = t;
        ++g->presentCount;
    }

    // Copies one image into the next swapchain image and presents it. Skips the frame when the swapchain
    // is out of date or the window has no area.
    void present(VkImage source, uint32_t width, uint32_t height, uint64_t presentId = 0) {
        if (g->resizeRequested.exchange(false)) {
            g->vsync = g->wantVsync.load();
            g->swapchainStale = true;
        }
        if (g->swapchainStale || !g->swapchain) {
            uint32_t w = g->wantWidth.load();
            uint32_t h = g->wantHeight.load();
            if (!createSwapchain(w ? w : width, h ? h : height, g->vsync)) {
                return;
            }
        }
        VkCommandBuffer cmd;
        const int c = beginRing(&cmd);
        uint32_t index = 0;
        VkResult r = g->vk.vkAcquireNextImageKHR(g->device, g->swapchain, kFenceTimeoutNs, g->acquired[c],
                                                 VK_NULL_HANDLE, &index);
        if (r == VK_ERROR_OUT_OF_DATE_KHR) {
            g->vk.vkEndCommandBuffer(cmd);
            g->swapchainStale = true;
            return;
        }
        if (r != VK_SUCCESS && r != VK_SUBOPTIMAL_KHR) {
            g->vk.vkEndCommandBuffer(cmd);
            checkVk(r, "vkAcquireNextImageKHR");
        }
        if (r == VK_SUBOPTIMAL_KHR) {
            g->swapchainStale = true;
        }
        VkImage target = g->swapImages[index];
        barriers(cmd, {
            imageBarrier(source, VK_IMAGE_LAYOUT_GENERAL, VK_IMAGE_LAYOUT_GENERAL, VK_ACCESS_MEMORY_WRITE_BIT,
                         VK_ACCESS_TRANSFER_READ_BIT, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED),
            imageBarrier(target, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 0,
                         VK_ACCESS_TRANSFER_WRITE_BIT, VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED),
        }, VK_PIPELINE_STAGE_TRANSFER_BIT);
        VkImageBlit blit = {};
        blit.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        blit.srcOffsets[1] = {static_cast<int32_t>(width), static_cast<int32_t>(height), 1};
        blit.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        blit.dstOffsets[1] = {static_cast<int32_t>(g->extent.width), static_cast<int32_t>(g->extent.height), 1};
        const bool sameSize = width == g->extent.width && height == g->extent.height;
        g->vk.vkCmdBlitImage(cmd, source, VK_IMAGE_LAYOUT_GENERAL, target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1,
                             &blit, sameSize ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
        VkImageMemoryBarrier toPresent = imageBarrier(target, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                                      VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_ACCESS_TRANSFER_WRITE_BIT, 0,
                                                      VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED);
        g->vk.vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0,
                                   nullptr, 0, nullptr, 1, &toPresent);
        submitRing(c, g->acquired[c], VK_PIPELINE_STAGE_TRANSFER_BIT, g->renderDone[index], VK_NULL_HANDLE);

        VkPresentInfoKHR pi = {VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
        pi.waitSemaphoreCount = 1;
        pi.pWaitSemaphores = &g->renderDone[index];
        pi.swapchainCount = 1;
        pi.pSwapchains = &g->swapchain;
        pi.pImageIndices = &index;
        // The real frame's present carries its Reflex frame id, so the driver can match it with the markers.
        // Ids must grow per swapchain; 0 means none.
        VkPresentIdKHR ids = {VK_STRUCTURE_TYPE_PRESENT_ID_KHR};
        if (g->presentIdEnabled && presentId > g->lastPresentId) {
            ids.swapchainCount = 1;
            ids.pPresentIds = &presentId;
            pi.pNext = &ids;
            g->lastPresentId = presentId;
        }
        r = g->vk.vkQueuePresentKHR(g->queue, &pi);
        if (r == VK_ERROR_OUT_OF_DATE_KHR || r == VK_SUBOPTIMAL_KHR) {
            g->swapchainStale = true;
        } else {
            checkVk(r, "vkQueuePresentKHR");
        }
        recordPresent(nowSeconds());
    }

    // Waits until t. Returns false early when a newer frame has been waiting longer than lateAfter seconds,
    // so the sequence is far behind and its remaining generated frames are dropped.
    bool waitUntil(double t, double lateAfter) {
        for (;;) {
            if (g->pendingCount.load() > 0 && nowSeconds() - g->pendingSince.load() > lateAfter) {
                return false;
            }
            const double rem = t - nowSeconds();
            if (rem <= 0.0) {
                return true;
            }
#if defined(_WIN32)
            if (rem > 0.0012 && g->timer) {
                const double slice = std::min(rem - 0.0008, 0.001);
                LARGE_INTEGER due;
                due.QuadPart = -static_cast<LONGLONG>(slice * 1.0e7);
                if (SetWaitableTimerEx(g->timer, &due, 0, nullptr, nullptr, nullptr, 0)) {
                    WaitForSingleObject(g->timer, 5);
                    continue;
                }
            }
#else
            if (rem > 0.0012) {
                const double slice = std::min(rem - 0.0008, 0.001);
                timespec ts = {0, static_cast<long>(slice * 1.0e9)};
                clock_nanosleep(CLOCK_MONOTONIC, 0, &ts, nullptr);
                continue;
            }
#endif
            cpuRelax();
        }
    }

    void setMatrix(float dst[4][4], const float* src) { std::memcpy(dst, src, 16 * sizeof(float)); }

    void processFrame(const fg_frame& f) {
        const uint32_t width = f.color.width;
        const uint32_t height = f.color.height;
        ensureImages(width, height);
        if (!g->disableBuffer) {
            VkBufferCreateInfo bci = {VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
            bci.size = 256;
            // NGX reads the buffer through its device address.
            bci.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT
                | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
            bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
            checkVk(g->vk.vkCreateBuffer(g->device, &bci, nullptr, &g->disableBuffer), "vkCreateBuffer");
            VkMemoryRequirements req;
            g->vk.vkGetBufferMemoryRequirements(g->device, g->disableBuffer, &req);
            VkMemoryAllocateFlagsInfo flags = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO};
            flags.flags = VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT;
            VkMemoryAllocateInfo mai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
            mai.pNext = &flags;
            mai.allocationSize = req.size;
            mai.memoryTypeIndex = findMemoryType(req.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT
                | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
            checkVk(g->vk.vkAllocateMemory(g->device, &mai, nullptr, &g->disableMemory), "vkAllocateMemory");
            checkVk(g->vk.vkBindBufferMemory(g->device, g->disableBuffer, g->disableMemory, 0), "vkBindBufferMemory");
            void* mapped = nullptr;
            checkVk(g->vk.vkMapMemory(g->device, g->disableMemory, 0, VK_WHOLE_SIZE, 0, &mapped), "vkMapMemory");
            g->disableMapped = static_cast<volatile uint8_t*>(mapped);
        }

        uint32_t generated = std::min<uint32_t>(f.multi_frame_count, kMaxGenerated);
        if (f.depth.view == 0 || f.motion.view == 0) {
            generated = 0;
        }
        const bool uir = f.hudless.view != 0 && f.ui.view != 0;
        if (generated > 0) {
            ensureFeature(width, height, f.depth.width, f.depth.height, uir);
        }
        const unsigned long long frameId = g->backbufferFrameId++;

        // GL's images come from VK_QUEUE_FAMILY_EXTERNAL and go back to it; native images (Minecraft's Vulkan
        // backend) stay in the queue family, so the barriers only order the accesses.
        const bool native = (g->info.flags & FG_START_NATIVE_IMAGES) != 0;
        const uint32_t family = native ? VK_QUEUE_FAMILY_IGNORED : g->info.queue_family;
        const uint32_t external = native ? VK_QUEUE_FAMILY_IGNORED : VK_QUEUE_FAMILY_EXTERNAL;
        std::vector<VkImageMemoryBarrier> acquire;
        std::vector<VkImageMemoryBarrier> release;
        const rr_image* inputs[] = {&f.color, &f.hudless, &f.ui, &f.depth, &f.motion};
        for (const rr_image* img : inputs) {
            if (img->image == 0) {
                continue;
            }
            VkImage image = reinterpret_cast<VkImage>(img->image);
            acquire.push_back(imageBarrier(image, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                           VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, 0,
                                           VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT,
                                           external, family));
            release.push_back(imageBarrier(image, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                           VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_ACCESS_SHADER_READ_BIT, 0,
                                           family, external));
        }
        for (uint32_t k = 0; k < generated; ++k) {
            acquire.push_back(imageBarrier(g->interp[k].image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL, 0,
                                           VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT,
                                           VK_QUEUE_FAMILY_IGNORED, VK_QUEUE_FAMILY_IGNORED));
        }
        acquire.push_back(imageBarrier(g->real.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                                       0, VK_ACCESS_TRANSFER_WRITE_BIT, VK_QUEUE_FAMILY_IGNORED,
                                       VK_QUEUE_FAMILY_IGNORED));

        if (!g->queries && g->info.timestamp_valid_bits > 0) {
            VkQueryPoolCreateInfo qci = {VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO};
            qci.queryType = VK_QUERY_TYPE_TIMESTAMP;
            qci.queryCount = 2;
            checkVk(g->vk.vkCreateQueryPool(g->device, &qci, nullptr, &g->queries), "vkCreateQueryPool");
        }

        VkCommandBuffer cmd;
        const int c = beginRing(&cmd);
        barriers(cmd, acquire, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);

        // The real frame is kept in an image of the present thread, so the slot is free once this submit ends.
        {
            VkImage color = reinterpret_cast<VkImage>(f.color.image);
            VkImageMemoryBarrier toSrc = imageBarrier(color, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                                                      VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_ACCESS_SHADER_READ_BIT,
                                                      VK_ACCESS_TRANSFER_READ_BIT, VK_QUEUE_FAMILY_IGNORED,
                                                      VK_QUEUE_FAMILY_IGNORED);
            g->vk.vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0,
                                       nullptr, 0, nullptr, 1, &toSrc);
            VkImageCopy copy = {};
            copy.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            copy.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            copy.extent = {width, height, 1};
            g->vk.vkCmdCopyImage(cmd, color, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, g->real.image,
                                 VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &copy);
            VkImageMemoryBarrier back[2] = {
                imageBarrier(color, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                             VK_ACCESS_TRANSFER_READ_BIT, VK_ACCESS_SHADER_READ_BIT, VK_QUEUE_FAMILY_IGNORED,
                             VK_QUEUE_FAMILY_IGNORED),
                imageBarrier(g->real.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL,
                             VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT, VK_QUEUE_FAMILY_IGNORED,
                             VK_QUEUE_FAMILY_IGNORED),
            };
            g->vk.vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0,
                                       nullptr, 0, nullptr, 2, back);
        }

        bool timed = false;
        if (generated > 0) {
            g->vk.vkCmdFillBuffer(cmd, g->disableBuffer, 0, 256, 0);
            barriers(cmd, {}, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
            if (g->queries) {
                g->vk.vkCmdResetQueryPool(cmd, g->queries, 0, 2);
                g->vk.vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, g->queries, 0);
                timed = true;
            }
            NVSDK_NGX_Resource_VK color = resource(f.color, false);
            NVSDK_NGX_Resource_VK hudless = resource(f.hudless, false);
            NVSDK_NGX_Resource_VK ui = resource(f.ui, false);
            NVSDK_NGX_Resource_VK depth = resource(f.depth, false);
            NVSDK_NGX_Resource_VK motion = resource(f.motion, false);
            NVSDK_NGX_Resource_VK disable = NVSDK_NGX_Create_Buffer_Resource_VK(g->disableBuffer, 4, true);

            NVSDK_NGX_DLSSG_Opt_Eval_Params opt = {};
            setMatrix(opt.cameraViewToClip, f.view_to_clip);
            setMatrix(opt.clipToCameraView, f.clip_to_view);
            setMatrix(opt.clipToPrevClip, f.clip_to_prev_clip);
            setMatrix(opt.prevClipToClip, f.prev_clip_to_clip);
            for (int i = 0; i < 4; ++i) {
                opt.clipToLensClip[i][i] = 1.0f;
            }
            opt.jitterOffset[0] = f.jitter_x;
            opt.jitterOffset[1] = f.jitter_y;
            opt.mvecScale[0] = f.mvec_scale_x;
            opt.mvecScale[1] = f.mvec_scale_y;
            std::memcpy(opt.cameraPos, f.camera_pos, sizeof(opt.cameraPos));
            std::memcpy(opt.cameraUp, f.camera_up, sizeof(opt.cameraUp));
            std::memcpy(opt.cameraRight, f.camera_right, sizeof(opt.cameraRight));
            std::memcpy(opt.cameraFwd, f.camera_fwd, sizeof(opt.cameraFwd));
            opt.cameraNear = f.camera_near;
            opt.cameraFar = f.camera_far;
            opt.cameraFOV = f.camera_fov;
            opt.cameraAspectRatio = f.camera_aspect;
            opt.colorBuffersHDR = false;
            opt.depthInverted = f.depth_inverted != 0;
            opt.cameraMotionIncluded = true;
            opt.reset = f.reset != 0;
            opt.notRenderingGameFrames = false;
            opt.orthoProjection = false;
            opt.motionVectorsInvalidValue = 65504.0f;
            opt.motionVectorsDilated = false;
            opt.menuDetectionEnabled = false;
            opt.mvecsSubrectSize = {f.motion.width, f.motion.height};
            opt.depthSubrectSize = {f.depth.width, f.depth.height};
            opt.backbufferSubrectSize = {width, height};
            opt.outputInterpSubrectSize = {width, height};
            if (uir) {
                opt.hudLessSubrectSize = {width, height};
                opt.uiSubrectSize = {width, height};
            }

            std::lock_guard<std::mutex> lock(rr_ngx_mutex());
            g->params->Set(NVSDK_NGX_DLSSG_Parameter_BackbufferFrameID, frameId);
            opt.multiFrameCount = generated;
            for (uint32_t k = 1; k <= generated; ++k) {
                NVSDK_NGX_Resource_VK out = resource(g->interp[k - 1], width, height);
                NVSDK_NGX_VK_DLSSG_Eval_Params eval = {};
                eval.pBackbuffer = &color;
                eval.pDepth = &depth;
                eval.pMVecs = &motion;
                eval.pHudless = uir ? &hudless : nullptr;
                eval.pUI = uir ? &ui : nullptr;
                eval.pOutputInterpFrame = &out;
                eval.pOutputRealFrame = nullptr;
                eval.pOutputDisableInterpolation = k == 1 ? &disable : nullptr;
                opt.multiFrameIndex = k;
                const NVSDK_NGX_Result r = NGX_VK_EVALUATE_DLSSG(cmd, g->feature, g->params, &eval, &opt);
                if (NVSDK_NGX_FAILED(r)) {
                    g->vk.vkEndCommandBuffer(cmd);
                    checkNgx(r, "NGX_VK_EVALUATE_DLSSG");
                }
            }
            if (timed) {
                g->vk.vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, g->queries, 1);
            }
        }
        barriers(cmd, release, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
        submitRing(c, reinterpret_cast<VkSemaphore>(f.gl_done), VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                   reinterpret_cast<VkSemaphore>(f.vk_done), VK_NULL_HANDLE);
        waitRing(c);
        {
            const double readyMs = (nowSeconds() - g->currentArrival) * 1000.0;
            std::lock_guard<std::mutex> guard(g->statsMutex);
            g->readyMsEma = g->readyMsEma == 0.0 ? readyMs : g->readyMsEma * 0.95 + readyMs * 0.05;
        }
        {
            std::lock_guard<std::mutex> guard(g->mutex);
            g->slotBusy[f.slot % kSlots] = false;
            g->slotSignalled[f.slot % kSlots] = true;
        }
        g->cv.notify_all();

        bool interpolate = generated > 0;
        if (generated > 0 && g->disableMapped != nullptr && g->disableMapped[0] != 0) {
            interpolate = false;
            std::lock_guard<std::mutex> guard(g->statsMutex);
            g->disabled += generated;
        }
        if (timed) {
            uint64_t ts[2] = {};
            if (g->vk.vkGetQueryPoolResults(g->device, g->queries, 0, 2, sizeof(ts), ts, sizeof(uint64_t),
                                            VK_QUERY_RESULT_64_BIT) == VK_SUCCESS) {
                const uint64_t mask = g->info.timestamp_valid_bits >= 64
                    ? ~0ull : ((1ull << g->info.timestamp_valid_bits) - 1);
                const double ms = static_cast<double>((ts[1] - ts[0]) & mask) * g->info.timestamp_period_ns / 1.0e6;
                std::lock_guard<std::mutex> guard(g->statsMutex);
                g->gpuMsEma = g->gpuMsEma == 0.0 ? ms : g->gpuMsEma * 0.95 + ms * 0.05;
            }
        }

        // Generated frames first, the real frame last, each 1/(n+1) of the real frame interval apart. The first
        // generated frame is shown as soon as it is ready, but no sooner than half a step after the last real
        // frame, so an early frame does not bunch up with the one before. While another frame is already
        // waiting, the spacing shrinks so the queue drains instead of adding a frame of latency.
        double interval;
        {
            std::lock_guard<std::mutex> guard(g->mutex);
            interval = g->intervalEma;
        }
        const uint32_t shown = interpolate ? generated : 0;
        double step = interval / static_cast<double>(shown + 1);
        const double ready = nowSeconds();
        double base = ready - step;
        if (g->lastRealPresent > 0.0 && ready - g->lastRealPresent < 2.0 * interval) {
            base = std::max(base, g->lastRealPresent - 0.5 * step);
        }
        if (g->pendingCount.load() > 0) {
            step *= kDrainSpacing;
        }
        for (uint32_t k = 0; k < shown; ++k) {
            if (!waitUntil(base + step * (k + 1), interval)) {
                std::lock_guard<std::mutex> guard(g->statsMutex);
                g->skipped += shown - k;
                break;
            }
            present(g->interp[k].image, width, height);
        }
        if (shown > 0) {
            waitUntil(base + step * (shown + 1), interval);
        }
        present(g->real.image, width, height, g->currentPresentId);
        g->lastRealPresent = nowSeconds();
        const double presentDelayMs = (g->lastRealPresent - g->currentArrival) * 1000.0;
        std::lock_guard<std::mutex> guard(g->statsMutex);
        g->lastGenerated = static_cast<int>(shown);
        g->presentDelayMsEma = g->presentDelayMsEma == 0.0 ? presentDelayMs
            : g->presentDelayMsEma * 0.9 + presentDelayMs * 0.1;
    }

    void threadMain() {
        for (;;) {
            fg_frame frame;
            {
                std::unique_lock<std::mutex> lock(g->mutex);
                g->cv.wait(lock, [] { return g->stopping || !g->pending.empty(); });
                if (g->pending.empty()) {
                    break;
                }
                frame = g->pending.front();
                g->pending.pop_front();
                g->currentArrival = g->arrivals.front();
                {
                    const double queuedMs = (nowSeconds() - g->currentArrival) * 1000.0;
                    std::lock_guard<std::mutex> stats(g->statsMutex);
                    g->queuedMsEma = g->queuedMsEma == 0.0 ? queuedMs : g->queuedMsEma * 0.95 + queuedMs * 0.05;
                }
                g->arrivals.pop_front();
                g->currentPresentId = g->presentIds.empty() ? 0 : g->presentIds.front();
                if (!g->presentIds.empty()) {
                    g->presentIds.pop_front();
                }
                if (!g->arrivals.empty()) {
                    g->pendingSince.store(g->arrivals.front());
                }
                g->pendingCount.store(static_cast<int>(g->pending.size()));
                g->working = true;
            }
            g->cv.notify_all();
            try {
                processFrame(frame);
            } catch (const std::exception& e) {
                setError(std::string("present thread: ") + e.what());
                std::lock_guard<std::mutex> guard(g->mutex);
                g->failed = true;
            }
            {
                std::lock_guard<std::mutex> guard(g->mutex);
                g->working = false;
                if (g->failed) {
                    g->pending.clear();
                    g->arrivals.clear();
                    g->presentIds.clear();
                    g->pendingCount.store(0);
                }
            }
            g->cv.notify_all();
            if (g->failed) {
                break;
            }
        }
    }

    template <typename T>
    void loadInstance(T& fn, PFN_vkGetInstanceProcAddr gipa, VkInstance instance, const char* name) {
        fn = reinterpret_cast<T>(gipa(instance, name));
        if (!fn) fail(std::string("missing Vulkan entry point ") + name);
    }

    template <typename T>
    void loadDevice(T& fn, PFN_vkGetDeviceProcAddr gdpa, VkDevice device, const char* name) {
        fn = reinterpret_cast<T>(gdpa(device, name));
        if (!fn) fail(std::string("missing Vulkan entry point ") + name);
    }

    void loadVulkan() {
        auto gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(g->info.gipa);
        auto gdpa = reinterpret_cast<PFN_vkGetDeviceProcAddr>(g->info.gdpa);
        Vk& v = g->vk;
#define FG_I(name) loadInstance(v.name, gipa, g->instance, #name)
#define FG_D(name) loadDevice(v.name, gdpa, g->device, #name)
        FG_I(vkGetPhysicalDeviceMemoryProperties);
        FG_I(vkGetPhysicalDeviceSurfaceSupportKHR);
        FG_I(vkGetPhysicalDeviceSurfaceCapabilitiesKHR);
        FG_I(vkGetPhysicalDeviceSurfaceFormatsKHR);
        FG_I(vkGetPhysicalDeviceSurfacePresentModesKHR);
        FG_I(vkDestroySurfaceKHR);
        FG_D(vkGetDeviceQueue);
        FG_D(vkCreateSwapchainKHR);
        FG_D(vkDestroySwapchainKHR);
        FG_D(vkGetSwapchainImagesKHR);
        FG_D(vkAcquireNextImageKHR);
        FG_D(vkQueuePresentKHR);
        FG_D(vkCreateCommandPool);
        FG_D(vkDestroyCommandPool);
        FG_D(vkAllocateCommandBuffers);
        FG_D(vkBeginCommandBuffer);
        FG_D(vkEndCommandBuffer);
        FG_D(vkResetCommandBuffer);
        FG_D(vkQueueSubmit);
        FG_D(vkQueueWaitIdle);
        FG_D(vkCreateFence);
        FG_D(vkDestroyFence);
        FG_D(vkWaitForFences);
        FG_D(vkResetFences);
        FG_D(vkCreateSemaphore);
        FG_D(vkDestroySemaphore);
        FG_D(vkCmdPipelineBarrier);
        FG_D(vkCmdBlitImage);
        FG_D(vkCmdCopyImage);
        FG_D(vkCmdFillBuffer);
        FG_D(vkCmdResetQueryPool);
        FG_D(vkCmdWriteTimestamp);
        FG_D(vkCreateQueryPool);
        FG_D(vkDestroyQueryPool);
        FG_D(vkGetQueryPoolResults);
        FG_D(vkCreateImage);
        FG_D(vkDestroyImage);
        FG_D(vkCreateImageView);
        FG_D(vkDestroyImageView);
        FG_D(vkGetImageMemoryRequirements);
        FG_D(vkBindImageMemory);
        FG_D(vkCreateBuffer);
        FG_D(vkDestroyBuffer);
        FG_D(vkGetBufferMemoryRequirements);
        FG_D(vkBindBufferMemory);
        FG_D(vkAllocateMemory);
        FG_D(vkFreeMemory);
        FG_D(vkMapMemory);
        FG_D(vkUnmapMemory);
        g->loaded = true;
        if ((g->info.flags & FG_START_LOW_LATENCY) != 0) {
            // Optional: a driver without them leaves frame generation running without Reflex.
            v.vkSetLatencySleepModeNV = reinterpret_cast<PFN_vkSetLatencySleepModeNV>(
                gdpa(g->device, "vkSetLatencySleepModeNV"));
            v.vkLatencySleepNV = reinterpret_cast<PFN_vkLatencySleepNV>(gdpa(g->device, "vkLatencySleepNV"));
            v.vkSetLatencyMarkerNV = reinterpret_cast<PFN_vkSetLatencyMarkerNV>(
                gdpa(g->device, "vkSetLatencyMarkerNV"));
            v.vkGetLatencyTimingsNV = reinterpret_cast<PFN_vkGetLatencyTimingsNV>(
                gdpa(g->device, "vkGetLatencyTimingsNV"));
            v.vkQueueNotifyOutOfBandNV = reinterpret_cast<PFN_vkQueueNotifyOutOfBandNV>(
                gdpa(g->device, "vkQueueNotifyOutOfBandNV"));
            v.vkWaitSemaphores = reinterpret_cast<PFN_vkWaitSemaphores>(gdpa(g->device, "vkWaitSemaphores"));
            if (!v.vkWaitSemaphores) {
                v.vkWaitSemaphores = reinterpret_cast<PFN_vkWaitSemaphores>(gdpa(g->device, "vkWaitSemaphoresKHR"));
            }
            if (v.vkSetLatencySleepModeNV && v.vkLatencySleepNV && v.vkSetLatencyMarkerNV && v.vkWaitSemaphores) {
                g->lowLatency = true;
            } else {
                g->latencyProblem = "the driver returned no VK_NV_low_latency2 entry points";
            }
        } else {
            g->latencyProblem = "the device was created without VK_NV_low_latency2 and VK_KHR_present_id";
        }
#undef FG_I
#undef FG_D
    }

#if !defined(_WIN32)
    void* presentThreadEntry(void*) {
        threadMain();
        return nullptr;
    }
#endif

    // The present thread calls NGX (feature creation, evaluation). On Linux it gets a 64 MiB stack: NGX
    // keeps about 1 MiB on the stack, and a thread's default size depends on the process's limits.
    void startPresentThread() {
#if defined(_WIN32)
        g->thread = std::thread(threadMain);
#else
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setstacksize(&attr, 64u << 20);
        const int r = pthread_create(&g->thread, &attr, &presentThreadEntry, nullptr);
        pthread_attr_destroy(&attr);
        if (r != 0) {
            fail("could not start the present thread: error " + std::to_string(r));
        }
        pthread_setname_np(g->thread, "phaserr-fg");
        g->threadStarted = true;
#endif
    }

    void joinPresentThread() {
#if defined(_WIN32)
        if (g->thread.joinable()) {
            g->thread.join();
        }
#else
        if (g->threadStarted) {
            pthread_join(g->thread, nullptr);
            g->threadStarted = false;
        }
#endif
    }

    // Frees every Vulkan and window object. The present thread is not running.
    void destroyAll() {
        g->sleeper.shutdown();
        if (g->device && g->loaded) {
            if (g->latencySemaphore) {
                g->vk.vkDestroySemaphore(g->device, g->latencySemaphore, nullptr);
                g->latencySemaphore = VK_NULL_HANDLE;
            }
            waitQueueIdle();
            releaseFeature();
            for (Image& img : g->interp) {
                destroyImage(img);
            }
            destroyImage(g->real);
            if (g->disableBuffer) g->vk.vkDestroyBuffer(g->device, g->disableBuffer, nullptr);
            if (g->disableMemory) g->vk.vkFreeMemory(g->device, g->disableMemory, nullptr);
            if (g->queries) g->vk.vkDestroyQueryPool(g->device, g->queries, nullptr);
            destroySwapchain();
            for (int i = 0; i < kRing; ++i) {
                if (g->fence[i]) g->vk.vkDestroyFence(g->device, g->fence[i], nullptr);
                if (g->acquired[i]) g->vk.vkDestroySemaphore(g->device, g->acquired[i], nullptr);
            }
            if (g->pool) g->vk.vkDestroyCommandPool(g->device, g->pool, nullptr);
        }
        if (g->instance && g->loaded) {
            destroySurface();
        }
        g->window.reset();
#if defined(_WIN32)
        if (g->timer) {
            CloseHandle(g->timer);
        }
#endif
        delete g;
        g = nullptr;
    }

} // namespace

RR_API int fg_abi_version(void) { return FG_SHIM_ABI_VERSION; }

static int fg_instance_extensions_impl(char* out, int capacity) {
    std::vector<std::string> names;
    NVSDK_NGX_FeatureDiscoveryInfo info = discoveryInfo();
    uint32_t count = 0;
    VkExtensionProperties* props = nullptr;
    if (NVSDK_NGX_SUCCEED(NVSDK_NGX_VULKAN_GetFeatureInstanceExtensionRequirements(&info, &count, &props))) {
        for (uint32_t i = 0; i < count; ++i) {
            addUnique(names, props[i].extensionName);
        }
    }
    for (const std::string& name : FgWindow::instanceExtensions()) {
        addUnique(names, name);
    }
    return writeList(names, out, capacity);
}

static int fg_device_extensions_impl(uint64_t instance, uint64_t physicalDevice, char* out, int capacity) {
    std::vector<std::string> names;
    NVSDK_NGX_FeatureDiscoveryInfo info = discoveryInfo();
    uint32_t count = 0;
    VkExtensionProperties* props = nullptr;
    if (NVSDK_NGX_SUCCEED(NVSDK_NGX_VULKAN_GetFeatureDeviceExtensionRequirements(
            reinterpret_cast<VkInstance>(instance), reinterpret_cast<VkPhysicalDevice>(physicalDevice), &info,
            &count, &props))) {
        for (uint32_t i = 0; i < count; ++i) {
            addUnique(names, props[i].extensionName);
        }
    }
    addUnique(names, VK_KHR_SWAPCHAIN_EXTENSION_NAME);
    return writeList(names, out, capacity);
}

static int fg_query_impl(int* available, int* multiFrameCountMax, int* needsUpdatedDriver, int* featureInitResult) {
    if (rr_ngx_device() == VK_NULL_HANDLE) {
        setError("NGX is not initialised");
        return 0;
    }
    std::lock_guard<std::mutex> lock(rr_ngx_mutex());
    NVSDK_NGX_Parameter* caps = nullptr;
    const NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_GetCapabilityParameters(&caps);
    if (NVSDK_NGX_FAILED(r) || caps == nullptr) {
        setError("NVSDK_NGX_VULKAN_GetCapabilityParameters failed: " + ngxText(r));
        return 0;
    }
    int value = 0;
    unsigned int uvalue = 0;
    if (available) {
        value = 0;
        caps->Get(NVSDK_NGX_Parameter_FrameGeneration_Available, &value);
        *available = value;
    }
    if (multiFrameCountMax) {
        uvalue = 0;
        caps->Get(NVSDK_NGX_DLSSG_Parameter_MultiFrameCountMax, &uvalue);
        *multiFrameCountMax = static_cast<int>(uvalue);
    }
    if (needsUpdatedDriver) {
        value = 0;
        caps->Get(NVSDK_NGX_Parameter_FrameGeneration_NeedsUpdatedDriver, &value);
        *needsUpdatedDriver = value;
    }
    if (featureInitResult) {
        value = 0;
        caps->Get(NVSDK_NGX_Parameter_FrameGeneration_FeatureInitResult, &value);
        *featureInitResult = value;
    }
    NVSDK_NGX_VULKAN_DestroyParameters(caps);
    return 1;
}

RR_API int fg_start(const fg_start_info* info) {
    if (g != nullptr) {
        setError("fg_start called twice");
        return 0;
    }
    if (info == nullptr || info->window == 0 || info->device == 0) {
        setError("fg_start: missing device or window");
        return 0;
    }
    g = new State();
    try {
        g->info = *info;
        g->instance = reinterpret_cast<VkInstance>(info->instance);
        g->physicalDevice = reinterpret_cast<VkPhysicalDevice>(info->physical_device);
        g->device = reinterpret_cast<VkDevice>(info->device);
        g->window = FgWindow::create(*info);
        g->vsync = info->vsync;
        g->wantWidth = info->width;
        g->wantHeight = info->height;
        g->wantVsync = info->vsync;
        loadVulkan();
        g->vk.vkGetPhysicalDeviceMemoryProperties(g->physicalDevice, &g->memory);
        g->vk.vkGetDeviceQueue(g->device, info->queue_family, info->queue_index, &g->queue);
        g->presentIdEnabled = g->lowLatency && (info->flags & FG_START_PRESENT_ID) != 0;
        if (!g->queue) {
            fail("no Vulkan queue " + std::to_string(info->queue_index) + " in family "
                 + std::to_string(info->queue_family));
        }
        VkCommandPoolCreateInfo pci = {VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
        pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        pci.queueFamilyIndex = info->queue_family;
        checkVk(g->vk.vkCreateCommandPool(g->device, &pci, nullptr, &g->pool), "vkCreateCommandPool");
        if (g->lowLatency) {
            // The timeline semaphore the driver signals when a Reflex sleep ends.
            VkSemaphoreTypeCreateInfo type = {VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO};
            type.semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE;
            type.initialValue = 0;
            VkSemaphoreCreateInfo semInfo = {VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
            semInfo.pNext = &type;
            if (g->vk.vkCreateSemaphore(g->device, &semInfo, nullptr, &g->latencySemaphore) != VK_SUCCESS) {
                g->lowLatency = false;
                g->latencyProblem = "could not create the timeline semaphore for the Reflex sleep";
            }
        }
        if (g->lowLatency && g->vk.vkQueueNotifyOutOfBandNV) {
            // The present queue's work (DLSS-G and the presents of real and generated frames) is not the
            // game's rendering, which Reflex paces. PHASERR_REFLEX_OOB: 0 leaves the queue in band, "render"
            // marks it as an out-of-band render queue, anything else (the default) as a present queue.
            const char* oob = std::getenv("PHASERR_REFLEX_OOB");
            const std::string choice = oob ? oob : "";
            if (choice != "0") {
                VkOutOfBandQueueTypeInfoNV type = {VK_STRUCTURE_TYPE_OUT_OF_BAND_QUEUE_TYPE_INFO_NV};
                type.queueType = choice == "render" ? VK_OUT_OF_BAND_QUEUE_TYPE_RENDER_NV
                                                    : VK_OUT_OF_BAND_QUEUE_TYPE_PRESENT_NV;
                g->vk.vkQueueNotifyOutOfBandNV(g->queue, &type);
            }
        }
        VkCommandBufferAllocateInfo cai = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        cai.commandPool = g->pool;
        cai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        cai.commandBufferCount = kRing;
        checkVk(g->vk.vkAllocateCommandBuffers(g->device, &cai, g->cmd), "vkAllocateCommandBuffers");
        for (int i = 0; i < kRing; ++i) {
            VkFenceCreateInfo fci = {VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
            checkVk(g->vk.vkCreateFence(g->device, &fci, nullptr, &g->fence[i]), "vkCreateFence");
            VkSemaphoreCreateInfo sci = {VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
            checkVk(g->vk.vkCreateSemaphore(g->device, &sci, nullptr, &g->acquired[i]), "vkCreateSemaphore");
        }

        std::string gameError;
        bool created = false;
        const std::string gameProblem = g->window->gameSurfaceProblem();
        if (info->window_mode == FG_WINDOW_GAME && !gameProblem.empty()) {
            fail(gameProblem);
        }
        if (info->window_mode != FG_WINDOW_CHILD && gameProblem.empty()) {
            try {
                createSurface(false);
                created = createSwapchain(info->width, info->height, info->vsync);
            } catch (const std::exception& e) {
                gameError = e.what();
                destroySwapchain();
                destroySurface();
                if (info->window_mode == FG_WINDOW_GAME) {
                    throw;
                }
            }
        }
        if (g->surface == VK_NULL_HANDLE) {
            createSurface(true);
            created = createSwapchain(info->width, info->height, info->vsync);
            if (!gameError.empty()) {
                setError("swapchain on the game window failed (" + gameError + "); using a child window");
            }
        }
        if (!created) {
            g->swapchainStale = true;
        }
#if defined(_WIN32)
        g->timer = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
#endif
        startPresentThread();
        return 1;
    } catch (const std::exception& e) {
        setError(e.what());
        destroyAll();
        return 0;
    }
}

RR_API int fg_resize(uint32_t width, uint32_t height, uint32_t logical_width, uint32_t logical_height, int vsync) {
    if (g == nullptr) {
        setError("frame generation is not started");
        return 0;
    }
    try {
        g->window->resize(width, height, logical_width, logical_height);
    } catch (const std::exception& e) {
        setError(e.what());
        return 0;
    }
    g->wantWidth = width;
    g->wantHeight = height;
    g->wantVsync = vsync;
    g->resizeRequested = true;
    return 1;
}

RR_API int fg_begin_slot(uint32_t slot, uint32_t timeoutMs) {
    if (g == nullptr) {
        setError("frame generation is not started");
        return 0;
    }
    std::unique_lock<std::mutex> lock(g->mutex);
    const uint32_t s = slot % kSlots;
    const bool ready = g->cv.wait_for(lock, std::chrono::milliseconds(timeoutMs), [s] {
        return g->failed || !g->slotBusy[s];
    });
    if (g->failed) {
        return 0;
    }
    if (!ready) {
        setError("timed out waiting for the present thread");
        return 0;
    }
    const bool signalled = g->slotSignalled[s];
    g->slotSignalled[s] = false;
    return signalled ? 1 : 2;
}

RR_API int fg_submit(const fg_frame* frame) {
    if (g == nullptr || frame == nullptr) {
        setError("frame generation is not started");
        return 0;
    }
    {
        std::lock_guard<std::mutex> guard(g->mutex);
        if (g->failed) {
            return 0;
        }
        const double now = nowSeconds();
        const double dt = now - g->lastArrival;
        if (g->lastArrival > 0.0 && dt > 0.0 && dt < 0.25) {
            g->intervalEma = g->intervalEma == 0.0 ? dt : g->intervalEma * 0.9 + dt * 0.1;
        } else {
            g->intervalEma = 0.0;
        }
        g->lastArrival = now;
        g->slotBusy[frame->slot % kSlots] = true;
        g->slotSignalled[frame->slot % kSlots] = false;
        if (g->pending.empty()) {
            g->pendingSince.store(now);
        }
        g->pending.push_back(*frame);
        g->arrivals.push_back(now);
        g->presentIds.push_back(g->handOffId.exchange(0));
        g->pendingCount.store(static_cast<int>(g->pending.size()));
    }
    g->cv.notify_all();
    return 1;
}

RR_API int fg_flush(uint32_t timeoutMs) {
    if (g == nullptr) {
        return 1;
    }
    std::unique_lock<std::mutex> lock(g->mutex);
    const bool done = g->cv.wait_for(lock, std::chrono::milliseconds(timeoutMs), [] {
        return g->failed || (g->pending.empty() && !g->working);
    });
    if (!done) {
        setError("timed out waiting for the present thread to finish");
        return 0;
    }
    return g->failed ? 0 : 1;
}

RR_API void fg_stop(void) {
    if (g == nullptr) {
        return;
    }
    {
        std::lock_guard<std::mutex> guard(g->mutex);
        g->stopping = true;
    }
    g->cv.notify_all();
    joinPresentThread();
    // destroyAll releases the DLSS-G feature, an NGX call.
    rr_ngx_call([] { destroyAll(); });
}

RR_API int fg_stats(double* out, int n) {
    if (g == nullptr || out == nullptr) {
        return 0;
    }
    double v[14] = {};
    {
        std::lock_guard<std::mutex> guard(g->statsMutex);
        const int count = std::min(g->presentCount, kStatsWindow);
        if (count >= 2) {
            std::vector<double> t(count);
            for (int i = 0; i < count; ++i) {
                t[i] = g->presentTimes[(g->presentCount - count + i) % kStatsWindow];
            }
            const double span = t[count - 1] - t[0];
            double mean = span / (count - 1);
            double var = 0.0;
            for (int i = 1; i < count; ++i) {
                const double d = (t[i] - t[i - 1]) - mean;
                var += d * d;
            }
            var /= (count - 1);
            v[0] = span > 0.0 ? (count - 1) / span : 0.0;
            v[3] = mean * 1000.0;
            v[4] = std::sqrt(var) * 1000.0;
            if (nowSeconds() - t[count - 1] > 1.0) {
                v[0] = 0.0;
            }
        }
        v[5] = g->gpuMsEma;
        v[6] = g->skipped;
        v[8] = g->lastGenerated;
    }
    {
        std::lock_guard<std::mutex> guard(g->mutex);
        v[1] = g->intervalEma > 0.0 ? 1.0 / g->intervalEma : 0.0;
    }
    v[2] = std::max(0.0, v[0] - v[1]);
    v[7] = (g->window && g->window->hasChild()) ? 1.0 : 0.0;
    v[9] = static_cast<double>(g->presentMode);
    {
        std::lock_guard<std::mutex> guard(g->statsMutex);
        v[10] = g->disabled;
        v[11] = g->readyMsEma;
        v[12] = g->queuedMsEma;
        v[13] = g->presentDelayMsEma;
    }
    const int count = std::min(n, 14);
    for (int i = 0; i < count; ++i) {
        out[i] = v[i];
    }
    return count;
}

namespace {
    bool latencyReady(const char* what) {
        if (g == nullptr) {
            setError(std::string(what) + ": frame generation is not started");
            return false;
        }
        if (!g->lowLatency) {
            setError(std::string(what) + ": low latency is unavailable (" + g->latencyProblem + ")");
            return false;
        }
        return true;
    }
} // namespace

RR_API int fg_latency_mode(int mode, uint32_t min_interval_us) {
    if (!latencyReady("fg_latency_mode")) {
        return 0;
    }
    g->latencyMode = std::clamp(mode, 0, 2);
    g->latencyIntervalUs = min_interval_us;
    std::shared_lock<std::shared_mutex> lock(g->swapchainLock);
    applyLatencyMode();
    return 1;
}

RR_API int fg_latency_sleep(uint32_t timeout_ms) {
    if (!latencyReady("fg_latency_sleep") || g->latencyMode.load() == 0) {
        return 0;
    }
    // A sleep is worth at most about a frame: the bound follows the smoothed interval between sleeps (long
    // frames do not lengthen it much, they are what it is for), and at least the frame cap.
    const double now = nowSeconds();
    if (g->sleptAt > 0.0) {
        const double interval = (now - g->sleptAt) * 1000.0;
        const double sample = std::min(interval, 2.0 * std::max(g->sleepIntervalMs, 1.0));
        g->sleepIntervalMs = g->sleepIntervalMs > 0.0 ? g->sleepIntervalMs * 0.9 + sample * 0.1 : interval;
    }
    g->sleptAt = now;
    double bound = std::clamp(g->sleepIntervalMs > 0.0 ? g->sleepIntervalMs : 100.0, 8.0, 100.0);
    bound = std::max(bound, g->latencyIntervalUs.load() / 1000.0 + 2.0);
    bound = std::min(bound, static_cast<double>(std::max<uint32_t>(timeout_ms, 1)));
    const uint64_t value = ++g->latencyValue;
    State* state = g;
    g->sleeper.run([state, value] {
        VkResult r = VK_ERROR_UNKNOWN;
        {
            std::shared_lock<std::shared_mutex> lock(state->swapchainLock);
            if (state->swapchain) {
                VkLatencySleepInfoNV info = {VK_STRUCTURE_TYPE_LATENCY_SLEEP_INFO_NV};
                info.signalSemaphore = state->latencySemaphore;
                info.value = value;
                r = state->vk.vkLatencySleepNV(state->device, state->swapchain, &info);
            }
        }
        if (r == VK_SUCCESS) {
            // Bounded: a driver that never signals must not hold the thread.
            VkSemaphoreWaitInfo wait = {VK_STRUCTURE_TYPE_SEMAPHORE_WAIT_INFO};
            wait.semaphoreCount = 1;
            wait.pSemaphores = &state->latencySemaphore;
            wait.pValues = &value;
            state->vk.vkWaitSemaphores(state->device, &wait, kLatencySignalTimeoutNs);
        }
    }, bound);
    const double sleptMs = (nowSeconds() - now) * 1000.0;
    std::lock_guard<std::mutex> guard(g->latencyStatsMutex);
    g->sleepMsEma = g->sleepMsEma == 0.0 ? sleptMs : g->sleepMsEma * 0.95 + sleptMs * 0.05;
    return 1;
}

RR_API int fg_latency_marker(int marker, uint64_t frame_id) {
    if (!latencyReady("fg_latency_marker")) {
        return 0;
    }
    if (marker == FG_LATENCY_PRESENT_START) {
        // The frame fg_submit hands over next; its real frame's present gets this id (FG_START_PRESENT_ID).
        g->handOffId = frame_id;
    }
    if (g->latencyApplied.load() == 0) {
        return 0;
    }
    if (g->sleeper.sleeping.load()) {
        return 0;
    }
    std::shared_lock<std::shared_mutex> lock(g->swapchainLock);
    if (!g->swapchain) {
        return 0;
    }
    VkSetLatencyMarkerInfoNV info = {VK_STRUCTURE_TYPE_SET_LATENCY_MARKER_INFO_NV};
    info.presentID = frame_id;
    info.marker = static_cast<VkLatencyMarkerNV>(marker);
    g->vk.vkSetLatencyMarkerNV(g->device, g->swapchain, &info);
    return 1;
}

RR_API int fg_latency_stats(double* out, int n) {
    if (out == nullptr || n <= 0) {
        return 0;
    }
    double v[12] = {};
    if (g != nullptr && g->lowLatency) {
        v[0] = 1.0;
        v[1] = g->latencyApplied.load();
        v[11] = g->latencyMode.load() != 0 ? g->latencyIntervalUs.load() : 0;
        // Like a marker, the query would wait for a sleep in progress; the last report stands meanwhile.
        if (g->latencyApplied.load() != 0 && g->vk.vkGetLatencyTimingsNV && !g->sleeper.sleeping.load()) {
            std::shared_lock<std::shared_mutex> lock(g->swapchainLock);
            if (g->swapchain) {
                VkGetLatencyMarkerInfoNV info = {VK_STRUCTURE_TYPE_GET_LATENCY_MARKER_INFO_NV};
                g->vk.vkGetLatencyTimingsNV(g->device, g->swapchain, &info);
                std::vector<VkLatencyTimingsFrameReportNV> reports(info.timingCount);
                for (VkLatencyTimingsFrameReportNV& r : reports) {
                    r = {VK_STRUCTURE_TYPE_LATENCY_TIMINGS_FRAME_REPORT_NV};
                }
                if (!reports.empty()) {
                    info.pTimings = reports.data();
                    g->vk.vkGetLatencyTimingsNV(g->device, g->swapchain, &info);
                    auto span = [](uint64_t from, uint64_t to) {
                        return from != 0 && to >= from ? static_cast<double>(to - from) / 1000.0 : 0.0;
                    };
                    double sum[7] = {};
                    uint64_t newest = 0;
                    int frames = 0;
                    for (uint32_t i = 0; i < info.timingCount && i < reports.size(); ++i) {
                        const VkLatencyTimingsFrameReportNV& r = reports[i];
                        if (r.simStartTimeUs == 0 || r.gpuRenderEndTimeUs == 0) {
                            continue;
                        }
                        ++frames;
                        sum[0] += span(r.simStartTimeUs, r.gpuRenderEndTimeUs);
                        sum[1] += span(r.simStartTimeUs, r.simEndTimeUs);
                        sum[2] += span(r.renderSubmitStartTimeUs, r.renderSubmitEndTimeUs);
                        sum[3] += span(r.presentStartTimeUs, r.presentEndTimeUs);
                        sum[4] += span(r.gpuRenderStartTimeUs, r.gpuRenderEndTimeUs);
                        sum[5] += span(r.inputSampleTimeUs, r.gpuRenderEndTimeUs);
                        newest = std::max<uint64_t>(newest, r.presentID);
                    }
                    if (frames > 0) {
                        std::lock_guard<std::mutex> guard(g->latencyStatsMutex);
                        g->latencyReport[0] = frames;
                        for (int i = 0; i < 6; ++i) {
                            g->latencyReport[1 + i] = sum[i] / frames;
                        }
                        g->latencyReport[7] = static_cast<double>(newest);
                    }
                }
            }
        }
        std::lock_guard<std::mutex> guard(g->latencyStatsMutex);
        v[2] = g->sleepMsEma;
        for (int i = 0; i < 8; ++i) {
            v[3 + i] = g->latencyReport[i];
        }
    }
    const int count = std::min(n, 12);
    for (int i = 0; i < count; ++i) {
        out[i] = v[i];
    }
    return count;
}

RR_API const char* fg_last_error(void) {
    thread_local std::string copy;
    std::lock_guard<std::mutex> guard(g_errorMutex);
    copy = g_error;
    return copy.c_str();
}

// Entry points that reach NGX from a JVM thread; see rr_ngx_call.

RR_API int fg_instance_extensions(char* out, int capacity) {
    int result = -1;
    rr_ngx_call([&] { result = fg_instance_extensions_impl(out, capacity); });
    return result;
}

RR_API int fg_device_extensions(uint64_t instance, uint64_t physicalDevice, char* out, int capacity) {
    int result = -1;
    rr_ngx_call([&] { result = fg_device_extensions_impl(instance, physicalDevice, out, capacity); });
    return result;
}

RR_API int fg_query(int* available, int* multiFrameCountMax, int* needsUpdatedDriver, int* featureInitResult) {
    int result = 0;
    rr_ngx_call([&] { result = fg_query_impl(available, multiFrameCountMax, needsUpdatedDriver, featureInitResult); });
    return result;
}
