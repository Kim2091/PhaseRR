package dev.kim2091.photondlssrr.fg;

import static org.lwjgl.opengl.EXTSemaphore.*;
import static org.lwjgl.opengl.GL11C.glFlush;
import static org.lwjgl.vulkan.VK10.*;

import dev.kim2091.photondlssrr.core.Backend;
import dev.kim2091.photondlssrr.core.Platform;
import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.ngx.Ngx;
import dev.kim2091.photondlssrr.rr.CameraView;
import dev.kim2091.photondlssrr.rr.FrameRequest;
import dev.kim2091.photondlssrr.rr.RrRuntime;
import dev.kim2091.photondlssrr.vk.Barriers;
import dev.kim2091.photondlssrr.vk.SharedImage;
import dev.kim2091.photondlssrr.vk.SharedSemaphore;
import dev.kim2091.photondlssrr.vk.VkContext;

import java.nio.IntBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.lwjgl.sdl.SDLProperties;
import org.lwjgl.sdl.SDLVideo;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * DLSS Frame Generation on the render thread. While a mode other than Off runs, the mod presents through
 * the shim's Vulkan swapchain instead of SDL_GL_SwapWindow: each frame's final colour, HUD-less colour, UI
 * image and the pack's depth and motion go into one of two image sets, and the shim's present thread
 * generates and paces the frames. Any error stops frame generation and hands presentation back to GL.
 * Minecraft's classes are reached only through {@link FgHooks}, so the harness can drive this class.
 */
public final class FgRuntime {
    private static final FgRuntime INSTANCE = new FgRuntime();
    private static final String STATUS = "Frame generation";
    private final FgLatency latency = new FgLatency();
    private int lastGenerated;
    private volatile String debugLine = "off";
    private static final String INPUTS = "Frame generation inputs";
    private static final int SLOTS = 2;
    private static final int WAIT_MS = 2000;
    private static final double ANCHOR_RANGE_BLOCKS = 4096.0;
    private static final double TELEPORT_BLOCKS = 16.0;

    private volatile FgSettings settings = FgSettings.OFF;
    private volatile boolean restart;

    private FgNative fg;
    private String nativeProblem;
    private boolean started;
    private String failure;
    private int multiFrameMax;

    private long sdlWindow;
    private int surfaceWidth;
    private int surfaceHeight;
    private boolean vsync;

    private final Slot[] slots = new Slot[SLOTS];
    private FgGl gl;
    private VkContext vk;
    private int frameIndex;
    private boolean slotOpen;
    private boolean haveGuides;
    private boolean haveHudless;
    private boolean presentedThisFrame;
    private boolean resetNext = true;
    private CameraView current;
    private CameraView previous;
    private float jitterX;
    private float jitterY;
    private double[] anchor;
    private final FgNative.Frame frame = new FgNative.Frame();
    private long lastStatusNanos;
    private long lastInputsNanos;
    private long lastInputsLogNanos;
    private boolean inputsLogged;
    private long lastLogNanos;

    /** One image set and its two semaphores. */
    private static final class Slot {
        SharedSemaphore glDone;
        SharedSemaphore vkDone;
        SharedImage color;
        SharedImage hudless;
        SharedImage ui;
        SharedImage depth;
        SharedImage motion;
        /** The images the last submit handed to Vulkan; GL takes them back before writing the slot. */
        List<SharedImage> handed = List.of();

        List<SharedImage> images() {
            List<SharedImage> out = new ArrayList<>(5);
            for (SharedImage img : new SharedImage[] {color, hudless, ui, depth, motion}) {
                if (img != null) {
                    out.add(img);
                }
            }
            return out;
        }
    }

    private FgRuntime() {
    }

    public static FgRuntime get() {
        return INSTANCE;
    }

    /** The current settings; the Vulkan backend's {@link FgVkRuntime} reads them too. */
    public FgSettings settings() {
        return settings;
    }

    public void configure(FgSettings s) {
        FgSettings old = settings;
        settings = s;
        failure = null;
        FgNotice.reset();
        FgVkRuntime.get().settingsChanged();
        if (old.windowMode() != s.windowMode() && started) {
            restart = true;
        }
        if (s.mode() == FgMode.OFF) {
            RrStatus.set(STATUS, "off (config)");
        }
    }

    private boolean wanted() {
        RrSettings rr = RrRuntime.get().settings();
        return settings.mode() != FgMode.OFF && rr != null && rr.enabled() && failure == null;
    }

    // Extensions, asked for when the RR runtime creates its Vulkan instance and device.

    public List<String> instanceExtensions(Ngx ngx) {
        FgNative n = load(ngx);
        if (n == null) {
            return List.of();
        }
        try {
            return n.instanceExtensions();
        } catch (RuntimeException e) {
            RrStatus.set(STATUS, "extension query failed: " + e.getMessage());
            return List.of();
        }
    }

    public List<String> deviceExtensions(Ngx ngx, long instance, long physicalDevice) {
        FgNative n = load(ngx);
        if (n == null) {
            return List.of();
        }
        try {
            List<String> exts = n.deviceExtensions(instance, physicalDevice);
            RrStatus.set("Frame generation device extensions", String.join(", ", exts));
            return exts;
        } catch (RuntimeException e) {
            RrStatus.set(STATUS, "extension query failed: " + e.getMessage());
            return List.of();
        }
    }

    private FgNative load(Ngx ngx) {
        if (fg != null) {
            return fg;
        }
        if (ngx == null) {
            return null;
        }
        StringBuilder why = new StringBuilder();
        fg = FgNative.load(ngx.shimPath, why);
        nativeProblem = fg == null ? why.toString() : null;
        return fg;
    }

    // Hooks, all on the render thread.

    /** GlSurface.configure: the window, its size and whether it waits for vblank. */
    public void onConfigure(long window, int width, int height, boolean vsyncOn) {
        sdlWindow = window;
        surfaceWidth = width;
        surfaceHeight = height;
        vsync = vsyncOn;
        if (started) {
            try {
                // The logical size too: on Wayland a move to a monitor with another scale changes it.
                NativeWindow win = nativeWindow(window);
                fg.resize(width, height, win.logicalWidth(), win.logicalHeight(), vsyncOn);
            } catch (Throwable t) {
                fail("resize failed", t);
            }
        }
    }

    /**
     * Minecraft.run, before it polls input for the next frame: the low latency setting's frame cap (the
     * OpenGL backend has no Reflex).
     */
    public void frameStart() {
        if (!started || failure != null) {
            return;
        }
        latency.frameStart(settings.lowLatency(), latency.capInterval(sdlWindow, vsync, lastGenerated));
    }

    /** One line for the F3 screen. */
    public String debugLine() {
        return debugLine;
    }

    /** Minecraft.renderFrame, before anything of the frame: waits for a free image set. */
    public void beginFrame() {
        if (presentedThisFrame) {
            presentedThisFrame = false;
            fail("the hook around SDL_GL_SwapWindow did not run (see the mixin lines in latest.log)", null);
            return;
        }
        try {
            if (restart || (started && !wanted())) {
                restart = false;
                stop();
                if (failure == null) {
                    RrStatus.set(STATUS, settings.mode() == FgMode.OFF ? "off (config)" : "restarting");
                }
            }
            if (!wanted()) {
                return;
            }
            if (!started && !start()) {
                return;
            }
            if (slotOpen) {
                return;
            }
            Slot slot = slots[frameIndex % SLOTS];
            int r = fg.beginSlot(frameIndex % SLOTS, WAIT_MS);
            if (r == 1 && !slot.handed.isEmpty()) {
                List<SharedImage> imgs = slot.handed;
                int[] textures = new int[imgs.size()];
                int[] layouts = new int[imgs.size()];
                for (int i = 0; i < textures.length; i++) {
                    textures[i] = imgs.get(i).glTexture;
                    layouts[i] = GL_LAYOUT_SHADER_READ_ONLY_EXT;
                }
                glWaitSemaphoreEXT(slot.vkDone.gl, new int[0], textures, layouts);
            }
            slot.handed = List.of();
            slotOpen = true;
            haveGuides = false;
            haveHudless = false;
        } catch (Throwable t) {
            fail("the present thread stopped", t);
        }
    }

    /** RrRuntime.runFrame, after RR wrote its output: the pack's guide buffer is this frame's. */
    public void onRrFrame(FrameRequest req, float jx, float jy) {
        if (!started || !slotOpen || req.view() == null) {
            return;
        }
        try {
            Slot slot = slots[frameIndex % SLOTS];
            int w = req.renderWidth();
            int h = req.renderHeight();
            slot.depth = ensure(slot.depth, "fg-depth", SharedImage.Format.R32F, w, h);
            slot.motion = ensure(slot.motion, "fg-motion", SharedImage.Format.RG16F, w, h);
            float[] p = req.view().projection();
            FgSettings s = settings;
            gl.guides(req.motionDepthBuffer(), slot.depth, slot.motion, p[10], p[14], s.invertMotionX() ? -1f : 1f,
                s.invertMotionY() ? 1f : -1f);
            current = req.view();
            // What resets RR's history (a new pipeline, another dimension, a new render size) is a scene
            // change for DLSS-G too.
            if (req.reset()) {
                resetNext = true;
            }
            jitterX = jx;
            jitterY = jy;
            haveGuides = true;
        } catch (Throwable t) {
            fail("the guide pass failed", t);
        }
    }

    /** Just before the GUI is drawn: texture holds the frame without HUD. */
    public void captureHudless(int texture, int w, int h) {
        if (!started || !slotOpen || !settings.uiRecomposition()) {
            return;
        }
        try {
            Slot slot = slots[frameIndex % SLOTS];
            slot.hudless = ensure(slot.hudless, "fg-hudless", SharedImage.Format.RGBA8, w, h);
            gl.copyUpright(texture, slot.hudless);
            haveHudless = true;
        } catch (Throwable t) {
            fail("the HUD-less copy failed", t);
        }
    }

    /**
     * Hands the finished frame (texture, w x h, with the GUI) to the present thread. gameFrame is false for
     * menus and frames without a level; those pass through. Returns true when the mod presents the frame,
     * so the GL blit and swap are skipped.
     */
    public boolean submitFrame(int texture, int w, int h, boolean gameFrame) {
        if (!started || !slotOpen) {
            return false;
        }
        try {
            Slot slot = slots[frameIndex % SLOTS];
            slot.color = ensure(slot.color, "fg-color", SharedImage.Format.RGBA8, w, h);
            gl.copyUpright(texture, slot.color);
            boolean hud = haveHudless && slot.hudless != null && slot.hudless.width == w && slot.hudless.height == h;
            if (hud) {
                slot.ui = ensure(slot.ui, "fg-ui", SharedImage.Format.RGBA8, w, h);
                gl.ui(slot.color, slot.hudless, slot.ui);
            }

            FgSettings s = settings;
            boolean game = gameFrame;
            int generated = Math.min(s.mode().generated, multiFrameMax);
            boolean guides = haveGuides && slot.depth != null && current != null;
            if (!game || !guides) {
                generated = 0;
            }
            FgNative.Frame f = frame;
            f.color = slot.color;
            f.hudless = hud ? slot.hudless : null;
            f.ui = hud ? slot.ui : null;
            f.depth = generated > 0 ? slot.depth : null;
            f.motion = generated > 0 ? slot.motion : null;
            f.glDone = slot.glDone.vk;
            f.vkDone = slot.vkDone.vk;
            f.slot = frameIndex % SLOTS;
            f.multiFrameCount = generated;
            f.depthInverted = false;
            if (generated > 0) {
                boolean reset = resetNext || previous == null;
                if (anchor == null || distance(anchor, current) > ANCHOR_RANGE_BLOCKS) {
                    anchor = new double[] {current.x(), current.y(), current.z()};
                    reset = true;
                }
                if (previous != null && Math.sqrt(sq(current.x() - previous.x()) + sq(current.y() - previous.y())
                    + sq(current.z() - previous.z())) > TELEPORT_BLOCKS) {
                    reset = true;
                }
                FgMatrices.fill(f, current, previous == null ? current : previous, anchor, s.flipClipY());
                f.reset = reset;
                FgMatrices.fillMotion(f, s, slot.motion.width, slot.motion.height, jitterX, jitterY);
                describeInputs(s, slot, f, w, h);
            } else {
                f.reset = true;
            }

            // Debug view: one of DLSS-G's inputs replaces the frame, which then passes through.
            if (game && showView(s.debug().view(), slot, hud, guides)) {
                generated = 0;
                f.depth = null;
                f.motion = null;
                f.multiFrameCount = 0;
                f.reset = true;
            }

            List<SharedImage> imgs = new ArrayList<>(5);
            for (SharedImage img : new SharedImage[] {f.color, f.hudless, f.ui, f.depth, f.motion}) {
                if (img != null) {
                    imgs.add(img);
                }
            }
            int[] textures = new int[imgs.size()];
            int[] layouts = new int[imgs.size()];
            for (int i = 0; i < textures.length; i++) {
                textures[i] = imgs.get(i).glTexture;
                layouts[i] = GL_LAYOUT_SHADER_READ_ONLY_EXT;
            }
            glSignalSemaphoreEXT(slot.glDone.gl, new int[0], textures, layouts);
            glFlush();
            latency.beforeHandOff();
            fg.submit(f);
            latency.handedOff();
            lastGenerated = generated;
            slot.handed = imgs;
            frameIndex++;
            slotOpen = false;
            presentedThisFrame = true;
            resetNext = generated == 0;
            previous = guides ? current : null;
            current = null;
            report(generated);
            return true;
        } catch (Throwable t) {
            fail("handing the frame to the present thread failed", t);
            return false;
        }
    }

    /** Draws the debug view over the slot's colour image. Returns false when the view's input is missing. */
    private boolean showView(FgDebug.View view, Slot slot, boolean hud, boolean guides) {
        switch (view) {
            case MOTION, DEPTH -> {
                if (!guides || slot.motion == null) {
                    return false;
                }
                float[] p = current.projection();
                gl.viewGuides(slot.depth, slot.motion, slot.color, view == FgDebug.View.DEPTH,
                    p[14] / (p[10] - 1.0f));
                return true;
            }
            case UI, HUDLESS -> {
                if (!hud) {
                    return false;
                }
                gl.copy(view == FgDebug.View.UI ? slot.ui : slot.hudless, slot.color);
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    /**
     * The "Frame generation inputs" status line, once a second: what DLSS-G is handed, and with the input
     * check on, how well the motion image agrees with the camera matrices.
     */
    private void describeInputs(FgSettings s, Slot slot, FgNative.Frame f, int w, int h) {
        long now = System.nanoTime();
        if (now - lastInputsNanos < 1_000_000_000L) {
            return;
        }
        lastInputsNanos = now;
        int mw = slot.motion.width;
        int mh = slot.motion.height;
        StringBuilder text = new StringBuilder(String.format(Locale.ROOT,
            "depth and motion %dx%d for %dx%d, mvecScale %s, jitter %+.2f %+.2f px, near %.3f far %.0f, "
                + "FOV %.1f deg, aspect %.3f (window %.3f)%s",
            mw, mh, w, h, s.debug().normalizedMotionScale() ? "1 / size (debug)" : "1 (pixels)", f.jitterX,
            f.jitterY, f.near, f.far, Math.toDegrees(f.fov), f.aspect, w / (double) h, f.reset ? ", reset" : ""));
        boolean check = s.debug().checkInputs();
        if (check) {
            // An 8 x 8 grid of texels, read back as DLSS-G gets them.
            int n = 64;
            int[] xs = new int[n];
            int[] ys = new int[n];
            for (int i = 0; i < n; i++) {
                xs[i] = Math.min(mw - 1, (int) ((i % 8 + 0.5) * mw / 8.0));
                ys[i] = Math.min(mh - 1, (int) ((i / 8 + 0.5) * mh / 8.0));
            }
            float[] depth = new float[n];
            float[] motion = new float[2 * n];
            gl.sample(slot.depth, slot.motion, xs, ys, depth, motion);
            text.append("; ").append(FgInputs.check(f.clipToPrevClip, mw, mh, xs, ys, depth, motion).describe());
        }
        RrStatus.setQuiet(INPUTS, text.toString());
        if (!inputsLogged || (check && now - lastInputsLogNanos >= 10_000_000_000L)) {
            inputsLogged = true;
            lastInputsLogNanos = now;
            RrLog.info(INPUTS + ": " + text);
        }
    }

    /** GlSurface.present: true when this frame went to the mod's swapchain, so SDL must not swap. */
    public boolean skipSwap() {
        boolean skip = presentedThisFrame;
        presentedThisFrame = false;
        return skip;
    }

    private SharedImage ensure(SharedImage img, String name, SharedImage.Format format, int w, int h) {
        if (img != null && img.width == w && img.height == h) {
            return img;
        }
        if (img != null) {
            img.close();
        }
        SharedImage created = new SharedImage(vk, name, format, w, h);
        VkCommandBuffer cmd = vk.begin();
        Barriers.apply(cmd, Barriers.release(created, VK_IMAGE_LAYOUT_UNDEFINED,
            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, vk.queueFamily()));
        vk.submitAndWait(VK_NULL_HANDLE, VK_NULL_HANDLE);
        return created;
    }

    private boolean start() {
        if (Backend.isVulkan()) {
            // FgHooks hands Vulkan-backend frames to FgVkRuntime; this class is the OpenGL path only.
            return false;
        }
        RrRuntime rr = RrRuntime.get();
        VkContext ctx = rr.readyContext();
        if (ctx == null) {
            RrStatus.setIfChanged(STATUS, "waiting: starts once DLSS-RR runs (Vulkan device and NGX)");
            FgNotice.waiting("waiting: starts once DLSS-RR runs (shaderpack with DLSS-RR, in a world)");
            return false;
        }
        FgNative n = load(rr.shim());
        if (n == null) {
            failure = "shim: " + nativeProblem;
            RrStatus.set(STATUS, "FAIL: " + failure);
            FgNotice.problem(failure);
            return false;
        }
        if (sdlWindow == 0 || surfaceWidth <= 0 || surfaceHeight <= 0) {
            RrStatus.setIfChanged(STATUS, "waiting for the window");
            return false;
        }
        if (ctx.queueCount() < 2) {
            failure = "the Vulkan queue family has one queue; frame generation needs a second one";
            RrStatus.set(STATUS, "FAIL: " + failure);
            FgNotice.problem(failure);
            return false;
        }
        if (Ngx.findNvidiaLibrary(rr.settings().dllDir(), FgNative.FG_DLL_NAME) == null) {
            failure = FgNative.FG_DLL_NAME + " is missing from " + rr.settings().dllDir().toAbsolutePath();
            RrStatus.set(STATUS, "FAIL: " + failure);
            FgNotice.problem(failure);
            return false;
        }
        try {
            FgNative.Capability cap = n.query();
            RrStatus.set("Frame generation support", String.format(Locale.ROOT,
                "DLSS-G available=%s, MultiFrameCountMax=%d (%s), needs updated driver=%s, feature init result 0x%x",
                cap.available(), cap.multiFrameCountMax(), maxText(cap.multiFrameCountMax()),
                cap.needsUpdatedDriver(), cap.featureInitResult()));
            if (!cap.available()) {
                failure = "NGX reports DLSS-G as unavailable (see Frame generation support)";
                RrStatus.set(STATUS, "FAIL: " + failure);
                FgNotice.problem(failure);
                return false;
            }
            multiFrameMax = Math.max(1, cap.multiFrameCountMax());
            NativeWindow win = nativeWindow(sdlWindow);
            if (win.problem() != null) {
                failure = win.problem();
                RrStatus.set(STATUS, "FAIL: " + failure);
                FgNotice.problem(failure);
                return false;
            }
            vk = ctx;
            gl = new FgGl();
            for (int i = 0; i < SLOTS; i++) {
                Slot s = new Slot();
                s.glDone = new SharedSemaphore(ctx);
                s.vkDone = new SharedSemaphore(ctx);
                slots[i] = s;
            }
            n.start(new FgNative.StartInfo(ctx.instance().address(), ctx.physicalDevice().address(),
                ctx.device().address(), ctx.vkGetInstanceProcAddr(), ctx.vkGetDeviceProcAddr(), win.window(),
                ctx.queueFamily(), 1, surfaceWidth, surfaceHeight, vsync, settings.windowMode(),
                ctx.timestampPeriodNs(), ctx.timestampValidBits(), win.display(), win.system(), win.logicalWidth(),
                win.logicalHeight()));
            started = true;
            latency.attach(n, false, "the OpenGL backend has no Reflex; it runs on the Vulkan backend");
            lastGenerated = 0;
            inputsLogged = false;
            frameIndex = 0;
            slotOpen = false;
            resetNext = true;
            previous = null;
            anchor = null;
            String note = n.lastError();
            if (n.abi() == FgNative.LEGACY_GL_ABI_VERSION) {
                // 0.9.0's shim: same structs, but DLSS-G is created without its internal size.
                String legacy = "older shim (frame generation ABI " + n.abi() + "): DLSS-G is created without the"
                    + " size of its depth and motion, so generated frames may smear; install the shim from the"
                    + " same build as the jar";
                RrLog.warn("Frame generation: " + legacy);
                note = note.isEmpty() ? legacy : note + "; " + legacy;
            }
            RrLog.info("Frame generation started: " + modeText(settings.mode()) + ", swapchain " + surfaceWidth + "x"
                + surfaceHeight + (note.isEmpty() ? "" : " (" + note + ")"));
            RrStatus.set(STATUS, "started" + (note.isEmpty() ? "" : " (" + note + ")"));
            FgNotice.running();
            return true;
        } catch (Throwable t) {
            fail("start failed", t);
            return false;
        }
    }

    /** The window handles the shim presents into, or problem when SDL has none it can use. */
    record NativeWindow(int system, long window, long display, int logicalWidth, int logicalHeight,
                                String problem) {
    }

    static NativeWindow nativeWindow(long sdlWindow) {
        int props = SDLVideo.SDL_GetWindowProperties(sdlWindow);
        int lw = 0;
        int lh = 0;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer w = stack.mallocInt(1);
            IntBuffer h = stack.mallocInt(1);
            if (SDLVideo.SDL_GetWindowSize(sdlWindow, w, h)) {
                lw = w.get(0);
                lh = h.get(0);
            }
        }
        if (Platform.WINDOWS) {
            long hwnd = SDLProperties.SDL_GetPointerProperty(props, SDLVideo.SDL_PROP_WINDOW_WIN32_HWND_POINTER, 0L);
            return new NativeWindow(FgNative.WINDOW_SYSTEM_WIN32, hwnd, 0L, lw, lh,
                hwnd == 0 ? "SDL gave no Win32 window handle" : null);
        }
        String driver = String.valueOf(SDLVideo.SDL_GetCurrentVideoDriver());
        if (driver.equals("wayland")) {
            long display = SDLProperties.SDL_GetPointerProperty(props,
                SDLVideo.SDL_PROP_WINDOW_WAYLAND_DISPLAY_POINTER, 0L);
            long surface = SDLProperties.SDL_GetPointerProperty(props,
                SDLVideo.SDL_PROP_WINDOW_WAYLAND_SURFACE_POINTER, 0L);
            return new NativeWindow(FgNative.WINDOW_SYSTEM_WAYLAND, surface, display, lw, lh,
                display == 0 || surface == 0 ? "SDL gave no Wayland display or surface" : null);
        }
        if (driver.equals("x11")) {
            long xid = SDLProperties.SDL_GetNumberProperty(props, SDLVideo.SDL_PROP_WINDOW_X11_WINDOW_NUMBER, 0L);
            return new NativeWindow(FgNative.WINDOW_SYSTEM_X11, xid, 0L, lw, lh,
                xid == 0 ? "SDL gave no X11 window" : null);
        }
        return new NativeWindow(-1, 0L, 0L, lw, lh,
            "frame generation needs SDL's x11 or wayland video driver, not " + driver);
    }

    private static String maxText(int max) {
        return max >= 3 ? "2x, 3x and 4x" : max == 2 ? "2x and 3x" : "2x only";
    }

    /** The configured mode, and the mode that runs when the GPU's MultiFrameCountMax is lower. */
    private String modeText(FgMode mode) {
        if (mode.generated > multiFrameMax) {
            return mode + " (runs as " + (multiFrameMax + 1) + "x, the GPU's maximum)";
        }
        return mode.toString();
    }

    private void report(int generated) {
        long now = System.nanoTime();
        if (now - lastStatusNanos < 1_000_000_000L) {
            return;
        }
        lastStatusNanos = now;
        double[] st = fg.stats();
        String mode = presentMode((int) st[9]);
        String text = String.format(Locale.ROOT,
            "%s: presented %.1f fps (real %.1f, generated %.1f), interval %.2f ms +- %.2f, DLSS-G GPU %.2f ms, "
                + "ready %.1f ms after submit (queued %.1f), %d generated per real frame%s, dropped late %d, dropped by DLSS-G %d, "
                + "%s on the %s window, max %s",
            modeText(settings.mode()), st[0], st[1], st[2], st[3], st[4], st[5], st[11], st[12], (int) st[8],
            generated == 0 ? " (passing through: menu, no RR guides or Present only)" : "", (long) st[6],
            (long) st[10], mode, st[7] != 0 ? "child" : "game", maxText(multiFrameMax));
        RrStatus.setQuiet(STATUS, text);
        String lat = latency.describe(settings.lowLatency(), st, vsync);
        RrStatus.setQuiet(FgVkRuntime.LATENCY_STATUS, lat);
        debugLine = String.format(Locale.ROOT, "%s %.0f fps (real %.0f), %s", settings.mode(), st[0], st[1],
            latency.shortText(settings.lowLatency(), st));
        if (now - lastLogNanos >= 10_000_000_000L) {
            lastLogNanos = now;
            RrLog.info(STATUS + ": " + text);
            RrLog.info(FgVkRuntime.LATENCY_STATUS + ": " + lat);
        }
    }

    private static String presentMode(int m) {
        return switch (m) {
            case 0 -> "IMMEDIATE";
            case 1 -> "MAILBOX";
            case 2 -> "FIFO";
            case 3 -> "FIFO_RELAXED";
            default -> "mode " + m;
        };
    }

    private void fail(String what, Throwable t) {
        String detail = t == null ? "" : ": " + t.getMessage();
        if (t != null) {
            RrLog.error("Frame generation stopped: " + what, t);
        } else {
            RrLog.error("Frame generation stopped: " + what);
        }
        failure = what + detail;
        stop();
        RrStatus.set(STATUS, "FAIL (press Save in the config screen to retry): " + failure);
        FgNotice.problem(failure);
    }

    /** Stops the present thread and frees everything; GL presents again from the next frame. */
    public void stop() {
        if (started) {
            try {
                if (!fg.flush(WAIT_MS)) {
                    RrLog.warn("Frame generation: " + fg.lastError());
                }
            } catch (Throwable t) {
                RrLog.warn("Frame generation flush failed: " + t);
            }
            try {
                fg.stop();
            } catch (Throwable t) {
                RrLog.warn("Frame generation stop failed: " + t);
            }
            started = false;
        }
        latency.detach();
        debugLine = "off";
        if (vk != null) {
            vk.waitIdle();
        }
        for (int i = 0; i < SLOTS; i++) {
            Slot s = slots[i];
            if (s == null) {
                continue;
            }
            for (SharedImage img : s.images()) {
                try {
                    img.close();
                } catch (Throwable ignored) {
                }
            }
            try {
                s.glDone.close();
                s.vkDone.close();
            } catch (Throwable ignored) {
            }
            slots[i] = null;
        }
        if (gl != null) {
            try {
                gl.close();
            } catch (Throwable ignored) {
            }
            gl = null;
        }
        vk = null;
        slotOpen = false;
        presentedThisFrame = false;
        previous = null;
        current = null;
    }

    /** Called when the RR runtime tears its Vulkan device down. */
    public void shutdown() {
        stop();
        fg = null;
        nativeProblem = null;
    }

    private static double distance(double[] a, CameraView v) {
        return Math.sqrt(sq(v.x() - a[0]) + sq(v.y() - a[1]) + sq(v.z() - a[2]));
    }

    private static double sq(double d) {
        return d * d;
    }
}
