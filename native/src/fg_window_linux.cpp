// Linux windows for frame generation: X11 through libxcb and Wayland through libwayland-client. Both
// libraries are loaded at run time, so the shim needs neither to load, and only the one SDL runs on is
// used. Their headers give the types; no function is linked directly.

#define VK_USE_PLATFORM_XCB_KHR
#define VK_USE_PLATFORM_WAYLAND_KHR

#include "fg_window.h"

#include <dlfcn.h>

#include <xcb/xcb.h>
#include <wayland-client-core.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <stdexcept>

namespace {

    [[noreturn]] void fail(const std::string& what) { throw std::runtime_error(what); }

    void* openLibrary(const char* name) {
        void* lib = dlopen(name, RTLD_NOW | RTLD_LOCAL);
        if (lib == nullptr) {
            fail(std::string("could not load ") + name + ": " + dlerror());
        }
        return lib;
    }

    template <typename T>
    void bindSymbol(T& fn, void* lib, const char* name) {
        fn = reinterpret_cast<T>(dlsym(lib, name));
        if (fn == nullptr) {
            fail(std::string("missing symbol ") + name);
        }
    }

    template <typename T>
    T instanceProc(VkInstance instance, PFN_vkGetInstanceProcAddr gipa, const char* name) {
        auto fn = reinterpret_cast<T>(gipa(instance, name));
        if (fn == nullptr) {
            fail(std::string("missing Vulkan entry point ") + name + " (is its instance extension enabled?)");
        }
        return fn;
    }

    void checkVk(VkResult r, const char* what) {
        if (r != VK_SUCCESS) {
            fail(std::string(what) + " failed: VkResult " + std::to_string(static_cast<int>(r)));
        }
    }

    // ---- X11 ---------------------------------------------------------------------------------------------

    struct Xcb {
        void* lib = nullptr;
        decltype(&xcb_connect) connect = nullptr;
        decltype(&xcb_connection_has_error) connectionHasError = nullptr;
        decltype(&xcb_disconnect) disconnect = nullptr;
        decltype(&xcb_generate_id) generateId = nullptr;
        decltype(&xcb_create_window) createWindow = nullptr;
        decltype(&xcb_map_window) mapWindow = nullptr;
        decltype(&xcb_configure_window) configureWindow = nullptr;
        decltype(&xcb_destroy_window) destroyWindow = nullptr;
        decltype(&xcb_flush) flush = nullptr;
        decltype(&xcb_get_geometry) getGeometry = nullptr;
        decltype(&xcb_get_geometry_reply) getGeometryReply = nullptr;

        Xcb() {
            lib = openLibrary("libxcb.so.1");
            bindSymbol(connect, lib, "xcb_connect");
            bindSymbol(connectionHasError, lib, "xcb_connection_has_error");
            bindSymbol(disconnect, lib, "xcb_disconnect");
            bindSymbol(generateId, lib, "xcb_generate_id");
            bindSymbol(createWindow, lib, "xcb_create_window");
            bindSymbol(mapWindow, lib, "xcb_map_window");
            bindSymbol(configureWindow, lib, "xcb_configure_window");
            bindSymbol(destroyWindow, lib, "xcb_destroy_window");
            bindSymbol(flush, lib, "xcb_flush");
            bindSymbol(getGeometry, lib, "xcb_get_geometry");
            bindSymbol(getGeometryReply, lib, "xcb_get_geometry_reply");
        }
    };

    // Own xcb connection (xcb is thread-safe; SDL's Xlib Display is not shared). Window ids are global to
    // the X server, so the child can live under SDL's window from this connection.
    class X11Window final : public FgWindow {
    public:
        explicit X11Window(uint32_t game) : game_(game) {
            conn_ = x_.connect(nullptr, nullptr);
            if (conn_ == nullptr || x_.connectionHasError(conn_)) {
                if (conn_ != nullptr) {
                    x_.disconnect(conn_);
                }
                fail("could not connect to the X server");
            }
        }

        ~X11Window() override {
            destroyChild();
            x_.disconnect(conn_);
            // libxcb stays loaded: unloading it while the driver may still reference it is not worth it.
        }

        VkSurfaceKHR createGameSurface(VkInstance instance, PFN_vkGetInstanceProcAddr gipa) override {
            return surfaceOn(instance, gipa, game_);
        }

        VkSurfaceKHR createChildSurface(VkInstance instance, PFN_vkGetInstanceProcAddr gipa) override {
            uint16_t w = 1, h = 1;
            parentSize(&w, &h);
            child_ = x_.generateId(conn_);
            // No background (no clears under the swapchain) and no event mask: pointer and key events
            // over the child propagate to the game window, which selected them.
            const uint32_t mask = XCB_CW_BACK_PIXMAP;
            const uint32_t values[] = {XCB_BACK_PIXMAP_NONE};
            x_.createWindow(conn_, XCB_COPY_FROM_PARENT, child_, game_, 0, 0, w, h, 0, XCB_WINDOW_CLASS_INPUT_OUTPUT,
                            XCB_COPY_FROM_PARENT, mask, values);
            x_.mapWindow(conn_, child_);
            x_.flush(conn_);
            return surfaceOn(instance, gipa, child_);
        }

        void destroyChild() override {
            if (child_ != 0) {
                x_.destroyWindow(conn_, child_);
                x_.flush(conn_);
                child_ = 0;
            }
        }

        bool hasChild() const override { return child_ != 0; }

        void resize(uint32_t, uint32_t, uint32_t, uint32_t) override {
            if (child_ == 0) {
                return;
            }
            uint16_t w = 1, h = 1;
            parentSize(&w, &h);
            const uint32_t values[] = {0, 0, w, h};
            x_.configureWindow(conn_, child_,
                               XCB_CONFIG_WINDOW_X | XCB_CONFIG_WINDOW_Y | XCB_CONFIG_WINDOW_WIDTH
                                   | XCB_CONFIG_WINDOW_HEIGHT,
                               values);
            x_.flush(conn_);
        }

    private:
        void parentSize(uint16_t* w, uint16_t* h) {
            xcb_get_geometry_reply_t* g = x_.getGeometryReply(conn_, x_.getGeometry(conn_, game_), nullptr);
            if (g == nullptr) {
                fail("xcb_get_geometry on the game window failed");
            }
            *w = std::max<uint16_t>(1, g->width);
            *h = std::max<uint16_t>(1, g->height);
            free(g);
        }

        VkSurfaceKHR surfaceOn(VkInstance instance, PFN_vkGetInstanceProcAddr gipa, uint32_t window) {
            auto create = instanceProc<PFN_vkCreateXcbSurfaceKHR>(instance, gipa, "vkCreateXcbSurfaceKHR");
            VkXcbSurfaceCreateInfoKHR info = {VK_STRUCTURE_TYPE_XCB_SURFACE_CREATE_INFO_KHR};
            info.connection = conn_;
            info.window = window;
            VkSurfaceKHR surface = VK_NULL_HANDLE;
            checkVk(create(instance, &info, nullptr, &surface), "vkCreateXcbSurfaceKHR");
            return surface;
        }

        Xcb x_;
        xcb_connection_t* conn_ = nullptr;
        uint32_t game_;
        uint32_t child_ = 0;
    };

    // ---- Wayland -----------------------------------------------------------------------------------------

    // Request opcodes from wayland.xml and viewporter.xml.
    constexpr uint32_t kDisplayGetRegistry = 1;
    constexpr uint32_t kRegistryBind = 0;
    constexpr uint32_t kCompositorCreateSurface = 0;
    constexpr uint32_t kCompositorCreateRegion = 1;
    constexpr uint32_t kSubcompositorDestroy = 0;
    constexpr uint32_t kSubcompositorGetSubsurface = 1;
    constexpr uint32_t kSubsurfaceDestroy = 0;
    constexpr uint32_t kSubsurfaceSetPosition = 1;
    constexpr uint32_t kSubsurfaceSetDesync = 5;
    constexpr uint32_t kSurfaceDestroy = 0;
    constexpr uint32_t kSurfaceSetInputRegion = 5;
    constexpr uint32_t kSurfaceCommit = 6;
    constexpr uint32_t kRegionDestroy = 0;
    constexpr uint32_t kViewporterDestroy = 0;
    constexpr uint32_t kViewporterGetViewport = 1;
    constexpr uint32_t kViewportDestroy = 0;
    constexpr uint32_t kViewportSetDestination = 2;
    constexpr uint32_t kMarshalDestroy = 1; // WL_MARSHAL_FLAG_DESTROY

    struct Wl {
        void* lib = nullptr;
        decltype(&wl_display_create_queue) createQueue = nullptr;
        decltype(&wl_event_queue_destroy) destroyQueue = nullptr;
        decltype(&wl_display_roundtrip_queue) roundtripQueue = nullptr;
        decltype(&wl_display_dispatch_queue_pending) dispatchQueuePending = nullptr;
        decltype(&wl_display_flush) flush = nullptr;
        decltype(&wl_display_get_error) getError = nullptr;
        decltype(&wl_proxy_create_wrapper) createWrapper = nullptr;
        decltype(&wl_proxy_wrapper_destroy) destroyWrapper = nullptr;
        decltype(&wl_proxy_set_queue) setQueue = nullptr;
        decltype(&wl_proxy_marshal_flags) marshal = nullptr;
        decltype(&wl_proxy_add_listener) addListener = nullptr;
        decltype(&wl_proxy_destroy) destroyProxy = nullptr;
        decltype(&wl_proxy_get_version) version = nullptr;
        const wl_interface* registryInterface = nullptr;
        const wl_interface* compositorInterface = nullptr;
        const wl_interface* subcompositorInterface = nullptr;
        const wl_interface* surfaceInterface = nullptr;
        const wl_interface* subsurfaceInterface = nullptr;
        const wl_interface* regionInterface = nullptr;

        Wl() {
            lib = openLibrary("libwayland-client.so.0");
            bindSymbol(createQueue, lib, "wl_display_create_queue");
            bindSymbol(destroyQueue, lib, "wl_event_queue_destroy");
            bindSymbol(roundtripQueue, lib, "wl_display_roundtrip_queue");
            bindSymbol(dispatchQueuePending, lib, "wl_display_dispatch_queue_pending");
            bindSymbol(flush, lib, "wl_display_flush");
            bindSymbol(getError, lib, "wl_display_get_error");
            bindSymbol(createWrapper, lib, "wl_proxy_create_wrapper");
            bindSymbol(destroyWrapper, lib, "wl_proxy_wrapper_destroy");
            bindSymbol(setQueue, lib, "wl_proxy_set_queue");
            bindSymbol(marshal, lib, "wl_proxy_marshal_flags");
            bindSymbol(addListener, lib, "wl_proxy_add_listener");
            bindSymbol(destroyProxy, lib, "wl_proxy_destroy");
            bindSymbol(version, lib, "wl_proxy_get_version");
            bindSymbol(registryInterface, lib, "wl_registry_interface");
            bindSymbol(compositorInterface, lib, "wl_compositor_interface");
            bindSymbol(subcompositorInterface, lib, "wl_subcompositor_interface");
            bindSymbol(surfaceInterface, lib, "wl_surface_interface");
            bindSymbol(subsurfaceInterface, lib, "wl_subsurface_interface");
            bindSymbol(regionInterface, lib, "wl_region_interface");
        }
    };

    // wp_viewporter is not in libwayland-client; its interfaces are described here (viewporter.xml, v1).
    struct ViewporterInterfaces {
        const wl_interface* types[6] = {};
        wl_message viewporterRequests[2] = {};
        wl_message viewportRequests[3] = {};
        wl_interface viewporter = {};
        wl_interface viewport = {};

        explicit ViewporterInterfaces(const wl_interface* surface) {
            types[4] = &viewport;
            types[5] = surface;
            viewporterRequests[0] = {"destroy", "", types};
            viewporterRequests[1] = {"get_viewport", "no", types + 4};
            viewportRequests[0] = {"destroy", "", types};
            viewportRequests[1] = {"set_source", "ffff", types};
            viewportRequests[2] = {"set_destination", "ii", types};
            viewporter = {"wp_viewporter", 1, 2, viewporterRequests, 0, nullptr};
            viewport = {"wp_viewport", 1, 3, viewportRequests, 0, nullptr};
        }
    };

    // A subsurface of SDL's wl_surface, desynchronised so the swapchain presents on its own, with an empty
    // input region so the game surface keeps the pointer. Its proxies live on a private event queue, so
    // nothing here dispatches SDL's events.
    class WaylandWindow final : public FgWindow {
    public:
        WaylandWindow(wl_display* display, wl_surface* game, uint32_t width, uint32_t height, uint32_t logicalWidth,
                      uint32_t logicalHeight)
            : display_(display), game_(game), viewporterTypes_(w_.surfaceInterface) {
            setSize(width, height, logicalWidth, logicalHeight);
            try {
                connect();
            } catch (...) {
                // The destructor does not run for a constructor that throws.
                release();
                throw;
            }
        }

        ~WaylandWindow() override { release(); }

        std::string gameSurfaceProblem() const override {
            return "on Wayland the game's surface belongs to its EGL context; frame generation presents into a "
                   "subsurface (window mode Auto or Child)";
        }

        VkSurfaceKHR createGameSurface(VkInstance, PFN_vkGetInstanceProcAddr) override {
            fail(gameSurfaceProblem());
        }

        VkSurfaceKHR createChildSurface(VkInstance instance, PFN_vkGetInstanceProcAddr gipa) override {
            if (subcompositor_ == nullptr) {
                fail("the Wayland compositor offers no wl_subcompositor");
            }
            checkScalable();
            const uint32_t cv = w_.version(compositor_);
            surface_ = w_.marshal(compositor_, kCompositorCreateSurface, w_.surfaceInterface, cv, 0, nullptr);
            sub_ = w_.marshal(subcompositor_, kSubcompositorGetSubsurface, w_.subsurfaceInterface,
                              w_.version(subcompositor_), 0, nullptr, surface_, game_);
            w_.marshal(sub_, kSubsurfaceSetPosition, nullptr, w_.version(sub_), 0, 0, 0);
            w_.marshal(sub_, kSubsurfaceSetDesync, nullptr, w_.version(sub_), 0);

            wl_proxy* region = w_.marshal(compositor_, kCompositorCreateRegion, w_.regionInterface, cv, 0, nullptr);
            w_.marshal(surface_, kSurfaceSetInputRegion, nullptr, cv, 0, region);
            w_.marshal(region, kRegionDestroy, nullptr, cv, kMarshalDestroy);

            if (viewporter_ != nullptr) {
                viewport_ = w_.marshal(viewporter_, kViewporterGetViewport, &viewporterTypes_.viewport, 1, 0,
                                       nullptr, surface_);
                setDestination();
            }
            w_.marshal(surface_, kSurfaceCommit, nullptr, cv, 0);
            // The subsurface and its position are parent state: they take effect on the parent's commit.
            // GL stops swapping while frame generation presents, so commit the parent here.
            w_.marshal(reinterpret_cast<wl_proxy*>(game_), kSurfaceCommit, nullptr,
                       w_.version(reinterpret_cast<wl_proxy*>(game_)), 0);
            w_.flush(display_);
            return surfaceOn(instance, gipa, reinterpret_cast<wl_surface*>(surface_));
        }

        void destroyChild() override {
            if (surface_ == nullptr) {
                return;
            }
            if (viewport_) {
                w_.marshal(viewport_, kViewportDestroy, nullptr, 1, kMarshalDestroy);
                viewport_ = nullptr;
            }
            w_.marshal(sub_, kSubsurfaceDestroy, nullptr, w_.version(sub_), kMarshalDestroy);
            sub_ = nullptr;
            w_.marshal(surface_, kSurfaceDestroy, nullptr, w_.version(surface_), kMarshalDestroy);
            surface_ = nullptr;
            w_.flush(display_);
        }

        bool hasChild() const override { return surface_ != nullptr; }

        // The viewport maps the swapchain's pixels onto the game window's logical size, so HiDPI and
        // fractional scales match the window below, also after the window moves to another scale.
        void resize(uint32_t width, uint32_t height, uint32_t logicalWidth, uint32_t logicalHeight) override {
            setSize(width, height, logicalWidth, logicalHeight);
            if (surface_ != nullptr) {
                checkScalable();
            }
            setDestination();
            // Drain the private queue (surface enter/leave events) so it does not grow.
            w_.dispatchQueuePending(display_, queue_);
            w_.flush(display_);
        }

    private:
        void connect() {
            queue_ = w_.createQueue(display_);
            auto* wrapper = static_cast<wl_proxy*>(w_.createWrapper(display_));
            if (queue_ == nullptr || wrapper == nullptr) {
                fail("could not create a Wayland event queue");
            }
            w_.setQueue(wrapper, queue_);
            registry_ = w_.marshal(wrapper, kDisplayGetRegistry, w_.registryInterface, w_.version(wrapper), 0,
                                   nullptr);
            w_.destroyWrapper(wrapper);
            static const RegistryListener listener = {&WaylandWindow::global, &WaylandWindow::globalRemove};
            w_.addListener(registry_, reinterpret_cast<void (**)(void)>(const_cast<RegistryListener*>(&listener)),
                           this);
            if (w_.roundtripQueue(display_, queue_) < 0) {
                fail("Wayland roundtrip failed (error " + std::to_string(w_.getError(display_)) + ")");
            }
            if (compositor_ == nullptr) {
                fail("the Wayland compositor offers no wl_compositor");
            }
        }

        void release() {
            destroyChild();
            if (viewporter_) w_.marshal(viewporter_, kViewporterDestroy, nullptr, 1, kMarshalDestroy);
            if (subcompositor_) w_.marshal(subcompositor_, kSubcompositorDestroy, nullptr, 1, kMarshalDestroy);
            if (compositor_) w_.destroyProxy(compositor_);
            if (registry_) w_.destroyProxy(registry_);
            viewporter_ = subcompositor_ = compositor_ = registry_ = nullptr;
            w_.flush(display_);
            if (queue_) w_.destroyQueue(queue_);
            queue_ = nullptr;
        }

        void setSize(uint32_t width, uint32_t height, uint32_t logicalWidth, uint32_t logicalHeight) {
            if (width == 0 || height == 0) {
                return;
            }
            width_ = width;
            height_ = height;
            // Without a logical size (SDL could not say), assume scale 1.
            logicalWidth_ = logicalWidth > 0 ? logicalWidth : width;
            logicalHeight_ = logicalHeight > 0 ? logicalHeight : height;
        }

        // Without wp_viewporter the subsurface is buffer-sized in window coordinates, and a buffer scale
        // would have to divide the swapchain size exactly (else wl_surface.invalid_size ends the game's
        // connection), so only scale 1 works there.
        void checkScalable() const {
            if (viewporter_ == nullptr && (logicalWidth_ != width_ || logicalHeight_ != height_)) {
                fail("the Wayland compositor offers no wp_viewporter, needed at a display scale other than 1 ("
                     + std::to_string(width_) + "x" + std::to_string(height_) + " pixels in a "
                     + std::to_string(logicalWidth_) + "x" + std::to_string(logicalHeight_) + " window)");
            }
        }

        struct RegistryListener {
            void (*global)(void*, wl_proxy*, uint32_t, const char*, uint32_t);
            void (*globalRemove)(void*, wl_proxy*, uint32_t);
        };

        static void global(void* data, wl_proxy* registry, uint32_t name, const char* iface, uint32_t version) {
            auto* self = static_cast<WaylandWindow*>(data);
            Wl& w = self->w_;
            if (std::strcmp(iface, "wl_compositor") == 0 && self->compositor_ == nullptr) {
                const uint32_t v = std::min<uint32_t>(version, 4);
                self->compositor_ = w.marshal(registry, kRegistryBind, w.compositorInterface, v, 0, name,
                                              w.compositorInterface->name, v, nullptr);
            } else if (std::strcmp(iface, "wl_subcompositor") == 0 && self->subcompositor_ == nullptr) {
                self->subcompositor_ = w.marshal(registry, kRegistryBind, w.subcompositorInterface, 1, 0, name,
                                                 w.subcompositorInterface->name, 1u, nullptr);
            } else if (std::strcmp(iface, "wp_viewporter") == 0 && self->viewporter_ == nullptr) {
                const wl_interface* vi = &self->viewporterTypes_.viewporter;
                self->viewporter_ = w.marshal(registry, kRegistryBind, vi, 1, 0, name, vi->name, 1u, nullptr);
            }
        }

        static void globalRemove(void*, wl_proxy*, uint32_t) {}

        // Double-buffered: applies with the child's next commit (the swapchain's next present).
        void setDestination() {
            if (viewport_ == nullptr) {
                return;
            }
            w_.marshal(viewport_, kViewportSetDestination, nullptr, 1, 0, static_cast<int32_t>(logicalWidth_),
                       static_cast<int32_t>(logicalHeight_));
        }

        VkSurfaceKHR surfaceOn(VkInstance instance, PFN_vkGetInstanceProcAddr gipa, wl_surface* surface) {
            auto create = instanceProc<PFN_vkCreateWaylandSurfaceKHR>(instance, gipa, "vkCreateWaylandSurfaceKHR");
            VkWaylandSurfaceCreateInfoKHR info = {VK_STRUCTURE_TYPE_WAYLAND_SURFACE_CREATE_INFO_KHR};
            info.display = display_;
            info.surface = surface;
            VkSurfaceKHR result = VK_NULL_HANDLE;
            checkVk(create(instance, &info, nullptr, &result), "vkCreateWaylandSurfaceKHR");
            return result;
        }

        Wl w_;
        wl_display* display_;
        wl_surface* game_;
        ViewporterInterfaces viewporterTypes_;
        wl_event_queue* queue_ = nullptr;
        wl_proxy* registry_ = nullptr;
        wl_proxy* compositor_ = nullptr;
        wl_proxy* subcompositor_ = nullptr;
        wl_proxy* viewporter_ = nullptr;
        wl_proxy* surface_ = nullptr;
        wl_proxy* sub_ = nullptr;
        wl_proxy* viewport_ = nullptr;
        uint32_t width_ = 1;
        uint32_t height_ = 1;
        uint32_t logicalWidth_ = 1;
        uint32_t logicalHeight_ = 1;
    };

} // namespace

std::unique_ptr<FgWindow> FgWindow::create(const fg_start_info& info) {
    switch (info.window_system) {
        case FG_WINDOW_SYSTEM_X11:
            if (info.window == 0) {
                fail("SDL gave no X11 window");
            }
            return std::make_unique<X11Window>(static_cast<uint32_t>(info.window));
        case FG_WINDOW_SYSTEM_WAYLAND:
            if (info.window == 0 || info.display == 0) {
                fail("SDL gave no Wayland display or surface");
            }
            return std::make_unique<WaylandWindow>(reinterpret_cast<wl_display*>(info.display),
                                                   reinterpret_cast<wl_surface*>(info.window), info.width,
                                                   info.height, info.logical_width, info.logical_height);
        default:
            fail("frame generation on Linux needs an X11 or Wayland window (window system "
                 + std::to_string(info.window_system) + ")");
    }
}

std::vector<std::string> FgWindow::instanceExtensions() {
    return {VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_XCB_SURFACE_EXTENSION_NAME, VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME};
}
