package dev.kim2091.photondlssrr.fg;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

import dev.kim2091.photondlssrr.core.RrLog;
import dev.kim2091.photondlssrr.core.RrSettings;
import dev.kim2091.photondlssrr.core.RrStatus;
import dev.kim2091.photondlssrr.ngx.Ngx;
import dev.kim2091.photondlssrr.rr.CameraView;
import dev.kim2091.photondlssrr.rr.RrRuntime;
import dev.kim2091.photondlssrr.vkrr.DeviceImage;
import dev.kim2091.photondlssrr.vkrr.VkNgxBoot;
import dev.kim2091.photondlssrr.vkrr.VkRrDevice;
import dev.kim2091.photondlssrr.vkrr.VkRrRuntime;

import java.nio.LongBuffer;
import java.util.Locale;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * DLSS Frame Generation on Minecraft's Vulkan backend (Iris 1.12). The design is the OpenGL path's
 * ({@link FgRuntime}): the shim's present thread owns a swapchain of its own and paces real and generated
 * frames on a queue of its own. What differs:
 * <ul>
 * <li>Device and queue: everything lives on Minecraft's own VkDevice, the one NGX already runs DLSS-RR on.
 * The present thread uses an extra queue in Minecraft's graphics family that {@link FgVkQueue} reserved at
 * device creation; the images stay in that family (fg_start_info flag FG_START_NATIVE_IMAGES), so there is
 * no external-memory interop and no queue family transfer.</li>
 * <li>Presentation: while frame generation runs, Minecraft does not acquire an image of its own swapchain
 * (the mixin skips GpuSurface.acquireNextTexture), so it skips its blit and present too and its swapchain
 * sits idle under the mod's. The mod's swapchain is always on a child surface over the game window (a
 * Wayland subsurface, an X11 or Win32 child window): the game window already holds Minecraft's swapchain,
 * and a second one on the same window is refused (VK_ERROR_NATIVE_WINDOW_IN_USE_KHR) or, on Wayland, a
 * protocol error.</li>
 * <li>Synchronisation: the passes that fill a slot are recorded into Minecraft's own command buffers (the
 * guide pass right after DLSS-RR in Iris's composite hook, the HUD-less copy before the GUI, the final copy
 * and UI pass before Minecraft submits the frame). The frame's submission waits on the slot's vkDone at its
 * start and signals renderDone at its end; the frame goes to the present thread only after Minecraft's
 * vkQueueSubmit, so the present thread's wait always has its signal submitted first.</li>
 * </ul>
 * Errors turn frame generation off with a status line and a one-time notice; Minecraft presents again from
 * the next frame. Render thread only.
 */
public final class FgVkRuntime {
    private static final FgVkRuntime INSTANCE = new FgVkRuntime();
    private static final String STATUS = "Frame generation";
    static final String LATENCY_STATUS = "Frame generation latency";
    private static final int SLOTS = 2;
    private static final int WAIT_MS = 2000;
    private static final double ANCHOR_RANGE_BLOCKS = 4096.0;
    private static final double TELEPORT_BLOCKS = 16.0;
    /** VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, what Minecraft's encoder takes for semaphore operations. */
    private static final long ALL_COMMANDS_2 = 0x10000L;
    private static final int WINDOW_CHILD = 1;

    /** Minecraft's command encoder as frame generation uses it; FgHooks supplies the real one. */
    public interface Encoder {
        /** A command buffer, begun, that runs in the current submission once handed to {@link #execute}. */
        VkCommandBuffer begin();

        /** Ends cmd and appends it to the current submission. */
        void execute(VkCommandBuffer cmd);

        /** The current submission waits on the binary semaphore before what is recorded after this call. */
        void waitSemaphore(long semaphore, long stageMask2);

        /** The current submission signals the binary semaphore after what was recorded before this call. */
        void signalSemaphore(long semaphore, long stageMask2);
    }

    private FgNative fg;
    private String nativeProblem;
    private VkRrDevice dev;
    private FgVkPasses passes;
    private boolean started;
    private boolean restart;
    private String failure;
    private boolean teardownPending;
    /**
     * A wait on a slot's vkDone sits in Minecraft's current, not yet submitted submission (openSlot). Until
     * that submission goes out (afterSubmit), nothing of frame generation may be destroyed: the submission
     * would name a destroyed semaphore (0.9.0-reflex d48a893 crashed in the driver's vkQueueSubmit2 that way
     * when frame generation was turned off in the config screen: the slot was opened before the input poll,
     * the config saved during the tick, and beginFrame stopped before the submit).
     */
    private boolean waitQueued;
    private int multiFrameMax;

    private long sdlWindow;
    private int surfaceWidth;
    private int surfaceHeight;
    private boolean vsync;

    private final Slot[] slots = new Slot[SLOTS];
    private int frameIndex;
    private boolean slotOpen;
    private boolean acquireSkipped;
    private boolean pendingSubmit;
    private boolean haveGuides;
    private boolean haveHudless;
    private boolean resetNext = true;
    private int pendingGenerated;
    private CameraView current;
    private CameraView previous;
    private float jitterX;
    private float jitterY;
    private double[] anchor;
    private final FgNative.Frame frame = new FgNative.Frame();
    private final FgLatency latency = new FgLatency();
    private int lastGenerated;
    private volatile String debugLine = "off";
    private long lastStatusNanos;
    private long lastLogNanos;

    /** One image set, the motion staging buffer and the two semaphores. */
    private static final class Slot {
        long renderDone = VK_NULL_HANDLE;
        long vkDone = VK_NULL_HANDLE;
        DeviceImage color;
        DeviceImage hudless;
        DeviceImage ui;
        DeviceImage depth;
        DeviceImage motion;
        long motionScratch = VK_NULL_HANDLE;
        long motionScratchMemory = VK_NULL_HANDLE;
        long motionScratchBytes;
    }

    private FgVkRuntime() {
    }

    public static FgVkRuntime get() {
        return INSTANCE;
    }

    private FgSettings settings() {
        return FgRuntime.get().settings();
    }

    /** The config changed: an error from the last run is retried. */
    void settingsChanged() {
        failure = null;
    }

    private boolean wanted() {
        RrSettings rr = RrRuntime.get().settings();
        return settings().mode() != FgMode.OFF && rr != null && rr.enabled() && failure == null;
    }

    // Hooks, all on the render thread.

    /** VulkanGpuSurface's constructor: the SDL window its VkSurfaceKHR is on. */
    public void onSurface(long window) {
        sdlWindow = window;
    }

    /** VulkanGpuSurface.configure: Minecraft's swapchain size and whether it waits for vblank. */
    public void onConfigure(int width, int height, boolean vsyncOn) {
        surfaceWidth = width;
        surfaceHeight = height;
        vsync = vsyncOn;
        if (started) {
            try {
                FgRuntime.NativeWindow win = FgRuntime.nativeWindow(sdlWindow);
                fg.resize(width, height, win.logicalWidth(), win.logicalHeight(), vsyncOn);
            } catch (Throwable t) {
                fail("resize failed", t);
            }
        }
    }

    /**
     * Minecraft.run, before it polls input for the next frame: while frame generation runs, waits for the
     * frame's image set here (before input is read, so the wait does not age the input), then runs the low
     * latency sleep (Reflex or the frame cap) and starts the frame's Reflex markers.
     */
    public void frameStart(Encoder encoder) {
        if (!started || teardownPending || restart || failure != null || !wanted()) {
            return;
        }
        try {
            if (!slotOpen) {
                openSlot(encoder);
            }
            latency.frameStart(settings().lowLatency(), latency.capInterval(sdlWindow, vsync, lastGenerated));
        } catch (Throwable t) {
            fail("the low latency wait failed", t);
        }
    }

    /** GameRenderer.render is about to record the frame: simulation ends, render submission starts. */
    public void beforeRender() {
        if (started && failure == null) {
            try {
                latency.marker(FgNative.MARKER_SIMULATION_END);
                latency.marker(FgNative.MARKER_RENDERSUBMIT_START);
            } catch (Throwable t) {
                fail("a Reflex marker failed", t);
            }
        }
    }

    /** One line for the F3 screen. */
    public String debugLine() {
        return debugLine;
    }

    /**
     * Minecraft.renderFrame, before anything of the frame: stops or starts frame generation, waits for a
     * free image set and makes the frame's submission wait until the present thread has released it.
     */
    public void beginFrame(Encoder encoder) {
        try {
            if (waitQueued && (teardownPending || restart || (started && !wanted()))) {
                // Stop after this frame's submission: Minecraft acquires and presents this frame itself
                // (skipAcquire is false while teardownPending), the mod's passes skip it, and the queued wait
                // on vkDone, already signalled by the present thread, goes out with the submit.
                teardownPending = true;
                return;
            }
            if (teardownPending) {
                teardownPending = false;
                stop();
            }
            if (restart || (started && !wanted())) {
                restart = false;
                stop();
                if (failure == null) {
                    RrStatus.set(STATUS, settings().mode() == FgMode.OFF ? "off (config)" : "restarting");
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
            openSlot(encoder);
        } catch (Throwable t) {
            fail("the present thread stopped", t);
        }
    }

    /** Waits for the frame's image set and makes the next submission wait until the present thread freed it. */
    private void openSlot(Encoder encoder) {
        int s = frameIndex % SLOTS;
        int r = fg.beginSlot(s, WAIT_MS);
        if (r == 1) {
            encoder.waitSemaphore(slots[s].vkDone, ALL_COMMANDS_2);
            waitQueued = true;
        }
        slotOpen = true;
        acquireSkipped = false;
        pendingSubmit = false;
        haveGuides = false;
        haveHudless = false;
    }

    /**
     * Minecraft.renderFrame's GpuSurface.acquireNextTexture: true when frame generation presents this frame,
     * so Minecraft must not acquire (it then skips its blit and present too).
     */
    public boolean skipAcquire() {
        if (started && slotOpen && failure == null && !teardownPending) {
            acquireSkipped = true;
            return true;
        }
        return false;
    }

    /**
     * Iris's composite hook, right after DLSS-RR was recorded into cmd: the pack's guide buffer (SSBO 9,
     * motion and linear depth at render size) belongs to this frame. jx, jy are the jitter in render pixels as
     * the OpenGL path hands it over. reset is true when RR's history resets this frame (a new pipeline, a new
     * render size, a teleport): a scene change for DLSS-G too.
     */
    public void onRrFrame(VkRrDevice device, VkCommandBuffer cmd, long guideBuffer, int renderWidth,
                          int renderHeight, CameraView view, float jx, float jy, boolean reset) {
        dev = device;
        if (!started || !slotOpen || !acquireSkipped || view == null || failure != null) {
            return;
        }
        try {
            Slot slot = slots[frameIndex % SLOTS];
            slot.depth = ensure(slot.depth, "fg-depth", DeviceImage.R32F, renderWidth, renderHeight);
            slot.motion = ensure(slot.motion, "fg-motion", DeviceImage.RG16F, renderWidth, renderHeight);
            ensureScratch(slot, 4L * renderWidth * renderHeight);
            float[] p = view.projection();
            FgSettings s = settings();
            passes.guides(cmd, frameIndex % SLOTS, guideBuffer, slot.depth, slot.motionScratch, slot.motion, p[10],
                p[14], s.invertMotionX() ? -1f : 1f, s.invertMotionY() ? 1f : -1f);
            current = view;
            if (reset) {
                resetNext = true;
            }
            jitterX = jx;
            jitterY = jy;
            haveGuides = true;
        } catch (Throwable t) {
            fail("the guide pass failed", t);
        }
    }

    /** Just before the GUI is drawn: image (GENERAL, OpenGL row order) holds the frame without HUD. */
    public void captureHudless(Encoder encoder, long image, int w, int h) {
        if (!started || !slotOpen || !acquireSkipped || failure != null || !settings().uiRecomposition()) {
            return;
        }
        try {
            Slot slot = slots[frameIndex % SLOTS];
            slot.hudless = ensure(slot.hudless, "fg-hudless", DeviceImage.RGBA8, w, h);
            VkCommandBuffer cmd = encoder.begin();
            passes.copyUpright(cmd, frameIndex % SLOTS, image, w, h, slot.hudless, null, null);
            encoder.execute(cmd);
            haveHudless = true;
        } catch (Throwable t) {
            fail("the HUD-less copy failed", t);
        }
    }

    /**
     * Minecraft.renderFrame, before it submits the frame: copies the finished frame (image, w x h, with the
     * GUI), builds the UI image and makes the submission signal the slot's renderDone. gameFrame is false for
     * menus and frames without a level; those pass through.
     */
    public void endFrame(Encoder encoder, long image, int w, int h, boolean gameFrame) {
        if (!started || !slotOpen || !acquireSkipped || failure != null) {
            return;
        }
        try {
            int index = frameIndex % SLOTS;
            Slot slot = slots[index];
            slot.color = ensure(slot.color, "fg-color", DeviceImage.RGBA8, w, h);
            boolean hud = haveHudless && slot.hudless != null && slot.hudless.width == w && slot.hudless.height == h;
            if (hud) {
                slot.ui = ensure(slot.ui, "fg-ui", DeviceImage.RGBA8, w, h);
            }
            VkCommandBuffer cmd = encoder.begin();
            passes.copyUpright(cmd, index, image, w, h, slot.color, hud ? slot.hudless : null, hud ? slot.ui : null);
            encoder.execute(cmd);
            encoder.signalSemaphore(slot.renderDone, ALL_COMMANDS_2);

            FgSettings s = settings();
            int generated = Math.min(s.mode().generated, multiFrameMax);
            boolean guides = haveGuides && slot.depth != null && current != null;
            if (!gameFrame || !guides) {
                generated = 0;
            }
            FgNative.Frame f = frame;
            f.nativeImages = new Ngx.Image[] {slot.color, hud ? slot.hudless : null, hud ? slot.ui : null,
                generated > 0 ? slot.depth : null, generated > 0 ? slot.motion : null};
            f.glDone = slot.renderDone;
            f.vkDone = slot.vkDone;
            f.slot = index;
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
                // The OpenGL path's rules: motion in pixels (scale 1, or 1 / size with the debug toggle) and the
                // jitter's Y negated, as the guides pass stores the images upright like FgGl's.
                FgMatrices.fillMotion(f, s, slot.motion.width, slot.motion.height, jitterX, jitterY);
            } else {
                f.reset = true;
            }
            pendingGenerated = generated;
            pendingSubmit = true;
        } catch (Throwable t) {
            fail("copying the frame failed", t);
        }
    }

    /**
     * Minecraft.renderFrame, right after CommandEncoder.submit: the frame's renderDone signal is now
     * submitted, so the present thread may wait on it.
     */
    public void afterSubmit() {
        // Minecraft's submission, with any wait openSlot queued into it, has gone out.
        waitQueued = false;
        if (!pendingSubmit) {
            return;
        }
        pendingSubmit = false;
        try {
            latency.beforeHandOff();
            fg.submit(frame);
            latency.handedOff();
            lastGenerated = pendingGenerated;
            boolean guides = frame.multiFrameCount > 0;
            frameIndex++;
            slotOpen = false;
            resetNext = pendingGenerated == 0;
            previous = guides ? current : null;
            current = null;
            report(pendingGenerated);
        } catch (Throwable t) {
            fail("handing the frame to the present thread failed", t);
        }
    }

    private DeviceImage ensure(DeviceImage img, String name, int format, int w, int h) {
        if (img != null && img.width == w && img.height == h) {
            return img;
        }
        if (img != null) {
            // Earlier frames may still read it; the present thread is done with it (beginSlot).
            dev.waitQueueIdle();
            img.close();
        }
        DeviceImage created = new DeviceImage(dev, name, format, w, h);
        try {
            dev.submitOnce(cmd -> {
                try (MemoryStack stack = stackPush()) {
                    VkImageMemoryBarrier.Buffer b = VkImageMemoryBarrier.calloc(1, stack);
                    FgVkPasses.transition(b.get(0), created.image, VK_IMAGE_LAYOUT_UNDEFINED,
                        VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, 0, VK_ACCESS_SHADER_READ_BIT);
                    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
                        null, null, b);
                }
            });
        } catch (RuntimeException e) {
            created.close();
            throw e;
        }
        return created;
    }

    private void ensureScratch(Slot slot, long bytes) {
        if (slot.motionScratch != VK_NULL_HANDLE && slot.motionScratchBytes == bytes) {
            return;
        }
        VkDevice device = dev.device();
        if (slot.motionScratch != VK_NULL_HANDLE) {
            dev.waitQueueIdle();
            freeScratch(slot);
        }
        try (MemoryStack stack = stackPush()) {
            LongBuffer p = stack.mallocLong(1);
            VkRrDevice.check(vkCreateBuffer(device, VkBufferCreateInfo.calloc(stack).sType$Default().size(bytes)
                .usage(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, p), "vkCreateBuffer (fg-motion staging)");
            slot.motionScratch = p.get(0);
            VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
            vkGetBufferMemoryRequirements(device, slot.motionScratch, req);
            VkRrDevice.check(vkAllocateMemory(device, VkMemoryAllocateInfo.calloc(stack).sType$Default()
                .allocationSize(req.size())
                .memoryTypeIndex(dev.findMemoryType(req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)), null, p),
                "vkAllocateMemory (fg-motion staging)");
            slot.motionScratchMemory = p.get(0);
            VkRrDevice.check(vkBindBufferMemory(device, slot.motionScratch, slot.motionScratchMemory, 0),
                "vkBindBufferMemory (fg-motion staging)");
            slot.motionScratchBytes = bytes;
        } catch (RuntimeException e) {
            freeScratch(slot);
            throw e;
        }
    }

    private void freeScratch(Slot slot) {
        if (slot.motionScratch != VK_NULL_HANDLE) {
            vkDestroyBuffer(dev.device(), slot.motionScratch, null);
        }
        if (slot.motionScratchMemory != VK_NULL_HANDLE) {
            vkFreeMemory(dev.device(), slot.motionScratchMemory, null);
        }
        slot.motionScratch = VK_NULL_HANDLE;
        slot.motionScratchMemory = VK_NULL_HANDLE;
        slot.motionScratchBytes = 0;
    }

    private long semaphore() {
        try (MemoryStack stack = stackPush()) {
            LongBuffer p = stack.mallocLong(1);
            VkRrDevice.check(vkCreateSemaphore(dev.device(), VkSemaphoreCreateInfo.calloc(stack).sType$Default(), null,
                p), "vkCreateSemaphore (frame generation)");
            return p.get(0);
        }
    }

    /** Sets status and failure; returns false. */
    private boolean refuse(String why) {
        failure = why;
        RrStatus.set(STATUS, "FAIL: " + why);
        FgNotice.problem(why);
        return false;
    }

    private boolean start() {
        RrSettings rr = RrRuntime.get().settings();
        if (dev == null || !VkRrRuntime.get().isReady()) {
            String why = "waiting: starts once DLSS-RR runs on Minecraft's Vulkan device (shaderpack with DLSS-RR, "
                + "in a world)";
            RrStatus.setIfChanged(STATUS, why);
            FgNotice.waiting(why);
            return false;
        }
        Ngx shim = VkNgxBoot.shim();
        if (fg == null && shim != null) {
            StringBuilder why = new StringBuilder();
            fg = FgNative.load(shim.shimPath, why);
            nativeProblem = fg == null ? why.toString() : null;
        }
        if (fg == null) {
            return refuse("shim: " + (shim == null ? VkNgxBoot.shimProblem() : nativeProblem));
        }
        if (fg.abi() < FgNative.PRE_LATENCY_ABI_VERSION) {
            return refuse("frame generation on the Vulkan backend needs the shim's frame generation ABI "
                + FgNative.ABI_VERSION + " (or " + FgNative.PRE_LATENCY_ABI_VERSION + " without Reflex); the "
                + "installed shim has " + fg.abi() + " (install the shim from the same build as the jar)");
        }
        String boot = VkNgxBoot.fgProblem();
        if (boot != null) {
            return refuse(boot);
        }
        String queue = FgVkQueue.problem();
        if (queue != null) {
            return refuse(queue);
        }
        if (FgVkQueue.family() != dev.queueFamily()) {
            return refuse("frame generation's queue is in family " + FgVkQueue.family() + ", Minecraft renders in "
                + dev.queueFamily());
        }
        if (sdlWindow == 0 || surfaceWidth <= 0 || surfaceHeight <= 0) {
            RrStatus.setIfChanged(STATUS, "waiting for the window");
            return false;
        }
        if (Ngx.findNvidiaLibrary(rr.dllDir(), FgNative.FG_DLL_NAME) == null) {
            return refuse(FgNative.FG_DLL_NAME + " is missing from " + rr.dllDir().toAbsolutePath());
        }
        try {
            FgNative.Capability cap = fg.query();
            RrStatus.set("Frame generation support", String.format(Locale.ROOT,
                "DLSS-G available=%s, MultiFrameCountMax=%d (%s), needs updated driver=%s, feature init result 0x%x "
                    + "(Vulkan backend)", cap.available(), cap.multiFrameCountMax(), maxText(cap.multiFrameCountMax()),
                cap.needsUpdatedDriver(), cap.featureInitResult()));
            if (!cap.available()) {
                return refuse("NGX reports DLSS-G as unavailable (see Frame generation support)");
            }
            multiFrameMax = Math.max(1, cap.multiFrameCountMax());
            FgRuntime.NativeWindow win = FgRuntime.nativeWindow(sdlWindow);
            if (win.problem() != null) {
                return refuse(win.problem());
            }
            passes = new FgVkPasses(dev, SLOTS);
            for (int i = 0; i < SLOTS; i++) {
                Slot s = new Slot();
                slots[i] = s;
                s.renderDone = semaphore();
                s.vkDone = semaphore();
            }
            // Reflex needs the shim's low latency functions and a device made with VK_NV_low_latency2.
            boolean lowLatency = fg.hasLatency() && VkNgxBoot.lowLatencyEnabled();
            // Experimental (PHASERR_REFLEX_IDS=1): the real frame's present carries the Reflex frame id.
            boolean presentIds = lowLatency && FgReflexIds.ENABLED && VkNgxBoot.presentIdFeature();
            // The game window holds Minecraft's own swapchain, so the mod's always goes on a child surface.
            fg.start(new FgNative.StartInfo(dev.instance().address(), dev.physicalDevice().address(),
                dev.device().address(), dev.vkGetInstanceProcAddr(), dev.vkGetDeviceProcAddr(), win.window(),
                FgVkQueue.family(), FgVkQueue.index(), surfaceWidth, surfaceHeight, vsync, WINDOW_CHILD,
                dev.timestampPeriodNs(), dev.timestampValidBits(), win.display(), win.system(), win.logicalWidth(),
                win.logicalHeight(), FgNative.START_NATIVE_IMAGES | (lowLatency ? FgNative.START_LOW_LATENCY : 0)
                | (presentIds ? FgNative.START_PRESENT_ID : 0)));
            started = true;
            frameIndex = 0;
            slotOpen = false;
            resetNext = true;
            previous = null;
            anchor = null;
            String note = fg.lastError();
            String reflexProblem = !fg.hasLatency() ? "the shim is from an older build (frame generation ABI "
                + fg.abi() + ")" : !VkNgxBoot.lowLatencyEnabled() ? VkNgxBoot.lowLatencyProblem() : null;
            boolean reflex = lowLatency && fg.latencyMode(0, 0);
            if (lowLatency && !reflex) {
                reflexProblem = fg.lastError();
            }
            latency.attach(fg, reflex, reflexProblem);
            lastGenerated = 0;
            RrLog.info("Frame generation started on the Vulkan backend: " + settings().mode() + ", swapchain "
                + surfaceWidth + "x" + surfaceHeight + " on a child surface, present queue " + FgVkQueue.index()
                + " of family " + FgVkQueue.family() + (note.isEmpty() ? "" : " (" + note + ")") + "; Reflex "
                + (reflex ? "available" : "unavailable: " + reflexProblem) + ", low latency setting "
                + settings().lowLatency() + (FgReflexIds.ENABLED ? ", PHASERR_REFLEX_IDS: submissions tagged, present "
                + "ids " + (presentIds ? "on" : "off (no presentId feature)") : ""));
            RrStatus.set(STATUS, "started (Vulkan backend)" + (note.isEmpty() ? "" : " (" + note + ")"));
            FgNotice.running();
            return true;
        } catch (Throwable t) {
            fail("start failed", t);
            return false;
        }
    }

    private static String maxText(int max) {
        return max >= 3 ? "2x, 3x and 4x" : max == 2 ? "2x and 3x" : "2x only";
    }

    private void report(int generated) {
        long now = System.nanoTime();
        if (now - lastStatusNanos < 1_000_000_000L) {
            return;
        }
        lastStatusNanos = now;
        double[] st = fg.stats();
        String text = String.format(Locale.ROOT,
            "%s (Vulkan backend): presented %.1f fps (real %.1f, generated %.1f), interval %.2f ms +- %.2f, "
                + "DLSS-G GPU %.2f ms, ready %.1f ms after submit (queued %.1f), %d generated per real frame%s, "
                + "dropped late %d, dropped by DLSS-G %d, %s on the %s window, max %s",
            settings().mode(), st[0], st[1], st[2], st[3], st[4], st[5], st[11], st[12], (int) st[8],
            generated == 0 ? " (passing through: menu, no RR guides or Present only)" : "", (long) st[6],
            (long) st[10], presentMode((int) st[9]), st[7] != 0 ? "child" : "game", maxText(multiFrameMax));
        RrStatus.setQuiet(STATUS, text);
        String lat = latency.describe(settings().lowLatency(), st, vsync);
        RrStatus.setQuiet(LATENCY_STATUS, lat);
        debugLine = String.format(Locale.ROOT, "%s %.0f fps (real %.0f), %s", settings().mode(), st[0], st[1],
            latency.shortText(settings().lowLatency(), st));
        if (now - lastLogNanos >= 10_000_000_000L) {
            lastLogNanos = now;
            RrLog.info(STATUS + ": " + text);
            RrLog.info(LATENCY_STATUS + ": " + lat);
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

    /**
     * Turns frame generation off. The objects go at the start of the next frame: commands of this frame that
     * Minecraft has not submitted yet may still name them.
     */
    private void fail(String what, Throwable t) {
        String detail = t == null ? "" : ": " + t.getMessage();
        if (t != null) {
            RrLog.error("Frame generation stopped (Vulkan backend): " + what, t);
        } else {
            RrLog.error("Frame generation stopped (Vulkan backend): " + what);
        }
        failure = what + detail;
        teardownPending = true;
        pendingSubmit = false;
        RrStatus.set(STATUS, "FAIL (press Save in the config screen to retry): " + failure);
        FgNotice.problem(failure);
    }

    /** Stops the present thread and frees everything; Minecraft presents again from the next frame. */
    private void stop() {
        // The render thread's Reflex calls end first; the shim then stops its sleep thread before the present
        // thread's swapchain goes (fg_stop's destroyAll).
        latency.detach();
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
        debugLine = "off";
        if (dev != null) {
            dev.waitQueueIdle();
        }
        for (int i = 0; i < SLOTS; i++) {
            Slot s = slots[i];
            if (s == null) {
                continue;
            }
            for (DeviceImage img : new DeviceImage[] {s.color, s.hudless, s.ui, s.depth, s.motion}) {
                if (img != null) {
                    try {
                        img.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            freeScratch(s);
            for (long sem : new long[] {s.renderDone, s.vkDone}) {
                if (sem != VK_NULL_HANDLE) {
                    vkDestroySemaphore(dev.device(), sem, null);
                }
            }
            slots[i] = null;
        }
        if (passes != null) {
            try {
                passes.close();
            } catch (Throwable ignored) {
            }
            passes = null;
        }
        slotOpen = false;
        acquireSkipped = false;
        pendingSubmit = false;
        previous = null;
        current = null;
    }

    /** Minecraft is destroying its Vulkan device: stops the present thread and frees everything now. */
    public void shutdown() {
        try {
            // Minecraft destroys its device: its pending submission is never submitted.
            teardownPending = false;
            waitQueued = false;
            stop();
        } catch (Throwable t) {
            RrLog.warn("Frame generation shutdown failed: " + t);
        }
        fg = null;
        dev = null;
    }

    private static double distance(double[] a, CameraView v) {
        return Math.sqrt(sq(v.x() - a[0]) + sq(v.y() - a[1]) + sq(v.z() - a[2]));
    }

    private static double sq(double d) {
        return d * d;
    }
}
