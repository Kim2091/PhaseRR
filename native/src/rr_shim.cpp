#include "rr_shim.h"

#if defined(_WIN32)
#include <windows.h>

#include <d3d11.h>
#include <d3d12.h>
#endif
#include <vulkan/vulkan.h>

#include <cstddef>
#include <cstdio>
#include <cstring>
#include <deque>
#include <functional>
#include <mutex>
#include <sstream>
#include <type_traits>
#include <string>
#include <vector>

#include "nvsdk_ngx_vk.h"
#include "nvsdk_ngx_helpers_vk.h"
#include "nvsdk_ngx_helpers_dlssd_vk.h"
// NGX_DLSSD_GET_OPTIMAL_SETTINGS lives here; the header builds without D3D on Linux too.
#include "nvsdk_ngx_helpers_dlssd_d3d.h"

#include "ngx_shared.h"

#if !defined(_WIN32)
#include <condition_variable>
#include <pthread.h>
#endif

static_assert(sizeof(rr_image) == 32, "rr_image must stay 32 bytes");
static_assert(sizeof(rr_inputs) == 480, "rr_inputs must stay 480 bytes");
static_assert(offsetof(rr_inputs, bias_current_color_mask) == 448, "ABI 3 fields must keep their offsets");

namespace {

    // A fixed GUID-like project id, as NGX asks of custom engines.
    constexpr const char* kProjectId = "6f3e2a91-5c4d-4b7e-9a10-2d8c7b5e4f03";
    constexpr const char* kEngineVersion = "0.1.0";

    std::string g_lastError;

    std::mutex g_logMutex;
    std::deque<std::string> g_logLines;
    constexpr size_t kMaxLogLines = 512;

    bool g_initialized = false;
    VkDevice g_device = VK_NULL_HANDLE;
    NVSDK_NGX_Parameter* g_params = nullptr;
    NVSDK_NGX_Handle* g_feature = nullptr;
    bool g_roughnessPacked = true;

    std::wstring g_dllDir;
    const wchar_t* g_pathList[1] = { nullptr };
    NVSDK_NGX_FeatureCommonInfo g_featureInfo = {};


#if !defined(_WIN32)
    // NVIDIA's Linux NGX runtime keeps buffers of about 1 MiB on the stack (seen in
    // NVSDK_NGX_VULKAN_GetFeatureRequirements). The JVM gives Java threads, Minecraft's render thread
    // included, 1 MiB stacks by default, so those calls overflow the stack and kill the game. Every NGX
    // call therefore runs on one native thread with a large stack while the caller waits for it.
    class NgxThread {
    public:
        static NgxThread& get() {
            static NgxThread* thread = new NgxThread(); // never destroyed: the thread outlives static teardown
            return *thread;
        }

        void run(const std::function<void()>& job) {
            if (!started_ || pthread_equal(pthread_self(), thread_)) {
                job();
                return;
            }
            std::unique_lock<std::mutex> lock(mutex_);
            cv_.wait(lock, [&] { return job_ == nullptr; });
            job_ = &job;
            done_ = false;
            cv_.notify_all();
            cv_.wait(lock, [&] { return done_; });
            job_ = nullptr;
            cv_.notify_all();
        }

    private:
        static constexpr size_t kStackBytes = 64u << 20;

        NgxThread() {
            pthread_attr_t attr;
            pthread_attr_init(&attr);
            pthread_attr_setstacksize(&attr, kStackBytes);
            started_ = pthread_create(&thread_, &attr, &NgxThread::entry, this) == 0;
            pthread_attr_destroy(&attr);
            if (started_) {
                pthread_setname_np(thread_, "phaserr-ngx");
                pthread_detach(thread_);
            }
        }

        static void* entry(void* self) {
            static_cast<NgxThread*>(self)->loop();
            return nullptr;
        }

        void loop() {
            std::unique_lock<std::mutex> lock(mutex_);
            for (;;) {
                cv_.wait(lock, [&] { return job_ != nullptr && !done_; });
                const std::function<void()>* job = job_;
                lock.unlock();
                (*job)();
                lock.lock();
                done_ = true;
                cv_.notify_all();
            }
        }

        pthread_t thread_{};
        bool started_ = false;
        std::mutex mutex_;
        std::condition_variable cv_;
        const std::function<void()>* job_ = nullptr;
        bool done_ = false;
    };
#endif

    // Runs f where NGX can be called: inline on Windows, on the large-stack NGX thread elsewhere.
    template <class F>
    auto onNgxThread(F f) -> decltype(f()) {
#if defined(_WIN32)
        return f();
#else
        if constexpr (std::is_void_v<decltype(f())>) {
            NgxThread::get().run([&] { f(); });
        } else {
            decltype(f()) result{};
            NgxThread::get().run([&] { result = f(); });
            return result;
        }
#endif
    }

    void setError(const std::string& text) { g_lastError = text; }

    std::string narrow(const wchar_t* wide) {
        if (wide == nullptr) {
            return std::string();
        }
#if defined(_WIN32)
        const int needed = WideCharToMultiByte(CP_UTF8, 0, wide, -1, nullptr, 0, nullptr, nullptr);
        if (needed <= 1) {
            return std::string();
        }
        std::string out(static_cast<size_t>(needed - 1), '\0');
        WideCharToMultiByte(CP_UTF8, 0, wide, -1, out.data(), needed, nullptr, nullptr);
        return out;
#else
        // wchar_t is UTF-32 here.
        std::string out;
        for (; *wide != L'\0'; ++wide) {
            const uint32_t c = static_cast<uint32_t>(*wide);
            if (c < 0x80) {
                out += static_cast<char>(c);
            } else if (c < 0x800) {
                out += static_cast<char>(0xC0 | (c >> 6));
                out += static_cast<char>(0x80 | (c & 0x3F));
            } else if (c < 0x10000) {
                out += static_cast<char>(0xE0 | (c >> 12));
                out += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
                out += static_cast<char>(0x80 | (c & 0x3F));
            } else {
                out += static_cast<char>(0xF0 | (c >> 18));
                out += static_cast<char>(0x80 | ((c >> 12) & 0x3F));
                out += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
                out += static_cast<char>(0x80 | (c & 0x3F));
            }
        }
        return out;
#endif
    }

    std::string resultText(NVSDK_NGX_Result result) {
        std::ostringstream os;
        os << "0x" << std::hex << static_cast<unsigned>(result);
        const std::string name = narrow(GetNGXResultAsString(result));
        if (!name.empty()) {
            os << " (" << name << ")";
        }
        return os.str();
    }

    bool failed(NVSDK_NGX_Result result, const char* what) {
        if (NVSDK_NGX_FAILED(result)) {
            setError(std::string(what) + " failed: " + resultText(result));
            return true;
        }
        return false;
    }

    void NVSDK_CONV logCallback(const char* message, NVSDK_NGX_Logging_Level, NVSDK_NGX_Feature) {
        if (message == nullptr) {
            return;
        }
        std::string line(message);
        while (!line.empty() && (line.back() == '\n' || line.back() == '\r')) {
            line.pop_back();
        }
        std::lock_guard<std::mutex> guard(g_logMutex);
        if (g_logLines.size() >= kMaxLogLines) {
            g_logLines.pop_front();
        }
        g_logLines.push_back(std::move(line));
    }

    void fillFeatureInfo(const wchar_t* dllDir, int verbose) {
        g_dllDir = dllDir != nullptr ? dllDir : L"";
        g_pathList[0] = g_dllDir.c_str();
        g_featureInfo = {};
        g_featureInfo.PathListInfo.Path = g_dllDir.empty() ? nullptr : g_pathList;
        g_featureInfo.PathListInfo.Length = g_dllDir.empty() ? 0u : 1u;
        g_featureInfo.LoggingInfo.LoggingCallback = &logCallback;
        g_featureInfo.LoggingInfo.MinimumLoggingLevel =
            verbose ? NVSDK_NGX_LOGGING_LEVEL_VERBOSE : NVSDK_NGX_LOGGING_LEVEL_ON;
        g_featureInfo.LoggingInfo.DisableOtherLoggingSinks = false;
    }

    NVSDK_NGX_FeatureDiscoveryInfo discoveryInfo() {
        NVSDK_NGX_FeatureDiscoveryInfo info = {};
        info.SDKVersion = NVSDK_NGX_Version_API;
        info.FeatureID = NVSDK_NGX_Feature_RayReconstruction;
        info.Identifier.IdentifierType = NVSDK_NGX_Application_Identifier_Type_Project_Id;
        info.Identifier.v.ProjectDesc.ProjectId = kProjectId;
        info.Identifier.v.ProjectDesc.EngineType = NVSDK_NGX_ENGINE_TYPE_CUSTOM;
        info.Identifier.v.ProjectDesc.EngineVersion = kEngineVersion;
        info.ApplicationDataPath = L".";
        info.FeatureInfo = &g_featureInfo;
        return info;
    }

    int writeExtensionList(uint32_t count, const VkExtensionProperties* props, char* out, int capacity) {
        std::string joined;
        for (uint32_t i = 0; i < count; ++i) {
            if (!joined.empty()) {
                joined += '\n';
            }
            joined += props[i].extensionName;
        }
        if (out == nullptr || capacity <= static_cast<int>(joined.size())) {
            setError("extension list buffer too small");
            return -1;
        }
        std::memcpy(out, joined.c_str(), joined.size() + 1);
        return static_cast<int>(count);
    }

    NVSDK_NGX_PerfQuality_Value perfQuality(int mode) {
        switch (mode) {
            case RR_MODE_QUALITY: return NVSDK_NGX_PerfQuality_Value_MaxQuality;
            case RR_MODE_BALANCED: return NVSDK_NGX_PerfQuality_Value_Balanced;
            case RR_MODE_PERFORMANCE: return NVSDK_NGX_PerfQuality_Value_MaxPerf;
            case RR_MODE_ULTRA_PERFORMANCE: return NVSDK_NGX_PerfQuality_Value_UltraPerformance;
            case RR_MODE_DLAA:
            default: return NVSDK_NGX_PerfQuality_Value_DLAA;
        }
    }

    NVSDK_NGX_Resource_VK toResource(const rr_image& img, bool readWrite) {
        VkImageSubresourceRange range = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 };
        return NVSDK_NGX_Create_ImageView_Resource_VK(reinterpret_cast<VkImageView>(img.view),
                                                      reinterpret_cast<VkImage>(img.image), range,
                                                      static_cast<VkFormat>(img.format), img.width,
                                                      img.height, readWrite);
    }

} // namespace

std::mutex& rr_ngx_mutex() {
    static std::mutex mutex;
    return mutex;
}

const char* rr_ngx_project_id() { return kProjectId; }
const char* rr_ngx_engine_version() { return kEngineVersion; }
const NVSDK_NGX_FeatureCommonInfo* rr_ngx_feature_info() { return &g_featureInfo; }
VkDevice rr_ngx_device() { return g_initialized ? g_device : VK_NULL_HANDLE; }

void rr_ngx_call(const std::function<void()>& job) {
#if defined(_WIN32)
    job();
#else
    NgxThread::get().run(job);
#endif
}

std::string rr_ngx_narrow(const wchar_t* wide) { return narrow(wide); }

RR_API int rr_abi_version(void) { return RR_SHIM_ABI_VERSION; }

static int rr_instance_extensions_impl(char* out, int capacity) {
    fillFeatureInfo(g_dllDir.c_str(), 0);
    NVSDK_NGX_FeatureDiscoveryInfo info = discoveryInfo();
    uint32_t count = 0;
    VkExtensionProperties* props = nullptr;
    const NVSDK_NGX_Result result =
        NVSDK_NGX_VULKAN_GetFeatureInstanceExtensionRequirements(&info, &count, &props);
    if (failed(result, "NVSDK_NGX_VULKAN_GetFeatureInstanceExtensionRequirements")) {
        return -1;
    }
    return writeExtensionList(count, props, out, capacity);
}

static int rr_device_extensions_impl(uint64_t instance, uint64_t physicalDevice, char* out, int capacity) {
    NVSDK_NGX_FeatureDiscoveryInfo info = discoveryInfo();
    uint32_t count = 0;
    VkExtensionProperties* props = nullptr;
    const NVSDK_NGX_Result result = NVSDK_NGX_VULKAN_GetFeatureDeviceExtensionRequirements(
        reinterpret_cast<VkInstance>(instance), reinterpret_cast<VkPhysicalDevice>(physicalDevice), &info,
        &count, &props);
    if (failed(result, "NVSDK_NGX_VULKAN_GetFeatureDeviceExtensionRequirements")) {
        return -1;
    }
    return writeExtensionList(count, props, out, capacity);
}

static int rr_feature_requirements_impl(uint64_t instance, uint64_t physicalDevice, int* supportedBits,
                                   int* minHwArch) {
    NVSDK_NGX_FeatureDiscoveryInfo info = discoveryInfo();
    NVSDK_NGX_FeatureRequirement requirement = {};
    const NVSDK_NGX_Result result = NVSDK_NGX_VULKAN_GetFeatureRequirements(
        reinterpret_cast<VkInstance>(instance), reinterpret_cast<VkPhysicalDevice>(physicalDevice), &info,
        &requirement);
    if (failed(result, "NVSDK_NGX_VULKAN_GetFeatureRequirements")) {
        return 0;
    }
    if (supportedBits) *supportedBits = static_cast<int>(requirement.FeatureSupported);
    if (minHwArch) *minHwArch = static_cast<int>(requirement.MinHWArchitecture);
    return 1;
}

static int rr_init_impl(uint64_t instance, uint64_t physicalDevice, uint64_t device, uint64_t gipa,
                   uint64_t gdpa, const wchar_t* dllDir, const wchar_t* logDir, int verboseLog) {
    if (g_initialized) {
        setError("rr_init called twice");
        return 0;
    }
    fillFeatureInfo(dllDir, verboseLog);

    const NVSDK_NGX_Result result = NVSDK_NGX_VULKAN_Init_with_ProjectID(
        kProjectId, NVSDK_NGX_ENGINE_TYPE_CUSTOM, kEngineVersion, logDir != nullptr ? logDir : L".",
        reinterpret_cast<VkInstance>(instance), reinterpret_cast<VkPhysicalDevice>(physicalDevice),
        reinterpret_cast<VkDevice>(device), reinterpret_cast<PFN_vkGetInstanceProcAddr>(gipa),
        reinterpret_cast<PFN_vkGetDeviceProcAddr>(gdpa), &g_featureInfo, NVSDK_NGX_Version_API);
    if (failed(result, "NVSDK_NGX_VULKAN_Init_with_ProjectID")) {
        return 0;
    }
    g_device = reinterpret_cast<VkDevice>(device);
    g_initialized = true;

    if (failed(NVSDK_NGX_VULKAN_GetCapabilityParameters(&g_params), "NVSDK_NGX_VULKAN_GetCapabilityParameters")) {
        g_params = nullptr;
        return 0;
    }
    return 1;
}

static int rr_query_impl(int* available, int* needsUpdatedDriver, int* minDriverMajor, int* minDriverMinor,
                    int* featureInitResult) {
    if (g_params == nullptr) {
        setError("NGX is not initialised");
        return 0;
    }
    int value = 0;
    unsigned int uvalue = 0;
    if (available) {
        value = 0;
        g_params->Get(NVSDK_NGX_Parameter_SuperSamplingDenoising_Available, &value);
        *available = value;
    }
    if (needsUpdatedDriver) {
        value = 0;
        g_params->Get(NVSDK_NGX_Parameter_SuperSamplingDenoising_NeedsUpdatedDriver, &value);
        *needsUpdatedDriver = value;
    }
    if (minDriverMajor) {
        uvalue = 0;
        g_params->Get(NVSDK_NGX_Parameter_SuperSamplingDenoising_MinDriverVersionMajor, &uvalue);
        *minDriverMajor = static_cast<int>(uvalue);
    }
    if (minDriverMinor) {
        uvalue = 0;
        g_params->Get(NVSDK_NGX_Parameter_SuperSamplingDenoising_MinDriverVersionMinor, &uvalue);
        *minDriverMinor = static_cast<int>(uvalue);
    }
    if (featureInitResult) {
        value = 0;
        g_params->Get(NVSDK_NGX_Parameter_SuperSamplingDenoising_FeatureInitResult, &value);
        *featureInitResult = value;
    }
    return 1;
}

static int rr_optimal_range_impl(int mode, uint32_t outWidth, uint32_t outHeight, uint32_t* optimalWidth,
                            uint32_t* optimalHeight, uint32_t* minWidth, uint32_t* minHeight,
                            uint32_t* maxWidth, uint32_t* maxHeight) {
    if (g_params == nullptr) {
        setError("NGX is not initialised");
        return 0;
    }
    unsigned int optW = 0, optH = 0, maxW = 0, maxH = 0, minW = 0, minH = 0;
    float sharpness = 0.0f;
    const NVSDK_NGX_Result result = NGX_DLSSD_GET_OPTIMAL_SETTINGS(
        g_params, outWidth, outHeight, perfQuality(mode), &optW, &optH, &maxW, &maxH, &minW, &minH, &sharpness);
    if (failed(result, "NGX_DLSSD_GET_OPTIMAL_SETTINGS")) {
        return 0;
    }
    if (optimalWidth) *optimalWidth = optW;
    if (optimalHeight) *optimalHeight = optH;
    if (minWidth) *minWidth = minW;
    if (minHeight) *minHeight = minH;
    if (maxWidth) *maxWidth = maxW;
    if (maxHeight) *maxHeight = maxH;
    return 1;
}

RR_API int rr_optimal(int mode, uint32_t outWidth, uint32_t outHeight, uint32_t* renderWidth,
                      uint32_t* renderHeight) {
    return rr_optimal_range(mode, outWidth, outHeight, renderWidth, renderHeight, nullptr, nullptr, nullptr,
                            nullptr);
}

static int rr_create_impl(uint64_t commandBuffer, uint32_t renderWidth, uint32_t renderHeight, uint32_t outWidth,
                     uint32_t outHeight, int mode, int preset, int roughnessPacked, int depthHw) {
    if (g_params == nullptr) {
        setError("NGX is not initialised");
        return 0;
    }
    std::lock_guard<std::mutex> lock(rr_ngx_mutex());
    if (g_feature != nullptr) {
        NVSDK_NGX_VULKAN_ReleaseFeature(g_feature);
        g_feature = nullptr;
    }

    const unsigned int presetValue = static_cast<unsigned int>(preset);
    g_params->Set(NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_DLAA, presetValue);
    g_params->Set(NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Quality, presetValue);
    g_params->Set(NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Balanced, presetValue);
    g_params->Set(NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_Performance, presetValue);
    g_params->Set(NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_UltraPerformance, presetValue);
    g_params->Set(NVSDK_NGX_Parameter_RayReconstruction_Hint_Render_Preset_UltraQuality, presetValue);

    NVSDK_NGX_DLSSD_Create_Params create = {};
    create.InDenoiseMode = NVSDK_NGX_DLSS_Denoise_Mode_DLUnified;
    create.InRoughnessMode =
        roughnessPacked ? NVSDK_NGX_DLSS_Roughness_Mode_Packed : NVSDK_NGX_DLSS_Roughness_Mode_Unpacked;
    create.InUseHWDepth = depthHw ? NVSDK_NGX_DLSS_Depth_Type_HW : NVSDK_NGX_DLSS_Depth_Type_Linear;
    create.InWidth = renderWidth;
    create.InHeight = renderHeight;
    create.InTargetWidth = outWidth;
    create.InTargetHeight = outHeight;
    create.InPerfQualityValue = perfQuality(mode);
    create.InFeatureCreateFlags = NVSDK_NGX_DLSS_Feature_Flags_IsHDR | NVSDK_NGX_DLSS_Feature_Flags_MVLowRes;
    create.InEnableOutputSubrects = false;

    const NVSDK_NGX_Result result = NGX_VULKAN_CREATE_DLSSD_EXT1(
        g_device, reinterpret_cast<VkCommandBuffer>(commandBuffer), 1, 1, &g_feature, g_params, &create);
    if (failed(result, "NGX_VULKAN_CREATE_DLSSD_EXT1")) {
        g_feature = nullptr;
        return 0;
    }
    g_roughnessPacked = roughnessPacked != 0;
    return 1;
}

static int rr_evaluate_impl(uint64_t commandBuffer, const rr_inputs* in) {
    if (g_feature == nullptr || g_params == nullptr) {
        setError("the RR feature is not created");
        return 0;
    }
    if (in == nullptr) {
        setError("rr_evaluate: null inputs");
        return 0;
    }

    NVSDK_NGX_Resource_VK color = toResource(in->color, false);
    NVSDK_NGX_Resource_VK diffuse = toResource(in->diffuse_albedo, false);
    NVSDK_NGX_Resource_VK specular = toResource(in->specular_albedo, false);
    NVSDK_NGX_Resource_VK normals = toResource(in->normals, false);
    NVSDK_NGX_Resource_VK roughness = toResource(in->roughness, false);
    NVSDK_NGX_Resource_VK depth = toResource(in->depth, false);
    NVSDK_NGX_Resource_VK motion = toResource(in->motion, false);
    NVSDK_NGX_Resource_VK output = toResource(in->output, true);
    NVSDK_NGX_Resource_VK hitDistance = toResource(in->specular_hit_distance, false);
    const bool hasHitDistance = in->specular_hit_distance.view != 0;
    NVSDK_NGX_Resource_VK biasMask = toResource(in->bias_current_color_mask, false);
    const bool hasBiasMask = in->bias_current_color_mask.view != 0;

    NVSDK_NGX_VK_DLSSD_Eval_Params eval = {};
    eval.pInColor = &color;
    eval.pInDiffuseAlbedo = &diffuse;
    eval.pInSpecularAlbedo = &specular;
    eval.pInNormals = &normals;
    eval.pInRoughness = (!g_roughnessPacked && in->roughness.view != 0) ? &roughness : nullptr;
    eval.pInDepth = &depth;
    eval.pInMotionVectors = &motion;
    eval.pInOutput = &output;
    if (hasHitDistance) {
        eval.pInSpecularHitDistance = &hitDistance;
        eval.pInWorldToViewMatrix = const_cast<float*>(in->world_to_view);
        eval.pInViewToClipMatrix = const_cast<float*>(in->view_to_clip);
    }
    if (hasBiasMask) {
        eval.pInBiasCurrentColorMask = &biasMask;
    }
    eval.InJitterOffsetX = in->jitter_x;
    eval.InJitterOffsetY = in->jitter_y;
    eval.InMVScaleX = in->mv_scale_x;
    eval.InMVScaleY = in->mv_scale_y;
    eval.InRenderSubrectDimensions.Width = in->render_width;
    eval.InRenderSubrectDimensions.Height = in->render_height;
    eval.InReset = in->reset;
    eval.InFrameTimeDeltaInMsec = in->frame_time_ms;
    eval.InPreExposure = 1.0f;
    eval.InExposureScale = 1.0f;

    std::lock_guard<std::mutex> lock(rr_ngx_mutex());
    const NVSDK_NGX_Result result = NGX_VULKAN_EVALUATE_DLSSD_EXT(
        reinterpret_cast<VkCommandBuffer>(commandBuffer), g_feature, g_params, &eval);
    if (failed(result, "NGX_VULKAN_EVALUATE_DLSSD_EXT")) {
        return 0;
    }
    return 1;
}

static uint64_t rr_vram_bytes_impl(void) {
    if (g_params == nullptr) {
        return 0;
    }
    unsigned long long bytes = 0;
    if (NVSDK_NGX_FAILED(NGX_DLSSD_GET_STATS(g_params, &bytes))) {
        return 0;
    }
    return bytes;
}

static void rr_release_impl(void) {
    std::lock_guard<std::mutex> lock(rr_ngx_mutex());
    if (g_feature != nullptr) {
        NVSDK_NGX_VULKAN_ReleaseFeature(g_feature);
        g_feature = nullptr;
    }
}

static void rr_shutdown_impl(void) {
    rr_release();
    std::lock_guard<std::mutex> lock(rr_ngx_mutex());
    if (g_params != nullptr) {
        NVSDK_NGX_VULKAN_DestroyParameters(g_params);
        g_params = nullptr;
    }
    if (g_initialized) {
        NVSDK_NGX_VULKAN_Shutdown1(g_device);
        g_initialized = false;
        g_device = VK_NULL_HANDLE;
    }
}

RR_API const char* rr_last_error(void) { return g_lastError.c_str(); }

RR_API int rr_poll_log(char* out, int capacity) {
    if (out == nullptr || capacity <= 1) {
        return 0;
    }
    std::lock_guard<std::mutex> guard(g_logMutex);
    if (g_logLines.empty()) {
        return 0;
    }
    const std::string& line = g_logLines.front();
    const size_t n = (line.size() < static_cast<size_t>(capacity - 1)) ? line.size() : static_cast<size_t>(capacity - 1);
    std::memcpy(out, line.data(), n);
    out[n] = '\0';
    g_logLines.pop_front();
    return static_cast<int>(n);
}

// The exported entry points that reach NGX; see onNgxThread.

RR_API int rr_instance_extensions(char* out, int capacity) {
    return onNgxThread([&] { return rr_instance_extensions_impl(out, capacity); });
}

RR_API int rr_device_extensions(uint64_t instance, uint64_t physicalDevice, char* out, int capacity) {
    return onNgxThread([&] { return rr_device_extensions_impl(instance, physicalDevice, out, capacity); });
}

RR_API int rr_feature_requirements(uint64_t instance, uint64_t physicalDevice, int* supportedBits,
                                   int* minHwArch) {
    return onNgxThread([&] { return rr_feature_requirements_impl(instance, physicalDevice, supportedBits, minHwArch); });
}

RR_API int rr_init(uint64_t instance, uint64_t physicalDevice, uint64_t device, uint64_t gipa,
                   uint64_t gdpa, const wchar_t* dllDir, const wchar_t* logDir, int verboseLog) {
    return onNgxThread([&] {
        return rr_init_impl(instance, physicalDevice, device, gipa, gdpa, dllDir, logDir, verboseLog);
    });
}

RR_API int rr_query(int* available, int* needsUpdatedDriver, int* minDriverMajor, int* minDriverMinor,
                    int* featureInitResult) {
    return onNgxThread([&] {
        return rr_query_impl(available, needsUpdatedDriver, minDriverMajor, minDriverMinor, featureInitResult);
    });
}

RR_API int rr_optimal_range(int mode, uint32_t outWidth, uint32_t outHeight, uint32_t* optimalWidth,
                            uint32_t* optimalHeight, uint32_t* minWidth, uint32_t* minHeight,
                            uint32_t* maxWidth, uint32_t* maxHeight) {
    return onNgxThread([&] {
        return rr_optimal_range_impl(mode, outWidth, outHeight, optimalWidth, optimalHeight, minWidth, minHeight,
                                     maxWidth, maxHeight);
    });
}

RR_API int rr_create(uint64_t commandBuffer, uint32_t renderWidth, uint32_t renderHeight, uint32_t outWidth,
                     uint32_t outHeight, int mode, int preset, int roughnessPacked, int depthHw) {
    return onNgxThread([&] {
        return rr_create_impl(commandBuffer, renderWidth, renderHeight, outWidth, outHeight, mode, preset,
                              roughnessPacked, depthHw);
    });
}

RR_API int rr_evaluate(uint64_t commandBuffer, const rr_inputs* in) {
    return onNgxThread([&] { return rr_evaluate_impl(commandBuffer, in); });
}

RR_API uint64_t rr_vram_bytes(void) {
    return onNgxThread([&] { return rr_vram_bytes_impl(); });
}

RR_API void rr_release(void) {
    onNgxThread([&] { rr_release_impl(); });
}

RR_API void rr_shutdown(void) {
    onNgxThread([&] { rr_shutdown_impl(); });
}
