#define VK_USE_PLATFORM_WIN32_KHR

#include "fg_window.h"

#include <windows.h>

#include <stdexcept>

namespace {

    constexpr const wchar_t* kChildClass = L"photon_dlss_rr_fg_child";

    [[noreturn]] void fail(const std::string& what) { throw std::runtime_error(what); }

    LRESULT CALLBACK childProc(HWND hwnd, UINT msg, WPARAM wp, LPARAM lp) {
        switch (msg) {
            case WM_NCHITTEST: return HTTRANSPARENT;
            case WM_ERASEBKGND: return 1;
            case WM_MOUSEACTIVATE: return MA_NOACTIVATE;
            default: return DefWindowProcW(hwnd, msg, wp, lp);
        }
    }

    HWND createChildWindow(HWND parent) {
        HINSTANCE instance = GetModuleHandleW(nullptr);
        WNDCLASSEXW wc = {};
        if (!GetClassInfoExW(instance, kChildClass, &wc)) {
            wc = {};
            wc.cbSize = sizeof(wc);
            wc.lpfnWndProc = &childProc;
            wc.hInstance = instance;
            wc.lpszClassName = kChildClass;
            wc.hCursor = nullptr;
            if (!RegisterClassExW(&wc)) {
                fail("RegisterClassExW failed: " + std::to_string(GetLastError()));
            }
        }
        RECT rc = {};
        GetClientRect(parent, &rc);
        HWND child = CreateWindowExW(WS_EX_NOPARENTNOTIFY, kChildClass, L"",
                                     WS_CHILD | WS_VISIBLE | WS_DISABLED | WS_CLIPSIBLINGS, 0, 0,
                                     rc.right - rc.left, rc.bottom - rc.top, parent, nullptr, instance, nullptr);
        if (child == nullptr) {
            fail("CreateWindowExW (child window) failed: " + std::to_string(GetLastError()));
        }
        return child;
    }

    VkSurfaceKHR createSurface(VkInstance instance, PFN_vkGetInstanceProcAddr gipa, HWND hwnd) {
        auto create = reinterpret_cast<PFN_vkCreateWin32SurfaceKHR>(gipa(instance, "vkCreateWin32SurfaceKHR"));
        if (create == nullptr) {
            fail("missing Vulkan entry point vkCreateWin32SurfaceKHR");
        }
        VkWin32SurfaceCreateInfoKHR info = {VK_STRUCTURE_TYPE_WIN32_SURFACE_CREATE_INFO_KHR};
        info.hinstance = GetModuleHandleW(nullptr);
        info.hwnd = hwnd;
        VkSurfaceKHR surface = VK_NULL_HANDLE;
        const VkResult r = create(instance, &info, nullptr, &surface);
        if (r != VK_SUCCESS) {
            fail("vkCreateWin32SurfaceKHR failed: VkResult " + std::to_string(static_cast<int>(r)));
        }
        return surface;
    }

    class Win32Window final : public FgWindow {
    public:
        explicit Win32Window(HWND game) : game_(game) {}

        ~Win32Window() override { destroyChild(); }

        VkSurfaceKHR createGameSurface(VkInstance instance, PFN_vkGetInstanceProcAddr gipa) override {
            return createSurface(instance, gipa, game_);
        }

        VkSurfaceKHR createChildSurface(VkInstance instance, PFN_vkGetInstanceProcAddr gipa) override {
            child_ = createChildWindow(game_);
            return createSurface(instance, gipa, child_);
        }

        void destroyChild() override {
            if (child_) {
                DestroyWindow(child_);
                child_ = nullptr;
            }
        }

        bool hasChild() const override { return child_ != nullptr; }

        void resize(uint32_t, uint32_t, uint32_t, uint32_t) override {
            if (child_) {
                RECT rc = {};
                GetClientRect(game_, &rc);
                SetWindowPos(child_, nullptr, 0, 0, rc.right - rc.left, rc.bottom - rc.top,
                             SWP_NOZORDER | SWP_NOACTIVATE);
            }
        }

    private:
        HWND game_;
        HWND child_ = nullptr;
    };

} // namespace

std::unique_ptr<FgWindow> FgWindow::create(const fg_start_info& info) {
    if (info.window_system != FG_WINDOW_SYSTEM_WIN32 || info.window == 0) {
        fail("frame generation needs a Win32 window here");
    }
    return std::make_unique<Win32Window>(reinterpret_cast<HWND>(info.window));
}

std::vector<std::string> FgWindow::instanceExtensions() {
    return {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_WIN32_SURFACE_EXTENSION_NAME};
}
