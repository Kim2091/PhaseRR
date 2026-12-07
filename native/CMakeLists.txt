cmake_minimum_required(VERSION 3.20)
project(rr_shim LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT WIN32 AND NOT CMAKE_SYSTEM_NAME STREQUAL "Linux")
  message(FATAL_ERROR "rr_shim builds on Windows and Linux only.")
endif()

# The NGX / DLSS SDK is never part of this tree. Point NGX_SDK_DIR at a local SDK root (the
# directory with include/ and lib/), e.g. a checkout of https://github.com/NVIDIA/DLSS.
set(NGX_SDK_DIR "$ENV{NGX_SDK_DIR}" CACHE PATH "Root of the NGX / DLSS SDK")
if(WIN32)
  set(VULKAN_INCLUDE_DIR "C:/VulkanSDK/1.4.357.0/Include" CACHE PATH "Directory containing vulkan/vulkan.h")
else()
  set(VULKAN_INCLUDE_DIR "/usr/include" CACHE PATH "Directory containing vulkan/vulkan.h")
endif()

if(NOT NGX_SDK_DIR)
  message(FATAL_ERROR "Set NGX_SDK_DIR to an NGX SDK root (see README.md).")
endif()
if(NOT EXISTS "${NGX_SDK_DIR}/include/nvsdk_ngx_helpers_dlssd_vk.h")
  message(FATAL_ERROR "${NGX_SDK_DIR}/include has no nvsdk_ngx_helpers_dlssd_vk.h")
endif()
if(NOT EXISTS "${NGX_SDK_DIR}/include/nvsdk_ngx_helpers_dlssg_vk.h")
  message(FATAL_ERROR "${NGX_SDK_DIR}/include has no nvsdk_ngx_helpers_dlssg_vk.h (DLSS Frame Generation)")
endif()
if(NOT EXISTS "${VULKAN_INCLUDE_DIR}/vulkan/vulkan.h")
  message(FATAL_ERROR "vulkan/vulkan.h was not found under ${VULKAN_INCLUDE_DIR}")
endif()

if(WIN32)
  # nvsdk_ngx_d.lib is built against the dynamic CRT (/MD).
  find_library(NGX_LIBRARY
    NAMES nvsdk_ngx_d
    PATHS "${NGX_SDK_DIR}/lib/Windows_x86_64/x64" "${NGX_SDK_DIR}/lib/x64"
    NO_DEFAULT_PATH
  )
  if(NOT NGX_LIBRARY)
    message(FATAL_ERROR "Could not find nvsdk_ngx_d.lib under ${NGX_SDK_DIR}")
  endif()
else()
  find_library(NGX_LIBRARY
    NAMES libnvsdk_ngx.a
    PATHS "${NGX_SDK_DIR}/lib/Linux_x86_64"
    NO_DEFAULT_PATH
  )
  if(NOT NGX_LIBRARY)
    message(FATAL_ERROR "Could not find libnvsdk_ngx.a under ${NGX_SDK_DIR}/lib/Linux_x86_64")
  endif()
endif()

if(WIN32)
  add_library(rr_shim SHARED src/rr_shim.cpp src/fg_shim.cpp src/fg_window_win32.cpp)
else()
  # The X11 (xcb) and Wayland window code loads libxcb and libwayland-client at run time; only their
  # headers are needed to build.
  find_path(XCB_INCLUDE_DIR xcb/xcb.h)
  find_path(WAYLAND_CLIENT_INCLUDE_DIR wayland-client-core.h)
  if(NOT XCB_INCLUDE_DIR OR NOT WAYLAND_CLIENT_INCLUDE_DIR)
    message(FATAL_ERROR "xcb/xcb.h and wayland-client-core.h are needed (libxcb and libwayland development headers)")
  endif()
  add_library(rr_shim SHARED src/rr_shim.cpp src/fg_shim.cpp src/fg_window_linux.cpp)
  target_include_directories(rr_shim SYSTEM PRIVATE "${XCB_INCLUDE_DIR}" "${WAYLAND_CLIENT_INCLUDE_DIR}")
endif()

target_include_directories(rr_shim PRIVATE include)
# SYSTEM: warnings inside the SDK and Vulkan headers are not ours to fix.
target_include_directories(rr_shim SYSTEM PRIVATE
  "${NGX_SDK_DIR}/include"
  "${VULKAN_INCLUDE_DIR}"
)

target_compile_definitions(rr_shim PRIVATE RR_SHIM_BUILD)

# Vulkan is reached only through the vkGetInstanceProcAddr/vkGetDeviceProcAddr pointers the
# caller passes; neither vulkan-1.lib nor libvulkan is linked.
if(WIN32)
  target_compile_definitions(rr_shim PRIVATE WIN32_LEAN_AND_MEAN NOMINMAX UNICODE _UNICODE)
  target_link_libraries(rr_shim PRIVATE "${NGX_LIBRARY}" advapi32 user32 version)
else()
  # Only the rr_/fg_ functions are exported (exports.map); libstdc++ is linked statically so the .so
  # loads on any distribution the JVM runs on.
  set_target_properties(rr_shim PROPERTIES CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
  # Vulkan structs are set up as {sType} and filled in after, as in the Windows build.
  target_compile_options(rr_shim PRIVATE -Wall -Wextra -Wno-missing-field-initializers -fPIC)
  target_link_options(rr_shim PRIVATE -static-libstdc++ -static-libgcc -Wl,--no-undefined
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
  set_property(TARGET rr_shim APPEND PROPERTY LINK_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
  # Release builds drop the symbol table (the exports stay), as the Windows DLL carries none.
  target_link_options(rr_shim PRIVATE $<$<CONFIG:Release>:-s>)
  target_link_libraries(rr_shim PRIVATE "${NGX_LIBRARY}" ${CMAKE_DL_LIBS} pthread)
endif()

if(MSVC)
  target_compile_options(rr_shim PRIVATE /W4 /permissive- /EHsc)
  set_property(TARGET rr_shim PROPERTY MSVC_RUNTIME_LIBRARY "MultiThreadedDLL")
endif()

if(WIN32)
  set_target_properties(rr_shim PROPERTIES OUTPUT_NAME "rr_shim" PREFIX "")
else()
  set_target_properties(rr_shim PROPERTIES OUTPUT_NAME "rr_shim" PREFIX "lib")
endif()
