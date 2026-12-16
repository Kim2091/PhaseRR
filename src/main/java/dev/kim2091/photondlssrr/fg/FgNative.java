package dev.kim2091.photondlssrr.fg;

import static java.lang.foreign.ValueLayout.*;

import dev.kim2091.photondlssrr.ngx.Ngx;
import dev.kim2091.photondlssrr.vk.SharedImage;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** FFM bindings to the frame generation half of the shim (fg_shim.h). */
public final class FgNative {
    /**
     * The shim's frame generation ABI this jar is built for (fg_shim.h FG_SHIM_ABI_VERSION). 4: the
     * fg_start_info flags (FG_START_NATIVE_IMAGES) and DLSS-G created with its internal (render) size. 5: low
     * latency (FG_START_LOW_LATENCY, fg_latency_*: NVIDIA Reflex through VK_NV_low_latency2) and a 14th
     * fg_stats value.
     */
    public static final int ABI_VERSION = 5;
    /**
     * The ABI before low latency. Same structs and functions as {@link #ABI_VERSION} without fg_latency_*;
     * both backends run on it, without Reflex (the frame cap of the low latency setting still applies).
     */
    public static final int PRE_LATENCY_ABI_VERSION = 4;
    /**
     * The released ABI the OpenGL path still runs on: 0.9.0's shim (ABI 2) has the same fg_start_info and
     * fg_frame layout, and the OpenGL path leaves flags 0. That shim creates DLSS-G without its internal size,
     * so the OpenGL path warns. ABI 3 was only used by unreleased test builds, for two different changes, and
     * is refused. The Vulkan backend needs {@link #ABI_VERSION}.
     */
    public static final int LEGACY_GL_ABI_VERSION = 2;

    /** fg_start_flags in fg_shim.h. */
    public static final int START_NATIVE_IMAGES = 1;
    /** The device has VK_NV_low_latency2 and VK_KHR_present_id: Reflex on the shim's swapchain (ABI 5). */
    public static final int START_LOW_LATENCY = 2;
    /** With START_LOW_LATENCY: the device has the presentId feature; the real frame's present gets its id. */
    public static final int START_PRESENT_ID = 4;

    /** fg_latency_marker_kind in fg_shim.h (VkLatencyMarkerNV). */
    public static final int MARKER_SIMULATION_START = 0;
    public static final int MARKER_SIMULATION_END = 1;
    public static final int MARKER_RENDERSUBMIT_START = 2;
    public static final int MARKER_RENDERSUBMIT_END = 3;
    public static final int MARKER_PRESENT_START = 4;
    public static final int MARKER_PRESENT_END = 5;
    public static final int MARKER_INPUT_SAMPLE = 6;
    /** fg_stats' value count (ABI 5; ABI 4 and 2 fill 13). */
    public static final int STATS = 14;
    /** fg_latency_stats' value count. */
    public static final int LATENCY_STATS = 12;
    public static final String FG_DLL_NAME = dev.kim2091.photondlssrr.core.Platform.WINDOWS ? "nvngx_dlssg.dll"
        : "libnvidia-ngx-dlssg.so.*";

    static final int START_INFO_SIZE = 104;

    /** fg_window_system in fg_shim.h. */
    public static final int WINDOW_SYSTEM_WIN32 = 0;
    public static final int WINDOW_SYSTEM_X11 = 1;
    public static final int WINDOW_SYSTEM_WAYLAND = 2;
    static final int FRAME_SIZE = 528;
    static final int IMAGE_SIZE = 32;

    private final Arena arena = Arena.ofShared();
    private final MethodHandle abiVersion;
    private final MethodHandle instanceExtensions;
    private final MethodHandle deviceExtensions;
    private final MethodHandle query;
    private final MethodHandle start;
    private final MethodHandle resize;
    private final MethodHandle beginSlot;
    private final MethodHandle submit;
    private final MethodHandle flush;
    private final MethodHandle stop;
    private final MethodHandle stats;
    private final MethodHandle lastError;
    // ABI 5 only; null on older shims.
    private MethodHandle latencyMode;
    private MethodHandle latencySleep;
    private MethodHandle latencyMarker;
    private MethodHandle latencyStats;
    private final MemorySegment latencyOut = arena.allocate(8L * LATENCY_STATS, 8);
    private final MemorySegment frame = arena.allocate(FRAME_SIZE, 8);
    private int abi;

    private FgNative(Path shim) {
        Linker linker = Linker.nativeLinker();
        SymbolLookup lib = SymbolLookup.libraryLookup(shim, arena);
        abiVersion = bind(linker, lib, "fg_abi_version", FunctionDescriptor.of(JAVA_INT));
        instanceExtensions = bind(linker, lib, "fg_instance_extensions",
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        deviceExtensions = bind(linker, lib, "fg_device_extensions",
            FunctionDescriptor.of(JAVA_INT, JAVA_LONG, JAVA_LONG, ADDRESS, JAVA_INT));
        query = bind(linker, lib, "fg_query", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, ADDRESS));
        start = bind(linker, lib, "fg_start", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        resize = bind(linker, lib, "fg_resize",
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
        beginSlot = bind(linker, lib, "fg_begin_slot", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT));
        submit = bind(linker, lib, "fg_submit", FunctionDescriptor.of(JAVA_INT, ADDRESS));
        flush = bind(linker, lib, "fg_flush", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
        stop = bind(linker, lib, "fg_stop", FunctionDescriptor.ofVoid());
        stats = bind(linker, lib, "fg_stats", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        lastError = bind(linker, lib, "fg_last_error", FunctionDescriptor.of(ADDRESS));
        if (lib.find("fg_latency_mode").isPresent()) {
            latencyMode = bind(linker, lib, "fg_latency_mode", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT));
            latencySleep = bind(linker, lib, "fg_latency_sleep", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
            latencyMarker = bind(linker, lib, "fg_latency_marker",
                FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_LONG));
            latencyStats = bind(linker, lib, "fg_latency_stats", FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT));
        }
    }

    private static MethodHandle bind(Linker linker, SymbolLookup lib, String name, FunctionDescriptor fd) {
        MemorySegment sym = lib.find(name).orElseThrow(() -> new IllegalStateException("the shim has no " + name));
        return linker.downcallHandle(sym, fd);
    }

    /** Binds the frame generation functions of an already loaded shim, or returns null with the reason. */
    public static FgNative load(Path shim, StringBuilder reasonOut) {
        try {
            FgNative fg = new FgNative(shim);
            int abi = fg.abiVersion();
            fg.abi = abi;
            if (abi != ABI_VERSION && abi != PRE_LATENCY_ABI_VERSION && abi != LEGACY_GL_ABI_VERSION) {
                reasonOut.append("the shim's frame generation ABI is ").append(abi).append(", this PhaseRR needs ")
                    .append(ABI_VERSION).append(" (or ").append(PRE_LATENCY_ABI_VERSION).append(" without Reflex, or ")
                    .append(LEGACY_GL_ABI_VERSION)
                    .append(" on the OpenGL backend): install the shim (librr_shim.so / rr_shim.dll) from the same")
                    .append(" build as the jar");
                return null;
            }
            return fg;
        } catch (Throwable t) {
            reasonOut.append("the shim has no frame generation functions (rebuild it): ").append(t.getMessage());
            return null;
        }
    }

    /** Whether the shim has the low latency functions (ABI 5). */
    public boolean hasLatency() {
        return abi >= ABI_VERSION && latencyMode != null;
    }

    /**
     * The ABI the loaded shim reports: {@link #ABI_VERSION}, {@link #PRE_LATENCY_ABI_VERSION} or
     * {@link #LEGACY_GL_ABI_VERSION}.
     */
    public int abi() {
        return abi;
    }

    public int abiVersion() {
        try {
            return (int) abiVersion.invokeExact();
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public List<String> instanceExtensions() {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment buf = a.allocate(8192);
            int n = (int) instanceExtensions.invokeExact(buf, 8192);
            if (n < 0) {
                throw new IllegalStateException(lastError());
            }
            return split(buf.getString(0));
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public List<String> deviceExtensions(long instance, long physicalDevice) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment buf = a.allocate(8192);
            int n = (int) deviceExtensions.invokeExact(instance, physicalDevice, buf, 8192);
            if (n < 0) {
                throw new IllegalStateException(lastError());
            }
            return split(buf.getString(0));
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public record Capability(boolean available, int multiFrameCountMax, boolean needsUpdatedDriver,
                             int featureInitResult) {
    }

    public Capability query() {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment p = a.allocate(16);
            int ok = (int) query.invokeExact(p.asSlice(0), p.asSlice(4), p.asSlice(8), p.asSlice(12));
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
            return new Capability(p.get(JAVA_INT, 0) != 0, p.get(JAVA_INT, 4), p.get(JAVA_INT, 8) != 0,
                p.get(JAVA_INT, 12));
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /**
     * window is the HWND, X11 window id or wl_surface pointer, display the wl_display pointer on Wayland
     * (else 0), windowSystem one of the WINDOW_SYSTEM_ constants.
     */
    public record StartInfo(long instance, long physicalDevice, long device, long gipa, long gdpa, long window,
                            int queueFamily, int queueIndex, int width, int height, boolean vsync, int windowMode,
                            float timestampPeriodNs, int timestampValidBits, long display, int windowSystem,
                            int logicalWidth, int logicalHeight, int flags) {
        /** Without flags, as the OpenGL path starts it. */
        public StartInfo(long instance, long physicalDevice, long device, long gipa, long gdpa, long window,
                         int queueFamily, int queueIndex, int width, int height, boolean vsync, int windowMode,
                         float timestampPeriodNs, int timestampValidBits, long display, int windowSystem,
                         int logicalWidth, int logicalHeight) {
            this(instance, physicalDevice, device, gipa, gdpa, window, queueFamily, queueIndex, width, height, vsync,
                windowMode, timestampPeriodNs, timestampValidBits, display, windowSystem, logicalWidth, logicalHeight, 0);
        }
    }

    public void start(StartInfo s) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment m = a.allocate(START_INFO_SIZE, 8);
            m.set(JAVA_LONG, 0, s.instance());
            m.set(JAVA_LONG, 8, s.physicalDevice());
            m.set(JAVA_LONG, 16, s.device());
            m.set(JAVA_LONG, 24, s.gipa());
            m.set(JAVA_LONG, 32, s.gdpa());
            m.set(JAVA_LONG, 40, s.window());
            m.set(JAVA_INT, 48, s.queueFamily());
            m.set(JAVA_INT, 52, s.queueIndex());
            m.set(JAVA_INT, 56, s.width());
            m.set(JAVA_INT, 60, s.height());
            m.set(JAVA_INT, 64, s.vsync() ? 1 : 0);
            m.set(JAVA_INT, 68, s.windowMode());
            m.set(JAVA_FLOAT, 72, s.timestampPeriodNs());
            m.set(JAVA_INT, 76, s.timestampValidBits());
            m.set(JAVA_LONG, 80, s.display());
            m.set(JAVA_INT, 88, s.windowSystem());
            m.set(JAVA_INT, 92, s.logicalWidth());
            m.set(JAVA_INT, 96, s.logicalHeight());
            m.set(JAVA_INT, 100, s.flags());
            int ok = (int) start.invokeExact(m);
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** width x height in pixels; logicalWidth x logicalHeight in window coordinates, 0 when unknown. */
    public void resize(int width, int height, int logicalWidth, int logicalHeight, boolean vsync) {
        try {
            int ok = (int) resize.invokeExact(width, height, logicalWidth, logicalHeight, vsync ? 1 : 0);
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** Returns 1 when GL must wait on the slot's semaphore, 2 when it must not; throws on failure. */
    public int beginSlot(int slot, int timeoutMs) {
        try {
            int r = (int) beginSlot.invokeExact(slot, timeoutMs);
            if (r == 0) {
                throw new IllegalStateException(lastError());
            }
            return r;
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** The frame the next {@link #submit} sends. Only the render thread touches it. */
    public static final class Frame {
        public SharedImage color, hudless, ui, depth, motion;
        public long glDone, vkDone;
        public int slot, multiFrameCount;
        public boolean reset, depthInverted;
        public float jitterX, jitterY, mvecScaleX, mvecScaleY;
        public float near, far, fov, aspect;
        public final float[] pos = new float[3], up = new float[3], right = new float[3], fwd = new float[3];
        public final float[] viewToClip = new float[16], clipToView = new float[16];
        public final float[] clipToPrevClip = new float[16], prevClipToClip = new float[16];
        /**
         * Vulkan backend: colour, HUD-less, UI, depth and motion as images on Minecraft's device (entries may be
         * null). When set, these are sent instead of the SharedImage fields.
         */
        public Ngx.Image[] nativeImages;
    }

    public void submit(Frame f) {
        MemorySegment s = frame;
        s.fill((byte) 0);
        Ngx.Image[] imgs = f.nativeImages != null ? f.nativeImages
            : new Ngx.Image[] {f.color, f.hudless, f.ui, f.depth, f.motion};
        for (int i = 0; i < 5; i++) {
            putImage(s, (long) i * IMAGE_SIZE, i < imgs.length ? imgs[i] : null);
        }
        s.set(JAVA_LONG, 160, f.glDone);
        s.set(JAVA_LONG, 168, f.vkDone);
        s.set(JAVA_INT, 176, f.slot);
        s.set(JAVA_INT, 180, f.multiFrameCount);
        s.set(JAVA_INT, 184, f.reset ? 1 : 0);
        s.set(JAVA_INT, 188, f.depthInverted ? 1 : 0);
        s.set(JAVA_FLOAT, 192, f.jitterX);
        s.set(JAVA_FLOAT, 196, f.jitterY);
        s.set(JAVA_FLOAT, 200, f.mvecScaleX);
        s.set(JAVA_FLOAT, 204, f.mvecScaleY);
        s.set(JAVA_FLOAT, 208, f.near);
        s.set(JAVA_FLOAT, 212, f.far);
        s.set(JAVA_FLOAT, 216, f.fov);
        s.set(JAVA_FLOAT, 220, f.aspect);
        putFloats(s, 224, f.pos);
        putFloats(s, 236, f.up);
        putFloats(s, 248, f.right);
        putFloats(s, 260, f.fwd);
        putFloats(s, 272, f.viewToClip);
        putFloats(s, 336, f.clipToView);
        putFloats(s, 400, f.clipToPrevClip);
        putFloats(s, 464, f.prevClipToClip);
        try {
            int ok = (int) submit.invokeExact(s);
            if (ok == 0) {
                throw new IllegalStateException(lastError());
            }
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public boolean flush(int timeoutMs) {
        try {
            return (int) flush.invokeExact(timeoutMs) != 0;
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public void stop() {
        try {
            stop.invokeExact();
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** See fg_stats in fg_shim.h for the order; {@link #STATS} values, those an older shim lacks are 0. */
    public double[] stats() {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment out = a.allocate(8L * STATS, 8);
            int n = (int) stats.invokeExact(out, STATS);
            double[] v = new double[STATS];
            for (int i = 0; i < n; i++) {
                v[i] = out.getAtIndex(JAVA_DOUBLE, i);
            }
            return v;
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** fg_latency_mode; false (with {@link #lastError()}) when low latency is unavailable. */
    public boolean latencyMode(int mode, int minIntervalUs) {
        try {
            return latencyMode != null && (int) latencyMode.invokeExact(mode, minIntervalUs) != 0;
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** fg_latency_sleep: the Reflex sleep at the start of a frame. */
    public boolean latencySleep(int timeoutMs) {
        try {
            return latencySleep != null && (int) latencySleep.invokeExact(timeoutMs) != 0;
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** fg_latency_marker; one of the MARKER_ constants. */
    public boolean latencyMarker(int marker, long frameId) {
        try {
            return latencyMarker != null && (int) latencyMarker.invokeExact(marker, frameId) != 0;
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    /** fg_latency_stats, {@link #LATENCY_STATS} values (all 0 on an older shim). See fg_shim.h for the order. */
    public double[] latencyStats() {
        double[] v = new double[LATENCY_STATS];
        if (latencyStats == null) {
            return v;
        }
        try {
            int n = (int) latencyStats.invokeExact(latencyOut, LATENCY_STATS);
            for (int i = 0; i < n; i++) {
                v[i] = latencyOut.getAtIndex(JAVA_DOUBLE, i);
            }
            return v;
        } catch (Throwable t) {
            throw wrap(t);
        }
    }

    public String lastError() {
        try {
            MemorySegment p = (MemorySegment) lastError.invokeExact();
            return p.reinterpret(4096).getString(0);
        } catch (Throwable t) {
            return "fg_last_error failed: " + t;
        }
    }

    private static void putImage(MemorySegment s, long base, Ngx.Image img) {
        if (img != null) {
            s.set(JAVA_LONG, base, img.vkImage());
            s.set(JAVA_LONG, base + 8, img.vkView());
            s.set(JAVA_INT, base + 16, img.vkFormat());
            s.set(JAVA_INT, base + 20, img.imageWidth());
            s.set(JAVA_INT, base + 24, img.imageHeight());
        }
    }

    private static void putFloats(MemorySegment s, long base, float[] v) {
        for (int i = 0; i < v.length; i++) {
            s.set(JAVA_FLOAT, base + 4L * i, v[i]);
        }
    }

    private static List<String> split(String joined) {
        List<String> out = new ArrayList<>();
        for (String s : joined.split("\n")) {
            if (!s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    private static RuntimeException wrap(Throwable t) {
        return t instanceof RuntimeException r ? r : new IllegalStateException(t);
    }
}
