#pragma once

// NGX state shared by the RR and frame generation halves of the shim.

#include <mutex>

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
