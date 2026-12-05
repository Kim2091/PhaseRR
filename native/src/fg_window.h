#pragma once

// The window frame generation presents into, per platform. The swapchain goes either on the game window
// itself or on a child surface that covers it: a Win32 child window, an X11 child window, or a Wayland
// subsurface. The child takes no input, so the game window keeps getting it.

#include <memory>
#include <string>
#include <vector>

#include <vulkan/vulkan.h>

#include "fg_shim.h"

class FgWindow {
public:
    // Throws std::runtime_error when the window system named in info cannot be used.
    static std::unique_ptr<FgWindow> create(const fg_start_info& info);

    // The instance extensions surface creation needs on this platform (VK_KHR_surface included).
    static std::vector<std::string> instanceExtensions();

    virtual ~FgWindow() = default;

    // Empty when a swapchain may go on the game window itself, else why not. On Wayland the game's
    // wl_surface belongs to its EGL context: a second WSI user on it is a protocol error that drops the
    // whole connection (wp_linux_drm_syncobj_surface_v1 created twice), so it is never tried.
    virtual std::string gameSurfaceProblem() const { return std::string(); }

    // A surface on the game window. Throws on failure.
    virtual VkSurfaceKHR createGameSurface(VkInstance instance, PFN_vkGetInstanceProcAddr gipa) = 0;

    // Creates the child surface over the game window and a Vulkan surface on it. Throws on failure.
    virtual VkSurfaceKHR createChildSurface(VkInstance instance, PFN_vkGetInstanceProcAddr gipa) = 0;

    // Frees the child; the Vulkan surface on it must be destroyed first.
    virtual void destroyChild() = 0;

    virtual bool hasChild() const = 0;

    // The game window is now width x height pixels and logicalWidth x logicalHeight in window
    // coordinates (0 when unknown); the child follows it. Throws when the child cannot follow.
    virtual void resize(uint32_t width, uint32_t height, uint32_t logicalWidth, uint32_t logicalHeight) = 0;
};
