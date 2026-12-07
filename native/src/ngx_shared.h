#pragma once

// NGX state shared by the RR and frame generation halves of the shim.

#include <functional>
#include <mutex>
#include <string>

#include <vulkan/vulkan.h>

#include "nvsdk_ngx_vk.h"

// Serialises NGX calls: RR runs on the render thread and frame generation on the present thread.
std::mutex& rr_ngx_mutex();

// The project id, engine version and feature info rr_init passed to NGX.
const char* rr_ngx_project_id();
const char* rr_ngx_engine_version();
const NVSDK_NGX_FeatureCommonInfo* rr_ngx_feature_info();

// The VkDevice NGX was initialised on, or VK_NULL_HANDLE before rr_init.
VkDevice rr_ngx_device();

// Runs job where NGX can be called from a JVM thread: inline on Windows, on the shim's large-stack NGX
// thread on Linux (NGX keeps about 1 MiB on the stack; JVM threads have 1 MiB). Waits for it.
void rr_ngx_call(const std::function<void()>& job);

// UTF-8 of an NGX wide string (UTF-16 on Windows, UTF-32 on Linux).
std::string rr_ngx_narrow(const wchar_t* wide);
